//! "Ask FRIDAY" plugin: receives text or a link shared from a phone, asks
//! FRIDAY via `friday-ctl goal --json <request>`, and returns its answer to the phone.
//! Under the Ask FRIDAY permission (`kdeconnect.pocketdesk.friday_ask`).
//! A phone without it hears `not_allowed` at once.
//! Never logs text, question, or answer (lengths only).

use dashmap::DashSet;
use friday_mobile_core::error::Result;
use friday_mobile_core::protocol::friday_ask::{
    AWAY_SUMMARY, AWAY_SUMMARY_REPLY, FRIDAY_ACK, FRIDAY_ANSWER, FRIDAY_ASK, FRIDAY_FEED,
    FRIDAY_FEED_REPLY, FRIDAY_PANIC, FRIDAY_UNDO, FRIDAY_UNDO_REPLY, WALK_AWAY, WALK_AWAY_REPLY,
    answer_error_body, answer_ok_body, ask_of, away_summary_reply_body, feed_error_body,
    feed_reply_from_ctl, id_of, request_text, undo_reply_body, walk_away_off_body,
    walk_away_reply_body, with_actions_done, with_id,
};
use friday_mobile_core::protocol::kdeconnect::{DeviceSender, NetworkPacket, Plugin};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// How long to wait before killing `friday-ctl`: 130 s.
const TIMEOUT: Duration = Duration::from_secs(130);

/// Active ask requests by device id, allowing only one ask at a time per phone.
static ACTIVE_ASKS: LazyLock<DashSet<String>> = LazyLock::new(Default::default);

/// Most unacknowledged answers kept per phone.
const MAX_UNACKED: usize = 10;

/// How long an answer waits for the phone's acknowledgement: 15 minutes.
const UNACKED_FOR: Duration = Duration::from_secs(15 * 60);

/// Answers the phone has not acknowledged, per device id, oldest first.
/// Memory only: never written to disk, gone when the daemon restarts.
#[derive(Default)]
pub struct UnackedAnswers(Mutex<PerDevice>);

/// One device's kept answers: `(request id, answer body, when kept)`.
type PerDevice = HashMap<String, Vec<(String, serde_json::Value, Instant)>>;

impl UnackedAnswers {
    fn lock(&self) -> std::sync::MutexGuard<'_, PerDevice> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Keep `body` (an answer, never an error) under the request `id`; the
    /// oldest goes when the phone already has [`MAX_UNACKED`].
    pub fn keep(&self, device: &str, id: &str, body: serde_json::Value, now: Instant) {
        let mut all = self.lock();
        let list = all.entry(device.to_string()).or_default();
        list.retain(|(kept, _, at)| kept != id && now.duration_since(*at) < UNACKED_FOR);
        list.push((id.to_string(), body, now));
        if list.len() > MAX_UNACKED {
            list.remove(0);
        }
    }

    /// The kept answer to `id`, if it is still within [`UNACKED_FOR`].
    pub fn replay(&self, device: &str, id: &str, now: Instant) -> Option<serde_json::Value> {
        self.lock()
            .get(device)?
            .iter()
            .find_map(|(kept, body, at)| {
                (kept == id && now.duration_since(*at) < UNACKED_FOR).then(|| body.clone())
            })
    }

    /// The phone stored the answer to `id`: forget it.
    pub fn ack(&self, device: &str, id: &str) {
        let mut all = self.lock();
        if let Some(list) = all.get_mut(device) {
            list.retain(|(kept, _, _)| kept != id);
            if list.is_empty() {
                all.remove(device);
            }
        }
    }

    /// How many answers wait for this phone to acknowledge them.
    pub fn count(&self, device: &str, now: Instant) -> usize {
        self.lock().get(device).map_or(0, |list| {
            list.iter()
                .filter(|(_, _, at)| now.duration_since(*at) < UNACKED_FOR)
                .count()
        })
    }
}

/// The answers the phones have not yet acknowledged.
pub static UNACKED: LazyLock<UnackedAnswers> = LazyLock::new(Default::default);

/// RAII guard ensuring a phone is removed from `ACTIVE_ASKS` when its turn completes.
struct AskGuard(String);

impl Drop for AskGuard {
    fn drop(&mut self) {
        ACTIVE_ASKS.remove(&self.0);
    }
}

/// Look for `friday-ctl` (or `friday-ctl.exe` on Windows) on `PATH`.
pub fn find_friday_ctl() -> Option<PathBuf> {
    find_on_path(if cfg!(windows) {
        "friday-ctl.exe"
    } else {
        "friday-ctl"
    })
}

/// Look for FRIDAY's `friday` command on `PATH` (Linux; it carries the panic switch).
pub fn find_friday() -> Option<PathBuf> {
    if cfg!(windows) {
        None
    } else {
        find_on_path("friday")
    }
}

/// An executable file called `binary` in one of `PATH`'s folders.
fn find_on_path(binary: &str) -> Option<PathBuf> {
    let path = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path) {
        let candidate = dir.join(binary);
        if candidate.is_file() {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                if candidate
                    .metadata()
                    .is_ok_and(|meta| meta.permissions().mode() & 0o111 != 0)
                {
                    return Some(candidate);
                }
            }
            #[cfg(not(unix))]
            {
                return Some(candidate);
            }
        }
    }
    None
}

