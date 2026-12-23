//! JNI-мост между Kotlin-оболочкой и Rust-ядром.
//!
//! Kotlin вызывает статические методы класса
//! `com.microprime.app.rust.MicroPrimeNative`.

use jni::objects::{JClass, JObjectArray, JShortArray, JString};
use jni::sys::{jboolean, jint, jshortArray};
use jni::JNIEnv;

use std::sync::OnceLock;

use crate::Player;

static PLAYER: OnceLock<Player> = OnceLock::new();

fn player() -> &'static Player {
    PLAYER.get_or_init(Player::new)
}

/// `MicroPrimeNative.nativeInit()` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_nativeInit(
    _env: JNIEnv,
    _class: JClass,
) {
    let p = player();
    p.set_volume_percent(p.volume_percent());
}

/// `MicroPrimeNative.setPlaylist(String[] paths)` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setPlaylist(
    mut env: JNIEnv,
    _class: JClass,
    paths: JObjectArray,
) {
    let len = env.get_array_length(&paths).unwrap_or(0);
    let mut list = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(&paths, i) {
            let jstr = JString::from(obj);
            let converted = env.get_string(&jstr).map(|s| -> String { s.into() });
            if let Ok(s) = converted {
                list.push(s);
            }
        }
    }
    player().set_playlist(list);
}

/// `MicroPrimeNative.loadTrack(int index)` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_loadTrack(
    _env: JNIEnv,
    _class: JClass,
    index: jint,
) -> jboolean {
    match player().load_track(index) {
        Ok(()) => 1,
        Err(_) => 0,
    }
}

/// `MicroPrimeNative.setVolumePercent(int percent)` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setVolumePercent(
    _env: JNIEnv,
    _class: JClass,
    percent: jint,
) {
    player().set_volume_percent(percent);
}

/// `MicroPrimeNative.getVolumePercent()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getVolumePercent(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().volume_percent()
}

/// `MicroPrimeNative.setBassBoost(boolean enabled, int strength)` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setBassBoost(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
    strength: jint,
) {
    player().set_bass_boost(enabled != 0, strength);
}

/// `MicroPrimeNative.isBassEnabled()` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_isBassEnabled(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if player().is_bass_enabled() {
        1
    } else {
        0
    }
}

/// `MicroPrimeNative.play()` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_play(
    _env: JNIEnv,
    _class: JClass,
) {
    player().set_playing(true);
}

/// `MicroPrimeNative.pause()` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_pause(
    _env: JNIEnv,
    _class: JClass,
) {
    player().set_playing(false);
}

/// `MicroPrimeNative.isPlaying()` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_isPlaying(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if player().is_playing() {
        1
    } else {
        0
    }
}

/// `MicroPrimeNative.seekSeconds(float seconds)` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_seekSeconds(
    _env: JNIEnv,
    _class: JClass,
    seconds: f32,
) {
    player().seek_seconds(seconds);
}

/// `MicroPrimeNative.positionMs()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_positionMs(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().position_ms()
}

/// `MicroPrimeNative.durationMs()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_durationMs(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().duration_ms()
}

/// `MicroPrimeNative.playlistLength()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_playlistLength(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().playlist_len()
}

/// `MicroPrimeNative.currentIndex()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_currentIndex(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().current_index()
}

/// `MicroPrimeNative.readPcm(int frames)` -> short[]
///
/// Возвращает блок PCM (i16, стерео) для записи в AudioTrack.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_readPcm(
    env: JNIEnv,
    _class: JClass,
    frames: jint,
) -> jshortArray {
    let pcm = player().read_pcm(frames.max(0) as usize);
    let len = pcm.len() as i32;
    let arr: JShortArray = match env.new_short_array(len) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    if len > 0 {
        let _ = env.set_short_array_region(&arr, 0, &pcm);
    }
    arr.into_raw()
}

/// `MicroPrimeNative.processMicPcm(short[] input)` -> short[]
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_processMicPcm(
    env: JNIEnv,
    _class: JClass,
    input: JShortArray,
) -> jshortArray {
    let len = env.get_array_length(&input).unwrap_or(0);
    let mut buf = vec![0i16; len as usize];
    if len > 0 {
        let _ = env.get_short_array_region(&input, 0, &mut buf);
    }
    let out = player().process_mic_pcm(&buf);
    let out_len = out.len() as i32;
    let arr: JShortArray = match env.new_short_array(out_len) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    if out_len > 0 {
        let _ = env.set_short_array_region(&arr, 0, &out);
    }
    arr.into_raw()
}

