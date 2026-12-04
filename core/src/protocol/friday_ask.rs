//! "Ask FRIDAY": sending text or a link from the phone to FRIDAY on the
//! computer and getting its answer back.
//! Under the Ask FRIDAY permission, off until the owner turns it on for a phone.

/// Phone → computer: `{text, question?, id?}`. The optional `id` is the
/// phone's request id: the computer keeps an answer until the phone
/// acknowledges it with [`FRIDAY_ACK`], and replays it if the same id is
/// asked again (a phone or computer without ids ignores the field).
pub const FRIDAY_ASK: &str = "kdeconnect.pocketdesk.friday_ask";

/// Computer → phone: `{answer, id?}` or `{error: reason, detail?, id?}`
/// (`id` echoes the ask's request id).
/// Reasons: `not_allowed`, `empty`, `not_installed`, `not_running`,
/// `needs_confirmation`, `failed`, `timed_out`.
pub const FRIDAY_ANSWER: &str = "kdeconnect.pocketdesk.friday_answer";

/// Phone → computer: stop FRIDAY on this computer, as its panic switch does
/// (`friday panic on`: coding agents, standing tasks, voice, screen recall,
/// clips and captions, until turned back on at the computer). Body `{}`;
/// answered with [`FRIDAY_ANSWER`] (`{answer}`: what FRIDAY said, or
/// `{error}`). Under the Ask FRIDAY permission.
pub const FRIDAY_PANIC: &str = "kdeconnect.pocketdesk.friday_panic";

/// Phone → computer: `{id}`, the phone has stored the answer to request `id`,
/// so the computer can forget it. No reply. Under the Ask FRIDAY permission.
pub const FRIDAY_ACK: &str = "kdeconnect.pocketdesk.friday_ack";

/// Phone → computer: `{since_unix?}`, the phone reconnected after 15 minutes
/// or more apart and asks what waits. Answered with [`AWAY_SUMMARY_REPLY`].
/// Under the Ask FRIDAY permission.
pub const AWAY_SUMMARY: &str = "kdeconnect.pocketdesk.away_summary";

/// Computer → phone: `{answers_ready, alerts_missed, asks_waiting,
/// approvals_missed, actions_done?}`, counts only.
pub const AWAY_SUMMARY_REPLY: &str = "kdeconnect.pocketdesk.away_summary_reply";

/// Phone → computer: `{}` — ask how many agent runs are going right now and
/// whether the screen is locked, remembered by the phone for a walk-away card.
/// Answered with [`WALK_AWAY_REPLY`]. Under the Ask FRIDAY permission.
pub const WALK_AWAY: &str = "kdeconnect.pocketdesk.walk_away";

/// Computer → phone: `{agents_running, screen_locked?}` or `{off: true}` or
/// `{error, detail?}`, counts and booleans only.
pub const WALK_AWAY_REPLY: &str = "kdeconnect.pocketdesk.walk_away_reply";

/// Phone → computer: `{}` — ask for the latest things FRIDAY did on its own
/// (up to 10 entries, secrets masked, 120 chars per line). Answered with
/// [`FRIDAY_FEED_REPLY`]. Under the Ask FRIDAY permission.
pub const FRIDAY_FEED: &str = "kdeconnect.pocketdesk.friday_feed";

/// Computer → phone: `{entries: [{id, what, when, ts, undoable}], off?}` or
/// `{error, detail?}`.
pub const FRIDAY_FEED_REPLY: &str = "kdeconnect.pocketdesk.friday_feed_reply";

/// Phone → computer: `{id}` — undo one file write from [`FRIDAY_FEED`].
/// Answered with [`FRIDAY_UNDO_REPLY`]. Under the Ask FRIDAY permission.
pub const FRIDAY_UNDO: &str = "kdeconnect.pocketdesk.friday_undo";

