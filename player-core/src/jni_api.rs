//! JNI rozhraní pro `cz.osp.player.core.NativeCore`.
//!
//! ## Vlastnictví deskriptoru
//! Kotlin otevře `ParcelFileDescriptor`, zavolá `detachFd()` a číslo předá do
//! `nativeOpen`. Tím se vlastnictví deskriptoru **přesouvá do Rustu**:
//! - když `nativeOpen` selže, Rust deskriptor zavře ještě před vyhozením výjimky;
//! - když uspěje, deskriptor patří dekodéru a zavře se přesně jednou v `nativeClose`
//!   (drop `std::fs::File`).
//!
//! Kotlin po předání deskriptor už nikdy nezavírá.

use std::fs::File;
use std::os::fd::FromRawFd;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;

use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jint, jlong, jlongArray, jstring};
use jni::JNIEnv;

use crate::decoder::Decoder;

const IO_EXCEPTION: &str = "java/io/IOException";
const STATE_EXCEPTION: &str = "java/lang/IllegalStateException";

fn throw(env: &mut JNIEnv, class: &str, msg: &str) {
    // Pokud už nějaká výjimka čeká, nepřepisujeme ji.
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new(class, msg);
    }
}

fn handle_ref<'a>(handle: jlong) -> Option<&'a Mutex<Decoder>> {
    if handle == 0 {
        None
    } else {
        // SAFETY: handle vznikl v nativeOpen z Box::into_raw a Kotlin ho po
        // nativeClose nepoužívá (NativeDecoder nastaví handle na 0).
        Some(unsafe { &*(handle as *const Mutex<Decoder>) })
    }
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeHello<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    name: JString<'l>,
) -> jstring {
    let name: String = match env.get_string(&name) {
        Ok(s) => s.into(),
        Err(_) => "?".into(),
    };
    match env.new_string(crate::hello(&name)) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Otevře dekodér nad deskriptorem (vlastnictví přechází na Rust). Vrací handle.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeOpen<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    fd: jint,
    extension: JString<'l>,
) -> jlong {
    if fd < 0 {
        throw(&mut env, IO_EXCEPTION, "Neplatný deskriptor souboru");
        return 0;
    }
    // SAFETY: Kotlin předal deskriptor z detachFd() a vzdal se ho; zavře ho jen tento File.
    let file = unsafe { File::from_raw_fd(fd) };
    let ext: Option<String> = env.get_string(&extension).ok().map(|s| s.into());

    let result = catch_unwind(AssertUnwindSafe(|| Decoder::open(file, ext.as_deref())));
    match result {
        Ok(Ok(decoder)) => Box::into_raw(Box::new(Mutex::new(decoder))) as jlong,
        Ok(Err(e)) => {
            throw(&mut env, IO_EXCEPTION, &e.to_string());
            0
        }
        Err(_) => {
            throw(&mut env, IO_EXCEPTION, "Dekodér při otevírání selhal (panic)");
            0
        }
    }
}