async fn run_ctl_output(
    binary: &Path,
    args: &[&str],
    timeout: Duration,
    wait_env: Option<(&str, &str)>,
) -> std::result::Result<(Option<i32>, Vec<u8>, Vec<u8>), &'static str> {
    let mut cmd = tokio::process::Command::new(binary);
    cmd.args(args)
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    if let Some((k, v)) = wait_env {
        cmd.env(k, v);
    }

    #[cfg(windows)]
    {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let child = cmd.spawn().map_err(|e| {
        tracing::warn!("Could not start friday-ctl: {e}");
        "failed"
    })?;

    match tokio::time::timeout(timeout, child.wait_with_output()).await {
        Ok(Ok(output)) => Ok((output.status.code(), output.stdout, output.stderr)),
        Ok(Err(e)) => {
            tracing::warn!("Failed waiting for friday-ctl: {e}");
            Err("failed")
        }
        Err(_) => Err("timed_out"),
    }
}

/// Run `friday-ctl goal --json --new-conversation <request>` (args, never a
/// shell). A new conversation each time, so a phone ask neither sees nor
/// joins what was asked at the desk.
pub async fn run_goal(
    binary: &Path,
    request: &str,
) -> std::result::Result<(Option<i32>, Vec<u8>, Vec<u8>), &'static str> {
    run_ctl_output(
        binary,
        &["goal", "--json", "--new-conversation", request],
        TIMEOUT,
        Some(("FRIDAY_CTL_WAIT_SECS", "120")),
    )
    .await
}

const FEED_TIMEOUT: Duration = Duration::from_secs(10);
const UNDO_TIMEOUT: Duration = Duration::from_secs(15);
const PRESENCE_TIMEOUT: Duration = Duration::from_secs(5);

/// Ask `friday-ctl undo-feed count <since_unix> --json` how many autonomous
/// actions completed since `since_unix`. Returns 0 on any error or when off.
pub async fn run_arrive_count(binary: &Path, since_unix: u64) -> usize {
    if since_unix == 0 {
        return 0;
    }
    let since = since_unix.to_string();
    match run_ctl_output(
        binary,
        &["undo-feed", "count", &since, "--json"],
        PRESENCE_TIMEOUT,
        None,
    )
    .await
    {
        Ok((Some(0), stdout, _)) => parse_last_json(&stdout)
            .and_then(|v| v.get("count").and_then(|c| c.as_u64()))
            .unwrap_or(0) as usize,
        _ => 0,
    }
}

/// Ask `friday-ctl walk-away --json` how many agent runs are going right now,
/// pairing it with `screen_locked` if known.
pub async fn run_walk_away(binary: &Path, screen_locked: Option<bool>) -> serde_json::Value {
    match run_ctl_output(binary, &["walk-away", "--json"], PRESENCE_TIMEOUT, None).await {
        Ok((Some(0), stdout, _)) => match parse_last_json(&stdout) {
            Some(v) if v.get("off").and_then(|b| b.as_bool()) == Some(true) => walk_away_off_body(),
            Some(v) => match v.get("agents_running").and_then(|n| n.as_u64()) {
                Some(n) => walk_away_reply_body(n as usize, screen_locked),
                None => walk_away_off_body(),
            },
            None => walk_away_off_body(),
        },
        _ => walk_away_off_body(),
    }
}

fn parse_last_json(stdout: &[u8]) -> Option<serde_json::Value> {
    String::from_utf8_lossy(stdout)
        .lines()
        .rev()
        .find_map(|l| serde_json::from_str::<serde_json::Value>(l.trim()).ok())
}

/// Run `friday-ctl undo-feed --json` and return a sanitized [`FRIDAY_FEED_REPLY`] body.
pub async fn run_feed(binary: &Path) -> serde_json::Value {
    match run_ctl_output(binary, &["undo-feed", "--json"], FEED_TIMEOUT, None).await {
        Ok((Some(0), stdout, _)) => match parse_last_json(&stdout) {
            Some(v) => feed_reply_from_ctl(&v),
            None => feed_error_body("failed", None),
        },
        Ok((_, stdout, _)) => {
            let detail = parse_last_json(&stdout)
                .and_then(|v| v.get("error").and_then(|e| e.as_str()).map(str::to_string));
            feed_error_body("failed", detail.as_deref())
        }
        Err(reason) => feed_error_body(reason, None),
    }
}

/// Run `friday-ctl undo-feed undo <id> --json` and return a [`FRIDAY_UNDO_REPLY`] body.
pub async fn run_undo(binary: &Path, id: &str) -> serde_json::Value {
    match run_ctl_output(
        binary,
        &["undo-feed", "undo", id, "--json"],
        UNDO_TIMEOUT,
        None,
    )
    .await
    {
        Ok((code, stdout, _)) => {
            if let Some(v) = parse_last_json(&stdout) {
                let ok = v
                    .get("ok")
                    .and_then(|b| b.as_bool())
                    .unwrap_or(code == Some(0));
                let msg = v.get("message").and_then(|s| s.as_str());
                let err = v.get("error").and_then(|s| s.as_str());
                return undo_reply_body(
                    Some(id),
                    ok,
                    msg,
                    if ok { None } else { err.or(Some("cant")) },
                );
            }
            undo_reply_body(
                Some(id),
                code == Some(0),
                None,
                if code == Some(0) { None } else { Some("cant") },
            )
        }
        Err(reason) => undo_reply_body(Some(id), false, None, Some(reason)),
    }
}

