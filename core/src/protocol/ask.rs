//! A question the computer asks its owner's phone (BF3): `pocketdesk ask`
//! waits for a Yes or No answered on the phone. No is one tap; Yes takes the
//! phone's fingerprint or screen lock. Under the Ask permission, on for the
//! owner's phones and off for someone else's or a paired computer.

/// Computer → phone: `{id, question, expires_unix, wait_secs}`: the phone
/// counts `wait_secs` from when it hears it, as the two clocks may differ.
pub const ASK: &str = "kdeconnect.pocketdesk.ask";
/// Phone → computer: `{id, answer: "yes" | "no"}`.
pub const ASK_ANSWER: &str = "kdeconnect.pocketdesk.ask_answer";

/// The most characters a question keeps.
pub const MAX_QUESTION: usize = 300;
/// The most detail lines a hard-stop card keeps.
pub const MAX_STOP_LINES: usize = 8;
/// The most characters one hard-stop detail line keeps.
pub const MAX_STOP_LINE_CHARS: usize = 160;
/// How long a question waits when not told: two minutes.
pub const DEFAULT_WAIT_SECS: u64 = 120;
/// How long a question may wait at most: an hour.
pub const MAX_WAIT_SECS: u64 = 3600;

/// Which of the four hard stops an approval request touches.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StopKind {
    /// Spending money (amount and payee).
    Spend,
    /// Sending as the person (recipient and subject).
    Send,
    /// Deleting or overwriting (file path and size, or first lines of a diff).
    Delete,
    /// Installing or sudo (package or command).
    Install,
}

impl StopKind {
    pub fn as_str(self) -> &'static str {
        match self {
            StopKind::Spend => "spend",
            StopKind::Send => "send",
            StopKind::Delete => "delete",
            StopKind::Install => "install",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "spend" | "spending" | "money" | "pay" | "payment" => Some(StopKind::Spend),
            "send" | "sending" | "message" | "email" => Some(StopKind::Send),
            "delete" | "deleting" | "overwrite" | "overwriting" | "remove" => {
                Some(StopKind::Delete)
            }
            "install" | "installing" | "sudo" | "admin" => Some(StopKind::Install),
            _ => None,
        }
    }
}

/// Optional structured detail for a hard-stop approval request.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct Stop {
    pub kind: StopKind,
    #[serde(default)]
    pub details: Vec<String>,
}

impl Stop {
    /// Build a cleaned, secret-masked, length-capped hard-stop card.
    pub fn new(kind: StopKind, details: impl IntoIterator<Item = impl AsRef<str>>) -> Self {
        let mut cleaned = Vec::new();
        for item in details {
            for raw_line in item.as_ref().split('\n') {
                let raw_line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
                if let Some(line) = clean_stop_line(raw_line) {
                    cleaned.push(line);
                    if cleaned.len() >= MAX_STOP_LINES {
                        return Self {
                            kind,
                            details: cleaned,
                        };
                    }
                }
            }
        }
        Self {
            kind,
            details: cleaned,
        }
    }

    /// Re-clean, mask secrets, and enforce line/character caps on a parsed `Stop`.
    pub fn cleaned(self) -> Self {
        Self::new(self.kind, self.details)
    }
}

/// An answer.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Answer {
    Yes,
    No,
}

impl Answer {
    pub fn word(self) -> &'static str {
        match self {
            Answer::Yes => "yes",
            Answer::No => "no",
        }
    }
}

/// `question` as it is shown: control characters and runs of white space
/// made one space, trimmed, at most [`MAX_QUESTION`] characters (cut with
/// `…`). `None` when nothing is left.
pub fn clean_question(question: &str) -> Option<String> {
    let flat: String = question
        .split(|c: char| c.is_whitespace() || c.is_control())
        .filter(|word| !word.is_empty())
        .collect::<Vec<_>>()
        .join(" ");
    if flat.is_empty() {
        return None;
    }
    if flat.chars().count() <= MAX_QUESTION {
        return Some(flat);
    }
    let kept: String = flat.chars().take(MAX_QUESTION - 1).collect();
    Some(format!("{}…", kept.trim_end()))
}

