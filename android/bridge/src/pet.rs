//! Desktop pet look and touch over the control channel.

use std::sync::LazyLock;
use std::time::Duration;

use friday_mobile_core::protocol::kdeconnect::NetworkPacket;
use friday_mobile_core::protocol::pet::{PET, PET_TOUCH};

/// Serialize pet look/touch queries so replies on [`PET`] never cross.
static PETTING: LazyLock<tokio::sync::Mutex<()>> = LazyLock::new(Default::default);

const PET_WITHIN: Duration = Duration::from_secs(5);

async fn query_pet(address: &str, port: u16, packet: &NetworkPacket) -> Result<String, String> {
    let _alone = PETTING.lock().await;
    crate::api::query_peer(address, port, packet, PET, PET_WITHIN)
        .await
        .map(|body| body.to_string())
}

/// Ask the computer for the desktop pet's current look.
pub async fn get_pet(address: String, port: u16) -> Result<String, String> {
    let request = look_packet();
    query_pet(&address, port, &request).await
}

/// Pet the desktop pet on the computer (calls its normal touch path).
pub async fn touch_pet(address: String, port: u16) -> Result<String, String> {
    let request = touch_packet();
    query_pet(&address, port, &request).await
}

fn look_packet() -> NetworkPacket {
    NetworkPacket::new(PET).with_body(serde_json::json!({}))
}

fn touch_packet() -> NetworkPacket {
    NetworkPacket::new(PET_TOUCH).with_body(serde_json::json!({}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pet_packets_use_expected_types() {
        assert_eq!(look_packet().packet_type, PET);
        assert_eq!(touch_packet().packet_type, PET_TOUCH);
    }
}