/// Vrací [sampleRate, channels, totalFrames (-1 = neznámé)].
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeInfo<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
) -> jlongArray {
    let Some(dec) = handle_ref(handle) else {
        throw(&mut env, STATE_EXCEPTION, "Dekodér je zavřený");
        return std::ptr::null_mut();
    };
    let info = match dec.lock() {
        Ok(d) => d.info(),
        Err(_) => {
            throw(&mut env, STATE_EXCEPTION, "Dekodér je v chybném stavu");
            return std::ptr::null_mut();
        }
    };
    let values = [
        info.sample_rate as jlong,
        info.channels as jlong,
        info.total_frames.map(|f| f as jlong).unwrap_or(-1),
    ];
    let Ok(arr) = env.new_long_array(values.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_long_array_region(&arr, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

/// Naplní `out` prokládanými vzorky. Vrací počet vzorků, 0 = konec souboru.
/// Chyba dekódování vyhodí IOException.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeRead<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    out: JFloatArray<'l>,
) -> jint {
    let Some(dec) = handle_ref(handle) else {
        throw(&mut env, STATE_EXCEPTION, "Dekodér je zavřený");
        return -1;
    };
    let len = env.get_array_length(&out).unwrap_or(0).max(0) as usize;
    let mut buf = vec![0f32; len];
    let result = catch_unwind(AssertUnwindSafe(|| match dec.lock() {
        Ok(mut d) => d.read(&mut buf),
        Err(_) => Err(crate::decoder::DecodeError::Failed("zámek dekodéru je otrávený".into())),
    }));
    match result {
        Ok(Ok(n)) => {
            if n > 0 && env.set_float_array_region(&out, 0, &buf[..n]).is_err() {
                return -1;
            }
            n as jint
        }
        Ok(Err(e)) => {
            throw(&mut env, IO_EXCEPTION, &e.to_string());
            -1
        }
        Err(_) => {
            throw(&mut env, IO_EXCEPTION, "Dekodér selhal (panic)");
            -1
        }
    }
}

/// Zavře dekodér a s ním i deskriptor. Volat přesně jednou na handle.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeClose<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: viz handle_ref; po tomto volání Kotlin handle nepoužije.
        drop(unsafe { Box::from_raw(handle as *mut Mutex<Decoder>) });
    }
}

// ===========================================================================
// Knihovna (SQLite + lofty). Jedna instance na proces, chráněná zámkem.
// ===========================================================================

use std::sync::OnceLock;

use jni::objects::JByteArray;
use jni::sys::jbyteArray;

use crate::library::Library;

static LIBRARY: OnceLock<Mutex<Option<Library>>> = OnceLock::new();

fn library() -> &'static Mutex<Option<Library>> {
    LIBRARY.get_or_init(|| Mutex::new(None))
}

fn with_library<T>(f: impl FnOnce(&mut Library) -> Result<T, String>) -> Result<T, String> {
    let mut guard = library().lock().map_err(|_| "zámek knihovny je otrávený".to_string())?;
    let lib = guard.as_mut().ok_or("knihovna není otevřená")?;
    catch_unwind(AssertUnwindSafe(|| f(lib))).unwrap_or_else(|_| Err("knihovna selhala (panic)".into()))
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(|s| s.into()).unwrap_or_default()
}

fn return_json(env: &mut JNIEnv, r: Result<serde_json::Value, String>) -> jstring {
    match r {
        Ok(v) => env.new_string(v.to_string()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
        Err(e) => {
            throw(env, IO_EXCEPTION, &e);
            std::ptr::null_mut()
        }
    }
}

/// Otevře (a případně migruje) databázi v interním úložišti aplikace.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeLibOpen<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    path: JString<'l>,
) {
    let path = jstr(&mut env, &path);
    let result = catch_unwind(AssertUnwindSafe(|| Library::open(&path))).unwrap_or_else(|_| Err("panic".into()));
    match (result, library().lock()) {
        (Ok(lib), Ok(mut g)) => *g = Some(lib),
        (Err(e), _) => throw(&mut env, IO_EXCEPTION, &format!("Knihovnu nelze otevřít: {e}")),
        (_, Err(_)) => throw(&mut env, IO_EXCEPTION, "zámek knihovny je otrávený"),
    }
}

/// Obecné volání knihovny: metoda + JSON argumenty → JSON.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeLibCall<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    method: JString<'l>,
    args: JString<'l>,
) -> jstring {
    let method = jstr(&mut env, &method);
    let args = jstr(&mut env, &args);
    let r = serde_json::from_str(&args)
        .map_err(|e| format!("neplatné argumenty: {e}"))
        .and_then(|a| with_library(|lib| lib.call(&method, &a)));
    return_json(&mut env, r)
}

