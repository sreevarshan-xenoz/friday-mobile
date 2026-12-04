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
/// approvals_missed}`, counts only.
pub const AWAY_SUMMARY_REPLY: &str = "kdeconnect.pocketdesk.away_summary_reply";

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
    }
}
