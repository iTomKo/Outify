use std::{cell::RefCell, fs, path::PathBuf};

use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JObject, JString, JValue},
    sys::{jboolean, jint, jstring},
};
use librespot_core::{FileId, audio_key::AudioKey};

fn offline_dir() -> Result<PathBuf, String> {
    crate::FILES_DIR
        .get()
        .map(|dir| dir.join("offline").join("audio"))
        .ok_or_else(|| "app files directory is not initialized".to_owned())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeDownloadTrack(
    mut env: JNIEnv,
    _class: JClass,
    uri: JString,
    bitrate: jint,
    listener: JObject,
) -> jstring {
    let uri: String = match env.get_string(&uri) {
        Ok(value) => value.into(),
        Err(error) => {
            return env
                .new_string(format!("error:{error}"))
                .map_or(std::ptr::null_mut(), |s| s.into_raw());
        }
    };
    let directory = match offline_dir() {
        Ok(directory) => directory,
        Err(error) => {
            return env
                .new_string(format!("error:{error}"))
                .map_or(std::ptr::null_mut(), |s| s.into_raw());
        }
    };
    let session = match crate::session::with_session(|session| session.clone()) {
        Ok(session) => session,
        Err(error) => {
            return env
                .new_string(format!("error:{error}"))
                .map_or(std::ptr::null_mut(), |s| s.into_raw());
        }
    };
    let env = RefCell::new(env);
    let result = crate::network_rt().block_on(crate::offline::download_track(
        &session,
        &uri,
        &directory,
        bitrate as u32,
        |done, total| {
            let mut env = env.borrow_mut();
            let _ = env.call_method(
                &listener,
                "onProgress",
                "(JJ)V",
                &[JValue::Long(done as i64), JValue::Long(total as i64)],
            );
        },
        |file_id, key| {
            let mut env = env.borrow_mut();
            let Ok(file_id) = env.new_string(file_id.to_base16()) else {
                return false;
            };
            let Ok(key_bytes) = env.byte_array_from_slice(&key) else {
                return false;
            };
            let stored = env
                .call_method(
                    &listener,
                    "onAudioKey",
                    "(Ljava/lang/String;[B)Z",
                    &[JValue::Object(&file_id), JValue::Object(&key_bytes)],
                )
                .and_then(|value| value.z())
                .unwrap_or(false);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
                false
            } else {
                stored
            }
        },
    ));
    let response = match result {
        Ok((file_id, format)) => format!("ok:{}:{}", file_id.to_base16(), format),
        Err(error) => format!("error:{error}"),
    };
    env.into_inner()
        .new_string(response)
        .map_or(std::ptr::null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeRemoveTrack(
    mut env: JNIEnv,
    _class: JClass,
    uri: JString,
) -> jboolean {
    let uri: String = match env.get_string(&uri) {
        Ok(value) => value.into(),
        Err(_) => return 0,
    };
    let directory = match offline_dir() {
        Ok(directory) => directory,
        Err(_) => return 0,
    };
    if crate::offline::remove_track(&uri, &directory).is_ok() {
        1
    } else {
        0
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeIsDownloaded(
    mut env: JNIEnv,
    _class: JClass,
    uri: JString,
) -> jboolean {
    let Ok(uri) = env.get_string(&uri) else {
        return 0;
    };
    let uri: String = uri.into();
    let Ok(spotify_uri) = librespot_core::SpotifyUri::from_uri(&uri) else {
        return 0;
    };
    let Ok(track_id) = librespot_core::SpotifyId::try_from(&spotify_uri) else {
        return 0;
    };
    let Ok(directory) = offline_dir() else {
        return 0;
    };
    let manifest = directory.join(format!("track_{}.manifest", track_id.to_base62()));
    let Some(file_id) = fs::read_to_string(manifest)
        .ok()
        .and_then(|id| FileId::from_base16(id.trim()))
    else {
        return 0;
    };
    if directory.join(file_id.to_base16()).is_file()
        && directory
            .join(format!("{}.key", file_id.to_base16()))
            .is_file()
    {
        1
    } else {
        0
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_cc_tomko_outify_playback_OfflineNative_nativeRegisterAudioKey(
    mut env: JNIEnv,
    _class: JClass,
    file_id: JString,
    key: JByteArray,
) -> jboolean {
    let Ok(file_id) = env.get_string(&file_id) else {
        return 0;
    };
    let file_id: String = file_id.into();
    let Some(file_id) = FileId::from_base16(&file_id) else {
        return 0;
    };
    let Ok(key) = env.convert_byte_array(&key) else {
        return 0;
    };
    let Ok(key) = <[u8; 16]>::try_from(key.as_slice()) else {
        return 0;
    };
    librespot_core::audio_key::register_local_audio_key(file_id, AudioKey(key));
    1
}
