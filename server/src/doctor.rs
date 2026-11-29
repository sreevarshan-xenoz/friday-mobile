//! `friday-mobile doctor`: the computer's side of the Connection Doctor the
//! phone has. It reads what `status --json` and `devices --json` report and
//! says, in order, what stops a phone reaching this computer and what to do.
//! It prints no address and no id.

use serde_json::{Value, json};

/// A phone that has not reported its battery for this long, outside a
/// session, has probably had the app stopped by the system.
const SILENT_SECS: u64 = 30 * 60;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Level {
    Good,
    Warn,
    Bad,
    Info,
}

#[derive(Debug, Clone)]
pub struct Check {
    pub level: Level,
    pub what: String,
    pub fix: Option<String>,
}

fn check(level: Level, what: impl Into<String>, fix: Option<&str>) -> Check {
    Check {
        level,
        what: what.into(),
        fix: fix.map(str::to_string),
    }
}

/// The findings, worst first within each part, for a `status` and a
/// `devices` object (see docs/local-api.md).
pub fn diagnose(status: &Value, devices: &Value, now_unix: u64) -> Vec<Check> {
    let mut out = Vec::new();
    if status["server"]["running"].as_bool() != Some(true) {
        out.push(check(
            Level::Bad,
            "The server is not running, so no phone can connect",
            Some("Start it with `friday-mobile start` (or `friday-mobile install` to start it at login)"),
        ));
        return out;
    }
    out.push(check(Level::Good, "The server is running", None));

    if status["endpoint"].is_null() {
        out.push(check(
            Level::Warn,
            "No way in from outside this network is announced",
            Some("Phones on the same Wi-Fi still connect. For mobile data, check the relay and direct-link settings"),
        ));
    } else {
        out.push(check(
            Level::Good,
            "A way in from outside this network is announced",
            None,
        ));
    }

    let phones = devices["devices"].as_array().cloned().unwrap_or_default();
    if phones.is_empty() {
        out.push(check(
            Level::Bad,
            "No phone is paired",
            Some("Open the desktop app's Devices page and scan the pairing code with the phone"),
        ));
        return out;
    }
    for phone in &phones {
        let name = phone["name"].as_str().unwrap_or("A phone");
        let in_session = phone["in_session"].as_bool() == Some(true);
        if in_session {
            out.push(check(Level::Good, format!("{name} is connected now"), None));
        }
        if phone["key_bound"].as_bool() != Some(true) {
            out.push(check(
                Level::Warn,
                format!("{name} has no key bound to it, so approvals from it are refused"),
                Some("Pair it again from the phone"),
            ));
        }
        if !in_session {
            let updated = phone["battery"]["updated_unix"].as_u64();
            match updated {
                None => out.push(check(
                    Level::Info,
                    format!("{name} has not reported since the server started"),
                    Some("Open the app on the phone once"),
                )),
                Some(t) if now_unix.saturating_sub(t) > SILENT_SECS => out.push(check(
                    Level::Warn,
                    format!(
                        "{name} has been silent for {} min: its app may have been stopped by the system",
                        now_unix.saturating_sub(t) / 60
                    ),
                    Some("On the phone: Settings, Battery, allow FRIDAY Mobile to run in the background (the app's Connection Doctor has the button)"),
                )),
                Some(_) => out.push(check(
                    Level::Good,
                    format!("{name} reported recently"),
                    None,
                )),
            }
        }
    }
    out
}

fn symbol(level: Level) -> &'static str {
    match level {
        Level::Good => "ok  ",
        Level::Warn => "warn",
        Level::Bad => "FAIL",
        Level::Info => "info",
    }
}

fn level_name(level: Level) -> &'static str {
    match level {
        Level::Good => "good",
        Level::Warn => "warn",
        Level::Bad => "bad",
        Level::Info => "info",
    }
}