/// Přečte tagy ze souboru a zapíše skladbu. Vlastnictví `fd` přechází na Rust
/// (zavře se na konci této funkce, i při chybě).
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeLibScanFile<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    fd: jint,
    args: JString<'l>,
) -> jstring {
    if fd < 0 {
        return return_json(&mut env, Err("neplatný deskriptor".into()));
    }
    // SAFETY: Kotlin předal deskriptor z detachFd(); zavře ho jen tento File.
    let file = unsafe { File::from_raw_fd(fd) };
    let args = jstr(&mut env, &args);
    let meta = crate::library::read_meta_file(file); // tagy se čtou mimo zámek knihovny
    let r = serde_json::from_str(&args)
        .map_err(|e| format!("neplatné argumenty: {e}"))
        .and_then(|a| with_library(|lib| lib.scan_upsert(&a, &meta)));
    return_json(&mut env, r)
}

/// Vrátí bajty vloženého obalu, nebo null. Vlastnictví `fd` přechází na Rust.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeLibCover<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    fd: jint,
) -> jbyteArray {
    if fd < 0 {
        return std::ptr::null_mut();
    }
    // SAFETY: viz výše.
    let file = unsafe { File::from_raw_fd(fd) };
    match crate::library::read_cover(file) {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(JByteArray::into_raw)
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

// ===========================================================================
// Seek a zvukové zpracování
// ===========================================================================

use jni::sys::{jboolean, jfloat, jlong as JLong};

use crate::dsp::Dsp;

/// Přesný seek na frame. Vrací skutečnou pozici; chyba = IOException.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeSeek<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
    frame: JLong,
) -> JLong {
    let Some(dec) = handle_ref(handle) else {
        throw(&mut env, STATE_EXCEPTION, "Dekodér je zavřený");
        return -1;
    };
    let r = catch_unwind(AssertUnwindSafe(|| match dec.lock() {
        Ok(mut d) => d.seek(frame.max(0) as u64),
        Err(_) => Err(crate::decoder::DecodeError::Failed("zámek dekodéru je otrávený".into())),
    }));
    match r {
        Ok(Ok(f)) => f as JLong,
        Ok(Err(e)) => {
            throw(&mut env, IO_EXCEPTION, &e.to_string());
            -1
        }
        Err(_) => {
            throw(&mut env, IO_EXCEPTION, "seek selhal (panic)");
            -1
        }
    }
}

fn dsp_ref<'a>(handle: JLong) -> Option<&'a Mutex<Dsp>> {
    // SAFETY: handle vznikl v nativeDspNew a po nativeDspFree se nepoužívá.
    (handle != 0).then(|| unsafe { &*(handle as *const Mutex<Dsp>) })
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeDspNew<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    rate: jint,
    channels: jint,
) -> JLong {
    Box::into_raw(Box::new(Mutex::new(Dsp::new(rate.max(1) as u32, channels.max(1) as u32)))) as JLong
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeDspFree<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
) {
    if handle != 0 {
        // SAFETY: viz dsp_ref.
        drop(unsafe { Box::from_raw(handle as *mut Mutex<Dsp>) });
    }
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeDspSetEq<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
    enabled: jboolean,
    preamp_db: jfloat,
    gains: JFloatArray<'l>,
) {
    let Some(d) = dsp_ref(handle) else { return };
    let mut g = [0f32; 10];
    let _ = env.get_float_array_region(&gains, 0, &mut g);
    if let Ok(mut d) = d.lock() {
        d.set_eq(enabled != 0, preamp_db, &g);
    }
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeDspReset<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
) {
    if let Some(Ok(mut d)) = dsp_ref(handle).map(|d| d.lock()) {
        d.reset();
    }
}

/// Zpracuje prvních `n` vzorků pole na místě (zesílení, EQ, ochrana proti přebuzení).
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeDspProcess<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
    buf: JFloatArray<'l>,
    n: jint,
    gain: jfloat,
) {
    let Some(d) = dsp_ref(handle) else { return };
    let Ok(mut d) = d.lock() else { return };
    if d.is_identity(gain) || n <= 0 {
        return;
    }
    let mut v = vec![0f32; n as usize];
    if env.get_float_array_region(&buf, 0, &mut v).is_err() {
        return;
    }
    d.process(&mut v, gain);
    let _ = env.set_float_array_region(&buf, 0, &v);
}

