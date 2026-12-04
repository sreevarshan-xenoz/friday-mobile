//! Candidate path racing with a short stagger and last-good path first.
//!
//! When more than one candidate path is known for a paired computer (e.g.
//! Home/LAN/Tailscale and iroh WAN), dialing them sequentially wastes the full
//! dial timeout (10 s+) whenever the first path is unreachable. Instead,
//! candidates are ordered with the last-good path first and dialed concurrently
//! with a short [`STAGGER`] (50 ms) between starts. The first candidate that
//! completes its handshake wins and every other in-flight dial is cancelled
//! immediately on drop.

use std::collections::{HashMap, VecDeque};
use std::future::{Future, poll_fn};
use std::pin::Pin;
use std::sync::{LazyLock, Mutex};
use std::task::Poll;
use std::time::Duration;

/// Delay between starting consecutive candidate path dials.
pub(crate) const STAGGER: Duration = Duration::from_millis(50);

/// Which road a session or control link came up by.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum Road {
    Home,
    Internet,
}

/// Boxed `Send` dial future used by call sites with heterogeneous path futures.
pub(crate) type BoxDial<'a, T, E> = Pin<Box<dyn Future<Output = Result<T, E>> + Send + 'a>>;

/// Boxed factory creating a candidate dial future only when its stagger slot arrives.
pub(crate) type BoxDialFn<'a, T, E> = Box<dyn FnOnce() -> BoxDial<'a, T, E> + Send + 'a>;

/// In-memory memory of the last path that successfully completed a handshake
/// per paired computer address.
#[derive(Default)]
pub(crate) struct LastGoodPaths(Mutex<HashMap<String, Road>>);

impl LastGoodPaths {
    pub(crate) fn get(&self, peer: &str) -> Option<Road> {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(peer)
            .copied()
    }

    pub(crate) fn record(&self, peer: &str, road: Road) {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(peer.to_string(), road);
    }
}

static LAST_GOOD_PATHS: LazyLock<LastGoodPaths> = LazyLock::new(LastGoodPaths::default);

pub(crate) fn last_good_road(peer: &str) -> Option<Road> {
    LAST_GOOD_PATHS.get(peer)
}

pub(crate) fn record_good_road(peer: &str, road: Road) {
    LAST_GOOD_PATHS.record(peer, road);
}

/// Order `candidates` so `preferred` (e.g. the last-good path) goes first while
/// preserving the relative order of the remaining candidates.
pub(crate) fn order_candidates<K: PartialEq, V>(
    candidates: Vec<(K, V)>,
    preferred: Option<&K>,
) -> Vec<(K, V)> {
    let Some(pref) = preferred else {
        return candidates;
    };
    let Some(pos) = candidates.iter().position(|(k, _)| k == pref) else {
        return candidates;
    };
    if pos == 0 {
        return candidates;
    }
    let mut ordered = Vec::with_capacity(candidates.len());
    let mut rest = Vec::with_capacity(candidates.len().saturating_sub(1));
    for (idx, item) in candidates.into_iter().enumerate() {
        if idx == pos {
            ordered.push(item);
        } else {
            rest.push(item);
        }
    }
    ordered.extend(rest);
    ordered
}

