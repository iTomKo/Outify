//! Durable encrypted audio downloads used by the local playback path.

use std::{
    fs,
    io::{Read, Write},
    path::Path,
};

use librespot_core::{FileId, Session, SpotifyId, SpotifyUri};
use librespot_metadata::{Metadata, Track, audio::file::AudioFileFormat};
use protobuf::Message;

fn quality(format: AudioFileFormat) -> u16 {
    use AudioFileFormat::*;
    match format {
        FLAC_FLAC_24BIT => 100,
        FLAC_FLAC => 95,
        OGG_VORBIS_320 | MP3_320 | AAC_320 | OTHER5 => 90,
        MP3_256 => 85,
        OGG_VORBIS_160 | MP3_160 | MP3_160_ENC | AAC_160 => 70,
        OGG_VORBIS_96 | MP3_96 => 50,
        AAC_48 => 30,
        AAC_24 => 20,
        XHE_AAC_24 => 40,
        XHE_AAC_16 => 30,
        XHE_AAC_12 => 20,
        MP4_128 => 60,
    }
}

pub async fn download_track<F, K>(
    session: &Session,
    uri: &str,
    directory: &Path,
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
    let track = Track::parse(&track_message, &spotify_uri)?;
    let (format, file_id) = track
        .files
        .iter()
        .max_by_key(|(format, _)| quality(**format))
        .map(|(format, file_id)| (*format, *file_id))
        .ok_or_else(|| librespot_core::Error::not_found("No downloadable audio format"))?;
    let track_id: SpotifyId = (&spotify_uri).try_into()?;
    fs::write(
        directory.join(format!("track_{}.metadata", track_id.to_base62())),
        raw_metadata,
    )?;
    let key = session.audio_key().request(track_id, file_id).await?;

    let final_path = directory.join(file_id.to_base16());
    let partial_path = directory.join(format!("{}.part", file_id.to_base16()));
    let mut audio = librespot_audio::AudioFile::open(session, file_id, 128 * 1024).await?;
    let total = audio.get_stream_loader_controller()?.len() as u64;
    let mut output = fs::File::create(&partial_path)?;
    let mut written = 0u64;
    let mut buffer = vec![0u8; 128 * 1024];
    loop {
        let count = audio.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        output.write_all(&buffer[..count])?;
        written += count as u64;
        progress(written, total);
    }
    output.sync_all()?;
    if written != total {
        let _ = fs::remove_file(&partial_path);
        return Err(librespot_core::Error::data_loss(
            "Audio download was incomplete",
        ));
    }
    fs::rename(&partial_path, &final_path)?;
    if !persist_key(file_id, key.0) {
        let _ = fs::remove_file(&final_path);
        return Err(librespot_core::Error::failed_precondition(
            "Could not protect the offline audio key with Android Keystore",
        ));
    }
    librespot_core::audio_key::register_local_audio_key(file_id, key);
    fs::write(
        directory.join(format!("track_{}.manifest", track_id.to_base62())),
        file_id.to_base16(),
    )?;
    Ok((file_id, format!("{format:?}")))
}

pub fn remove_track(uri: &str, directory: &Path) -> Result<(), librespot_core::Error> {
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
        let still_referenced = fs::read_dir(directory)?.flatten().any(|entry| {
            let path = entry.path();
            path.extension().is_some_and(|extension| extension == "manifest")
                && fs::read_to_string(path).is_ok_and(|value| value.trim() == file_name)
        });
        if !still_referenced {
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

#[cfg(test)]
mod tests {
    use super::quality;
    use librespot_metadata::audio::file::AudioFileFormat;

    #[test]
    fn ranks_lossless_audio_above_lossy_formats() {
        assert!(quality(AudioFileFormat::FLAC_FLAC_24BIT) > quality(AudioFileFormat::FLAC_FLAC));
        assert!(quality(AudioFileFormat::FLAC_FLAC) > quality(AudioFileFormat::OGG_VORBIS_320));
        assert!(
            quality(AudioFileFormat::OGG_VORBIS_320) > quality(AudioFileFormat::OGG_VORBIS_160)
        );
    }
}
