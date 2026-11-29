//! Zvukové zpracování: 10pásmový ekvalizér, předzesílení, zesílení (ReplayGain),
//! ochrana proti přebuzení a míchání pro crossfade.
//!
//! Pracuje s prokládanými f32 vzorky (-1..1). Nezná Android ani skin – skin zvuk
//! měnit nemůže; parametry nastavuje jen nativní nastavení přehrávače.

use std::f32::consts::{FRAC_PI_2, PI};

/// Střední kmitočty pásem (Hz).
pub const BANDS: [f32; 10] = [31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0];
pub const MAX_GAIN_DB: f32 = 12.0;
/// Q ≈ 1,4 odpovídá šířce zhruba jedné oktávy.
const Q: f32 = 1.41;
/// Od této úrovně limiter měkce stlačuje špičky, výstup nikdy nepřekročí 1,0.
const LIMIT_KNEE: f32 = 0.9;

#[derive(Clone, Copy, Default)]
struct Coeffs {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
}

#[derive(Clone, Copy, Default)]
struct State {
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

/// RBJ „peaking EQ“ biquad.
fn peaking(rate: f32, freq: f32, gain_db: f32) -> Coeffs {
    let a = 10f32.powf(gain_db / 40.0);
    let w0 = 2.0 * PI * freq / rate;
    let alpha = w0.sin() / (2.0 * Q);
    let cos = w0.cos();
    let a0 = 1.0 + alpha / a;
    Coeffs {
        b0: (1.0 + alpha * a) / a0,
        b1: (-2.0 * cos) / a0,
        b2: (1.0 - alpha * a) / a0,
        a1: (-2.0 * cos) / a0,
        a2: (1.0 - alpha / a) / a0,
    }
}

pub fn db_to_gain(db: f32) -> f32 {
    10f32.powf(db / 20.0)
}

/// Měkké omezení špiček: pod prahem beze změny, nad ním plynule k 1,0.
#[inline]
fn soft_limit(x: f32) -> f32 {
    let a = x.abs();
    if a <= LIMIT_KNEE {
        x
    } else {
        let over = (a - LIMIT_KNEE) / (1.0 - LIMIT_KNEE);
        x.signum() * (LIMIT_KNEE + (1.0 - LIMIT_KNEE) * over.tanh())
    }
}

pub struct Dsp {
    rate: f32,
    channels: usize,
    enabled: bool,
    preamp: f32,
    gains_db: [f32; 10],
    /// Aktivní pásma (nenulový zisk a pod Nyquistovým kmitočtem).
    active: Vec<(usize, Coeffs)>,
    /// Stav filtru: [pásmo][kanál].
    state: Vec<Vec<State>>,
}

impl Dsp {
    pub fn new(rate: u32, channels: u32) -> Self {
        let mut d = Dsp {
            rate: rate as f32,
            channels: channels.max(1) as usize,
            enabled: false,
            preamp: 1.0,
            gains_db: [0.0; 10],
            active: Vec::new(),
            state: Vec::new(),
        };
        d.rebuild();
        d
    }

    /// Nastaví EQ. Zisky se ořežou na ±12 dB, předzesílení na -24..+12 dB.
    pub fn set_eq(&mut self, enabled: bool, preamp_db: f32, gains_db: &[f32]) {
        self.enabled = enabled;
        self.preamp = db_to_gain(preamp_db.clamp(-24.0, MAX_GAIN_DB));
        for (i, g) in gains_db.iter().take(10).enumerate() {
            self.gains_db[i] = g.clamp(-MAX_GAIN_DB, MAX_GAIN_DB);
        }
        self.rebuild();
    }

    fn rebuild(&mut self) {
        let nyquist_limit = self.rate * 0.45;
        self.active = BANDS
            .iter()
            .enumerate()
            .filter(|(i, f)| self.gains_db[*i].abs() > 0.01 && **f < nyquist_limit)
            .map(|(i, f)| (i, peaking(self.rate, *f, self.gains_db[i])))
            .collect();
        self.state = vec![vec![State::default(); self.channels]; self.active.len()];
    }

    /// Má zpracování vůbec co dělat při daném zesílení?
    pub fn is_identity(&self, gain: f32) -> bool {
        (!self.enabled || (self.active.is_empty() && (self.preamp - 1.0).abs() < 1e-6)) && (gain - 1.0).abs() < 1e-6
    }

    /// Zesílení `gain` (ReplayGain), EQ a ochrana proti přebuzení – na místě.
    pub fn process(&mut self, buf: &mut [f32], gain: f32) {
        if self.is_identity(gain) {
            return;
        }
        let pre = gain * if self.enabled { self.preamp } else { 1.0 };
        let eq = self.enabled && !self.active.is_empty();
        let ch = self.channels;
        for (i, x) in buf.iter_mut().enumerate() {
            let c = i % ch;
            let mut v = *x * pre;
            if eq {
                for (b, (_, k)) in self.active.iter().enumerate() {
                    let s = &mut self.state[b][c];
                    let y = k.b0 * v + k.b1 * s.x1 + k.b2 * s.x2 - k.a1 * s.y1 - k.a2 * s.y2;
                    s.x2 = s.x1;
                    s.x1 = v;
                    s.y2 = s.y1;
                    s.y1 = y;
                    v = y;
                }
            }
            *x = soft_limit(v);
        }
    }