/// Computer → phone: `{id?, ok, message?, error?, detail?}`.
pub const FRIDAY_UNDO_REPLY: &str = "kdeconnect.pocketdesk.friday_undo_reply";

/// Most entries a feed reply carries.
pub const MAX_FEED_ENTRIES: usize = 10;

/// Most characters a feed line carries.
pub const MAX_FEED_LINE: usize = 120;

/// One item in the "FRIDAY did X" feed.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct FeedEntry {
    pub id: String,
    pub what: String,
    pub when: String,
    pub ts: i64,
    pub undoable: bool,
}

/// Clean one single-line feed string (dropping control/bidi chars and collapsing
/// whitespace) and cap it at `limit` chars with `…`.
pub fn clean_feed_line(text: &str, limit: usize) -> Option<String> {
    let stripped: String = text
        .chars()
        .filter(|c| !is_bidi_mark(*c))
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    let collapsed = stripped.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        return None;
    }
    if collapsed.chars().count() <= limit {
        return Some(collapsed);
    }
    let cut: String = collapsed.chars().take(limit.saturating_sub(1)).collect();
    Some(format!("{}…", cut.trim_end()))
}

/// Sanitize and build a [`FRIDAY_FEED_REPLY`] body from raw feed JSON output.
pub fn feed_reply_from_ctl(value: &serde_json::Value) -> serde_json::Value {
    let off = value.get("off").and_then(|v| v.as_bool()).unwrap_or(false);
    let mut entries = Vec::new();
    if let Some(arr) = value.get("entries").and_then(|v| v.as_array()) {
        for item in arr.iter().take(MAX_FEED_ENTRIES) {
            let Some(id) = id_of(item) else { continue };
            let Some(what) = item
                .get("what")
                .and_then(|v| v.as_str())
                .and_then(|s| clean_feed_line(s, MAX_FEED_LINE))
            else {
                continue;
            };
            let when = item
                .get("when")
                .and_then(|v| v.as_str())
                .and_then(|s| clean_feed_line(s, 32))
                .unwrap_or_default();
            let ts = item.get("ts").and_then(|v| v.as_i64()).unwrap_or(0);
            let undoable = item
                .get("undoable")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            entries.push(FeedEntry {
                id,
                what,
                when,
                ts,
                undoable,
            });
        }
    }
    let mut body = serde_json::json!({ "entries": entries });
    if off {
        body["off"] = serde_json::Value::Bool(true);
    }
    body
}

/// Build an error [`FRIDAY_FEED_REPLY`] body.
pub fn feed_error_body(reason: &str, detail: Option<&str>) -> serde_json::Value {
    answer_error_body(reason, detail)
}

/// Build a [`FRIDAY_UNDO`] packet body.
pub fn undo_body(id: &str) -> serde_json::Value {
    serde_json::json!({ "id": id })
}

/// Build a [`FRIDAY_UNDO_REPLY`] body.
pub fn undo_reply_body(
    id: Option<&str>,
    ok: bool,
    message: Option<&str>,
    error: Option<&str>,
) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    if let Some(id) = id {
        map.insert("id".to_string(), serde_json::Value::String(id.to_string()));
    }
    map.insert("ok".to_string(), serde_json::Value::Bool(ok));
    if let Some(m) = message.and_then(|s| clean_feed_line(s, MAX_DETAIL)) {
        map.insert("message".to_string(), serde_json::Value::String(m));
    }
    if let Some(e) = error.and_then(|s| clean_feed_line(s, MAX_DETAIL)) {
        map.insert("error".to_string(), serde_json::Value::String(e));
    }
    serde_json::Value::Object(map)
}

/// The packet body for [`AWAY_SUMMARY`].
pub fn away_summary_body(since_unix: u64) -> serde_json::Value {
    serde_json::json!({ "since_unix": since_unix })
}

