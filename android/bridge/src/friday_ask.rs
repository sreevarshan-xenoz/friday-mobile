//! "Ask FRIDAY": sending text and an optional question to FRIDAY on the computer.

use std::collections::HashSet;
use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use friday_mobile_core::protocol::friday_ask::{
    AWAY_SUMMARY, AWAY_SUMMARY_REPLY, FRIDAY_ACK, FRIDAY_ANSWER, FRIDAY_ASK, FRIDAY_FEED,
    FRIDAY_FEED_REPLY, FRIDAY_PANIC, FRIDAY_UNDO, FRIDAY_UNDO_REPLY, WALK_AWAY, WALK_AWAY_REPLY,
    answer_of, ask_body, away_summary_body, clean_question, clean_text, id_of, undo_body, with_id,
};
use friday_mobile_core::protocol::kdeconnect::NetworkPacket;

/// How long to wait for FRIDAY's answer: 140 s (to accommodate 130 s execution timeout).
const ANSWER_WITHIN: Duration = Duration::from_secs(140);

/// The computers (`address:port`) that echoed a request id in an answer:
/// they keep answers for a retry. Memory only; the phone app keeps its own copy.
static ID_AWARE: LazyLock<Mutex<HashSet<String>>> = LazyLock::new(Default::default);

fn host_key(address: &str, port: u16) -> String {
    format!("{address}:{port}")
}

/// Whether this computer has echoed a request id since the app started.
pub fn knows_ids(address: &str, port: u16) -> bool {
    ID_AWARE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .contains(&host_key(address, port))
}

/// Construct the packet, or `Err("empty")` if text cleans to empty. A blank
/// or odd `id` goes as no id.
fn ask_packet(
    text: &str,
    question: Option<&str>,
    id: Option<&str>,
) -> Result<NetworkPacket, String> {
    let text = clean_text(text).ok_or_else(|| "empty".to_string())?;
    let question = question.and_then(clean_question);
    let id = id.and_then(|id| id_of(&serde_json::json!({ "id": id })));
    Ok(NetworkPacket::new(FRIDAY_ASK)
        .with_body(with_id(ask_body(&text, question.as_deref()), id.as_deref())))
}

/// Ask FRIDAY on the computer at `address`:`port`. Returns `Ok(answer)` or `Err(reason)`.
pub async fn send_ask(
    address: String,
    port: u16,
    text: String,
    question: Option<String>,
    id: Option<String>,
) -> Result<String, String> {
    let packet = ask_packet(&text, question.as_deref(), id.as_deref())?;
    let sent_id = packet.body.get("id").is_some();
    let answer = crate::api::query_peer(&address, port, &packet, FRIDAY_ANSWER, ANSWER_WITHIN)
        .await
        .map_err(|e| {
            if e.to_lowercase().contains("timeout") || e.to_lowercase().contains("timed out") {
                "timed_out".to_string()
            } else {
                e
            }
        })?;
    if sent_id && answer.get("id") == packet.body.get("id") {
        ID_AWARE
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(host_key(&address, port));
    }
    answer_of(&answer)
}

/// Tell the computer the phone has stored the answer to request `id`, so it
/// can forget it. No answer comes back.
pub async fn send_ack(address: String, port: u16, id: String) -> Result<(), String> {
    let id = id_of(&serde_json::json!({ "id": id })).ok_or_else(|| "empty".to_string())?;
    let packet = NetworkPacket::new(FRIDAY_ACK).with_body(serde_json::json!({ "id": id }));
    crate::api::push_packet(&address, port, &packet).await
}

/// How long to wait for what waited on the computer: a short ask, and a
/// computer too old to know it never answers.
const AWAY_WITHIN: Duration = Duration::from_secs(8);