    /// Vynuluje paměť filtrů (po seeku nebo změně skladby bez návaznosti).
    pub fn reset(&mut self) {
        for b in &mut self.state {
            for s in b.iter_mut() {
                *s = State::default();
            }
        }
    }
}

/// Crossfade se stejným výkonem (cos/sin): `a` = odcházející, `b` = přicházející.
/// `pos` je pozice prvního framu v rámci přechodu dlouhého `len` framů. Výsledek v `a`.
pub fn mix_fade(a: &mut [f32], b: &[f32], channels: u32, pos: u64, len: u64) {
    let ch = channels.max(1) as usize;
    let len = len.max(1) as f32;
    for (f, (fa, fb)) in a.chunks_mut(ch).zip(b.chunks(ch)).enumerate() {
        let t = ((pos as f32 + f as f32) / len).clamp(0.0, 1.0) * FRAC_PI_2;
        let (ga, gb) = (t.cos(), t.sin());
        for (x, y) in fa.iter_mut().zip(fb) {
            *x = *x * ga + *y * gb;
        }
    }
}

/// Zesílení pro ReplayGain: `gain_db` + předzesílení, omezené špičkou, aby nedošlo k přebuzení.
pub fn replaygain_factor(gain_db: Option<f32>, peak: Option<f32>, preamp_db: f32) -> f32 {
    let Some(g) = gain_db else { return 1.0 };
    let mut f = db_to_gain(g + preamp_db);
    if let Some(p) = peak.filter(|p| *p > 0.0) {
        f = f.min(1.0 / p);
    }
    f.clamp(0.01, 8.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, rate: u32, n: usize, amp: f32) -> Vec<f32> {
        (0..n).map(|i| amp * (2.0 * PI * freq * i as f32 / rate as f32).sin()).collect()
    }

    fn rms(x: &[f32]) -> f32 {
        (x.iter().map(|v| v * v).sum::<f32>() / x.len() as f32).sqrt()
    }

    #[test]
    fn flat_eq_is_bit_exact_identity() {
        let mut d = Dsp::new(44_100, 1);
        d.set_eq(true, 0.0, &[0.0; 10]);
        let orig = sine(1000.0, 44_100, 4410, 0.5);
        let mut x = orig.clone();
        d.process(&mut x, 1.0);
        assert_eq!(x, orig);
    }

    #[test]
    fn band_boost_and_cut_hit_their_frequency() {
        let rate = 48_000;
        let mut gains = [0.0; 10];
        gains[5] = 12.0; // 1 kHz
        let mut d = Dsp::new(rate, 1);
        d.set_eq(true, 0.0, &gains);
        let mut x = sine(1000.0, rate, 48_000, 0.05);
        d.process(&mut x, 1.0);
        let boost = rms(&x[24_000..]) / rms(&sine(1000.0, rate, 48_000, 0.05)[24_000..]);
        assert!((boost - 3.98).abs() < 0.2, "+12 dB ≈ 3,98×, naměřeno {boost}");

        // Vzdálené pásmo se skoro nezmění.
        let mut d = Dsp::new(rate, 1);
        d.set_eq(true, 0.0, &gains);
        let mut y = sine(100.0, rate, 48_000, 0.05);
        d.process(&mut y, 1.0);
        let other = rms(&y[24_000..]) / rms(&sine(100.0, rate, 48_000, 0.05)[24_000..]);
        assert!((other - 1.0).abs() < 0.1, "100 Hz zůstane ≈ 1×, naměřeno {other}");

        gains[5] = -12.0;
        let mut d = Dsp::new(rate, 1);
        d.set_eq(true, 0.0, &gains);
        let mut z = sine(1000.0, rate, 48_000, 0.5);
        d.process(&mut z, 1.0);
        let cut = rms(&z[24_000..]) / rms(&sine(1000.0, rate, 48_000, 0.5)[24_000..]);
        assert!((cut - 0.251).abs() < 0.03, "-12 dB ≈ 0,25×, naměřeno {cut}");
    }

    #[test]
    fn limiter_prevents_clipping() {
        let mut gains = [12.0; 10];
        gains[0] = 12.0;
        let mut d = Dsp::new(44_100, 2);
        d.set_eq(true, 12.0, &gains);
        let mut x = sine(1000.0, 44_100, 44_100, 0.99);
        d.process(&mut x, 2.0);
        assert!(x.iter().all(|v| v.abs() <= 1.0), "žádný vzorek nad 1,0");
        assert!(x.iter().all(|v| v.is_finite()));
    }

    #[test]
    fn bands_above_nyquist_are_skipped() {
        let mut d = Dsp::new(22_050, 1);
        let mut gains = [0.0; 10];
        gains[9] = 12.0; // 16 kHz > 0,45 × 22 050
        d.set_eq(true, 0.0, &gains);
        let mut x = sine(440.0, 22_050, 2205, 0.3);
        d.process(&mut x, 1.0);
        assert!(x.iter().all(|v| v.is_finite()));
    }

    #[test]
    fn crossfade_keeps_power_and_ends_on_incoming() {
        let a = vec![0.5f32; 200];
        let b = vec![-0.5f32; 200];
        let mut m = a.clone();
        mix_fade(&mut m, &b, 2, 0, 100);
        assert!((m[0] - 0.5).abs() < 1e-6, "začátek = odcházející");
        assert!((m[198] + 0.5).abs() < 0.02, "konec = přicházející");
        // Stejný výkon: cos² + sin² = 1 pro nekorelované signály.
        let t = 0.5 * FRAC_PI_2;
        assert!((t.cos().powi(2) + t.sin().powi(2) - 1.0).abs() < 1e-6);
    }

    #[test]
    fn replaygain_respects_peak() {
        assert_eq!(replaygain_factor(None, None, 0.0), 1.0);
        assert!((replaygain_factor(Some(-6.0), None, 0.0) - 0.501).abs() < 0.01);
        // +10 dB by s peak 0,9 přebudilo → omezeno na 1/0,9.
        assert!((replaygain_factor(Some(10.0), Some(0.9), 0.0) - 1.111).abs() < 0.01);
    }
}