/// The packet body for [`AWAY_SUMMARY_REPLY`].
pub fn away_summary_reply_body(
    answers_ready: usize,
    alerts_missed: usize,
    asks_waiting: usize,
    approvals_missed: usize,
) -> serde_json::Value {
    serde_json::json!({
        "answers_ready": answers_ready,
        "alerts_missed": alerts_missed,
        "asks_waiting": asks_waiting,
        "approvals_missed": approvals_missed,
    })
}

/// Attach `actions_done` to an [`AWAY_SUMMARY_REPLY`] body (ignored by older phones).
pub fn with_actions_done(mut body: serde_json::Value, actions_done: usize) -> serde_json::Value {
    if let Some(map) = body.as_object_mut() {
        map.insert("actions_done".to_string(), serde_json::json!(actions_done));
    }
    body
}

/// The packet body for [`WALK_AWAY_REPLY`] (counts and booleans only).
pub fn walk_away_reply_body(
    agents_running: usize,
    screen_locked: Option<bool>,
) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    map.insert(
        "agents_running".to_string(),
        serde_json::json!(agents_running),
    );
    if let Some(locked) = screen_locked {
        map.insert("screen_locked".to_string(), serde_json::Value::Bool(locked));
    }
    serde_json::Value::Object(map)
}

/// The packet body for [`WALK_AWAY_REPLY`] when the feature is off or not installed.
pub fn walk_away_off_body() -> serde_json::Value {
    serde_json::json!({ "off": true })
}

/// The most characters a request id keeps.
pub const MAX_ID: usize = 64;

/// The most characters the shared text keeps.
pub const MAX_TEXT: usize = crate::protocol::note::MAX_NOTE;

/// The most characters a question keeps.
pub const MAX_QUESTION: usize = 500;

/// The most bytes an answer keeps: 16 KiB.
pub const MAX_ANSWER_BYTES: usize = 16 * 1024;

/// The most characters an error detail keeps.
pub const MAX_DETAIL: usize = 300;

/// What the phone's Ask FRIDAY chat sends as the text when nothing was
/// shared (the text cannot be empty): the question then goes alone.
pub const NO_CONTEXT: &str = "No extra context.";

/// Default prompt when no question is given.
pub const DEFAULT_QUESTION: &str = "What is this about? Answer briefly.";

/// Whether `c` turns the text around it: an embedding, override or
/// isolate, or a line or paragraph separator.
fn is_bidi_mark(c: char) -> bool {
    matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{2028}' | '\u{2029}')
}

/// Clean text dropping control chars (except line ends and tabs) and bidi marks,
/// trimming blank lines at ends, capped at `limit` chars (cut with `…`).
fn clean_with_limit(text: &str, limit: usize) -> Option<String> {
    let kept: String = text
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .chars()
        .filter(|c| (!c.is_control() || *c == '\n' || *c == '\t') && !is_bidi_mark(*c))
        .collect();
    let trimmed = kept.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.chars().count() <= limit {
        return Some(trimmed.to_string());
    }
    let cut: String = trimmed.chars().take(limit - 1).collect();
    Some(format!("{}…", cut.trim_end()))
}

/// Clean the context text using the note cleaning rules (max [`MAX_TEXT`] characters).
pub fn clean_text(text: &str) -> Option<String> {
    crate::protocol::note::clean_note(text)
}

/// Clean an optional question (max [`MAX_QUESTION`] characters).
pub fn clean_question(question: &str) -> Option<String> {
    clean_with_limit(question, MAX_QUESTION)
}

/// Clean detail message for error responses (max [`MAX_DETAIL`] characters).
pub fn clean_detail(detail: &str) -> String {
    let trimmed = detail.trim();
    if trimmed.chars().count() <= MAX_DETAIL {
        trimmed.to_string()
    } else {
        let cut: String = trimmed.chars().take(MAX_DETAIL - 1).collect();
        format!("{}…", cut.trim_end())
    }
}