/// Ask the computer what waited since `since_unix`: its reply body (counts only).
pub async fn send_away_summary(
    address: String,
    port: u16,
    since_unix: u64,
) -> Result<String, String> {
    let packet = NetworkPacket::new(AWAY_SUMMARY).with_body(away_summary_body(since_unix));
    crate::api::query_peer(&address, port, &packet, AWAY_SUMMARY_REPLY, AWAY_WITHIN)
        .await
        .map(|body| body.to_string())
}

const WALK_AWAY_WITHIN: Duration = Duration::from_secs(5);

/// Ask the computer how many agent runs are going right now (and screen lock state if known).
pub async fn send_walk_away(address: String, port: u16) -> Result<String, String> {
    let packet = NetworkPacket::new(WALK_AWAY).with_body(serde_json::json!({}));
    crate::api::query_peer(&address, port, &packet, WALK_AWAY_REPLY, WALK_AWAY_WITHIN)
        .await
        .map(|body| body.to_string())
}

const FEED_WITHIN: Duration = Duration::from_secs(12);
const UNDO_WITHIN: Duration = Duration::from_secs(16);

fn map_timeout(err: String) -> String {
    if err.to_lowercase().contains("timeout") || err.to_lowercase().contains("timed out") {
        "timed_out".to_string()
    } else {
        err
    }
}

/// Ask the computer for the latest things FRIDAY did on its own.
pub async fn send_feed(address: String, port: u16) -> Result<String, String> {
    let packet = NetworkPacket::new(FRIDAY_FEED).with_body(serde_json::json!({}));
    crate::api::query_peer(&address, port, &packet, FRIDAY_FEED_REPLY, FEED_WITHIN)
        .await
        .map(|body| body.to_string())
        .map_err(map_timeout)
}

/// Ask the computer to undo one feed entry by `id`.
pub async fn send_undo(address: String, port: u16, id: String) -> Result<String, String> {
    let id = id_of(&serde_json::json!({ "id": id })).ok_or_else(|| "empty".to_string())?;
    let packet = NetworkPacket::new(FRIDAY_UNDO).with_body(undo_body(&id));
    crate::api::query_peer(&address, port, &packet, FRIDAY_UNDO_REPLY, UNDO_WITHIN)
        .await
        .map(|body| body.to_string())
        .map_err(map_timeout)
}

/// How long to wait for the computer to stop FRIDAY: its panic switch stops a
/// few services, and a computer too old to know the packet never answers.
const PANIC_WITHIN: Duration = Duration::from_secs(25);

/// Stop FRIDAY on the computer at `address`:`port` (its panic switch).
/// `Ok(what FRIDAY said)` or `Err(reason)`.
pub async fn send_panic(address: String, port: u16) -> Result<String, String> {
    let packet = NetworkPacket::new(FRIDAY_PANIC).with_body(serde_json::json!({}));
    let answer = crate::api::query_peer(&address, port, &packet, FRIDAY_ANSWER, PANIC_WITHIN)
        .await
        .map_err(|e| {
            if e.to_lowercase().contains("timeout") || e.to_lowercase().contains("timed out") {
                "timed_out".to_string()
            } else {
                e
            }
        })?;
    answer_of(&answer)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ask_packet_cleans_inputs_and_rejects_empty() {
        let packet = ask_packet("  hello world \n", Some(" what is this? "), None).unwrap();
        assert_eq!(packet.packet_type, FRIDAY_ASK);
        assert_eq!(packet.body["text"], "hello world");
        assert_eq!(packet.body["question"], "what is this?");

        assert_eq!(
            ask_packet(" \t\n ", None, None).err().as_deref(),
            Some("empty")
        );
        // No id goes as before; a good id rides along; an odd one is dropped.
        assert!(packet.body.get("id").is_none());
        let with = ask_packet("hi", None, Some("3f2a-9")).unwrap();
        assert_eq!(with.body["id"], "3f2a-9");
        assert!(
            ask_packet("hi", None, Some("a b"))
                .unwrap()
                .body
                .get("id")
                .is_none()
        );
    }
}
