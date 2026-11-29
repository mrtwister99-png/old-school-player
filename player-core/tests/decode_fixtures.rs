use std::fs::File;
use std::path::PathBuf;

use oldschool_core::decoder::{DecodeError, Decoder};

fn fixture(name: &str) -> File {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../tests/fixtures").join(name);
    File::open(&p).unwrap_or_else(|e| panic!("nelze otevřít {}: {e}", p.display()))
}

/// Dekóduje celý soubor; vrací (info, celkový počet framů, špička).
fn decode_all(name: &str, ext: &str) -> (oldschool_core::decoder::StreamInfo, u64, f32) {
    let mut d = Decoder::open(fixture(name), Some(ext)).expect("open");
    let info = d.info();
    // Schválně buffer, který není násobkem počtu kanálů.
    let mut buf = vec![0f32; 4097];
    let mut samples = 0u64;
    let mut peak = 0f32;
    loop {
        let n = d.read(&mut buf).expect("read");
        if n == 0 {
            break;
        }
        assert_eq!(n % info.channels as usize, 0, "vrací jen celé framy");
        for s in &buf[..n] {
            peak = peak.max(s.abs());
        }
        samples += n as u64;
    }
    // Po konci zůstává konec.
    assert_eq!(d.read(&mut buf).unwrap(), 0);
    (info, samples / info.channels as u64, peak)
}

#[test]
fn mp3_44k1_stereo() {
    let (info, frames, peak) = decode_all("sine440_44k1_stereo.mp3", "mp3");
    assert_eq!(info.sample_rate, 44_100);
    assert_eq!(info.channels, 2);
    // ffmpeg sine má amplitudu 0,125; upmix mono→stereo ji sníží o 3 dB.
    // 2 s ± jeden MP3 rámec kvůli enkodérovému zpoždění/paddingu.
    let expected = 2 * 44_100;
    assert!((frames as i64 - expected as i64).abs() <= 1152 * 2, "frames = {frames}");
    assert!(peak > 0.05, "skutečný signál, ne ticho (peak {peak})");
}

#[test]
fn flac_48k_mono_24bit() {
    let (info, frames, peak) = decode_all("sine660_48k_mono24.flac", "flac");
    assert_eq!(info.sample_rate, 48_000);
    assert_eq!(info.channels, 1);
    assert_eq!(info.total_frames, Some(72_000));
    assert_eq!(frames, 72_000, "FLAC je bezztrátový – přesný počet framů");
    assert!(peak > 0.05);
}

#[test]
fn garbage_is_rejected_not_panicking() {
    match Decoder::open(fixture("garbage.mp3"), Some("mp3")) {
        Err(DecodeError::UnsupportedFormat(_)) | Err(DecodeError::NoAudio) => {}
        Err(e) => panic!("neočekávaná chyba: {e}"),
        Ok(_) => panic!("text nesmí projít jako MP3"),
    }
}

#[test]
fn empty_file_is_rejected() {
    assert!(Decoder::open(fixture("empty.flac"), Some("flac")).is_err());
}

#[test]
fn hello_roundtrip() {
    assert!(oldschool_core::hello("test").contains("test"));
}