/// Run `friday panic on` (args, never a shell), at most [`PANIC_TIMEOUT`]:
/// FRIDAY's own line on success, `failed` with its words otherwise.
pub async fn run_panic(binary: &Path) -> serde_json::Value {
    let mut cmd = tokio::process::Command::new(binary);
    cmd.arg("panic")
        .arg("on")
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    let Ok(child) = cmd.spawn() else {
        return answer_error_body("failed", None);
    };
    match tokio::time::timeout(PANIC_TIMEOUT, child.wait_with_output()).await {
        Ok(Ok(out)) if out.status.success() => {
            let said = String::from_utf8_lossy(&out.stdout).trim().to_string();
            answer_ok_body(if said.is_empty() {
                "FRIDAY is stopped."
            } else {
                &said
            })
        }
        Ok(Ok(out)) => {
            answer_error_body("failed", Some(String::from_utf8_lossy(&out.stderr).trim()))
        }
        Ok(Err(_)) => answer_error_body("failed", None),
        Err(_) => answer_error_body("timed_out", None),
    }
}

/// How long `friday panic on` may take: it stops a few user services.
const PANIC_TIMEOUT: Duration = Duration::from_secs(20);

/// Parse the output of `friday-ctl goal --json`:
/// exit 0 -> {answer: result};
/// exit 3 -> needs_confirmation;
/// exit 4 -> timed_out;
/// exit 5 -> not_running;
/// else failed (send FRIDAY's `error` text along as `detail`, max 300 chars).
pub fn parse_friday_output(
    exit_code: Option<i32>,
    stdout: &[u8],
    _stderr: &[u8],
) -> serde_json::Value {
    // The one JSON line `--json` prints (specs/ask-json.md in FRIDAY).
    let reply = String::from_utf8_lossy(stdout)
        .lines()
        .find_map(|l| serde_json::from_str::<serde_json::Value>(l.trim()).ok());
    let field = |k: &str| {
        reply
            .as_ref()
            .and_then(|v| v.get(k))
            .and_then(|v| v.as_str())
            .map(str::to_string)
    };
    match exit_code {
        Some(0) => match field("result") {
            Some(answer) => answer_ok_body(&answer),
            None => answer_error_body("failed", None),
        },
        Some(3) => answer_error_body("needs_confirmation", None),
        Some(4) => answer_error_body("timed_out", None),
        Some(5) => answer_error_body("not_running", None),
        // FRIDAY's own words for why; never its raw output.
        _ => answer_error_body("failed", field("error").as_deref()),
    }
}

/// A phone without the Ask FRIDAY permission hears `not_allowed` at once.
pub async fn answer_denied(packet: &NetworkPacket, sender: &dyn DeviceSender) {
    if packet.packet_type == FRIDAY_ASK || packet.packet_type == FRIDAY_PANIC {
        let _ = sender
            .send_packet(
                &NetworkPacket::new(FRIDAY_ANSWER)
                    .with_body(answer_error_body("not_allowed", None)),
            )
            .await;
    } else if packet.packet_type == FRIDAY_FEED {
        let _ = sender
            .send_packet(
                &NetworkPacket::new(FRIDAY_FEED_REPLY)
                    .with_body(feed_error_body("not_allowed", None)),
            )
            .await;
    } else if packet.packet_type == FRIDAY_UNDO {
        let id = id_of(&packet.body);
        let _ = sender
            .send_packet(
                &NetworkPacket::new(FRIDAY_UNDO_REPLY).with_body(undo_reply_body(
                    id.as_deref(),
                    false,
                    None,
                    Some("not_allowed"),
                )),
            )
            .await;
    } else if packet.packet_type == WALK_AWAY {
        let _ = sender
            .send_packet(
                &NetworkPacket::new(WALK_AWAY_REPLY)
                    .with_body(answer_error_body("not_allowed", None)),
            )
            .await;
    }
}

/// The plugin asking FRIDAY on this computer for the phone.
pub struct FridayAskPlugin;

impl FridayAskPlugin {
    pub fn new() -> Self {
        Self
    }
}

impl Default for FridayAskPlugin {
    fn default() -> Self {
        Self::new()
    }
}

