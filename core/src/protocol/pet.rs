//! Desktop pet look and touch over the phone channel (mobile queue item 9).
//!
//! Carries only what `pet_life` already holds (kind, mood word, one fixed-pool
//! line, bond/energy/stone counts) — never private text. Hidden when the pet
//! feature is off or private mode is on.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

/// Phone → computer: `{}` (request the pet's look).
/// Computer → phone: `{kind, mood, line, bond, energy, stones, finished}` or
/// `{hidden: true}`.
pub const PET: &str = "kdeconnect.pocketdesk.pet";

/// Phone → computer: `{}` (pet the desktop pet via its normal touch path).
/// Answered with [`PET`].
pub const PET_TOUCH: &str = "kdeconnect.pocketdesk.pet_touch";

const MAX_WORD: usize = 32;
const MAX_LINE: usize = 120;

/// What the phone card shows for the active hatched pet.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PetLook {
    pub kind: String,
    pub mood: String,
    #[serde(default)]
    pub line: String,
    #[serde(default)]
    pub bond: i32,
    #[serde(default)]
    pub energy: i32,
    #[serde(default)]
    pub stones: u32,
    #[serde(default)]
    pub finished: u32,
}

fn clean_text(raw: &str, max_chars: usize) -> String {
    let cleaned: String = raw
        .chars()
        .filter(|c| !c.is_control() || *c == ' ')
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.chars().count() <= max_chars {
        trimmed.to_string()
    } else {
        let cut: String = trimmed.chars().take(max_chars.saturating_sub(1)).collect();
        format!("{}…", cut.trim_end())
    }
}

/// The body sent when the pet is hidden (off, private mode, egg, or not installed).
pub fn hidden_body() -> Value {
    json!({ "hidden": true })
}

/// The body sent when a hatched pet is visible.
pub fn look_body(look: &PetLook) -> Value {
    json!({
        "kind": look.kind,
        "mood": look.mood,
        "line": look.line,
        "bond": look.bond,
        "energy": look.energy,
        "stones": look.stones,
        "finished": look.finished,
    })
}

/// Parse `friday-ctl pet phone` / `friday-ctl pet phone-touch` JSON output.
/// Returns `None` when hidden, off, malformed, or missing kind/mood.
pub fn parse_look(stdout: &[u8]) -> Option<PetLook> {
    let line = std::str::from_utf8(stdout)
        .ok()?
        .lines()
        .find_map(|l| serde_json::from_str::<Value>(l.trim()).ok())?;
    if line.get("hidden").and_then(Value::as_bool) == Some(true)
        || line.get("off").and_then(Value::as_bool) == Some(true)
    {
        return None;
    }
    let kind = clean_text(line.get("kind")?.as_str()?, MAX_WORD);
    let mood = clean_text(line.get("mood")?.as_str()?, MAX_WORD);
    if kind.is_empty() || mood.is_empty() {
        return None;
    }
    let text = line
        .get("line")
        .and_then(Value::as_str)
        .map(|s| clean_text(s, MAX_LINE))
        .unwrap_or_default();
    let bond = line
        .get("bond")
        .and_then(Value::as_i64)
        .unwrap_or(0)
        .clamp(0, 100) as i32;
    let energy = line
        .get("energy")
        .and_then(Value::as_i64)
        .unwrap_or(0)
        .clamp(0, 100) as i32;
    let stones = line.get("stones").and_then(Value::as_u64).unwrap_or(0) as u32;
    let finished = line.get("finished").and_then(Value::as_u64).unwrap_or(0) as u32;
    Some(PetLook {
        kind,
        mood,
        line: text,
        bond,
        energy,
        stones,
        finished,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_pet_look_and_drops_hidden_or_off() {
        let raw = br#"{"kind":"cookie","mood":"happy","line":"drifting.","bond":42,"energy":80,"stones":3,"finished":1,"extra":true}"#;
        let look = parse_look(raw).expect("valid look");
        assert_eq!(
            look,
            PetLook {
                kind: "cookie".into(),
                mood: "happy".into(),
                line: "drifting.".into(),
                bond: 42,
                energy: 80,
                stones: 3,
                finished: 1,
            }
        );
        assert_eq!(look_body(&look)["kind"], "cookie");

        assert!(parse_look(br#"{"hidden":true}"#).is_none());
        assert!(parse_look(br#"{"off":true}"#).is_none());
        assert!(parse_look(br#"not json"#).is_none());
        assert_eq!(hidden_body(), json!({ "hidden": true }));
    }

    #[test]
    fn clamps_counts_and_tolerates_missing_optional_fields() {
        let raw = br#"{"kind":"ferro","mood":"calm","bond":250,"energy":-5}"#;
        let look = parse_look(raw).expect("minimal look");
        assert_eq!(look.line, "");
        assert_eq!(look.bond, 100);
        assert_eq!(look.energy, 0);
        assert_eq!(look.stones, 0);
    }
}
