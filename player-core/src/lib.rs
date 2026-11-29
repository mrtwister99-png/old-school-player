//! Old School Player – přehrávací jádro.
//!
//! Jádro vlastní dekódování (a později DSP). Nezná Android Activity, WebView,
//! CSS ani aktivní skin. Na Androidu se volá přes JNI z `cz.osp.player.core.NativeCore`.

pub mod decoder;
pub mod dsp;
pub mod library;
pub mod lyrics;
pub mod meter;
pub mod skin;

#[cfg(target_os = "android")]
mod jni_api;

pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

/// Malé volání pro ověření propojení Kotlin → Rust → Kotlin.
pub fn hello(name: &str) -> String {
    format!("player-core {CORE_VERSION} zdraví {name}")
}
