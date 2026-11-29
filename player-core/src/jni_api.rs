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
