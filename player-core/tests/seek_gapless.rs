use std::fs::File;
use std::path::PathBuf;

use oldschool_core::decoder::Decoder;

fn fx(name: &str) -> File {
    File::open(PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../tests/fixtures").join(name)).unwrap()
}

fn ext(name: &str) -> &str {
    name.rsplit('.').next().unwrap()
}

fn decode(name: &str) -> (Vec<f32>, u32) {
    let mut d = Decoder::open(fx(name), Some(ext(name))).unwrap();
    let ch = d.info().channels;
    let mut out = Vec::new();
    let mut buf = vec![0f32; 4096];
    loop {
        let n = d.read(&mut buf).unwrap();
        if n == 0 {
            break;
        }
        out.extend_from_slice(&buf[..n]);
    }
    (out, ch)
}

#[test]
fn flac_seek_is_sample_exact() {
    let (full, ch) = decode("sine660_48k_mono24.flac");
    for target in [0u64, 1, 4095, 4096, 30_000, 71_999] {
        let mut d = Decoder::open(fx("sine660_48k_mono24.flac"), Some("flac")).unwrap();
        assert_eq!(d.seek(target).unwrap(), target);
        let mut rest = Vec::new();
        let mut buf = vec![0f32; 1000];
        loop {
            let n = d.read(&mut buf).unwrap();
            if n == 0 {
                break;
            }
            rest.extend_from_slice(&buf[..n]);
        }
        let from = target as usize * ch as usize;
        assert_eq!(rest.len(), full.len() - from, "délka po seeku na {target}");
        assert_eq!(&rest[..], &full[from..], "obsah po seeku na {target} je shodný se souvislým dekódováním");
    }
}

#[test]
fn seek_past_end_clamps_and_ends() {
    let mut d = Decoder::open(fx("sine660_48k_mono24.flac"), Some("flac")).unwrap();
    assert_eq!(d.seek(10_000_000).unwrap(), 72_000);
    let mut buf = vec![0f32; 1000];
    assert_eq!(d.read(&mut buf).unwrap(), 0);
}

#[test]
fn mp3_seek_lands_close_and_keeps_length() {
    let (full, ch) = decode("sine440_44k1_stereo.mp3");
    let total = full.len() as u64 / ch as u64;
    let mut d = Decoder::open(fx("sine440_44k1_stereo.mp3"), Some("mp3")).unwrap();
    let target = 50_000;
    d.seek(target).unwrap();
    let mut n_rest = 0u64;
    let mut buf = vec![0f32; 4096];
    loop {
        let n = d.read(&mut buf).unwrap();
        if n == 0 {
            break;
        }
        n_rest += n as u64;
    }
    let got = total - n_rest / ch as u64;
    assert!((got as i64 - target as i64).abs() <= 1, "MP3 seek na {target}, skutečně {got}");
}

/// Dělený signál: souvislý tón rozříznutý v nezarovnaném místě. Bez mezery musí
/// části dát dohromady přesně původní délku a na spoji nesmí být skok ani ticho.
fn assert_gapless(a: &str, b: &str, max_step: f32) {
    let (pa, ch) = decode(a);
    let (pb, _) = decode(b);
    let frames = (pa.len() + pb.len()) / ch as usize;
    assert_eq!(frames, 132_300, "{a} + {b}: součet délek = 3 s při 44,1 kHz");
    let joined: Vec<f32> = pa.iter().chain(pb.iter()).step_by(ch as usize).copied().collect();
    let seam = pa.len() / ch as usize;
    // Největší krok mezi sousedními vzorky v okolí spoje vs. jinde v signálu.
    let step = |i: usize| (joined[i] - joined[i - 1]).abs();
    let at_seam = (seam - 3..seam + 3).map(step).fold(0f32, f32::max);
    let typical = (1000..seam - 1000).map(step).fold(0f32, f32::max);
    assert!(at_seam <= typical * max_step, "{a}/{b}: skok na spoji {at_seam} vs. běžně {typical}");
    let silent = (seam - 50..seam + 50).filter(|&i| joined[i].abs() < 1e-4).count();
    assert!(silent < 4, "{a}/{b}: ticho na spoji ({silent} vzorků)");
}

#[test]
fn flac_split_signal_is_gapless() {
    assert_gapless("gapless/part1.flac", "gapless/part2.flac", 1.05);
}

#[test]
fn mp3_split_signal_is_gapless_with_lame_tag() {
    // MP3 je ztrátové a každá část je zakódovaná zvlášť, takže okraje mají drobný artefakt
    // (naměřeno ~2,4× běžného kroku). Chybějící nebo přebývající kus signálu by dal skok
    // až ~46× (plná amplituda) a nesouhlasila by délka – to test odhalí.
    assert_gapless("gapless/part1.mp3", "gapless/part2.mp3", 4.0);
}
