//! Storage overview for offline downloads.

use std::{fs, path::Path};

use jni::{
    JNIEnv,
    objects::{JClass, JObject},
    sys::{jlong, jobjectArray},
};
use librespot_core::FileId;
use protobuf::Message;

fn size_of(path: &Path) -> u64 {
    fs::metadata(path).map_or(0, |m| m.len())
}

/// One "uri\tbytes\ttitle\tartist" line per finished download.
fn list_downloads(directory: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(directory) else {
        return Vec::new();
    };
    entries
        .flatten()
        .filter_map(|entry| {
            let manifest = entry.path();
            let id = manifest
                .file_name()?
                .to_str()?
                .strip_prefix("track_")?
                .strip_suffix(".manifest")?;
            let file_id = FileId::from_base16(fs::read_to_string(&manifest).ok()?.trim())?;
            let audio = directory.join(file_id.to_base16());
            let key = directory.join(format!("{}.key", file_id.to_base16()));
            if !audio.is_file() || !key.is_file() {
                return None;
            }
            let metadata = directory.join(format!("track_{id}.metadata"));
            let bytes = size_of(&audio) + size_of(&key) + size_of(&metadata) + size_of(&manifest);

            let track = fs::read(&metadata).ok().and_then(|raw| {
                librespot_protocol::metadata::Track::parse_from_bytes(&raw).ok()
            });
            let clean = |text: &str| text.replace(['\t', '\n'], " ");
            let title = track.as_ref().map_or_else(String::new, |t| clean(t.name()));
            let artist = track
                .as_ref()
                .and_then(|t| t.artist.first())
                .map_or_else(String::new, |a| clean(a.name()));

            Some(format!("spotify:track:{id}\t{bytes}\t{title}\t{artist}"))
        })
        .collect()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeListDownloads(
    mut env: JNIEnv,
    _class: JClass,
) -> jobjectArray {
    let lines = crate::FILES_DIR
        .get()
        .map(|dir| list_downloads(&dir.join("offline").join("audio")))
        .unwrap_or_default();
    let Ok(array) = env.new_object_array(lines.len() as i32, "java/lang/String", JObject::null())
    else {
        return std::ptr::null_mut();
    };
    for (index, line) in lines.iter().enumerate() {
        let Ok(text) = env.new_string(line) else {
            return std::ptr::null_mut();
        };
        if env.set_object_array_element(&array, index as i32, &text).is_err() {
            return std::ptr::null_mut();
        }
        // Large libraries would otherwise pile up local references
        let _ = env.delete_local_ref(text);
    }
    array.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeStorageBytes(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let Some(dir) = crate::FILES_DIR.get() else {
        return 0;
    };
    fs::read_dir(dir.join("offline").join("audio"))
        .map(|entries| entries.flatten().map(|e| size_of(&e.path())).sum::<u64>())
        .unwrap_or(0) as jlong
}