/// Dial `candidates` concurrently with `stagger` between consecutive starts.
///
/// Candidate 0 starts immediately. Each subsequent candidate starts `stagger`
/// after the previous one started, or immediately if all already-started
/// candidates have failed. Returns `(winner_key, output)` for the first
/// candidate whose future resolves to `Ok`, synchronously dropping every other
/// in-flight future (and never invoking factories for unstarted candidates).
/// Earlier-started candidates win ties. If all candidates fail, returns all
/// `(key, err)` pairs.
pub(crate) async fn race_staggered<K, T, E, F, Fut>(
    candidates: Vec<(K, F)>,
    stagger: Duration,
) -> Result<(K, T), Vec<(K, E)>>
where
    K: Clone,
    F: FnOnce() -> Fut,
    Fut: Future<Output = Result<T, E>>,
{
    let mut pending: VecDeque<(K, F)> = candidates.into_iter().collect();
    let Some((first_key, first_make)) = pending.pop_front() else {
        return Err(Vec::new());
    };

    let mut active: Vec<(K, Pin<Box<Fut>>)> = Vec::with_capacity(pending.len() + 1);
    active.push((first_key, Box::pin(first_make())));

    let mut next_timer: Option<Pin<Box<tokio::time::Sleep>>> = if pending.is_empty() {
        None
    } else if stagger.is_zero() {
        while let Some((key, make)) = pending.pop_front() {
            active.push((key, Box::pin(make())));
        }
        None
    } else {
        Some(Box::pin(tokio::time::sleep(stagger)))
    };

    let mut errors: Vec<(K, E)> = Vec::new();

    poll_fn(|cx| {
        loop {
            let mut i = 0;
            while i < active.len() {
                match active[i].1.as_mut().poll(cx) {
                    Poll::Ready(Ok(session)) => {
                        let key = active[i].0.clone();
                        return Poll::Ready(Ok((key, session)));
                    }
                    Poll::Ready(Err(reason)) => {
                        let (key, _) = active.remove(i);
                        errors.push((key, reason));
                    }
                    Poll::Pending => {
                        i += 1;
                    }
                }
            }

            if active.is_empty() {
                if let Some((key, make)) = pending.pop_front() {
                    active.push((key, Box::pin(make())));
                    next_timer = if pending.is_empty() {
                        None
                    } else {
                        Some(Box::pin(tokio::time::sleep(stagger)))
                    };
                    continue;
                }
                return Poll::Ready(Err(std::mem::take(&mut errors)));
            }

            if let Some(timer) = next_timer.as_mut()
                && timer.as_mut().poll(cx).is_ready()
            {
                if let Some((key, make)) = pending.pop_front() {
                    active.push((key, Box::pin(make())));
                    next_timer = if pending.is_empty() {
                        None
                    } else {
                        Some(Box::pin(tokio::time::sleep(stagger)))
                    };
                    continue;
                }
                next_timer = None;
            }

            return Poll::Pending;
        }
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::time::{Instant, sleep};

    fn dial(
        after: Duration,
        outcome: Result<&'static str, &'static str>,
        dropped: Arc<AtomicBool>,
        started: Arc<AtomicBool>,
    ) -> impl FnOnce() -> Pin<Box<dyn Future<Output = Result<&'static str, String>> + Send>> {
        struct DropFlag(Arc<AtomicBool>, bool);
        impl Drop for DropFlag {
            fn drop(&mut self) {
                if !self.1 {
                    self.0.store(true, Ordering::SeqCst);
                }
            }
        }
        move || {
            Box::pin(async move {
                started.store(true, Ordering::SeqCst);
                let mut flag = DropFlag(dropped, false);
                sleep(after).await;
                flag.1 = true;
                outcome.map_err(String::from)
            })
        }
    }

    fn flags() -> (Arc<AtomicBool>, Arc<AtomicBool>) {
        (
            Arc::new(AtomicBool::new(false)),
            Arc::new(AtomicBool::new(false)),
        )
    }

    const SECS: fn(u64) -> Duration = Duration::from_secs;
    const MS: fn(u64) -> Duration = Duration::from_millis;

    #[test]
    fn order_candidates_puts_last_good_first_and_keeps_relative_order() {
        let candidates = vec![
            ("lan", 1),
            ("wifi_direct", 2),
            ("tailscale", 3),
            ("iroh", 4),
        ];
        let ordered = order_candidates(candidates, Some(&"tailscale"));
        assert_eq!(
            ordered,
            vec![
                ("tailscale", 3),
                ("lan", 1),
                ("wifi_direct", 2),
                ("iroh", 4)
            ]
        );
    }

    #[test]
    fn last_good_paths_remembers_and_updates_per_peer() {
        let store = LastGoodPaths::default();
        assert_eq!(store.get("192.0.2.10"), None);
        store.record("192.0.2.10", Road::Internet);
        assert_eq!(store.get("192.0.2.10"), Some(Road::Internet));
        assert_eq!(store.get("192.0.2.20"), None);
        store.record("192.0.2.10", Road::Home);
        assert_eq!(store.get("192.0.2.10"), Some(Road::Home));
    }

    /// A computer on the same network answering within 50 ms wins before the
    /// next candidate is even started.
    #[tokio::test(start_paused = true)]
    async fn first_candidate_answering_within_stagger_wins_without_starting_others() {
        let (home_dropped, home_started) = flags();
        let (net_dropped, net_started) = flags();
        let began = Instant::now();
        let won = race_staggered(
            vec![
                (
                    Road::Home,
                    dial(MS(30), Ok("home"), home_dropped, home_started),
                ),
                (
                    Road::Internet,
                    dial(SECS(1), Ok("net"), net_dropped, net_started.clone()),
                ),
            ],
            STAGGER,
        )
        .await;
        assert_eq!(won, Ok((Road::Home, "home")));
        assert_eq!(began.elapsed(), MS(30));
        assert!(!net_started.load(Ordering::SeqCst), "never dialed");
    }

    /// Home silent past the 50 ms stagger: internet starts at 50 ms, answers
    /// first, wins, and home is cancelled synchronously.
    #[tokio::test(start_paused = true)]
    async fn slower_first_candidate_loses_and_is_dropped_when_second_wins() {
        let (home_dropped, home_started) = flags();
        let (net_dropped, net_started) = flags();
        let began = Instant::now();
        let won = race_staggered(
            vec![
                (
                    Road::Home,
                    dial(SECS(10), Ok("home"), home_dropped.clone(), home_started),
                ),
                (
                    Road::Internet,
                    dial(MS(120), Ok("net"), net_dropped.clone(), net_started),
                ),
            ],
            STAGGER,
        )
        .await;
        assert_eq!(won, Ok((Road::Internet, "net")));
        assert_eq!(began.elapsed(), STAGGER + MS(120));
        assert!(home_dropped.load(Ordering::SeqCst), "home was cancelled");
        assert!(!net_dropped.load(Ordering::SeqCst));
    }

    /// Last-good path placed first starts at t = 0 and avoids paying the stagger
    /// or waiting on a dead primary path.
    #[tokio::test(start_paused = true)]
    async fn last_good_path_first_starts_immediately_and_cancels_others() {
        let (home_dropped, home_started) = flags();
        let (net_dropped, net_started) = flags();
        let candidates = order_candidates(
            vec![
                (
                    Road::Home,
                    dial(
                        SECS(10),
                        Ok("home"),
                        home_dropped.clone(),
                        home_started.clone(),
                    ),
                ),
                (
                    Road::Internet,
                    dial(MS(40), Ok("net"), net_dropped, net_started.clone()),
                ),
            ],
            Some(&Road::Internet),
        );
        let began = Instant::now();
        let won = race_staggered(candidates, STAGGER).await;
        assert_eq!(won, Ok((Road::Internet, "net")));
        assert_eq!(began.elapsed(), MS(40));
        assert!(net_started.load(Ordering::SeqCst));
        assert!(!home_started.load(Ordering::SeqCst), "home never started");
    }

    /// Four candidates (LAN, Wi-Fi direct, Tailscale, iroh) staggered by 50 ms:
    /// candidate 3 succeeds fastest once started, cancelling 1 and 2 and never
    /// starting 4.
    #[tokio::test(start_paused = true)]
    async fn four_candidate_staggered_race_keeps_first_winner_and_cancels_rest() {
        let (d1, s1) = flags();
        let (d2, s2) = flags();
        let (d3, s3) = flags();
        let (d4, s4) = flags();
        let began = Instant::now();
        let won = race_staggered(
            vec![
                ("lan", dial(SECS(5), Ok("lan"), d1.clone(), s1.clone())),
                (
                    "wifi_direct",
                    dial(SECS(5), Ok("wifi_direct"), d2.clone(), s2.clone()),
                ),
                (
                    "tailscale",
                    dial(MS(25), Ok("tailscale"), d3.clone(), s3.clone()),
                ),
                ("iroh", dial(MS(10), Ok("iroh"), d4, s4.clone())),
            ],
            STAGGER,
        )
        .await;
        // tailscale is index 2 -> starts at 100 ms, finishes at 125 ms; iroh (150 ms) never starts.
        assert_eq!(won, Ok(("tailscale", "tailscale")));
        assert_eq!(began.elapsed(), MS(125));
        assert!(s1.load(Ordering::SeqCst) && d1.load(Ordering::SeqCst));
        assert!(s2.load(Ordering::SeqCst) && d2.load(Ordering::SeqCst));
        assert!(s3.load(Ordering::SeqCst) && !d3.load(Ordering::SeqCst));
        assert!(!s4.load(Ordering::SeqCst), "iroh was never started");
    }

    /// Early failure on candidate 0 starts candidate 1 at once without waiting
    /// out the remaining stagger.
    #[tokio::test(start_paused = true)]
    async fn early_failure_starts_next_candidate_immediately() {
        let (home_dropped, home_started) = flags();
        let (net_dropped, net_started) = flags();
        let began = Instant::now();
        let won = race_staggered(
            vec![
                (
                    Road::Home,
                    dial(MS(10), Err("refused"), home_dropped, home_started),
                ),
                (
                    Road::Internet,
                    dial(MS(80), Ok("net"), net_dropped, net_started),
                ),
            ],
            STAGGER,
        )
        .await;
        assert_eq!(won, Ok((Road::Internet, "net")));
        assert_eq!(began.elapsed(), MS(10) + MS(80));
    }

    /// All candidates failing returns every error once the slowest completes.
    #[tokio::test(start_paused = true)]
    async fn all_failing_returns_every_error() {
        let (d1, s1) = flags();
        let (d2, s2) = flags();
        let began = Instant::now();
        let lost = race_staggered(
            vec![
                (Road::Home, dial(SECS(10), Err("home timed out"), d1, s1)),
                (Road::Internet, dial(SECS(3), Err("relay refused"), d2, s2)),
            ],
            STAGGER,
        )
        .await;
        assert_eq!(
            lost,
            Err(vec![
                (Road::Internet, "relay refused".to_string()),
                (Road::Home, "home timed out".to_string()),
            ])
        );
        assert_eq!(began.elapsed(), SECS(10));
    }

    /// Ties go to the earlier-started (preferred) candidate.
    #[tokio::test(start_paused = true)]
    async fn tie_goes_to_earlier_started_candidate() {
        let (d1, s1) = flags();
        let (d2, s2) = flags();
        let won = race_staggered(
            vec![
                (Road::Home, dial(STAGGER + MS(500), Ok("home"), d1, s1)),
                (Road::Internet, dial(MS(500), Ok("net"), d2.clone(), s2)),
            ],
            STAGGER,
        )
        .await;
        assert_eq!(won, Ok((Road::Home, "home")));
        assert!(d2.load(Ordering::SeqCst));
    }
}