/// Format the request text for FRIDAY.
///
/// With question:
/// ```text
/// <question>
///
/// Use this text as context:
/// """
/// <text>
/// """
/// ```
///
/// Without question:
/// ```text
/// What is this about? Answer briefly.
///
/// Use this text as context:
/// """
/// <text>
/// """
/// ```
pub fn request_text(text: &str, question: Option<&str>) -> String {
    let q = match question {
        Some(q) if !q.trim().is_empty() => q.trim(),
        _ => DEFAULT_QUESTION,
    };
    // A typed question with nothing shared: no empty context block for
    // FRIDAY to read (and spend tokens on).
    if text.trim() == NO_CONTEXT && question.is_some_and(|q| !q.trim().is_empty()) {
        return q.to_string();
    }
    format!("{q}\n\nUse this text as context:\n\"\"\"\n{text}\n\"\"\"")
}

/// A request id from a packet body: 1 to [`MAX_ID`] ASCII letters, digits,
/// `-` or `_`; anything else counts as no id.
pub fn id_of(body: &serde_json::Value) -> Option<String> {
    let id = body.get("id")?.as_str()?;
    let ok = !id.is_empty()
        && id.len() <= MAX_ID
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
    ok.then(|| id.to_string())
}

/// `body` with the request `id` added, when there is one.
pub fn with_id(mut body: serde_json::Value, id: Option<&str>) -> serde_json::Value {
    if let (Some(id), Some(map)) = (id, body.as_object_mut()) {
        map.insert("id".to_string(), serde_json::Value::String(id.to_string()));
    }
    body
}

/// The packet body for `kdeconnect.pocketdesk.friday_ask`.
pub fn ask_body(text: &str, question: Option<&str>) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    map.insert(
        "text".to_string(),
        serde_json::Value::String(text.to_string()),
    );
    if let Some(q) = question {
        map.insert(
            "question".to_string(),
            serde_json::Value::String(q.to_string()),
        );
    }
    serde_json::Value::Object(map)
}

/// Parse an incoming `kdeconnect.pocketdesk.friday_ask` packet body.
/// Returns cleaned `(text, question)`.
pub fn ask_of(body: &serde_json::Value) -> Option<(String, Option<String>)> {
    let raw_text = body.get("text")?.as_str()?;
    let text = clean_text(raw_text)?;
    let question = body
        .get("question")
        .and_then(|v| v.as_str())
        .and_then(clean_question);
    Some((text, question))
}

/// Cap an answer to [`MAX_ANSWER_BYTES`] (16 KiB) on a char boundary.
pub fn cap_answer(answer: &str) -> &str {
    if answer.len() <= MAX_ANSWER_BYTES {
        answer
    } else {
        let mut end = MAX_ANSWER_BYTES;
        while end > 0 && !answer.is_char_boundary(end) {
            end -= 1;
        }
        &answer[..end]
    }
}

/// The packet body for a successful FRIDAY answer.
pub fn answer_ok_body(answer: &str) -> serde_json::Value {
    let capped = cap_answer(answer);
    serde_json::json!({ "answer": capped })
}

/// The packet body for a FRIDAY error answer.
pub fn answer_error_body(reason: &str, detail: Option<&str>) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    map.insert(
        "error".to_string(),
        serde_json::Value::String(reason.to_string()),
    );
    if let Some(d) = detail {
        let cleaned = clean_detail(d);
        if !cleaned.is_empty() {
            map.insert("detail".to_string(), serde_json::Value::String(cleaned));
        }
    }
    serde_json::Value::Object(map)
}

