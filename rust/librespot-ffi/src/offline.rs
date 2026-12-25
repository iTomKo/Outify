//! Durable encrypted audio downloads used by the local playback path.

use std::{
    fs,
    io::{Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{Mutex, MutexGuard},
};

use librespot_core::{FileId, Session, SpotifyId, SpotifyUri};
use librespot_metadata::{Metadata, Track, audio::file::AudioFileFormat};
use protobuf::Message;

/// Serialises committing and removing audio files shared between tracks.
static COMMIT: Mutex<()> = Mutex::new(());

fn commit_lock() -> MutexGuard<'static, ()> {
    COMMIT.lock().unwrap_or_else(|e| e.into_inner())
}

/// Deletes the partial file on every exit path; a no-op once it has been renamed.
struct PartFile(PathBuf);

impl Drop for PartFile {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

/// Whether any finished download points at this audio file.
fn is_referenced(directory: &Path, file_name: &str) -> Result<bool, std::io::Error> {
    Ok(fs::read_dir(directory)?.flatten().any(|entry| {
        let path = entry.path();
        path.extension()
            .is_some_and(|extension| extension == "manifest")
            && fs::read_to_string(path).is_ok_and(|value| value.trim() == file_name)
    }))
}

fn pick_order(bitrate: u32) -> [AudioFileFormat; 3] {
    use AudioFileFormat::{OGG_VORBIS_96 as LOW, OGG_VORBIS_160 as MID, OGG_VORBIS_320 as HIGH};
    match bitrate {
        96 => [LOW, MID, HIGH],
        160 => [MID, LOW, HIGH],
        _ => [HIGH, MID, LOW],
    }
}

pub async fn download_track<F, K>(
    session: &Session,
    uri: &str,
    directory: &Path,
    bitrate: u32,
    mut progress: F,
    mut persist_key: K,
) -> Result<(FileId, String), librespot_core::Error>
where
    F: FnMut(u64, u64),
    K: FnMut(FileId, [u8; 16]) -> bool,
{
    fs::create_dir_all(directory)?;
    let spotify_uri = SpotifyUri::from_uri(uri)?;
    let raw_metadata = session.spclient().get_track_metadata(&spotify_uri).await?;
    let track_message = librespot_protocol::metadata::Track::parse_from_bytes(&raw_metadata)?;
    let mut track = Track::parse(&track_message, &spotify_uri)?;
    let mut audio_uri = spotify_uri.clone();
    if track.files.is_empty() {
        for alternative in track.alternatives.0.clone() {
            let raw = session.spclient().get_track_metadata(&alternative).await?;
            let message = librespot_protocol::metadata::Track::parse_from_bytes(&raw)?;
            let candidate = Track::parse(&message, &alternative)?;
            if !candidate.files.is_empty() {
                track = candidate;
                audio_uri = alternative;
                break;
            }
        }
    }
    let (format, file_id) = pick_order(bitrate)
        .into_iter()
        .find_map(|format| track.files.get(&format).map(|id| (format, *id)))
        .ok_or_else(|| {
            librespot_core::Error::not_found(format!(
                "No downloadable audio format, found {:?}",
                track.files.keys().collect::<Vec<_>>()
            ))
        })?;
    let audio_track_id: SpotifyId = (&audio_uri).try_into()?;
    let key = session.audio_key().request(audio_track_id, file_id).await?;
    fs::write(
        directory.join(format!("track_{}.metadata", audio_track_id.to_base62())),
        raw_metadata,
    )?;

    let file_name = file_id.to_base16();
    let final_path = directory.join(&file_name);
    let partial_path = directory.join(format!("{file_name}.{}.part", audio_track_id.to_base62()));
    let _part = PartFile(partial_path.clone());
    let mut audio = librespot_audio::AudioFile::open(session, file_id, 128 * 1024).await?;
    let total = audio.get_stream_loader_controller()?.len() as u64;
    let mut output = fs::File::create(&partial_path)?;
    let mut written = 0u64;
    let mut buffer = vec![0u8; 128 * 1024];
    let mut retries = 0;
    let mut failures = 0u64;
    loop {
        match audio.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => {
                output.write_all(&buffer[..count])?;
                written += count as u64;
                progress(written, total);
                failures = 0;
            }
            Err(e) if failures < 3 => {
                failures += 1;
                log::warn!("Read failed at {written}/{total} ({e}), reopening");
                tokio::time::sleep(std::time::Duration::from_secs(2 * failures)).await;
                match librespot_audio::AudioFile::open(session, file_id, 128 * 1024).await {
                    Ok(mut fresh) => {
                        fresh.seek(SeekFrom::Start(written))?;
                        audio = fresh;
                    }
                    Err(e) => log::warn!("Reopen failed: {e}"),
                }
            }
            Err(e) => return Err(e.into()),
        }
    }
    output.sync_all()?;
    if written != total {
        return Err(librespot_core::Error::data_loss(
            "Audio download was incomplete",
        ));
    }

    // No awaits below: held until the manifest is written.
    let _commit = commit_lock();
    fs::rename(&partial_path, &final_path)?;
    if !persist_key(file_id, key.0) {
        if !is_referenced(directory, &file_name)? {
            let _ = fs::remove_file(&final_path);
        }
        return Err(librespot_core::Error::failed_precondition(
            "Could not protect the offline audio key with Android Keystore",
        ));
    }
    librespot_core::audio_key::register_local_audio_key(file_id, key);
    fs::write(
        directory.join(format!("track_{}.manifest", audio_track_id.to_base62())),
        &file_name,
    )?;
    Ok((file_id, format!("{format:?}")))
}

pub fn remove_track(uri: &str, directory: &Path) -> Result<(), librespot_core::Error> {
    let _commit = commit_lock();
    let spotify_uri = SpotifyUri::from_uri(uri)?;
    let track_id: SpotifyId = (&spotify_uri).try_into()?;
    let manifest = directory.join(format!("track_{}.manifest", track_id.to_base62()));
    let _ = fs::remove_file(directory.join(format!("track_{}.metadata", track_id.to_base62())));
    let file_id = fs::read_to_string(&manifest)
        .ok()
        .and_then(|id| FileId::from_base16(id.trim()));
    let _ = fs::remove_file(&manifest);
    if let Some(file_id) = file_id {
        let file_name = file_id.to_base16();
        if !is_referenced(directory, &file_name)? {
            for path in [
                directory.join(&file_name),
                directory.join(format!("{file_name}.key")),
            ] {
                match fs::remove_file(path) {
                    Ok(()) => {}
                    Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                    Err(error) => return Err(error.into()),
                }
            }
            librespot_core::audio_key::unregister_local_audio_key(file_id);
        }
    }
    Ok(())
}

    // #[cfg(test)]
    // mod tests {
    //     use super::quality;
    //     use librespot_metadata::audio::file::AudioFileFormat;
    //
    //     #[test]
    //     fn ranks_lossless_audio_above_lossy_formats() {
    //         assert!(quality(AudioFileFormat::FLAC_FLAC_24BIT) > quality(AudioFileFormat::FLAC_FLAC));
    //         assert!(quality(AudioFileFormat::FLAC_FLAC) > quality(AudioFileFormat::OGG_VORBIS_320));
    //         assert!(
    //             quality(AudioFileFormat::OGG_VORBIS_320) > quality(AudioFileFormat::OGG_VORBIS_160)
    //         );
    //     }
    // }
