//! Remote controls reuse the existing Connect session, never Activate or a local player.
use crate::collection_session::CollectionSession;
use librespot_connect::ConnectDevices;
use librespot_core::Error;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Play {
    pub context_uri: String,
    pub track_uri: Option<String>,
    pub shuffle: Option<bool>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Target {
    pub session: CollectionSession,
    pub runtime: u64,
    pub connection: u64,
    pub ownership: u64,
    pub device_id: String,
    pub track_key: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Command {
    pub target: Target,
    pub action: String,
    pub value: Option<i64>,
    pub play: Option<Play>,
    pub track: Option<QueueTrack>,
    pub queue: Option<Queue>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueTrack {
    pub uri: String,
    #[serde(default)]
    pub uid: String,
    #[serde(default)]
    pub metadata: HashMap<String, String>,
    #[serde(default)]
    pub provider: String,
    #[serde(default)]
    pub album_uri: String,
    #[serde(default)]
    pub artist_uri: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Queue {
    #[serde(default)]
    pub previous_tracks: Vec<QueueTrack>,
    #[serde(default)]
    pub next_tracks: Vec<QueueTrack>,
    #[serde(default)]
    pub queue_revision: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct QueueEntry {
    uri: String,
    is_queue: bool,
    #[serde(default)]
    uid: String,
    #[serde(default)]
    provider: String,
    #[serde(default)]
    metadata: HashMap<String, String>,
    #[serde(default)]
    album_uri: String,
    #[serde(default)]
    artist_uri: String,
}

#[derive(Serialize)]
pub struct ContextIndex {
    pub page: u32,
    pub track: u32,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Snapshot {
    target: Target,
    local_device_id: String,
    device_name: String,
    uri: String,
    duration_ms: i64,
    position_ms: i64,
    sampled_at_ms: i64,
    speed: f64,
    playing: bool,
    buffering: bool,
    shuffle: bool,
    repeat_context: bool,
    repeat_track: bool,
    volume: Option<u32>,
    allowed: Vec<&'static str>,
    queue_revision: String,
    current_track: Option<QueueEntry>,
    next_tracks: Vec<QueueEntry>,
    previous_tracks: Vec<QueueEntry>,
    index: ContextIndex,
}

fn track_key(roster: &ConnectDevices) -> String {
    roster
        .player_state
        .as_ref()
        .map(|p| format!("{}|{}|{}", p.playback_id, p.track.uid, p.track.uri))
        .unwrap_or_default()
}

fn queue_entry(track: &librespot_protocol::player::ProvidedTrack) -> QueueEntry {
    let is_queue = track.provider == "queue"
        || track
            .metadata
            .get("is_queued")
            .is_some_and(|value| value == "true");
    QueueEntry {
        uri: track.uri.clone(),
        is_queue,
        uid: track.uid.clone(),
        provider: track.provider.clone(),
        metadata: track.metadata.clone(),
        album_uri: track.album_uri.clone(),
        artist_uri: track.artist_uri.clone(),
    }
}

fn queue_entries(tracks: &[librespot_protocol::player::ProvidedTrack]) -> Vec<QueueEntry> {
    tracks
        .iter()
        .filter(|t| !t.uri.is_empty())
        // Internal delimiters and non-catalog items are not editable queue entries.
        .filter(|t| {
            t.metadata
                .get("hidden")
                .is_none_or(|value| value != "true")
        })
        .filter(|t| t.uri.starts_with("spotify:track:") || t.uri.starts_with("spotify:episode:"))
        .take(100)
        .map(queue_entry)
        .collect()
}

fn is_set_action(action: &str) -> bool {
    matches!(
        action,
        "set_shuffling_context" | "set_repeating_context" | "set_repeating_track"
    )
}

fn allowed(roster: &ConnectDevices, action: &str) -> bool {
    let Some(info) = roster.devices.get(&roster.active_device_id) else {
        return false;
    };
    let Some(p) = roster.player_state.as_ref() else {
        return false;
    };
    if !info.can_play
        || info.is_offline
        || info.capabilities.connect_disabled
        || info.capabilities.restrict_to_local
        || !info.capabilities.is_controllable
        || !info.disallow_playback_reasons.is_empty()
    {
        return false;
    }
    for r in [&p.restrictions, &p.context_restrictions] {
        if !r.disallow_remote_control_reasons.is_empty() {
            return false;
        }
        if action == "resume" && !r.disallow_playing_reasons.is_empty() {
            return false;
        }
        let reasons = match action {
            "play" => {
                if !r.disallow_interrupting_playback_reasons.is_empty()
                    || !r.disallow_updating_context_reasons.is_empty()
                {
                    return false;
                }
                &r.disallow_playing_reasons
            }
            "resume" => &r.disallow_resuming_reasons,
            "pause" => &r.disallow_pausing_reasons,
            "skip_next" => &r.disallow_skipping_next_reasons,
            "skip_prev" => &r.disallow_skipping_prev_reasons,
            "seek_to" => &r.disallow_seeking_reasons,
            "volume" => {
                if info.capabilities.disable_volume || info.capabilities.volume_steps <= 0 {
                    return false;
                }
                continue;
            }
            "set_shuffling_context" => &r.disallow_toggling_shuffle_reasons,
            "set_repeating_context" => &r.disallow_toggling_repeat_context_reasons,
            "set_repeating_track" => &r.disallow_toggling_repeat_track_reasons,
            "add_to_queue" => &r.disallow_add_to_queue_reasons,
            "set_queue" => &r.disallow_set_queue_reasons,
            _ => return false,
        };
        if !reasons.is_empty() {
            return false;
        }
    }
    if action == "set_queue" && p.queue_revision.is_empty() {
        return false;
    }
    (!p.track.uri.is_empty() || action == "volume" || action == "play")
        && (action != "seek_to" || p.duration > 0)
}

pub fn snapshot(
    roster: &ConnectDevices,
    local: String,
    session: CollectionSession,
    runtime: u64,
    now: i64,
    delta_ms: i64,
) -> Snapshot {
    let p = roster.player_state.clone().unwrap_or_default();
    let speed = if p.playback_speed.is_finite() && p.playback_speed > 0.0 {
        p.playback_speed
    } else {
        1.0
    };
    let playing = p.is_playing && !p.is_paused && !p.is_buffering;
    let elapsed = if playing && p.timestamp > 0 {
        now.saturating_sub(p.timestamp.saturating_sub(delta_ms))
            .max(0)
    } else {
        0
    };
    let duration = p.duration.max(0);
    let position = p
        .position_as_of_timestamp
        .max(0)
        .saturating_add((elapsed as f64 * speed) as i64);
    let info = roster.devices.get(&roster.active_device_id);
    Snapshot {
        target: Target {
            session,
            runtime,
            connection: roster.connection_generation,
            ownership: roster.ownership_generation,
            device_id: roster.active_device_id.clone(),
            track_key: track_key(roster),
        },
        local_device_id: local,
        device_name: info.map(|i| i.name.clone()).unwrap_or_default(),
        uri: p.track.uri.clone(),
        duration_ms: duration,
        position_ms: if duration > 0 {
            position.min(duration)
        } else {
            position
        },
        sampled_at_ms: now,
        speed,
        playing,
        buffering: p.is_buffering && !p.is_paused,
        shuffle: p.options.shuffling_context,
        repeat_context: p.options.repeating_context,
        repeat_track: p.options.repeating_track,
        volume: info
            .filter(|i| !i.capabilities.disable_volume && i.capabilities.volume_steps > 0)
            .map(|i| i.volume.min(u16::MAX as u32)),
        allowed: [
            "play",
            "resume",
            "pause",
            "skip_next",
            "skip_prev",
            "seek_to",
            "volume",
            "set_shuffling_context",
            "set_repeating_context",
            "set_repeating_track",
            "add_to_queue",
            "set_queue",
        ]
        .into_iter()
        .filter(|a| allowed(roster, a))
        .collect(),
        queue_revision: p.queue_revision.clone(),
        current_track: (!p.track.uri.is_empty()).then(|| queue_entry(&p.track)),
        next_tracks: queue_entries(&p.next_tracks),
        previous_tracks: queue_entries(&p.prev_tracks),
        index: p
            .index
            .as_ref()
            .map(|i| ContextIndex {
                page: i.page,
                track: i.track,
            })
            .unwrap_or(ContextIndex { page: 0, track: 0 }),
    }
}

const MAX_QUEUE_TRACKS: usize = 200;
const MAX_QUEUE_TRACK_METADATA: usize = 64;

fn validate_queue_track(track: &QueueTrack, username: &str) -> Result<(), Error> {
    catalog_uri(&track.uri, username, true)?;
    if track.metadata.len() > MAX_QUEUE_TRACK_METADATA {
        return Err(Error::invalid_argument("Queue track metadata is too large"));
    }
    for value in [
        &track.uid,
        &track.provider,
        &track.album_uri,
        &track.artist_uri,
    ] {
        if value.len() > 2048 {
            return Err(Error::invalid_argument("Queue track field is too long"));
        }
    }
    Ok(())
}

pub fn validate(roster: &ConnectDevices, command: &Command, local: &str) -> Result<(), Error> {
    let t = &command.target;
    if t.device_id == local
        || t.device_id.is_empty()
        || t.device_id != roster.active_device_id
        || t.connection != roster.connection_generation
        || t.ownership != roster.ownership_generation
    {
        return Err(Error::failed_precondition(
            "Playback device changed; refresh before retrying",
        ));
    }
    if !allowed(roster, &command.action) {
        return Err(Error::permission_denied(
            "Remote control is unavailable or restricted",
        ));
    }
    if command.action == "play" {
        let play = command
            .play
            .as_ref()
            .ok_or_else(|| Error::invalid_argument("Missing play context"))?;
        play_payload(command)?;
        if let Some(shuffle) = play.shuffle {
            let p = roster
                .player_state
                .as_ref()
                .ok_or_else(|| Error::unavailable("Player state unavailable"))?;
            if shuffle != p.options.shuffling_context
                && [&p.restrictions, &p.context_restrictions]
                    .iter()
                    .any(|r| !r.disallow_toggling_shuffle_reasons.is_empty())
            {
                return Err(Error::permission_denied("Shuffle is restricted"));
            }
        }
    } else if command.play.is_some() {
        return Err(Error::invalid_argument(
            "Unexpected play context on transport command",
        ));
    }
    match command.action.as_str() {
        "add_to_queue" => {
            if command.value.is_some() || command.queue.is_some() {
                return Err(Error::invalid_argument("Unexpected payload on add_to_queue"));
            }
            let track = command
                .track
                .as_ref()
                .ok_or_else(|| Error::invalid_argument("Missing queue track"))?;
            validate_queue_track(track, &command.target.session.account_id)?;
        }
        "set_queue" => {
            if command.value.is_some() || command.track.is_some() {
                return Err(Error::invalid_argument("Unexpected payload on set_queue"));
            }
            let queue = command
                .queue
                .as_ref()
                .ok_or_else(|| Error::invalid_argument("Missing queue"))?;
            let p = roster
                .player_state
                .as_ref()
                .ok_or_else(|| Error::unavailable("Player state unavailable"))?;
            if queue.queue_revision.is_empty() || queue.queue_revision != p.queue_revision {
                return Err(Error::failed_precondition(
                    "Queue changed; refresh before retrying",
                ));
            }
            if queue.previous_tracks.len() > MAX_QUEUE_TRACKS
                || queue.next_tracks.len() > MAX_QUEUE_TRACKS
            {
                return Err(Error::invalid_argument("Queue is too large"));
            }
            for track in queue
                .previous_tracks
                .iter()
                .chain(queue.next_tracks.iter())
            {
                validate_queue_track(track, &command.target.session.account_id)?;
            }
        }
        _ => {
            if command.track.is_some() || command.queue.is_some() {
                return Err(Error::invalid_argument(
                    "Unexpected queue payload on transport command",
                ));
            }
        }
    }
    if command.action == "seek_to" {
        if t.track_key.is_empty() || t.track_key != track_key(roster) {
            return Err(Error::failed_precondition("Track changed before seek"));
        }
        let value = command
            .value
            .ok_or_else(|| Error::invalid_argument("Missing seek position"))?;
        if value < 0
            || roster
                .player_state
                .as_ref()
                .is_none_or(|p| value > p.duration)
        {
            return Err(Error::invalid_argument("Seek position outside track"));
        }
    }
    if command.action == "volume" && !command.value.is_some_and(|v| (0..=65535).contains(&v)) {
        return Err(Error::invalid_argument("Invalid volume"));
    }
    if is_set_action(&command.action) && !command.value.is_some_and(|v| v == 0 || v == 1) {
        return Err(Error::invalid_argument("Invalid option value"));
    }
    Ok(())
}

// Accept only supported catalog contexts, never arbitrary URLs or an unrelated user's collection.
fn catalog_uri(raw: &str, username: &str, track_only: bool) -> Result<String, Error> {
    use librespot_core::SpotifyId;
    let canonical_id = |id: &str| SpotifyId::from_base62(id).map(|id| id.to_base62());
    if raw.len() > 2048 {
        return Err(Error::invalid_argument("Play URI is too long"));
    }
    let parts: Vec<_> = raw.split(':').collect();
    let uri = match parts.as_slice() {
        ["spotify", kind @ ("track" | "episode"), id] => {
            format!("spotify:{kind}:{}", canonical_id(id)?)
        }
        [
            "spotify",
            kind @ ("album" | "artist" | "playlist" | "show"),
            id,
        ] if !track_only => format!("spotify:{kind}:{}", canonical_id(id)?),
        ["spotify", "user", user, "playlist", id] if !track_only && !user.is_empty() => {
            format!("spotify:user:{user}:playlist:{}", canonical_id(id)?)
        }
        ["outify", "liked"] if !track_only => format!("spotify:user:{username}:collection"),
        ["outify", "liked", "artist", id] if !track_only => format!(
            "spotify:user:{username}:collection:artist:{}",
            canonical_id(id)?
        ),
        ["spotify", "user", user, "collection"] if !track_only && *user == username => {
            raw.to_owned()
        }
        ["spotify", "user", user, "collection", "artist", id]
            if !track_only && *user == username =>
        {
            format!(
                "spotify:user:{username}:collection:artist:{}",
                canonical_id(id)?
            )
        }
        ["spotify", "station", "track", id] if !track_only => {
            format!("spotify:station:track:{}", canonical_id(id)?)
        }
        _ => return Err(Error::invalid_argument("Unsupported remote play URI")),
    };
    Ok(uri)
}

fn play_payload(command: &Command) -> Result<serde_json::Value, Error> {
    let play = command
        .play
        .as_ref()
        .ok_or_else(|| Error::invalid_argument("Missing play context"))?;
    let context = catalog_uri(&play.context_uri, &command.target.session.account_id, false)?;
    let track = play
        .track_uri
        .as_ref()
        .map(|uri| catalog_uri(uri, &command.target.session.account_id, true))
        .transpose()?;
    let mut options = serde_json::json!({"seek_to": 0, "initially_paused": false});
    if let Some(track) = track {
        options["skip_to"] = serde_json::json!({"track_uri": track});
    }
    if let Some(shuffle) = play.shuffle {
        options["player_options_override"] = serde_json::json!({"shuffling_context": shuffle});
    }
    Ok(serde_json::json!({
        "endpoint": "play",
        "context": {"uri": context, "url": format!("context://{context}"), "metadata": {}},
        "play_origin": {"feature_identifier": "outify", "feature_version": env!("CARGO_PKG_VERSION")},
        "options": options,
        "logging_params": {},
    }))
}

fn queue_track_payload(
    track: &QueueTrack,
    force_queued: bool,
    username: &str,
) -> Result<serde_json::Value, Error> {
    let uri = catalog_uri(&track.uri, username, true)?;
    let mut metadata = track.metadata.clone();
    let queued = force_queued
        || track.provider == "queue"
        || metadata
            .get("is_queued")
            .is_some_and(|value| value == "true");
    let provider = if queued {
        metadata.insert("is_queued".to_owned(), "true".to_owned());
        "queue"
    } else if track.provider.is_empty() {
        "context"
    } else {
        track.provider.as_str()
    };
    let mut payload = serde_json::Map::new();
    payload.insert("uri".into(), serde_json::json!(uri));
    if !track.uid.is_empty() {
        payload.insert("uid".into(), serde_json::json!(track.uid));
    }
    if !metadata.is_empty() {
        payload.insert("metadata".into(), serde_json::json!(metadata));
    }
    payload.insert("provider".into(), serde_json::json!(provider));
    if !track.album_uri.is_empty() {
        payload.insert("albumUri".into(), serde_json::json!(track.album_uri));
    }
    if !track.artist_uri.is_empty() {
        payload.insert("artistUri".into(), serde_json::json!(track.artist_uri));
    }
    Ok(serde_json::Value::Object(payload))
}

pub fn wire(command: &Command, local: &str) -> Result<(http::Method, String, Vec<u8>), Error> {
    let target = crate::native_request::component(&command.target.device_id);
    let local = crate::native_request::component(local);
    let (method, endpoint, body) = if command.action == "volume" {
        (
            http::Method::PUT,
            format!("/connect-state/v1/connect/volume/from/{local}/to/{target}"),
            serde_json::json!({"volume": command.value}),
        )
    } else {
        let mut payload = if command.action == "play" {
            play_payload(command)?
        } else if command.action == "add_to_queue" {
            let track = command
                .track
                .as_ref()
                .ok_or_else(|| Error::invalid_argument("Missing queue track"))?;
            serde_json::json!({
                "endpoint": "add_to_queue",
                "track": queue_track_payload(
                    track,
                    true,
                    &command.target.session.account_id,
                )?,
                "logging_params": {},
            })
        } else if command.action == "set_queue" {
            let queue = command
                .queue
                .as_ref()
                .ok_or_else(|| Error::invalid_argument("Missing queue"))?;
            let next_tracks = queue
                .next_tracks
                .iter()
                .map(|track| {
                    queue_track_payload(track, false, &command.target.session.account_id)
                })
                .collect::<Result<Vec<_>, _>>()?;
            let prev_tracks = queue
                .previous_tracks
                .iter()
                .map(|track| {
                    queue_track_payload(track, false, &command.target.session.account_id)
                })
                .collect::<Result<Vec<_>, _>>()?;
            serde_json::json!({
                "endpoint": "set_queue",
                "next_tracks": next_tracks,
                "prev_tracks": prev_tracks,
                "queue_revision": queue.queue_revision,
                "logging_params": {},
            })
        } else {
            serde_json::json!({"endpoint": command.action})
        };
        if command.action == "seek_to" {
            payload["value"] = serde_json::json!(command.value);
        } else if is_set_action(&command.action) {
            payload["value"] = serde_json::json!(command.value == Some(1));
            payload["logging_params"] = serde_json::json!({});
        }
        (
            http::Method::POST,
            format!("/connect-state/v1/player/command/from/{local}/to/{target}"),
            serde_json::json!({"command": payload}),
        )
    };
    Ok((method, endpoint, body.to_string().into_bytes()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use librespot_protocol::{
        connect::{Capabilities, DeviceInfo},
        player::{PlayerState, ProvidedTrack},
    };
    use protobuf::MessageField;

    fn fixture() -> (ConnectDevices, Command) {
        let roster = ConnectDevices {
            active_device_id: "speaker".into(),
            connection_generation: 4,
            ownership_generation: 9,
            devices: [(
                "speaker".into(),
                DeviceInfo {
                    can_play: true,
                    volume: 32000,
                    capabilities: MessageField::some(Capabilities {
                        is_controllable: true,
                        volume_steps: 64,
                        ..Default::default()
                    }),
                    ..Default::default()
                },
            )]
            .into(),
            player_state: Some(PlayerState {
                track: MessageField::some(ProvidedTrack {
                    uri: "spotify:track:abc".into(),
                    uid: "uid".into(),
                    ..Default::default()
                }),
                playback_id: "playback".into(),
                duration: 180000,
                timestamp: 10000,
                position_as_of_timestamp: 12000,
                playback_speed: 1.0,
                is_playing: true,
                queue_revision: "rev-1".into(),
                ..Default::default()
            }),
            ..Default::default()
        };
        let target = snapshot(
            &roster,
            "local".into(),
            CollectionSession {
                account_id: "account".into(),
                session_id: "login".into(),
            },
            7,
            10000,
            0,
        )
        .target;
        (
            roster,
            Command {
                target,
                action: "seek_to".into(),
                value: Some(90000),
                play: None,
                track: None,
                queue: None,
            },
        )
    }

    #[test]
    fn target_guards_reject_disconnect_handoff_and_away_back() {
        let (mut roster, command) = fixture();
        assert!(validate(&roster, &command, "local").is_ok());
        roster.connection_generation += 1;
        assert!(validate(&roster, &command, "local").is_err());
        roster.connection_generation -= 1;
        roster.ownership_generation += 1;
        assert!(validate(&roster, &command, "local").is_err());
        roster.ownership_generation -= 1;
        roster.active_device_id = "another".into();
        assert!(validate(&roster, &command, "local").is_err());
        roster.active_device_id = "local".into();
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[test]
    fn seek_is_bound_to_the_playback_instance_even_for_a_repeated_track() {
        let (mut roster, command) = fixture();
        roster.player_state.as_mut().unwrap().playback_id = "new-instance".into();
        assert!(validate(&roster, &command, "local").is_err());
        let mut pause = command;
        pause.action = "pause".into();
        pause.value = None;
        assert!(validate(&roster, &pause, "local").is_ok());
    }

    #[test]
    fn restrictions_and_capabilities_are_enforced_without_using_transfer_restrictions() {
        let (mut roster, mut command) = fixture();
        roster
            .devices
            .get_mut("speaker")
            .unwrap()
            .disallow_transfer_reasons
            .push("no-transfer".into());
        assert!(validate(&roster, &command, "local").is_ok());
        roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default()
            .disallow_seeking_reasons
            .push("ad".into());
        assert!(validate(&roster, &command, "local").is_err());
        command.action = "volume".into();
        command.value = Some(10000);
        assert!(validate(&roster, &command, "local").is_ok());
        roster
            .devices
            .get_mut("speaker")
            .unwrap()
            .capabilities
            .as_mut()
            .unwrap()
            .disable_volume = true;
        assert!(validate(&roster, &command, "local").is_err());
        command.action = "pause".into();
        command.value = None;
        roster
            .player_state
            .as_mut()
            .unwrap()
            .context_restrictions
            .mut_or_insert_default()
            .disallow_remote_control_reasons
            .push("restricted".into());
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[test]
    fn paused_volume_is_valid_and_invalid_values_and_unknown_actions_are_rejected() {
        let (mut roster, mut command) = fixture();
        roster.player_state.as_mut().unwrap().is_paused = true;
        command.action = "volume".into();
        for value in [0, 65535] {
            command.value = Some(value);
            assert!(validate(&roster, &command, "local").is_ok());
        }
        for value in [-1, 65536] {
            command.value = Some(value);
            assert!(validate(&roster, &command, "local").is_err());
        }
        command.action = "activate".into();
        assert!(validate(&roster, &command, "local").is_err());
        command.action = "seek_to".into();
        command.value = Some(180001);
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[test]
    fn position_uses_server_offset_and_never_advances_paused_or_buffering_tracks() {
        let (mut roster, command) = fixture();
        let read = |r: &ConnectDevices| {
            snapshot(
                r,
                "local".into(),
                command.target.session.clone(),
                7,
                12000,
                1000,
            )
        };
        assert_eq!(read(&roster).position_ms, 15000);
        roster.player_state.as_mut().unwrap().is_paused = true;
        assert_eq!(read(&roster).position_ms, 12000);
        assert!(!read(&roster).buffering, "a paused player is not buffering");
        roster.player_state.as_mut().unwrap().is_paused = false;
        roster.player_state.as_mut().unwrap().is_buffering = true;
        assert_eq!(read(&roster).position_ms, 12000);
        assert!(!read(&roster).playing);
        assert!(read(&roster).buffering);
    }

    #[test]
    fn wire_commands_use_connect_json_and_never_activate_or_transfer() {
        let (_, mut command) = fixture();
        let (method, endpoint, body) = wire(&command, "local").unwrap();
        assert_eq!(method, http::Method::POST);
        assert_eq!(
            endpoint,
            "/connect-state/v1/player/command/from/local/to/speaker"
        );
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(&body).unwrap(),
            serde_json::json!({"command":{"endpoint":"seek_to","value":90000}})
        );
        command.action = "volume".into();
        command.value = Some(65535);
        let (method, endpoint, body) = wire(&command, "local").unwrap();
        assert_eq!(method, http::Method::PUT);
        assert_eq!(
            endpoint,
            "/connect-state/v1/connect/volume/from/local/to/speaker"
        );
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(&body).unwrap(),
            serde_json::json!({"volume":65535})
        );
    }

    fn option_command(action: &str, value: Option<i64>) -> (ConnectDevices, Command) {
        let (roster, mut command) = fixture();
        command.action = action.into();
        command.value = value;
        (roster, command)
    }

    fn allowed_actions(roster: &ConnectDevices) -> Vec<&'static str> {
        snapshot(
            roster,
            "local".into(),
            CollectionSession {
                account_id: "account".into(),
                session_id: "login".into(),
            },
            7,
            10000,
            0,
        )
        .allowed
    }

    #[test]
    fn shuffle_and_repeat_are_allowed_and_respect_toggling_restrictions() {
        let (mut roster, _) = fixture();
        let all = allowed_actions(&roster);
        for action in [
            "set_shuffling_context",
            "set_repeating_context",
            "set_repeating_track",
        ] {
            assert!(all.contains(&action), "{action}");
        }

        let restrictions = roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default();
        restrictions
            .disallow_toggling_shuffle_reasons
            .push("autoplay".into());
        let restricted = allowed_actions(&roster);
        assert!(!restricted.contains(&"set_shuffling_context"));
        assert!(restricted.contains(&"set_repeating_context"));
        assert!(restricted.contains(&"set_repeating_track"));

        let restrictions = roster
            .player_state
            .as_mut()
            .unwrap()
            .context_restrictions
            .mut_or_insert_default();
        restrictions
            .disallow_toggling_repeat_context_reasons
            .push("autoplay".into());
        let restricted = allowed_actions(&roster);
        assert!(!restricted.contains(&"set_repeating_context"));
        assert!(restricted.contains(&"set_repeating_track"));

        roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default()
            .disallow_toggling_repeat_track_reasons
            .push("autoplay".into());
        let restricted = allowed_actions(&roster);
        assert!(!restricted.contains(&"set_repeating_track"));
    }

    #[test]
    fn shuffle_and_repeat_wire_as_connect_set_value_commands() {
        for (action, enabled) in [
            ("set_shuffling_context", true),
            ("set_repeating_context", true),
            ("set_repeating_track", true),
            ("set_shuffling_context", false),
            ("set_repeating_context", false),
            ("set_repeating_track", false),
        ] {
            let (roster, command) = option_command(action, Some(i64::from(enabled)));
            assert!(validate(&roster, &command, "local").is_ok());
            let (method, endpoint, body) = wire(&command, "local").unwrap();
            assert_eq!(method, http::Method::POST);
            assert_eq!(
                endpoint,
                "/connect-state/v1/player/command/from/local/to/speaker"
            );
            let payload: serde_json::Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(payload["command"]["endpoint"], action);
            assert_eq!(payload["command"]["value"], enabled);
            // Validate against the receiver's actual command codec.
            let decoded: librespot_core::dealer::protocol::Command =
                serde_json::from_value(payload["command"].clone()).unwrap();
            match decoded {
                librespot_core::dealer::protocol::Command::SetShufflingContext(c) => {
                    assert_eq!(action, "set_shuffling_context");
                    assert_eq!(c.value, enabled);
                }
                librespot_core::dealer::protocol::Command::SetRepeatingContext(c) => {
                    assert_eq!(action, "set_repeating_context");
                    assert_eq!(c.value, enabled);
                }
                librespot_core::dealer::protocol::Command::SetRepeatingTrack(c) => {
                    assert_eq!(action, "set_repeating_track");
                    assert_eq!(c.value, enabled);
                }
                other => panic!("unexpected command: {other}"),
            }
        }

        for invalid in [None, Some(-1), Some(2)] {
            let (roster, command) = option_command("set_shuffling_context", invalid);
            assert!(validate(&roster, &command, "local").is_err());
        }
    }

    fn play_command(
        context: &str,
        track: Option<&str>,
        shuffle: Option<bool>,
    ) -> (ConnectDevices, Command) {
        let (roster, mut command) = fixture();
        command.action = "play".into();
        command.value = None;
        command.play = Some(Play {
            context_uri: context.into(),
            track_uri: track.map(str::to_owned),
            shuffle,
        });
        (roster, command)
    }

    #[test]
    fn selecting_a_track_uses_remote_play_and_never_a_transfer_or_activation() {
        let track = "spotify:track:4cOdK2wGLETKBW3PvgPWqT";
        let (roster, command) = play_command(track, None, None);
        assert!(validate(&roster, &command, "local").is_ok());
        let (method, endpoint, body) = wire(&command, "local").unwrap();
        assert_eq!(method, http::Method::POST);
        assert_eq!(
            endpoint,
            "/connect-state/v1/player/command/from/local/to/speaker"
        );
        let payload: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(payload["command"]["endpoint"], "play");
        assert_eq!(payload["command"]["context"]["uri"], track);
        assert_eq!(payload["command"]["options"]["seek_to"], 0);
        assert_eq!(payload["command"]["options"]["initially_paused"], false);
        assert!(
            payload["command"]["options"]
                .get("player_options_override")
                .is_none()
        );
        // Validate against the receiver's actual command codec, not only our own JSON shape.
        let decoded: librespot_core::dealer::protocol::PlayCommand =
            serde_json::from_value(payload["command"].clone()).unwrap();
        assert_eq!(decoded.context.uri.unwrap(), track);
    }

    #[test]
    fn contexts_skip_to_the_selected_track_and_resolve_liked_using_the_bound_account() {
        let track = "spotify:track:4cOdK2wGLETKBW3PvgPWqT";
        let artist = "6xBZgSMsnKVmaAxzWEwMSD";
        for (context, expected) in [
            (
                "outify:liked".to_owned(),
                "spotify:user:account:collection".to_owned(),
            ),
            (
                format!("outify:liked:artist:{artist}"),
                format!("spotify:user:account:collection:artist:{artist}"),
            ),
            (
                "spotify:album:6raEoLfzOskhSksjJIHjA3".to_owned(),
                "spotify:album:6raEoLfzOskhSksjJIHjA3".to_owned(),
            ),
        ] {
            let (roster, command) = play_command(&context, Some(track), Some(true));
            assert!(validate(&roster, &command, "local").is_ok());
            let (_, _, body) = wire(&command, "local").unwrap();
            let payload: serde_json::Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(payload["command"]["context"]["uri"], expected);
            assert_eq!(payload["command"]["options"]["skip_to"]["track_uri"], track);
            assert_eq!(
                payload["command"]["options"]["player_options_override"]["shuffling_context"],
                true
            );
            let decoded: librespot_core::dealer::protocol::PlayCommand =
                serde_json::from_value(payload["command"].clone()).unwrap();
            assert_eq!(decoded.options.skip_to.unwrap().track_uri.unwrap(), track);
            assert_eq!(
                decoded
                    .options
                    .player_options_override
                    .unwrap()
                    .shuffling_context,
                Some(true)
            );
        }
    }

    #[test]
    fn remote_selection_rejects_stale_ownership_restricted_contexts_and_invalid_uris() {
        let track = "spotify:track:4cOdK2wGLETKBW3PvgPWqT";
        let (mut roster, command) = play_command(track, None, None);
        roster.ownership_generation += 1;
        assert!(validate(&roster, &command, "local").is_err());
        roster.ownership_generation -= 1;
        roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default()
            .disallow_interrupting_playback_reasons
            .push("ad".into());
        assert!(validate(&roster, &command, "local").is_err());
        for invalid in [
            "",
            "https://example.com/track",
            "spotify:track:bad/id",
            "spotify:user:someone-else:collection",
            "spotify:local:artist:album:title:1",
            "outify:liked:artist:invalid",
        ] {
            let (roster, command) = play_command(invalid, None, None);
            assert!(validate(&roster, &command, "local").is_err(), "{invalid}");
        }
        let (roster, command) =
            play_command(track, Some("spotify:album:6raEoLfzOskhSksjJIHjA3"), None);
        assert!(validate(&roster, &command, "local").is_err());
    }

    fn queue_track(uri: &str, uid: &str, provider: &str, metadata: &[(&str, &str)]) -> QueueTrack {
        QueueTrack {
            uri: uri.into(),
            uid: uid.into(),
            metadata: metadata
                .iter()
                .map(|(key, value)| (key.to_string(), value.to_string()))
                .collect(),
            provider: provider.into(),
            album_uri: String::new(),
            artist_uri: String::new(),
        }
    }

    #[test]
    fn queue_snapshot_exposes_revision_tracks_and_capabilities() {
        let (mut roster, _) = fixture();
        roster.player_state.as_mut().unwrap().next_tracks = vec![
            ProvidedTrack {
                uri: "spotify:track:4cOdK2wGLETKBW3PvgPWqT".into(),
                uid: "ctx-1".into(),
                provider: "context".into(),
                metadata: [("context_index".to_string(), "2".to_string())].into(),
                album_uri: "spotify:album:6raEoLfzOskhSksjJIHjA3".into(),
                artist_uri: "spotify:artist:6xBZgSMsnKVmaAxzWEwMSD".into(),
                ..Default::default()
            },
            ProvidedTrack {
                uri: "spotify:track:0VjIjW4GlUZAMYd2vXMi3b".into(),
                uid: "q0".into(),
                provider: "queue".into(),
                metadata: [("is_queued".to_string(), "true".to_string())].into(),
                ..Default::default()
            },
            ProvidedTrack {
                uri: "spotify:delimiter".into(),
                uid: "delimiter0".into(),
                provider: "context".into(),
                metadata: [("hidden".to_string(), "true".to_string())].into(),
                ..Default::default()
            },
            ProvidedTrack {
                uri: "spotify:local:artist:album:title:1".into(),
                uid: "local".into(),
                provider: "context".into(),
                ..Default::default()
            },
        ];
        let snap = snapshot(
            &roster,
            "local".into(),
            CollectionSession {
                account_id: "account".into(),
                session_id: "login".into(),
            },
            7,
            10000,
            0,
        );
        assert_eq!(snap.queue_revision, "rev-1");
        assert!(snap.allowed.contains(&"add_to_queue"));
        assert!(snap.allowed.contains(&"set_queue"));
        assert_eq!(snap.current_track.as_ref().unwrap().uri, "spotify:track:abc");
        assert_eq!(snap.next_tracks.len(), 2);
        assert!(!snap.next_tracks[0].is_queue);
        assert_eq!(snap.next_tracks[0].uid, "ctx-1");
        assert_eq!(snap.next_tracks[0].provider, "context");
        assert_eq!(snap.next_tracks[0].metadata["context_index"], "2");
        assert_eq!(
            snap.next_tracks[0].album_uri,
            "spotify:album:6raEoLfzOskhSksjJIHjA3"
        );
        assert_eq!(
            snap.next_tracks[0].artist_uri,
            "spotify:artist:6xBZgSMsnKVmaAxzWEwMSD"
        );
        assert!(snap.next_tracks[1].is_queue);
        assert_eq!(snap.next_tracks[1].uid, "q0");
        assert_eq!(snap.next_tracks[1].metadata["is_queued"], "true");
    }

    #[test]
    fn queue_capabilities_respect_set_and_add_restrictions() {
        let (mut roster, _) = fixture();
        roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default()
            .disallow_add_to_queue_reasons
            .push("ad".into());
        let restricted = allowed_actions(&roster);
        assert!(!restricted.contains(&"add_to_queue"));
        assert!(restricted.contains(&"set_queue"));

        roster
            .player_state
            .as_mut()
            .unwrap()
            .context_restrictions
            .mut_or_insert_default()
            .disallow_set_queue_reasons
            .push("ad".into());
        let restricted = allowed_actions(&roster);
        assert!(!restricted.contains(&"set_queue"));
    }

    #[test]
    fn add_to_queue_wires_a_queued_provided_track_and_validates_uri() {
        let (roster, mut command) = fixture();
        command.action = "add_to_queue".into();
        command.value = None;
        command.track = Some(queue_track(
            "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
            "",
            "queue",
            &[("is_queued", "true")],
        ));
        assert!(validate(&roster, &command, "local").is_ok());
        let (method, endpoint, body) = wire(&command, "local").unwrap();
        assert_eq!(method, http::Method::POST);
        assert_eq!(
            endpoint,
            "/connect-state/v1/player/command/from/local/to/speaker"
        );
        let payload: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(payload["command"]["endpoint"], "add_to_queue");
        assert_eq!(
            payload["command"]["track"]["uri"],
            "spotify:track:4cOdK2wGLETKBW3PvgPWqT"
        );
        assert_eq!(payload["command"]["track"]["metadata"]["is_queued"], "true");
        assert_eq!(payload["command"]["track"]["provider"], "queue");
        assert_eq!(payload["command"]["logging_params"], serde_json::json!({}));
        let decoded: librespot_core::dealer::protocol::Command =
            serde_json::from_value(payload["command"].clone()).unwrap();
        match decoded {
            librespot_core::dealer::protocol::Command::AddToQueue(decoded) => {
                assert_eq!(decoded.track.uri, "spotify:track:4cOdK2wGLETKBW3PvgPWqT");
                assert_eq!(
                    decoded.track.metadata.get("is_queued").map(String::as_str),
                    Some("true")
                );
            }
            other => panic!("unexpected command: {other}"),
        }

        for invalid in [
            "",
            "spotify:album:6raEoLfzOskhSksjJIHjA3",
            "spotify:playlist:6raEoLfzOskhSksjJIHjA3",
            "outify:liked",
            "https://example.com/track",
        ] {
            command.track.as_mut().unwrap().uri = invalid.into();
            assert!(validate(&roster, &command, "local").is_err(), "{invalid}");
        }
        command.track = None;
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[test]
    fn set_queue_round_trips_tracks_and_requires_current_revision() {
        let (roster, mut command) = fixture();
        command.action = "set_queue".into();
        command.value = None;
        let queued = queue_track(
            "spotify:episode:4cOdK2wGLETKBW3PvgPWqT",
            "q7",
            "queue",
            &[("is_queued", "true")],
        );
        let mut context = queue_track(
            "spotify:track:0VjIjW4GlUZAMYd2vXMi3b",
            "ctx-2",
            "context",
            &[("context_index", "3")],
        );
        context.album_uri = "spotify:album:6raEoLfzOskhSksjJIHjA3".into();
        context.artist_uri = "spotify:artist:6xBZgSMsnKVmaAxzWEwMSD".into();
        command.queue = Some(Queue {
            previous_tracks: vec![context.clone()],
            next_tracks: vec![queued.clone(), context.clone()],
            queue_revision: "rev-1".into(),
        });
        assert!(validate(&roster, &command, "local").is_ok());
        let (method, endpoint, body) = wire(&command, "local").unwrap();
        assert_eq!(method, http::Method::POST);
        assert_eq!(
            endpoint,
            "/connect-state/v1/player/command/from/local/to/speaker"
        );
        let payload: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(payload["command"]["endpoint"], "set_queue");
        assert_eq!(payload["command"]["queue_revision"], "rev-1");
        assert_eq!(payload["command"]["logging_params"], serde_json::json!({}));
        assert_eq!(payload["command"]["next_tracks"][0]["uri"], queued.uri);
        assert_eq!(payload["command"]["next_tracks"][0]["uid"], "q7");
        assert_eq!(
            payload["command"]["next_tracks"][0]["metadata"]["is_queued"],
            "true"
        );
        assert_eq!(payload["command"]["next_tracks"][0]["provider"], "queue");
        assert_eq!(payload["command"]["next_tracks"][1]["uid"], "ctx-2");
        assert_eq!(
            payload["command"]["next_tracks"][1]["metadata"]["context_index"],
            "3"
        );
        assert_eq!(payload["command"]["next_tracks"][1]["provider"], "context");
        assert_eq!(
            payload["command"]["next_tracks"][1]["albumUri"],
            context.album_uri
        );
        assert_eq!(
            payload["command"]["next_tracks"][1]["artistUri"],
            context.artist_uri
        );
        assert_eq!(payload["command"]["prev_tracks"].as_array().unwrap().len(), 1);

        let decoded: librespot_core::dealer::protocol::Command =
            serde_json::from_value(payload["command"].clone()).unwrap();
        match decoded {
            librespot_core::dealer::protocol::Command::SetQueue(decoded) => {
                assert_eq!(decoded.queue_revision, "rev-1");
                assert_eq!(decoded.next_tracks.len(), 2);
                assert_eq!(decoded.prev_tracks.len(), 1);
                assert_eq!(decoded.next_tracks[0].uid, "q7");
                assert_eq!(decoded.next_tracks[1].metadata["context_index"], "3");
                assert_eq!(
                    decoded.next_tracks[1].album_uri,
                    "spotify:album:6raEoLfzOskhSksjJIHjA3"
                );
            }
            other => panic!("unexpected command: {other}"),
        }

        command.queue.as_mut().unwrap().queue_revision = "rev-0".into();
        assert!(validate(&roster, &command, "local").is_err());
        command.queue.as_mut().unwrap().queue_revision = "".into();
        assert!(validate(&roster, &command, "local").is_err());
        command.queue.as_mut().unwrap().queue_revision = "rev-1".into();
        command.track = Some(queued.clone());
        assert!(validate(&roster, &command, "local").is_err());
        command.track = None;
        command.queue.as_mut().unwrap().next_tracks[0].uri =
            "spotify:album:6raEoLfzOskhSksjJIHjA3".into();
        assert!(validate(&roster, &command, "local").is_err());
        command.queue = None;
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[test]
    fn queue_commands_are_rejected_when_restricted() {
        let (mut roster, mut command) = fixture();
        command.action = "add_to_queue".into();
        command.value = None;
        command.track = Some(queue_track(
            "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
            "",
            "queue",
            &[("is_queued", "true")],
        ));
        roster
            .player_state
            .as_mut()
            .unwrap()
            .restrictions
            .mut_or_insert_default()
            .disallow_add_to_queue_reasons
            .push("ad".into());
        assert!(validate(&roster, &command, "local").is_err());
    }

    #[tokio::test]
    async fn remote_http_attempt_does_not_replay_a_rate_limit_or_ambiguous_failure() {
        use tokio::{
            io::{AsyncReadExt, AsyncWriteExt},
            net::TcpListener,
        };
        for response in [
            Some(
                "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            ),
            None,
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let address = listener.local_addr().unwrap();
            let server = tokio::spawn(async move {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut bytes = [0; 4096];
                let _ = socket.read(&mut bytes).await.unwrap();
                if let Some(response) = response {
                    socket.write_all(response.as_bytes()).await.unwrap();
                }
                socket.shutdown().await.unwrap();
                // The future returning an error is not permission to replay the command.
                assert!(
                    tokio::time::timeout(std::time::Duration::from_millis(100), listener.accept())
                        .await
                        .is_err()
                );
            });
            let client = librespot_core::http_client::HttpClient::new(None);
            let request = http::Request::builder()
                .method(http::Method::POST)
                .uri(format!("http://{address}/command"))
                .body(bytes::Bytes::from_static(
                    b"{\"command\":{\"endpoint\":\"skip_next\"}}",
                ))
                .unwrap();
            let result = tokio::time::timeout(
                std::time::Duration::from_secs(2),
                client.request_body_once(request),
            )
            .await
            .unwrap();
            assert!(result.is_err());
            server.await.unwrap();
        }
    }
}