/// Parse an incoming `kdeconnect.pocketdesk.friday_answer` packet body.
/// Returns `Ok(answer)` on success, or `Err(reason_or_detail)` on failure.
pub fn answer_of(body: &serde_json::Value) -> Result<String, String> {
    if let Some(answer) = body.get("answer").and_then(|v| v.as_str()) {
        return Ok(answer.to_string());
    }
    if let Some(reason) = body.get("error").and_then(|v| v.as_str()) {
        let detail = body.get("detail").and_then(|v| v.as_str());
        if let (true, Some(detail)) = (reason == "failed", detail.filter(|d| !d.trim().is_empty()))
        {
            return Err(detail.to_string());
        }
        return Err(reason.to_string());
    }
    Err("failed".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn text_and_question_cleaning() {
        assert_eq!(
            clean_text("\r\n  https://example.com  \r\n").as_deref(),
            Some("https://example.com")
        );
        assert_eq!(clean_text("   \n\t  "), None);

        assert_eq!(
            clean_question("  What is this about?  ").as_deref(),
            Some("What is this about?")
        );
        assert_eq!(clean_question(" \n\t "), None);

        let long_question = "q".repeat(MAX_QUESTION + 50);
        let cut = clean_question(&long_question).unwrap();
        assert_eq!(cut.chars().count(), MAX_QUESTION);
        assert!(cut.ends_with('…'));
    }

    #[test]
    fn request_text_formatting() {
        let text = "Here is some context";
        let with_q = request_text(text, Some("Summarize this"));
        assert_eq!(
            with_q,
            "Summarize this\n\nUse this text as context:\n\"\"\"\nHere is some context\n\"\"\""
        );

        let without_q = request_text(text, None);
        assert_eq!(
            without_q,
            "What is this about? Answer briefly.\n\nUse this text as context:\n\"\"\"\nHere is some context\n\"\"\""
        );

        // The phone chat's typed question with nothing shared goes alone.
        assert_eq!(request_text(NO_CONTEXT, Some(" Hi? ")), "Hi?");
        // Without a question the placeholder is still the context.
        assert!(request_text(NO_CONTEXT, None).contains(NO_CONTEXT));

        let empty_q = request_text(text, Some("   "));
        assert_eq!(
            empty_q,
            "What is this about? Answer briefly.\n\nUse this text as context:\n\"\"\"\nHere is some context\n\"\"\""
        );
    }

    #[test]
    fn ask_body_and_parsing() {
        let body = ask_body("context text", Some("my question"));
        let parsed = ask_of(&body);
        assert_eq!(
            parsed,
            Some(("context text".to_string(), Some("my question".to_string())))
        );

        let body_no_q = ask_body("context text", None);
        let parsed_no_q = ask_of(&body_no_q);
        assert_eq!(parsed_no_q, Some(("context text".to_string(), None)));

        assert_eq!(ask_of(&json!({"text": "   "})), None);
        assert_eq!(ask_of(&json!({})), None);
    }

    #[test]
    fn answer_body_and_parsing() {
        let ok = answer_ok_body("42 is the answer");
        assert_eq!(answer_of(&ok), Ok("42 is the answer".to_string()));

        let err_reason = answer_error_body("not_allowed", None);
        assert_eq!(answer_of(&err_reason), Err("not_allowed".to_string()));

        let err_failed = answer_error_body("failed", Some("Still answering the last one"));
        assert_eq!(
            answer_of(&err_failed),
            Err("Still answering the last one".to_string())
        );

        let err_without_detail = answer_error_body("failed", None);
        assert_eq!(answer_of(&err_without_detail), Err("failed".to_string()));
    }

    #[test]
    fn answer_capping_at_16_kib() {
        let long_answer = "a".repeat(MAX_ANSWER_BYTES + 500);
        let capped = cap_answer(&long_answer);
        assert_eq!(capped.len(), MAX_ANSWER_BYTES);
    }

    #[test]
    fn detail_cleaning() {
        assert_eq!(clean_detail("  err  "), "err");
        let long_detail = "d".repeat(MAX_DETAIL + 50);
        let cut = clean_detail(&long_detail);
        assert_eq!(cut.chars().count(), MAX_DETAIL);
        assert!(cut.ends_with('…'));
    }

    #[test]
    fn request_ids_are_checked_and_optional() {
        assert_eq!(
            id_of(&json!({"id": "3f2a-B_9"})).as_deref(),
            Some("3f2a-B_9")
        );
        assert_eq!(id_of(&json!({})), None);
        assert_eq!(id_of(&json!({"id": ""})), None);
        assert_eq!(id_of(&json!({"id": "a b"})), None);
        assert_eq!(id_of(&json!({"id": 7})), None);
        assert_eq!(id_of(&json!({"id": "x".repeat(MAX_ID + 1)})), None);
        // An old phone's body parses as before.
        assert!(ask_of(&json!({"text": "hi"})).is_some());
        assert_eq!(
            with_id(answer_ok_body("a"), Some("q1")),
            json!({"answer": "a", "id": "q1"})
        );
        assert_eq!(with_id(answer_ok_body("a"), None), json!({"answer": "a"}));
        // The id never changes how an answer reads.
        assert_eq!(
            answer_of(&with_id(answer_ok_body("a"), Some("q1"))),
            Ok("a".to_string())
        );
    }

    #[test]
    fn the_away_summary_is_counts_only() {
        assert_eq!(away_summary_body(7), json!({"since_unix": 7}));
        let body = away_summary_reply_body(2, 0, 1, 0);
        assert_eq!(
            body,
            json!({"answers_ready": 2, "alerts_missed": 0, "asks_waiting": 1, "approvals_missed": 0})
        );
        assert_eq!(
            with_actions_done(body, 3),
            json!({
                "answers_ready": 2,
                "alerts_missed": 0,
                "asks_waiting": 1,
                "approvals_missed": 0,
                "actions_done": 3,
            })
        );
    }

    #[test]
    fn walk_away_reply_is_counts_and_optional_lock_only() {
        assert_eq!(
            walk_away_reply_body(2, None),
            json!({ "agents_running": 2 })
        );
        assert_eq!(
            walk_away_reply_body(1, Some(true)),
            json!({ "agents_running": 1, "screen_locked": true })
        );
        assert_eq!(
            walk_away_reply_body(0, Some(false)),
            json!({ "agents_running": 0, "screen_locked": false })
        );
        assert_eq!(walk_away_off_body(), json!({ "off": true }));
    }

    #[test]
    fn feed_reply_caps_entries_and_line_length_and_drops_bad_ids() {
        let long_what = format!("power-profile: {}\nmore", "a".repeat(150));
        let mut raw_entries = Vec::new();
        for i in 0..12 {
            raw_entries.push(json!({
                "id": format!("id-{i}"),
                "what": if i == 0 { long_what.clone() } else { format!("step {i}") },
                "when": "14:23",
                "ts": 100 + i,
                "undoable": i == 1,
            }));
        }
        raw_entries.push(json!({
            "id": "bad id!",
            "what": "ignored",
            "when": "14:23",
            "ts": 1,
            "undoable": true,
        }));
        let reply = feed_reply_from_ctl(&json!({ "entries": raw_entries }));
        let arr = reply["entries"].as_array().unwrap();
        assert_eq!(arr.len(), MAX_FEED_ENTRIES);
        assert_eq!(
            arr[0]["what"].as_str().unwrap().chars().count(),
            MAX_FEED_LINE
        );
        assert!(arr[0]["what"].as_str().unwrap().ends_with('…'));
        assert_eq!(arr[1]["undoable"], true);
        assert_eq!(arr[2]["undoable"], false);

        assert_eq!(undo_body("id-1"), json!({"id": "id-1"}));
        assert_eq!(
            undo_reply_body(Some("id-1"), true, Some("restored"), None),
            json!({"id": "id-1", "ok": true, "message": "restored"})
        );
        assert_eq!(
            undo_reply_body(Some("id-1"), false, None, Some("changed")),
            json!({"id": "id-1", "ok": false, "error": "changed"})
        );
    }
}