/// The checks as the local API's JSON.
pub fn to_json(checks: &[Check]) -> Value {
    let items: Vec<Value> = checks
        .iter()
        .map(|c| json!({"level": level_name(c.level), "what": c.what, "fix": c.fix}))
        .collect();
    crate::local_api::versioned(json!({
        "ok": !checks.iter().any(|c| c.level == Level::Bad),
        "checks": items,
    }))
}

/// `friday-mobile doctor`: prints the findings. Exit code 0 when nothing is
/// broken, 1 when something is.
pub fn run(as_json: bool) -> anyhow::Result<i32> {
    let dir = crate::state::state_dir()?;
    let now = friday_mobile_core::local::pin::now_unix();
    let running = friday_mobile_core::local::server::is_running(&dir);
    let status = crate::local_api::status(&dir, now, running);
    let devices = crate::local_api::devices(&dir, now, running).map_err(anyhow::Error::msg)?;
    let checks = diagnose(&status, &devices, now);
    let code = i32::from(checks.iter().any(|c| c.level == Level::Bad));
    if as_json {
        println!("{}", to_json(&checks));
        return Ok(code);
    }
    for c in &checks {
        println!("{}  {}", symbol(c.level), c.what);
        if let Some(fix) = &c.fix {
            println!("      {fix}");
        }
    }
    Ok(code)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn up() -> Value {
        json!({"server": {"running": true}, "endpoint": {"relay": "x"}})
    }
    fn phone(extra: Value) -> Value {
        let mut p = json!({"name": "Test phone", "in_session": false, "key_bound": true,
            "battery": {"updated_unix": 1_000_000}});
        for (k, v) in extra.as_object().unwrap() {
            p[k] = v.clone();
        }
        p
    }
    fn levels(checks: &[Check]) -> Vec<Level> {
        checks.iter().map(|c| c.level).collect()
    }

    #[test]
    fn a_stopped_server_is_the_only_finding() {
        let c = diagnose(&json!({"server": {"running": false}}), &json!({}), 0);
        assert_eq!(levels(&c), vec![Level::Bad]);
        assert!(c[0].fix.as_deref().unwrap().contains("friday-mobile start"));
    }

    #[test]
    fn no_paired_phone_is_a_failure() {
        let c = diagnose(&up(), &json!({"devices": []}), 0);
        assert!(
            c.iter()
                .any(|c| c.level == Level::Bad && c.what.contains("paired"))
        );
    }

    #[test]
    fn a_silent_phone_is_told_about_battery_settings() {
        let d = json!({"devices": [phone(json!({}))]});
        let c = diagnose(&up(), &d, 1_000_000 + 3 * 3600);
        let w = c.iter().find(|c| c.level == Level::Warn).unwrap();
        assert!(w.what.contains("180 min"));
        assert!(w.fix.as_deref().unwrap().contains("Battery"));
    }

    #[test]
    fn a_recent_report_and_a_session_are_good() {
        let d = json!({"devices": [phone(json!({}))]});
        let c = diagnose(&up(), &d, 1_000_000 + 60);
        assert!(
            !c.iter()
                .any(|c| c.level == Level::Warn || c.level == Level::Bad)
        );
        let d = json!({"devices": [phone(json!({"in_session": true}))]});
        let c = diagnose(&up(), &d, 9_999_999);
        assert!(c.iter().any(|c| c.what.contains("connected now")));
    }

    #[test]
    fn an_unbound_key_and_a_missing_endpoint_warn() {
        let d = json!({"devices": [phone(json!({"key_bound": false}))]});
        let s = json!({"server": {"running": true}, "endpoint": null});
        let c = diagnose(&s, &d, 1_000_060);
        assert_eq!(c.iter().filter(|c| c.level == Level::Warn).count(), 2);
    }

    #[test]
    fn the_json_says_whether_anything_is_broken() {
        let bad = diagnose(&json!({"server": {"running": false}}), &json!({}), 0);
        assert_eq!(to_json(&bad)["ok"], false);
        let good = diagnose(&up(), &json!({"devices": [phone(json!({}))]}), 1_000_060);
        assert_eq!(to_json(&good)["ok"], true);
        assert_eq!(to_json(&good)["api"], 1);
    }
}
