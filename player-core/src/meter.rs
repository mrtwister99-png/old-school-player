//! Měřič úrovně pro skiny: `--level`, `--bass`, `--mid`, `--treble` ze skutečného PCM.
//!
//! Vstupem jsou prokládané vzorky přesně tak, jak jdou do zvukového výstupu (po EQ a zesílení).
//! Výstupem jsou čtyři hodnoty 0–1 po každém bloku. Žádná náhoda, žádný časovač – když nic
//! nehraje, neměří se nic a skin dostane nuly (pokles řeší [Meter::decay]).
//!
//! Balistika podobná VU metru: rychlý náběh (~10 ms) a pomalejší pokles (~300 ms), aby metr
//! při tichu plynule klesl a po pauze se ustálil. Úroveň je RMS v dBFS převedená lineárně
//! z rozsahu −60…0 dB na 0…1. Pásma: dolní propust 250 Hz (basy), horní propust 4 kHz (výšky),
//! střed = pásmová propust 250 Hz–4 kHz. `--beat` záměrně není (viz docs/SKINS.md).

use std::f32::consts::PI;

const FLOOR_DB: f32 = -60.0;
const ATTACK_MS: f32 = 10.0;
const RELEASE_MS: f32 = 300.0;
const BASS_HZ: f32 = 250.0;
const TREBLE_HZ: f32 = 4000.0;

#[derive(Clone, Copy, Default)]
struct OnePole {
    a: f32,
    z: f32,
}

impl OnePole {
    fn lowpass(rate: f32, hz: f32) -> Self {
        OnePole { a: 1.0 - (-2.0 * PI * hz / rate).exp(), z: 0.0 }
    }
    #[inline]
    fn lp(&mut self, x: f32) -> f32 {
        self.z += self.a * (x - self.z);
        self.z
    }
}

/// Dva póly za sebou = strmější filtr (12 dB/okt.), stačí pro hrubé rozdělení pásem.
#[derive(Clone, Copy, Default)]
struct Lp2(OnePole, OnePole);

impl Lp2 {
    fn new(rate: f32, hz: f32) -> Self {
        Lp2(OnePole::lowpass(rate, hz), OnePole::lowpass(rate, hz))
    }
    #[inline]
    fn run(&mut self, x: f32) -> f32 {
        let y = self.0.lp(x);
        self.1.lp(y)
    }
}

pub struct Meter {
    rate: f32,
    channels: usize,
    bass: Lp2,
    below_treble: Lp2,
    /// Vyhlazené hodnoty [level, bass, mid, treble].
    value: [f32; 4],
}

fn db_to_unit(rms: f32) -> f32 {
    if rms <= 1e-9 {
        return 0.0;
    }
    let db = 20.0 * rms.log10();
    ((db - FLOOR_DB) / -FLOOR_DB).clamp(0.0, 1.0)
}

impl Meter {
    pub fn new(rate: u32, channels: u32) -> Self {
        let r = rate.max(1) as f32;
        Meter {
            rate: r,
            channels: channels.max(1) as usize,
            bass: Lp2::new(r, BASS_HZ),
            below_treble: Lp2::new(r, TREBLE_HZ),
            value: [0.0; 4],
        }
    }

    fn smooth(&mut self, target: [f32; 4], frames: usize) {
        let dt_ms = frames as f32 * 1000.0 / self.rate;
        for (v, t) in self.value.iter_mut().zip(target) {
            let tau = if t > *v { ATTACK_MS } else { RELEASE_MS };
            let k = 1.0 - (-dt_ms / tau).exp();
            *v += (t - *v) * k;
        }
    }

    /// Změří blok prokládaných vzorků a vrátí vyhlazené [level, bass, mid, treble].
    pub fn process(&mut self, buf: &[f32]) -> [f32; 4] {
        let ch = self.channels;
        let frames = buf.len() / ch;
        if frames == 0 {
            return self.value;
        }
        let (mut all, mut lo, mut mid, mut hi) = (0f64, 0f64, 0f64, 0f64);
        for f in buf.chunks_exact(ch) {
            let x = f.iter().sum::<f32>() / ch as f32; // mono součet
            let b = self.bass.run(x);
            let below = self.below_treble.run(x);
            let t = x - below; // horní propust = signál − dolní propust 4 kHz
            let m = below - b; // střed = (pod 4 kHz) − (pod 250 Hz)
            all += (x * x) as f64;
            lo += (b * b) as f64;
            mid += (m * m) as f64;
            hi += (t * t) as f64;
        }
        let n = frames as f64;
        let rms = |e: f64| (e / n).sqrt() as f32;
        // RMS sinusovky je 1/√2 amplitudy → +3 dB, aby plná sinusovka dala ~1,0.
        let target = [all, lo, mid, hi].map(|e| db_to_unit(rms(e) * std::f32::consts::SQRT_2));
        self.smooth(target, frames);
        self.value
    }