/// Strip ANSI CSI escapes and control chars, mask secrets, and cap a single
/// hard-stop detail line to [`MAX_STOP_LINE_CHARS`].
pub fn clean_stop_line(line: &str) -> Option<String> {
    let mut stripped = String::with_capacity(line.len());
    let mut chars = line.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\u{1b}' && chars.peek() == Some(&'[') {
            chars.next();
            for c in chars.by_ref() {
                if c.is_ascii_alphabetic() {
                    break;
                }
            }
        } else if c == '\t' {
            stripped.push(' ');
        } else if !c.is_control() && !is_bidi_control(c) {
            stripped.push(c);
        }
    }
    let trimmed = stripped.trim_end();
    if trimmed.trim().is_empty() {
        return None;
    }
    let masked = mask_secrets(trimmed);
    if masked.chars().count() <= MAX_STOP_LINE_CHARS {
        return Some(masked);
    }
    let kept: String = masked.chars().take(MAX_STOP_LINE_CHARS - 1).collect();
    Some(format!("{}…", kept.trim_end()))
}

fn is_bidi_control(c: char) -> bool {
    matches!(
        c,
        '\u{061C}' | '\u{200E}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}'
    )
}

/// Replace secret-looking values (passwords, API keys, tokens, URL credentials,
/// bearer headers, PEM private keys) with `***`.
pub fn mask_secrets(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < text.len() {
        let rest = &text[i..];
        if let Some((advance, replacement)) = match_secret_at(text, i) {
            out.push_str(&replacement);
            i += advance;
            continue;
        }
        let ch = rest.chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn match_secret_at(text: &str, i: usize) -> Option<(usize, String)> {
    let rest = &text[i..];
    // 1. PEM private key header.
    if rest.starts_with("-----BEGIN ")
        && let Some(end) = rest.find("PRIVATE KEY-----")
    {
        return Some((end + "PRIVATE KEY-----".len(), "***".to_string()));
    }
    // 2. URL userinfo password: `://user:pass@host`.
    if let Some(after) = rest.strip_prefix("://") {
        let auth_end = after
            .find(|c: char| c.is_whitespace() || matches!(c, '/' | '?' | '#' | '\'' | '"'))
            .unwrap_or(after.len());
        let auth = &after[..auth_end];
        if let Some(at) = auth.find('@') {
            let userinfo = &auth[..at];
            if let Some(colon) = userinfo.find(':') {
                let user = &userinfo[..colon];
                return Some((3 + at + 1, format!("://{user}:***@")));
            }
        }
    }
    // Only check token/flag/key patterns at a boundary.
    let at_boundary = i == 0
        || text[..i]
            .chars()
            .next_back()
            .is_some_and(|c| !c.is_ascii_alphanumeric() && c != '_' && c != '-');
    if !at_boundary {
        return None;
    }
    // 3. A CLI flag that names a secret, with its value after = or a space.
    if let Some(after_dashes) = rest.strip_prefix("--")
        && let Some((flag_len, sep_len, val_len, quote)) = match_secret_flag(after_dashes)
    {
        let prefix = &rest[..2 + flag_len + sep_len];
        let masked = match quote {
            Some(q) => format!("{prefix}{q}***{q}"),
            None => format!("{prefix}***"),
        };
        return Some((2 + flag_len + sep_len + val_len, masked));
    }
    // 4. `Bearer <token>` or `Basic <token>`.
    for scheme in [
        "Bearer ", "bearer ", "BEARER ", "Basic ", "basic ", "BASIC ",
    ] {
        if let Some(after) = rest.strip_prefix(scheme) {
            let spaces = after.len() - after.trim_start_matches(' ').len();
            let val_start = &after[spaces..];
            let (val_len, quote) = secret_value_span(val_start);
            if val_len > 0 {
                let prefix = &rest[..scheme.len() + spaces];
                let masked = match quote {
                    Some(q) => format!("{prefix}{q}***{q}"),
                    None => format!("{prefix}***"),
                };
                return Some((scheme.len() + spaces + val_len, masked));
            }
        }
    }
    // 5. A secret-named key with its value after = or a colon, bare or quoted.
    if let Some((total_len, prefix, quote)) = match_secret_assignment(rest) {
        let masked = match quote {
            Some(q) => format!("{prefix}{q}***{q}"),
            None => format!("{prefix}***"),
        };
        return Some((total_len, masked));
    }
    // 6. Known standalone secret token formats.
    if let Some(tok_len) = match_known_token(rest) {
        return Some((tok_len, "***".to_string()));
    }
    None
}

fn is_secret_key_name(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    const EXACT: &[&str] = &[
        "password",
        "passwd",
        "pwd",
        "passphrase",
        "secret",
        "token",
        "apikey",
        "api_key",
        "api-key",
        "access_token",
        "access-token",
        "auth_token",
        "auth-token",
        "refresh_token",
        "refresh-token",
        "client_secret",
        "client-secret",
        "private_key",
        "private-key",
        "session_key",
        "session-key",
        "auth",
    ];
    if EXACT.contains(&lower.as_str()) {
        return true;
    }
    const SUFFIXES: &[&str] = &[
        "_password",
        "-password",
        "_passwd",
        "-passwd",
        "_passphrase",
        "-passphrase",
        "_secret",
        "-secret",
        "_token",
        "-token",
        "_api_key",
        "-api-key",
        "_apikey",
        "-apikey",
        "_private_key",
        "-private-key",
        "_session_key",
        "-session-key",
    ];
    SUFFIXES.iter().any(|s| lower.ends_with(s))
}

fn ident_len(s: &str) -> usize {
    s.bytes()
        .take_while(|b| b.is_ascii_alphanumeric() || *b == b'_' || *b == b'-')
        .count()
}

fn secret_value_span(s: &str) -> (usize, Option<char>) {
    if let Some(q) = s.chars().next().filter(|c| *c == '"' || *c == '\'') {
        let rest = &s[1..];
        if let Some(end) = rest.find(q) {
            return (1 + end + 1, Some(q));
        }
    }
    let len = s
        .char_indices()
        .find(|(_, c)| c.is_whitespace() || matches!(c, '\'' | '"' | ',' | ';' | ')'))
        .map_or(s.len(), |(idx, _)| idx);
    (len, None)
}

fn match_secret_flag(after_dashes: &str) -> Option<(usize, usize, usize, Option<char>)> {
    let flag_len = ident_len(after_dashes);
    if flag_len == 0 || !is_secret_key_name(&after_dashes[..flag_len]) {
        return None;
    }
    let after_flag = &after_dashes[flag_len..];
    let sep_len = if after_flag.starts_with('=') {
        1
    } else if after_flag.starts_with(' ') {
        after_flag.len() - after_flag.trim_start_matches(' ').len()
    } else {
        return None;
    };
    let (val_len, quote) = secret_value_span(&after_flag[sep_len..]);
    if val_len == 0 {
        return None;
    }
    Some((flag_len, sep_len, val_len, quote))
}

fn match_secret_assignment(rest: &str) -> Option<(usize, String, Option<char>)> {
    let (quoted, key_start) = if let Some(after_q) = rest.strip_prefix('"') {
        (Some('"'), after_q)
    } else if let Some(after_q) = rest.strip_prefix('\'') {
        (Some('\''), after_q)
    } else {
        (None, rest)
    };
    let klen = ident_len(key_start);
    if klen == 0 || !is_secret_key_name(&key_start[..klen]) {
        return None;
    }
    let mut offset = usize::from(quoted.is_some()) + klen;
    if let Some(q) = quoted {
        if !rest[offset..].starts_with(q) {
            return None;
        }
        offset += 1;
    }
    let after_key = &rest[offset..];
    let sep_len = if after_key.starts_with('=') && quoted.is_none() {
        1
    } else {
        let after_colon = after_key.strip_prefix(':')?;
        let ws = after_colon.len() - after_colon.trim_start_matches(' ').len();
        if ws == 0 {
            return None;
        }
        1 + ws
    };
    let (val_len, val_quote) = secret_value_span(&rest[offset + sep_len..]);
    if val_len == 0 {
        return None;
    }
    let prefix = rest[..offset + sep_len].to_string();
    Some((offset + sep_len + val_len, prefix, val_quote))
}

fn match_known_token(rest: &str) -> Option<usize> {
    let tok_len = rest
        .bytes()
        .take_while(|b| b.is_ascii_alphanumeric() || matches!(*b, b'_' | b'-' | b'.'))
        .count();
    let tok = &rest[..tok_len];
    if (tok.starts_with("AKIA") || tok.starts_with("ASIA"))
        && tok.len() == 20
        && tok[4..]
            .bytes()
            .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit())
    {
        return Some(tok.len());
    }
    if (tok.starts_with("ghp_")
        || tok.starts_with("gho_")
        || tok.starts_with("ghu_")
        || tok.starts_with("ghs_")
        || tok.starts_with("ghr_"))
        && tok.len() >= 24
    {
        return Some(tok.len());
    }
    if tok.starts_with("github_pat_") && tok.len() >= 31 {
        return Some(tok.len());
    }
    if tok.starts_with("glpat-") && tok.len() >= 22 {
        return Some(tok.len());
    }
    if (tok.starts_with("xoxb-")
        || tok.starts_with("xoxp-")
        || tok.starts_with("xoxa-")
        || tok.starts_with("xoxr-"))
        && tok.len() >= 15
    {
        return Some(tok.len());
    }
    if tok.starts_with("AIza") && tok.len() == 39 {
        return Some(tok.len());
    }
    if (tok.starts_with("sk-") || tok.starts_with("sk_live_") || tok.starts_with("sk_test_"))
        && tok.len() >= 19
    {
        return Some(tok.len());
    }
    if tok.starts_with("eyJ") {
        let mut parts = tok.split('.');
        if let (Some(a), Some(b), Some(c), None) =
            (parts.next(), parts.next(), parts.next(), parts.next())
            && a.len() >= 10
            && b.starts_with("eyJ")
            && b.len() >= 10
            && c.len() >= 10
        {
            return Some(tok.len());
        }
    }
    None
}

/// Whether `id` can name a question: short, of letters, digits and `-`.
pub fn is_ask_id(id: &str) -> bool {
    (1..=64).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

/// The question's packet body, sent at `now_unix`.
pub fn ask_body(id: &str, question: &str, expires_unix: u64, now_unix: u64) -> serde_json::Value {
    ask_body_with_stop(id, question, None, expires_unix, now_unix)
}

/// The question's packet body, optionally carrying a cleaned hard-stop card
/// (`stop`, ignored by older phones).
pub fn ask_body_with_stop(
    id: &str,
    question: &str,
    stop: Option<&Stop>,
    expires_unix: u64,
    now_unix: u64,
) -> serde_json::Value {
    let mut body = serde_json::json!({
        "id": id,
        "question": question,
        "expires_unix": expires_unix,
        "wait_secs": expires_unix.saturating_sub(now_unix),
    });
    if let Some(stop) = stop {
        let cleaned = stop.clone().cleaned();
        body["stop"] = serde_json::json!({
            "kind": cleaned.kind.as_str(),
            "details": cleaned.details,
        });
    }
    body
}

/// The hard-stop card an `ask` body carries, cleaned, secret-masked, and
/// capped; `None` when absent or unknown.
pub fn stop_of(body: &serde_json::Value) -> Option<Stop> {
    let obj = body.get("stop")?.as_object()?;
    let kind = StopKind::parse(obj.get("kind")?.as_str()?)?;
    let details: Vec<String> = match obj.get("details") {
        None => Vec::new(),
        Some(v) => v
            .as_array()?
            .iter()
            .filter_map(|item| item.as_str().map(str::to_string))
            .collect(),
    };
    Some(Stop::new(kind, details))
}

/// How long the question in `body` still waits, if it says.
pub fn wait_secs_of(body: &serde_json::Value) -> Option<u64> {
    body.get("wait_secs")?.as_u64()
}

/// The question an `ask` body carries: its id, its words (cleaned) and when
/// it stops waiting; `None` for anything else.
pub fn question_of(body: &serde_json::Value) -> Option<(String, String, u64)> {
    let id = body.get("id")?.as_str().filter(|id| is_ask_id(id))?;
    let question = clean_question(body.get("question")?.as_str()?)?;
    let expires = body.get("expires_unix")?.as_u64()?;
    Some((id.to_string(), question, expires))
}

/// The answer's packet body.
pub fn answer_body(id: &str, answer: Answer) -> serde_json::Value {
    serde_json::json!({ "id": id, "answer": answer.word() })
}

/// The answer an `ask_answer` body carries; `None` for anything else.
pub fn answer_of(body: &serde_json::Value) -> Option<(String, Answer)> {
    let id = body.get("id")?.as_str().filter(|id| is_ask_id(id))?;
    let answer = match body.get("answer")?.as_str()? {
        "yes" => Answer::Yes,
        "no" => Answer::No,
        _ => return None,
    };
    Some((id.to_string(), answer))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn a_question_is_one_line_and_kept_short() {
        assert_eq!(
            clean_question("  Deploy\n\tto  production?\u{7}  ").as_deref(),
            Some("Deploy to production?")
        );
        assert_eq!(clean_question(" \n\t "), None);
        let long = "a".repeat(MAX_QUESTION + 50);
        let cut = clean_question(&long).unwrap();
        assert_eq!(cut.chars().count(), MAX_QUESTION);
        assert!(cut.ends_with('…'));
    }

    #[test]
    fn a_question_and_its_answer_go_both_ways() {
        let body = ask_body("q-1", "Deploy?", 1_120, 1_000);
        assert_eq!(
            question_of(&body),
            Some(("q-1".to_string(), "Deploy?".to_string(), 1_120))
        );
        assert_eq!(wait_secs_of(&body), Some(120));
        assert_eq!(
            wait_secs_of(&ask_body("q-1", "Deploy?", 1_120, 1_200)),
            Some(0)
        );
        assert_eq!(
            answer_of(&answer_body("q-1", Answer::Yes)),
            Some(("q-1".to_string(), Answer::Yes))
        );
        assert_eq!(
            answer_of(&json!({"id": "q-1", "answer": "no"})),
            Some(("q-1".to_string(), Answer::No))
        );
    }

    #[test]
    fn anything_else_is_not_a_question_or_an_answer() {
        assert_eq!(answer_of(&json!({"id": "q-1", "answer": "maybe"})), None);
        assert_eq!(answer_of(&json!({"id": "../x", "answer": "yes"})), None);
        assert_eq!(answer_of(&json!({"answer": "yes"})), None);
        assert_eq!(
            question_of(&json!({"id": "q", "question": " ", "expires_unix": 1})),
            None
        );
        assert_eq!(question_of(&json!({"id": "q", "question": "Go?"})), None);
        assert!(!is_ask_id(&"a".repeat(65)));
        assert!(!is_ask_id(""));
    }

    #[test]
    fn hard_stop_payload_round_trips_and_older_fields_stay_intact() {
        let plain = ask_body("q-1", "Deploy?", 1_120, 1_000);
        assert!(plain.get("stop").is_none());
        assert_eq!(stop_of(&plain), None);

        let stop = Stop::new(StopKind::Spend, ["Amount: $49.00", "Payee: Acme Corp"]);
        let body = ask_body_with_stop("q-2", "Pay invoice?", Some(&stop), 1_120, 1_000);
        assert_eq!(
            question_of(&body),
            Some(("q-2".to_string(), "Pay invoice?".to_string(), 1_120))
        );
        assert_eq!(stop_of(&body), Some(stop));
        assert_eq!(
            stop_of(&json!({"id": "q-3", "stop": {"kind": "unknown", "details": []}})),
            None
        );
        assert_eq!(
            stop_of(&json!({"id": "q-4", "stop": {"kind": "send", "details": "not-an-array"}})),
            None
        );
    }

    #[test]
    fn hard_stop_details_are_capped_in_lines_and_length() {
        let long_line = "x".repeat(MAX_STOP_LINE_CHARS + 40);
        let many_lines: Vec<String> = std::iter::once(long_line)
            .chain((1..=15).map(|i| format!("line {i}")))
            .collect();
        let stop = Stop::new(StopKind::Delete, many_lines);
        assert_eq!(stop.details.len(), MAX_STOP_LINES);
        assert_eq!(stop.details[0].chars().count(), MAX_STOP_LINE_CHARS);
        assert!(stop.details[0].ends_with('…'));
        assert_eq!(
            stop.details[MAX_STOP_LINES - 1],
            format!("line {}", MAX_STOP_LINES - 1)
        );

        let multiline = Stop::new(
            StopKind::Delete,
            ["/tmp/a.txt (12 B)\n- old\n+ new\n\n\u{1b}[31m+ red\u{1b}[0m"],
        );
        assert_eq!(
            multiline.details,
            vec!["/tmp/a.txt (12 B)", "- old", "+ new", "+ red"]
        );
    }

    #[test]
    fn hard_stop_secrets_are_masked_without_harming_normal_text() {
        // Built at run time so no token-shaped text sits in the source.
        let secret_cases: Vec<(String, &str)> = vec![
            (
                format!(
                    "curl -H 'Authorization: {}{}' https://api.example.com",
                    "Bearer ",
                    "t".repeat(12)
                ),
                "curl -H 'Authorization: Bearer ***' https://api.example.com",
            ),
            (
                format!(
                    "psql postgres://alice:{}@db.internal:5432/app",
                    "p".repeat(10)
                ),
                "psql postgres://alice:***@db.internal:5432/app",
            ),
            (
                format!(
                    "deploy --password={} --token {}{}",
                    "x".repeat(8),
                    concat!("gh", "p_"),
                    "a".repeat(36)
                ),
                "deploy --password=*** --token ***",
            ),
            (
                format!("+ API_KEY=\"sk-proj-{}\"", "b".repeat(30)),
                "+ API_KEY=\"***\"",
            ),
            (
                format!("key=AKIA{} xoxb-{}", "A".repeat(16), "1".repeat(10)),
                "key=*** ***",
            ),
        ];
        for (input, expected) in &secret_cases {
            assert_eq!(mask_secrets(input), *expected, "input: {input}");
        }
        let cases = [
            (
                concat!("-----", "BEGIN ", "OPENSSH ", "PRIVATE ", "KEY-----"),
                "***",
            ),
            // Normal hard-stop fields must stay readable.
            ("Amount: $49.00", "Amount: $49.00"),
            ("Payee: Acme Corp", "Payee: Acme Corp"),
            (
                "Recipient: alice@example.com",
                "Recipient: alice@example.com",
            ),
            (
                "Subject: Your password reset",
                "Subject: Your password reset",
            ),
            ("sudo pacman -Syu", "sudo pacman -Syu"),
        ];
        for (input, expected) in cases {
            assert_eq!(mask_secrets(input), expected, "input: {input}");
        }
    }
}
