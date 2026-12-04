//! Desktop pet look and touch (`kdeconnect.pocketdesk.pet`,
//! `kdeconnect.pocketdesk.pet_touch`).
//!
//! Reads the pet's current look via `friday-ctl pet phone` and pets it via
//! `friday-ctl pet phone-touch` (the same touch path the desktop pet uses).
//! Returns `{hidden: true}` when `friday-ctl` is absent, the pet feature is
//! off, private mode is on, or the pet is still an egg.

use std::path::Path;
use std::time::Duration;

use friday_mobile_core::error::Result;
use friday_mobile_core::protocol::kdeconnect::{DeviceSender, NetworkPacket, Plugin};
use friday_mobile_core::protocol::pet::{PET, PET_TOUCH, hidden_body, look_body, parse_look};
use serde_json::Value;

use crate::plugins::friday_ask::find_friday_ctl;

/// How long to wait for `friday-ctl pet`: it reads/writes one tiny JSON file.
const TIMEOUT: Duration = Duration::from_secs(5);

/// Run `friday-ctl pet <sub>` (`phone` or `phone-touch`) and return the packet
/// body for [`PET`].
pub async fn run_pet_ctl(binary: &Path, sub: &str) -> Value {
    let mut cmd = tokio::process::Command::new(binary);
    cmd.arg("pet")
        .arg(sub)
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);

    #[cfg(windows)]
    {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let Ok(child) = cmd.spawn() else {
        return hidden_body();
    };
    match tokio::time::timeout(TIMEOUT, child.wait_with_output()).await {
        Ok(Ok(out)) if out.status.success() => {
            parse_look(&out.stdout).map_or_else(hidden_body, |look| look_body(&look))
        }
        _ => hidden_body(),
    }
}

/// The plugin sharing the desktop pet's look and touch with a paired phone.
pub struct PetPlugin;

#[async_trait::async_trait]
impl Plugin for PetPlugin {
    fn name(&self) -> &'static str {
        "pet"
    }

    fn incoming_capabilities(&self) -> &'static [&'static str] {
        &[PET, PET_TOUCH]
    }

    fn outgoing_capabilities(&self) -> &'static [&'static str] {
        &[PET]
    }

    async fn handle_packet(&self, packet: &NetworkPacket, sender: &dyn DeviceSender) -> Result<()> {
        let sub = match packet.packet_type.as_str() {
            PET => "phone",
            PET_TOUCH => "phone-touch",
            _ => return Ok(()),
        };
        let body = match find_friday_ctl() {
            Some(ctl) => run_pet_ctl(&ctl, sub).await,
            None => hidden_body(),
        };
        sender
            .send_packet(&NetworkPacket::new(PET).with_body(body))
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    fn fake_ctl(dir: &Path, script: &str) -> std::path::PathBuf {
        use std::os::unix::fs::PermissionsExt;
        let path = dir.join("friday-ctl");
        std::fs::write(&path, format!("#!/bin/sh\n{script}\n")).unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        path
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn look_and_touch_call_friday_ctl_and_hide_when_off() {
        let dir = std::env::temp_dir().join(format!("fm-pet-ctl-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let ctl = fake_ctl(
            &dir,
            r#"if [ "$1 $2" = "pet phone" ]; then
  echo '{"kind":"cookie","mood":"calm","line":"drifting.","bond":20,"energy":70,"stones":0,"finished":0}'
elif [ "$1 $2" = "pet phone-touch" ]; then
  echo '{"kind":"cookie","mood":"happy","line":"that is nice.","bond":21,"energy":70,"stones":0,"finished":0}'
else
  exit 2
fi"#,
        );
        let look = run_pet_ctl(&ctl, "phone").await;
        assert_eq!(look["kind"], "cookie");
        assert_eq!(look["bond"], 20);
        let touched = run_pet_ctl(&ctl, "phone-touch").await;
        assert_eq!(touched["mood"], "happy");
        assert_eq!(touched["bond"], 21);

        let hidden = fake_ctl(&dir, r#"echo '{"hidden":true}'"#);
        assert_eq!(run_pet_ctl(&hidden, "phone").await, hidden_body());

        let failing = fake_ctl(&dir, "exit 1");
        assert_eq!(run_pet_ctl(&failing, "phone").await, hidden_body());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn pet_packets_need_the_ask_permission() {
        use friday_mobile_core::protocol::permissions::{Capability, capability_for};
        assert_eq!(capability_for(PET), Some(Capability::FridayAsk));
        assert_eq!(capability_for(PET_TOUCH), Some(Capability::FridayAsk));
    }
}