/// Crossfade: do `a` smíchá `b` (prvních `n` vzorků) se stejným výkonem.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeMixFade<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    a: JFloatArray<'l>,
    b: JFloatArray<'l>,
    n: jint,
    channels: jint,
    pos: JLong,
    len: JLong,
) {
    if n <= 0 {
        return;
    }
    let mut va = vec![0f32; n as usize];
    let mut vb = vec![0f32; n as usize];
    if env.get_float_array_region(&a, 0, &mut va).is_err() || env.get_float_array_region(&b, 0, &mut vb).is_err() {
        return;
    }
    crate::dsp::mix_fade(&mut va, &vb, channels.max(1) as u32, pos.max(0) as u64, len.max(1) as u64);
    let _ = env.set_float_array_region(&a, 0, &va);
}

// ===========================================================================
// Skiny – stejný validátor jako nástroj skin-check
// ===========================================================================

/// Ověří ZIP a rozbalí ho do `dir` (neexistující složka). Vrací JSON
/// `{"ok":true,"manifest":{…},…}` nebo `{"ok":false,"code":…,"message":…,"file":…}`.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeSkinInstall<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    zip: JByteArray<'l>,
    dir: JString<'l>,
) -> jstring {
    let dir = jstr(&mut env, &dir);
    let bytes = env.convert_byte_array(&zip).unwrap_or_default();
    let result = catch_unwind(AssertUnwindSafe(|| {
        match crate::skin::read_zip(&bytes, crate::skin::Options::default()) {
            Ok(pkg) => match crate::skin::write_to(std::path::Path::new(&dir), &pkg) {
                Ok(()) => crate::skin::summary_json(&pkg),
                Err(e) => serde_json::json!({"ok": false, "code": "io", "message": format!("skin nelze uložit: {e}")}),
            },
            Err(r) => r.to_json(),
        }
    }))
    .unwrap_or_else(|_| serde_json::json!({"ok": false, "code": "panic", "message": "validátor selhal"}));
    return_json(&mut env, Ok(result))
}

/// Ověří manifest nainstalovaného skinu (seznam skinů). Stejný JSON jako výše.
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeSkinManifest<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    json: JString<'l>,
    builtin: jboolean,
) -> jstring {
    let text = jstr(&mut env, &json);
    let opts = crate::skin::Options { allow_reserved_id: builtin != 0 };
    let r = match crate::skin::parse_manifest(text.as_bytes(), opts) {
        Ok(m) => serde_json::json!({"ok": true, "manifest": m.to_json()}),
        Err(e) => e.to_json(),
    };
    return_json(&mut env, Ok(r))
}

// ===========================================================================
// Měřič úrovně pro skiny (--level, --bass, --mid, --treble)
// ===========================================================================

use crate::meter::Meter;

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeMeterNew<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    rate: jint,
    channels: jint,
) -> JLong {
    Box::into_raw(Box::new(Mutex::new(Meter::new(rate.max(1) as u32, channels.max(1) as u32)))) as JLong
}

#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeMeterFree<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
) {
    if handle != 0 {
        // SAFETY: handle vznikl v nativeMeterNew a po nativeMeterFree se nepoužívá.
        drop(unsafe { Box::from_raw(handle as *mut Mutex<Meter>) });
    }
}

/// Změří prvních `n` vzorků a zapíše [level, bass, mid, treble] do `out` (délka ≥ 4).
#[no_mangle]
pub extern "system" fn Java_cz_osp_player_core_NativeCore_nativeMeterProcess<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: JLong,
    buf: JFloatArray<'l>,
    n: jint,
    out: JFloatArray<'l>,
) {
    if handle == 0 || n <= 0 {
        return;
    }
    // SAFETY: viz nativeMeterFree.
    let meter = unsafe { &*(handle as *const Mutex<Meter>) };
    let mut v = vec![0f32; n as usize];
    if env.get_float_array_region(&buf, 0, &mut v).is_err() {
        return;
    }
    let Ok(mut m) = meter.lock() else { return };
    let r = m.process(&v);
    let _ = env.set_float_array_region(&out, 0, &r);
}