    /// Pokles při pauze/tichu bez vstupu (např. UI po zastavení): `ms` milisekund ticha.
    pub fn decay(&mut self, ms: f32) -> [f32; 4] {
        let frames = (ms * self.rate / 1000.0) as usize;
        self.smooth([0.0; 4], frames.max(1));
        self.value
    }

    pub fn reset(&mut self) {
        self.value = [0.0; 4];
        self.bass = Lp2::new(self.rate, BASS_HZ);
        self.below_treble = Lp2::new(self.rate, TREBLE_HZ);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, rate: u32, secs: f32, amp: f32, ch: usize) -> Vec<f32> {
        let n = (rate as f32 * secs) as usize;
        (0..n).flat_map(|i| std::iter::repeat_n(amp * (2.0 * PI * freq * i as f32 / rate as f32).sin(), ch)).collect()
    }

    /// Projede signál po 20ms blocích (jako přehrávač) a vrátí poslední hodnoty.
    fn run(m: &mut Meter, sig: &[f32], ch: usize) -> [f32; 4] {
        let block = 882 * ch;
        let mut last = [0.0; 4];
        for c in sig.chunks(block) {
            last = m.process(c);
        }
        last
    }

    #[test]
    fn silence_is_zero() {
        let mut m = Meter::new(44_100, 2);
        let v = run(&mut m, &vec![0.0; 44_100 * 2], 2);
        assert_eq!(v, [0.0; 4]);
    }

    #[test]
    fn loud_sine_reads_high_and_quiet_reads_low() {
        let mut m = Meter::new(44_100, 2);
        let loud = run(&mut m, &sine(1000.0, 44_100, 1.0, 0.9, 2), 2);
        assert!(loud[0] > 0.95, "−1 dBFS sinusovka ≈ 1,0, naměřeno {}", loud[0]);
        let mut m = Meter::new(44_100, 2);
        let quiet = run(&mut m, &sine(1000.0, 44_100, 1.0, 0.01, 2), 2);
        assert!((quiet[0] - 0.33).abs() < 0.03, "−40 dBFS ≈ 0,33, naměřeno {}", quiet[0]);
    }

    #[test]
    fn bands_separate_bass_mid_treble() {
        let mut m = Meter::new(48_000, 1);
        let bass = run(&mut m, &sine(60.0, 48_000, 1.0, 0.5, 1), 1);
        assert!(bass[1] > bass[3] + 0.3, "60 Hz: basy {} ≫ výšky {}", bass[1], bass[3]);
        let mut m = Meter::new(48_000, 1);
        let mid = run(&mut m, &sine(1000.0, 48_000, 1.0, 0.5, 1), 1);
        assert!(mid[2] > mid[1] && mid[2] > mid[3], "1 kHz: střed {:?}", mid);
        let mut m = Meter::new(48_000, 1);
        let treble = run(&mut m, &sine(10_000.0, 48_000, 1.0, 0.5, 1), 1);
        assert!(treble[3] > treble[1] + 0.3, "10 kHz: výšky {} ≫ basy {}", treble[3], treble[1]);
    }

    #[test]
    fn falls_in_silence_and_settles_after_pause() {
        let mut m = Meter::new(44_100, 2);
        let loud = run(&mut m, &sine(440.0, 44_100, 0.5, 0.8, 2), 2)[0];
        // 100 ms ticha: klesá, ale ne skokem (balistika).
        let after100 = run(&mut m, &vec![0.0; 4410 * 2], 2)[0];
        assert!(after100 < loud && after100 > 0.3, "pokles plynulý: {loud} → {after100}");
        // 1,5 s ticha: prakticky nula.
        let settled = run(&mut m, &vec![0.0; 44_100 * 3 / 2 * 2], 2)[0];
        assert!(settled < 0.01, "po pauze ustáleno: {settled}");
        // decay bez vstupu (pauza): také k nule.
        let mut m2 = Meter::new(44_100, 2);
        run(&mut m2, &sine(440.0, 44_100, 0.5, 0.8, 2), 2);
        assert!(m2.decay(2000.0)[0] < 0.01);
    }

    #[test]
    fn attack_is_fast() {
        let mut m = Meter::new(44_100, 1);
        let v = m.process(&sine(440.0, 44_100, 0.04, 0.8, 1)); // 40 ms
        assert!(v[0] > 0.9, "náběh do 40 ms: {}", v[0]);
    }
}