/// `MicroPrimeNative.nativeVersion()` -> String
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_nativeVersion(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let version = env
        .new_string("microprime-core 1.1.0 (rust)")
        .unwrap_or_else(|_| env.new_string("").expect("jstring"));
    version.into_raw()
}

/// `MicroPrimeNative.hasCore()` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_hasCore(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    1
}

/// `MicroPrimeNative.setEq(int low, int mid, int high)` -> void
///
/// Значения в десятых долях дБ (-120..120).
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setEq(
    _env: JNIEnv,
    _class: JClass,
    low: jint,
    mid: jint,
    high: jint,
) {
    player().set_eq(low, mid, high);
}

/// `MicroPrimeNative.getEqLow()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getEqLow(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().eq_low_db()
}

/// `MicroPrimeNative.getEqMid()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getEqMid(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().eq_mid_db()
}

/// `MicroPrimeNative.getEqHigh()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getEqHigh(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().eq_high_db()
}

/// `MicroPrimeNative.setStereoWidth(int percent)` -> void
///
/// 0 — моно, 100 — исходный, 200 — вдвое шире.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setStereoWidth(
    _env: JNIEnv,
    _class: JClass,
    percent: jint,
) {
    player().set_stereo_width(percent);
}

/// `MicroPrimeNative.getStereoWidth()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getStereoWidth(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().stereo_width()
}

/// `MicroPrimeNative.getTrackTitle()` -> String
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getTrackTitle(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let title = player().track_meta().title;
    env.new_string(title)
        .unwrap_or_else(|_| env.new_string("").expect("jstring"))
        .into_raw()
}

/// `MicroPrimeNative.getTrackArtist()` -> String
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getTrackArtist(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let artist = player().track_meta().artist;
    env.new_string(artist)
        .unwrap_or_else(|_| env.new_string("").expect("jstring"))
        .into_raw()
}

/// `MicroPrimeNative.getTrackAlbum()` -> String
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getTrackAlbum(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let album = player().track_meta().album;
    env.new_string(album)
        .unwrap_or_else(|_| env.new_string("").expect("jstring"))
        .into_raw()
}

/// `MicroPrimeNative.getBassStrength()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getBassStrength(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().bass_strength()
}

/// `MicroPrimeNative.isEof()` -> boolean
///
/// Декодер дочитал файл — пора переходить к следующему треку.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_isEof(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if player().is_eof() {
        1
    } else {
        0
    }
}

/// `MicroPrimeNative.setEqPreset(int index)` -> boolean
///
/// Применяет встроенный пресет эквалайзера.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setEqPreset(
    _env: JNIEnv,
    _class: JClass,
    index: jint,
) -> jboolean {
    if player().set_eq_preset(index) {
        1
    } else {
        0
    }
}

/// `MicroPrimeNative.getLevel()` -> int
///
/// Уровень сигнала (RMS) последнего блока, 0..100.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getLevel(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().level()
}

/// `MicroPrimeNative.setBassStrength(int strength)` -> void
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setBassStrength(
    _env: JNIEnv,
    _class: JClass,
    strength: jint,
) {
    let enabled = player().is_bass_enabled() || strength > 0;
    player().set_bass_boost(enabled, strength);
}

/// `MicroPrimeNative.setReverb(boolean enabled, int room, int damping, int wet)` -> void
///
/// Настройки реверберации задаются одним вызовом — так ядро и оболочка
/// не разъезжаются по параметрам.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setReverb(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
    room_size: jint,
    damping: jint,
    wet: jint,
) {
    player().set_reverb(enabled != 0, room_size, damping, wet);
}

/// `MicroPrimeNative.isReverbEnabled()` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_isReverbEnabled(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if player().reverb_enabled() {
        1
    } else {
        0
    }
}

/// `MicroPrimeNative.getReverbRoomSize()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getReverbRoomSize(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().reverb_room_size()
}

/// `MicroPrimeNative.getReverbDamping()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getReverbDamping(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().reverb_damping()
}

/// `MicroPrimeNative.getReverbWet()` -> int
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_getReverbWet(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    player().reverb_wet()
}

/// `MicroPrimeNative.setNormalize(boolean enabled)` -> void
///
/// Выравнивание громкости между треками: тихий трек поднимается,
/// громкий — приглушается.
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_setNormalize(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) {
    player().set_normalize(enabled != 0);
}

/// `MicroPrimeNative.isNormalizeEnabled()` -> boolean
#[no_mangle]
pub extern "system" fn Java_com_microprime_app_rust_MicroPrimeNative_isNormalizeEnabled(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if player().normalize_enabled() {
        1
    } else {
        0
    }
}