#[async_trait::async_trait]
impl Plugin for FridayAskPlugin {
    fn name(&self) -> &'static str {
        "friday_ask"
    }

    fn incoming_capabilities(&self) -> &'static [&'static str] {
        &[
            FRIDAY_ASK,
            FRIDAY_PANIC,
            FRIDAY_ACK,
            AWAY_SUMMARY,
            FRIDAY_FEED,
            FRIDAY_UNDO,
            WALK_AWAY,
        ]
    }

    fn outgoing_capabilities(&self) -> &'static [&'static str] {
        &[
            FRIDAY_ANSWER,
            AWAY_SUMMARY_REPLY,
            FRIDAY_FEED_REPLY,
            FRIDAY_UNDO_REPLY,
            WALK_AWAY_REPLY,
        ]
    }

    async fn handle_packet(&self, packet: &NetworkPacket, sender: &dyn DeviceSender) -> Result<()> {
        if packet.packet_type == FRIDAY_PANIC {
            tracing::info!(device = %sender.device_id(), "A phone stopped FRIDAY (panic switch)");
            let body = match find_friday() {
                Some(friday) => run_panic(&friday).await,
                None => answer_error_body("not_installed", None),
            };
            return sender
                .send_packet(&NetworkPacket::new(FRIDAY_ANSWER).with_body(body))
                .await;
        }
        if packet.packet_type == FRIDAY_FEED {
            let body = match find_friday_ctl() {
                Some(ctl) => run_feed(&ctl).await,
                None => feed_error_body("not_installed", None),
            };
            return sender
                .send_packet(&NetworkPacket::new(FRIDAY_FEED_REPLY).with_body(body))
                .await;
        }
        if packet.packet_type == FRIDAY_UNDO {
            let Some(id) = id_of(&packet.body) else {
                return sender
                    .send_packet(
                        &NetworkPacket::new(FRIDAY_UNDO_REPLY).with_body(undo_reply_body(
                            None,
                            false,
                            None,
                            Some("empty"),
                        )),
                    )
                    .await;
            };
            let body = match find_friday_ctl() {
                Some(ctl) => run_undo(&ctl, &id).await,
                None => undo_reply_body(Some(&id), false, None, Some("not_installed")),
            };
            return sender
                .send_packet(&NetworkPacket::new(FRIDAY_UNDO_REPLY).with_body(body))
                .await;
        }
        if packet.packet_type == AWAY_SUMMARY {
            // Counts only. Alerts and PAM approval requests are not kept for a
            // phone that was away (a missed alert is dropped, an approval times
            // out), so those two are always 0.
            let since_unix = packet
                .body
                .get("since_unix")
                .and_then(|v| v.as_u64())
                .unwrap_or(0);
            let actions_done = match (since_unix > 0, find_friday_ctl()) {
                (true, Some(ctl)) => run_arrive_count(&ctl, since_unix).await,
                _ => 0,
            };
            let now = Instant::now();
            let body = with_actions_done(
                away_summary_reply_body(
                    UNACKED.count(sender.device_id(), now),
                    0,
                    crate::asks::waiting_count(),
                    0,
                ),
                actions_done,
            );
            return sender
                .send_packet(&NetworkPacket::new(AWAY_SUMMARY_REPLY).with_body(body))
                .await;
        }
        if packet.packet_type == WALK_AWAY {
            let locked = crate::privacy::session_locked();
            let body = match find_friday_ctl() {
                Some(ctl) => run_walk_away(&ctl, locked).await,
                None => walk_away_off_body(),
            };
            return sender
                .send_packet(&NetworkPacket::new(WALK_AWAY_REPLY).with_body(body))
                .await;
        }
        if packet.packet_type == FRIDAY_ACK {
            if let Some(id) = id_of(&packet.body) {
                UNACKED.ack(sender.device_id(), &id);
            }
            return Ok(());
        }
        if packet.packet_type != FRIDAY_ASK {
            return Ok(());
        }

        let device_id = sender.device_id().to_string();
        let request_id = id_of(&packet.body);

        // The same request again (its answer was lost on the way): the answer
        // already made, not FRIDAY asked twice.
        if let Some(id) = &request_id
            && let Some(body) = UNACKED.replay(&device_id, id, Instant::now())
        {
            tracing::info!(device = %device_id, "Replaying an unacknowledged answer");
            return sender
                .send_packet(&NetworkPacket::new(FRIDAY_ANSWER).with_body(body))
                .await;
        }

        // One ask at a time per phone
        if !ACTIVE_ASKS.insert(device_id.clone()) {
            tracing::info!(device = %device_id, "Another ask is still running for this phone");
            let reply = NetworkPacket::new(FRIDAY_ANSWER).with_body(answer_error_body(
                "failed",
                Some("Still answering the last one"),
            ));
            sender.send_packet(&reply).await?;
            return Ok(());
        }
        let _guard = AskGuard(device_id.clone());

        // Check text
        let Some((text, question)) = ask_of(&packet.body) else {
            let reply =
                NetworkPacket::new(FRIDAY_ANSWER).with_body(answer_error_body("empty", None));
            sender.send_packet(&reply).await?;
            return Ok(());
        };

        // Find binary
        let Some(ctl_path) = find_friday_ctl() else {
            tracing::info!(device = %device_id, "friday-ctl is not installed");
            let reply = NetworkPacket::new(FRIDAY_ANSWER)
                .with_body(answer_error_body("not_installed", None));
            sender.send_packet(&reply).await?;
            return Ok(());
        };

        // Format request
        let request = request_text(&text, question.as_deref());

        // Never log text, question, or answer (lengths only)
        tracing::info!(
            device = %device_id,
            text_len = text.len(),
            question_len = question.as_ref().map(|q| q.len()).unwrap_or(0),
            "Asking FRIDAY"
        );

        let body = match run_goal(&ctl_path, &request).await {
            Ok((code, stdout, stderr)) => parse_friday_output(code, &stdout, &stderr),
            Err("timed_out") => answer_error_body("timed_out", None),
            Err(reason) => answer_error_body(reason, None),
        };

        let is_ok = body.get("answer").is_some();
        let answer_len = body
            .get("answer")
            .and_then(|v| v.as_str())
            .map(|s| s.len())
            .unwrap_or(0);
        tracing::info!(
            device = %device_id,
            success = is_ok,
            answer_len = answer_len,
            "FRIDAY replied"
        );

        // Only a real answer waits for the phone's acknowledgement; an error is
        // asked again.
        let body = with_id(body, request_id.as_deref());
        if let (true, Some(id)) = (is_ok, &request_id) {
            UNACKED.keep(&device_id, id, body.clone(), Instant::now());
        }

        sender
            .send_packet(&NetworkPacket::new(FRIDAY_ANSWER).with_body(body))
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use tokio::sync::Mutex;

    struct MockSender {
        device_id: String,
        sent: Arc<Mutex<Vec<NetworkPacket>>>,
    }

    #[async_trait::async_trait]
    impl DeviceSender for MockSender {
        fn device_id(&self) -> &str {
            &self.device_id
        }

        fn connection_id(&self) -> &str {
            "test-conn"
        }

        async fn send_packet(&self, packet: &NetworkPacket) -> Result<()> {
            self.sent.lock().await.push(packet.clone());
            Ok(())
        }
    }

    #[test]
    fn parse_output_mapping() {
        // Exit 0 with JSON result
        let out_0 = parse_friday_output(Some(0), br#"{"result": "Stockholm"}"#, b"");
        assert_eq!(out_0, serde_json::json!({ "answer": "Stockholm" }));

        // Exit 3 -> needs_confirmation
        let out_3 = parse_friday_output(Some(3), b"", b"");
        assert_eq!(out_3, serde_json::json!({ "error": "needs_confirmation" }));

        // Exit 4 -> timed_out
        let out_4 = parse_friday_output(Some(4), b"", b"");
        assert_eq!(out_4, serde_json::json!({ "error": "timed_out" }));

        // Exit 5 -> not_running
        let out_5 = parse_friday_output(Some(5), b"", b"");
        assert_eq!(out_5, serde_json::json!({ "error": "not_running" }));

        // Other exit with JSON error
        let out_err_json = parse_friday_output(Some(1), br#"{"error": "API quota exceeded"}"#, b"");
        assert_eq!(
            out_err_json,
            serde_json::json!({ "error": "failed", "detail": "API quota exceeded" })
        );

        // stderr is for people at the computer: never sent to the phone.
        let out_err_stderr =
            parse_friday_output(Some(2), b"", b"Network error connecting to daemon");
        assert_eq!(out_err_stderr, serde_json::json!({ "error": "failed" }));
        // A completed ask with no result is not an answer.
        let out_no_result = parse_friday_output(Some(0), b"not json", b"");
        assert_eq!(out_no_result, serde_json::json!({ "error": "failed" }));
    }

    #[tokio::test]
    async fn permission_denied_answers_immediately() {
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-test".to_string(),
            sent: sent.clone(),
        };

        let packet = NetworkPacket::new(FRIDAY_ASK);
        answer_denied(&packet, &sender).await;

        let sent_packets = sent.lock().await;
        assert_eq!(sent_packets.len(), 1);
        assert_eq!(sent_packets[0].packet_type, FRIDAY_ANSWER);
        assert_eq!(
            sent_packets[0].body,
            serde_json::json!({ "error": "not_allowed" })
        );
    }

    #[tokio::test]
    async fn one_at_a_time_rule() {
        let plugin = FridayAskPlugin::new();
        let sent1 = Arc::new(Mutex::new(Vec::new()));
        let sender1 = MockSender {
            device_id: "phone-busy".to_string(),
            sent: sent1.clone(),
        };

        // Manually hold active ask for "phone-busy"
        ACTIVE_ASKS.insert("phone-busy".to_string());

        let packet =
            NetworkPacket::new(FRIDAY_ASK).with_body(serde_json::json!({ "text": "hello" }));
        plugin.handle_packet(&packet, &sender1).await.unwrap();

        let packets = sent1.lock().await;
        assert_eq!(packets.len(), 1);
        assert_eq!(packets[0].packet_type, FRIDAY_ANSWER);
        assert_eq!(
            packets[0].body,
            serde_json::json!({ "error": "failed", "detail": "Still answering the last one" })
        );

        ACTIVE_ASKS.remove("phone-busy");
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn fake_friday_ctl_exit_code_mapping() {
        use std::os::unix::fs::PermissionsExt;

        let temp_dir = std::env::temp_dir().join(format!("fake-ctl-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&temp_dir);
        std::fs::create_dir_all(&temp_dir).unwrap();

        let script_path = temp_dir.join("friday-ctl");
        // The script returns different exits depending on request text:
        let script_content = r#"#!/bin/sh
if echo "$*" | grep -q "code0"; then
    echo '{"result": "Success answer"}'
    exit 0
elif echo "$*" | grep -q "code3"; then
    exit 3
elif echo "$*" | grep -q "code4"; then
    exit 4
elif echo "$*" | grep -q "code5"; then
    exit 5
else
    echo '{"error": "Custom failure"}'
    exit 1
fi
"#;
        std::fs::write(&script_path, script_content).unwrap();
        let mut perms = std::fs::metadata(&script_path).unwrap().permissions();
        perms.set_mode(0o755);
        std::fs::set_permissions(&script_path, perms).unwrap();

        // Prepend temp_dir to PATH
        let original_path = std::env::var_os("PATH").unwrap();
        let mut new_path = temp_dir.as_os_str().to_os_string();
        new_path.push(":");
        new_path.push(&original_path);
        unsafe {
            std::env::set_var("PATH", &new_path);
        }

        assert_eq!(find_friday_ctl(), Some(script_path.clone()));

        // Test exit 0
        let (code, stdout, stderr) = run_goal(&script_path, "code0").await.unwrap();
        assert_eq!(code, Some(0));
        assert_eq!(
            parse_friday_output(code, &stdout, &stderr),
            serde_json::json!({ "answer": "Success answer" })
        );

        // Test exit 3
        let (code, stdout, stderr) = run_goal(&script_path, "code3").await.unwrap();
        assert_eq!(code, Some(3));
        assert_eq!(
            parse_friday_output(code, &stdout, &stderr),
            serde_json::json!({ "error": "needs_confirmation" })
        );

        // Test exit 4
        let (code, stdout, stderr) = run_goal(&script_path, "code4").await.unwrap();
        assert_eq!(code, Some(4));
        assert_eq!(
            parse_friday_output(code, &stdout, &stderr),
            serde_json::json!({ "error": "timed_out" })
        );

        // Test exit 5
        let (code, stdout, stderr) = run_goal(&script_path, "code5").await.unwrap();
        assert_eq!(code, Some(5));
        assert_eq!(
            parse_friday_output(code, &stdout, &stderr),
            serde_json::json!({ "error": "not_running" })
        );

        // Test exit 1 with error
        let (code, stdout, stderr) = run_goal(&script_path, "code1").await.unwrap();
        assert_eq!(code, Some(1));
        assert_eq!(
            parse_friday_output(code, &stdout, &stderr),
            serde_json::json!({ "error": "failed", "detail": "Custom failure" })
        );

        // Restore PATH
        unsafe {
            std::env::set_var("PATH", original_path);
        }
        let _ = std::fs::remove_dir_all(&temp_dir);
    }

    #[cfg(unix)]
    fn fake_friday(dir: &std::path::Path, script: &str) -> PathBuf {
        use std::os::unix::fs::PermissionsExt;
        let path = dir.join("friday");
        std::fs::write(&path, format!("#!/bin/sh\n{script}\n")).unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        path
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn the_panic_switch_says_what_friday_said() {
        let dir = std::env::temp_dir().join(format!("fm-panic-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let ok = fake_friday(
            &dir,
            r#"[ "$1 $2" = "panic on" ] && echo "FRIDAY is stopped: agents" || exit 9"#,
        );
        assert_eq!(run_panic(&ok).await["answer"], "FRIDAY is stopped: agents");
        let bad = fake_friday(&dir, "echo nope >&2; exit 1");
        let body = run_panic(&bad).await;
        assert_eq!(body["error"], "failed");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_panic_needs_the_ask_friday_permission() {
        use friday_mobile_core::protocol::permissions::{Capability, capability_for};
        assert_eq!(capability_for(FRIDAY_PANIC), Some(Capability::FridayAsk));
    }

    #[test]
    fn an_unacked_answer_is_replayed_until_acked() {
        let store = UnackedAnswers::default();
        let t0 = Instant::now();
        store.keep("p", "q1", answer_ok_body("a1"), t0);
        assert_eq!(store.replay("p", "q1", t0), Some(answer_ok_body("a1")));
        // Another phone, or another id, gets nothing.
        assert_eq!(store.replay("other", "q1", t0), None);
        assert_eq!(store.replay("p", "q2", t0), None);
        assert_eq!(store.count("p", t0), 1);
        store.ack("p", "q1");
        assert_eq!(store.replay("p", "q1", t0), None);
        assert_eq!(store.count("p", t0), 0);
    }

    #[test]
    fn an_unacked_answer_expires_after_15_minutes() {
        let store = UnackedAnswers::default();
        let t0 = Instant::now();
        store.keep("p", "q1", answer_ok_body("a1"), t0);
        let almost = t0 + UNACKED_FOR - Duration::from_secs(1);
        assert!(store.replay("p", "q1", almost).is_some());
        let late = t0 + UNACKED_FOR;
        assert_eq!(store.replay("p", "q1", late), None);
        assert_eq!(store.count("p", late), 0);
    }

    #[test]
    fn a_phone_keeps_at_most_ten_unacked_answers() {
        let store = UnackedAnswers::default();
        let t0 = Instant::now();
        for n in 0..12 {
            store.keep("p", &format!("q{n}"), answer_ok_body("a"), t0);
        }
        assert_eq!(store.count("p", t0), MAX_UNACKED);
        // The oldest two went.
        assert_eq!(store.replay("p", "q0", t0), None);
        assert_eq!(store.replay("p", "q1", t0), None);
        assert!(store.replay("p", "q2", t0).is_some());
        assert!(store.replay("p", "q11", t0).is_some());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn the_same_id_asked_again_is_replayed_not_asked_twice() {
        use std::os::unix::fs::PermissionsExt;
        let dir = std::env::temp_dir().join(format!("fm-ask-id-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let counter = dir.join("runs");
        // A fake friday-ctl that counts how often it ran.
        let script = dir.join("friday-ctl");
        std::fs::write(
            &script,
            format!(
                "#!/bin/sh\necho x >> '{}'\necho '{{\"result\": \"the answer\"}}'\n",
                counter.display()
            ),
        )
        .unwrap();
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
        let path = std::env::var_os("PATH").unwrap();
        let mut with_fake = dir.as_os_str().to_os_string();
        with_fake.push(":");
        with_fake.push(&path);
        unsafe { std::env::set_var("PATH", &with_fake) };

        let plugin = FridayAskPlugin::new();
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-replay-test".to_string(),
            sent: sent.clone(),
        };
        let ask = |id: Option<&str>| {
            NetworkPacket::new(FRIDAY_ASK)
                .with_body(with_id(serde_json::json!({ "text": "hello" }), id))
        };
        let runs = || std::fs::read_to_string(&counter).map_or(0, |s| s.lines().count());

        plugin
            .handle_packet(&ask(Some("req-1")), &sender)
            .await
            .unwrap();
        plugin
            .handle_packet(&ask(Some("req-1")), &sender)
            .await
            .unwrap();
        assert_eq!(runs(), 1);
        {
            let got = sent.lock().await;
            assert_eq!(got.len(), 2);
            assert_eq!(got[0].body, got[1].body);
            assert_eq!(got[0].body["id"], "req-1");
            assert_eq!(got[0].body["answer"], "the answer");
        }

        // Acknowledged: asking the id again asks FRIDAY again.
        let ack = NetworkPacket::new(FRIDAY_ACK).with_body(serde_json::json!({ "id": "req-1" }));
        plugin.handle_packet(&ack, &sender).await.unwrap();
        plugin
            .handle_packet(&ask(Some("req-1")), &sender)
            .await
            .unwrap();
        assert_eq!(runs(), 2);

        // An old phone sends no id: asked every time, nothing kept, no id echoed.
        plugin.handle_packet(&ask(None), &sender).await.unwrap();
        plugin.handle_packet(&ask(None), &sender).await.unwrap();
        assert_eq!(runs(), 4);
        assert!(sent.lock().await.last().unwrap().body.get("id").is_none());

        unsafe { std::env::set_var("PATH", path) };
        let _ = std::fs::remove_dir_all(&dir);
        UNACKED.ack("phone-replay-test", "req-1");
    }

    #[test]
    fn the_ack_needs_the_ask_friday_permission() {
        use friday_mobile_core::protocol::permissions::{Capability, capability_for};
        assert_eq!(capability_for(FRIDAY_ACK), Some(Capability::FridayAsk));
    }

    #[tokio::test]
    async fn errors_and_the_panic_are_never_kept_or_replayed() {
        let plugin = FridayAskPlugin::new();
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-noreplay".to_string(),
            sent: sent.clone(),
        };
        // An empty ask with an id is an error answer: nothing is kept.
        let bad = NetworkPacket::new(FRIDAY_ASK)
            .with_body(serde_json::json!({ "text": "  ", "id": "req-e" }));
        plugin.handle_packet(&bad, &sender).await.unwrap();
        assert_eq!(UNACKED.count("phone-noreplay", Instant::now()), 0);
        assert_eq!(sent.lock().await[0].body["error"], "empty");
        assert_eq!(
            UNACKED.replay("phone-noreplay", "req-e", Instant::now()),
            None
        );
    }

    #[tokio::test]
    async fn the_away_summary_counts_unacked_answers_and_sends_zero_where_nothing_is_kept() {
        let plugin = FridayAskPlugin::new();
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-away-test".to_string(),
            sent: sent.clone(),
        };
        let ask = NetworkPacket::new(AWAY_SUMMARY).with_body(serde_json::json!({"since_unix": 1}));
        plugin.handle_packet(&ask, &sender).await.unwrap();
        UNACKED.keep("phone-away-test", "a1", answer_ok_body("x"), Instant::now());
        UNACKED.keep("phone-away-test", "a2", answer_ok_body("y"), Instant::now());
        plugin.handle_packet(&ask, &sender).await.unwrap();
        let got = sent.lock().await;
        assert_eq!(got[0].packet_type, AWAY_SUMMARY_REPLY);
        assert_eq!(got[0].body["answers_ready"], 0);
        assert_eq!(got[1].body["answers_ready"], 2);
        assert_eq!(got[1].body["alerts_missed"], 0);
        assert_eq!(got[1].body["approvals_missed"], 0);
        // Counts only: no text of any answer.
        assert!(!got[1].body.to_string().contains('x'));
        drop(got);
        UNACKED.ack("phone-away-test", "a1");
        UNACKED.ack("phone-away-test", "a2");
    }

    #[test]
    fn the_away_summary_needs_the_ask_friday_permission() {
        use friday_mobile_core::protocol::permissions::{Capability, capability_for};
        assert_eq!(capability_for(AWAY_SUMMARY), Some(Capability::FridayAsk));
        assert_eq!(capability_for(FRIDAY_FEED), Some(Capability::FridayAsk));
        assert_eq!(capability_for(FRIDAY_UNDO), Some(Capability::FridayAsk));
        assert_eq!(capability_for(WALK_AWAY), Some(Capability::FridayAsk));
    }

    #[tokio::test]
    async fn denied_and_invalid_feed_or_undo_reply_at_once() {
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-feed-denied".to_string(),
            sent: sent.clone(),
        };
        answer_denied(&NetworkPacket::new(FRIDAY_FEED), &sender).await;
        answer_denied(
            &NetworkPacket::new(FRIDAY_UNDO).with_body(serde_json::json!({"id": "e1"})),
            &sender,
        )
        .await;
        let plugin = FridayAskPlugin::new();
        plugin
            .handle_packet(
                &NetworkPacket::new(FRIDAY_UNDO).with_body(serde_json::json!({"id": "bad id"})),
                &sender,
            )
            .await
            .unwrap();
        let got = sent.lock().await;
        assert_eq!(got.len(), 3);
        assert_eq!(got[0].packet_type, FRIDAY_FEED_REPLY);
        assert_eq!(got[0].body["error"], "not_allowed");
        assert_eq!(got[1].packet_type, FRIDAY_UNDO_REPLY);
        assert_eq!(got[1].body["ok"], false);
        assert_eq!(got[1].body["error"], "not_allowed");
        assert_eq!(got[2].packet_type, FRIDAY_UNDO_REPLY);
        assert_eq!(got[2].body["ok"], false);
        assert_eq!(got[2].body["error"], "empty");
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn fake_friday_ctl_serves_feed_and_undo() {
        use std::os::unix::fs::PermissionsExt;

        let dir = std::env::temp_dir().join(format!("fm-feed-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let ctl = dir.join("friday-ctl");
        std::fs::write(
            &ctl,
            r#"#!/bin/sh
if [ "$1" = "undo-feed" ] && [ "$2" = "--json" ]; then
    echo '{"entries":[{"id":"a1","what":"filesystem.write: write notes.txt","when":"14:23","ts":100,"undoable":true}]}'
    exit 0
elif [ "$1" = "undo-feed" ] && [ "$2" = "undo" ] && [ "$3" = "a1" ]; then
    echo '{"id":"a1","ok":true,"message":"notes.txt is back."}'
    exit 0
else
    echo '{"id":"'"$3"'","ok":false,"error":"changed"}'
    exit 1
fi
"#,
        )
        .unwrap();
        std::fs::set_permissions(&ctl, std::fs::Permissions::from_mode(0o755)).unwrap();

        let feed = run_feed(&ctl).await;
        assert_eq!(feed["entries"][0]["id"], "a1");
        assert_eq!(feed["entries"][0]["undoable"], true);

        let ok = run_undo(&ctl, "a1").await;
        assert_eq!(ok["ok"], true);
        assert_eq!(ok["message"], "notes.txt is back.");

        let cant = run_undo(&ctl, "missing").await;
        assert_eq!(cant["ok"], false);
        assert_eq!(cant["error"], "changed");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn fake_friday_ctl_serves_arrive_count_and_walk_away() {
        use std::os::unix::fs::PermissionsExt;

        let dir = std::env::temp_dir().join(format!("fm-presence-ctl-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let ctl = dir.join("friday-ctl");
        std::fs::write(
            &ctl,
            r#"#!/bin/sh
if [ "$1" = "undo-feed" ] && [ "$2" = "count" ] && [ "$3" = "100" ]; then
    echo '{"count":4}'
    exit 0
elif [ "$1" = "walk-away" ]; then
    echo '{"agents_running":2}'
    exit 0
else
    exit 1
fi
"#,
        )
        .unwrap();
        std::fs::set_permissions(&ctl, std::fs::Permissions::from_mode(0o755)).unwrap();

        assert_eq!(run_arrive_count(&ctl, 100).await, 4);
        assert_eq!(run_arrive_count(&ctl, 0).await, 0);
        assert_eq!(
            run_walk_away(&ctl, None).await,
            serde_json::json!({ "agents_running": 2 })
        );
        assert_eq!(
            run_walk_away(&ctl, Some(true)).await,
            serde_json::json!({ "agents_running": 2, "screen_locked": true })
        );

        let off = dir.join("friday-ctl-off");
        std::fs::write(&off, "#!/bin/sh\necho '{\"off\":true}'\n").unwrap();
        std::fs::set_permissions(&off, std::fs::Permissions::from_mode(0o755)).unwrap();
        assert_eq!(run_walk_away(&off, Some(true)).await, walk_away_off_body());

        let sent = Arc::new(Mutex::new(Vec::new()));
        let sender = MockSender {
            device_id: "phone-walk-denied".to_string(),
            sent: sent.clone(),
        };
        answer_denied(&NetworkPacket::new(WALK_AWAY), &sender).await;
        let got = sent.lock().await;
        assert_eq!(got[0].packet_type, WALK_AWAY_REPLY);
        assert_eq!(got[0].body["error"], "not_allowed");

        let _ = std::fs::remove_dir_all(&dir);
    }
}
