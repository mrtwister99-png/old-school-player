//! Dekódování jednoho zvukového souboru do prokládaného PCM (f32).
//!
//! Modul nezná Android ani UI. Dostane otevřený `File` (na Androidu vznikne
//! z deskriptoru předaného z Kotlinu) a vrací bloky PCM, explicitní konec
//! souboru nebo chybu.

use std::fmt;
use std::fs::File;

use symphonia::core::codecs::audio::{AudioDecoder, AudioDecoderOptions};
use symphonia::core::errors::Error as SymError;
use symphonia::core::formats::probe::Hint;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo, TrackType};
use symphonia::core::io::{MediaSource, MediaSourceStream};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::units::{TimeBase, Timestamp};

/// Kolik po sobě jdoucích poškozených paketů tolerujeme, než soubor vzdáme.
const MAX_CONSECUTIVE_DECODE_ERRORS: u32 = 64;

/// Skutečné parametry dekódovaného proudu (zjištěné z prvního dekódovaného bloku,
/// ne jen z hlavičky).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StreamInfo {
    pub sample_rate: u32,
    pub channels: u32,
    /// Celková délka ve framech, pokud ji kontejner zná (FLAC ano, MP3 jen s Xing/Info hlavičkou).
    pub total_frames: Option<u64>,
}

#[derive(Debug)]
pub enum DecodeError {
    /// Zdroj nejde posouvat / není to běžný soubor (např. roura od poskytovatele).
    UnsupportedSource(String),
    /// Formát nebo kodek, který neumíme.
    UnsupportedFormat(String),
    /// Soubor neobsahuje žádný zvuk.
    NoAudio,
    /// Parametry proudu se změnily uprostřed souboru (v0.1 nepodporujeme).
    StreamChanged,
    /// I/O nebo neopravitelná chyba dekodéru.
    Failed(String),
}

impl fmt::Display for DecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DecodeError::UnsupportedSource(m) => write!(f, "Nepodporovaný zdroj: {m}"),
            DecodeError::UnsupportedFormat(m) => write!(f, "Nepodporovaný formát: {m}"),
            DecodeError::NoAudio => write!(f, "Soubor neobsahuje zvukovou stopu"),
            DecodeError::StreamChanged => {
                write!(f, "Parametry zvuku se uprostřed souboru změnily (zatím nepodporováno)")
            }
            DecodeError::Failed(m) => write!(f, "Chyba dekódování: {m}"),
        }
    }
}

impl std::error::Error for DecodeError {}

pub struct Decoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn AudioDecoder>,
    track_id: u32,
    info: StreamInfo,
    pending: Vec<f32>,
    pending_pos: usize,
    ended: bool,
    time_base: Option<TimeBase>,
    /// Kolik vzorků po seeku ještě zahodit, aby pozice seděla na vzorek přesně.
    skip_samples: u64,
}

impl Decoder {
    /// Otevře soubor. `File` se tímto přesouvá do dekodéru a zavře se, až se
    /// `Decoder` zahodí (nebo hned, pokud `open` selže).
    pub fn open(file: File, extension_hint: Option<&str>) -> Result<Self, DecodeError> {
        if !file.is_seekable() {
            return Err(DecodeError::UnsupportedSource(
                "poskytovatel nedodal běžný soubor s možností posunu (např. roura nebo síťový proud)"
                    .into(),
            ));
        }

        let mss = MediaSourceStream::new(Box::new(file), Default::default());
        let mut hint = Hint::new();
        if let Some(ext) = extension_hint.filter(|e| !e.is_empty()) {
            hint.with_extension(ext);
        }

        let format = symphonia::default::get_probe()
            .probe(&hint, mss, FormatOptions::default(), MetadataOptions::default())
            .map_err(|e| match e {
                SymError::Unsupported(m) => DecodeError::UnsupportedFormat(m.into()),
                other => DecodeError::UnsupportedFormat(other.to_string()),
            })?;

        let track = format
            .default_track(TrackType::Audio)
            .or_else(|| format.first_track_known_codec(TrackType::Audio))
            .ok_or(DecodeError::NoAudio)?;
        let track_id = track.id;
        let total_frames = track.num_frames;
        let time_base = track.time_base;
        let params = track
            .codec_params
            .as_ref()
            .and_then(|p| p.audio())
            .ok_or(DecodeError::NoAudio)?
            .clone();

        let decoder = symphonia::default::get_codecs()
            .make_audio_decoder(&params, &AudioDecoderOptions::default())
            .map_err(|e| DecodeError::UnsupportedFormat(e.to_string()))?;

        let mut this = Decoder {
            format,
            decoder,
            track_id,
            info: StreamInfo { sample_rate: 0, channels: 0, total_frames },
            pending: Vec::new(),
            pending_pos: 0,
            ended: false,
            time_base,
            skip_samples: 0,
        };

        // Skutečnou frekvenci a počet kanálů vezmeme z prvního dekódovaného bloku.
        if !this.decode_next_packet()? {
            return Err(DecodeError::NoAudio);
        }
        Ok(this)
    }

    pub fn info(&self) -> StreamInfo {
        self.info
    }

    /// Přesný seek na daný frame (od začátku skladby, bez zpoždění enkodéru).
    /// Kontejner skočí před cíl, zbytek se dodekóduje a zahodí. Vrací skutečnou pozici.
    pub fn seek(&mut self, frame: u64) -> Result<u64, DecodeError> {
        let rate = self.info.sample_rate.max(1) as u64;
        let frame = match self.info.total_frames {
            Some(total) => frame.min(total),
            None => frame,
        };
        if self.info.total_frames.is_some_and(|t| frame >= t) {
            // Na konec (nebo za něj) se neseekuje – rovnou konec souboru.
            self.pending.clear();
            self.pending_pos = 0;
            self.ended = true;
            return Ok(frame);
        }
        // Seek v časové základně stopy (ne přes sekundy – zaokrouhlení by ztratilo vzorky).
        let ts = match self.time_base {
            Some(tb) => frame * tb.denom.get() as u64 / (tb.numer.get() as u64 * rate),
            None => frame,
        };
        let seeked = self
            .format
            .seek(SeekMode::Accurate, SeekTo::Timestamp { ts: Timestamp::from(ts as i64), track_id: self.track_id })
            .map_err(|e| DecodeError::Failed(format!("seek selhal: {e}")))?;
        self.decoder.reset();
        self.pending.clear();
        self.pending_pos = 0;
        self.ended = false;
        let diff_ts = (seeked.required_ts.get() - seeked.actual_ts.get()).max(0) as u64;
        let diff_frames = match self.time_base {
            Some(tb) => diff_ts * tb.numer.get() as u64 * rate / tb.denom.get() as u64,
            None => diff_ts,
        };
        self.skip_samples = diff_frames * self.info.channels.max(1) as u64;
        Ok(frame)
    }

    /// Zapíše do `out` prokládané vzorky (jen celé framy).
    /// Vrací počet zapsaných vzorků; `Ok(0)` znamená konec souboru.
    pub fn read(&mut self, out: &mut [f32]) -> Result<usize, DecodeError> {
        let ch = self.info.channels.max(1) as usize;
        let capacity = out.len() - out.len() % ch;
        if capacity == 0 {
            return Err(DecodeError::Failed("výstupní buffer je menší než jeden frame".into()));
        }
        let mut written = 0;
        while written < capacity {
            if self.pending_pos >= self.pending.len() {
                if self.ended || !self.decode_next_packet()? {
                    break;
                }
                continue;
            }
            let n = (capacity - written).min(self.pending.len() - self.pending_pos);
            out[written..written + n]
                .copy_from_slice(&self.pending[self.pending_pos..self.pending_pos + n]);
            written += n;
            self.pending_pos += n;
        }
        Ok(written)
    }

    /// Dekóduje další paket své stopy do `pending`. Vrací `false` na konci souboru.
    fn decode_next_packet(&mut self) -> Result<bool, DecodeError> {
        let mut errors = 0u32;
        loop {
            let packet = match self.format.next_packet() {
                Ok(Some(p)) => p,
                Ok(None) => {
                    self.ended = true;
                    return Ok(false);
                }
                Err(SymError::ResetRequired) => return Err(DecodeError::StreamChanged),
                Err(e) => return Err(DecodeError::Failed(e.to_string())),
            };
            if packet.track_id != self.track_id {
                continue;
            }
            match self.decoder.decode(&packet) {
                Ok(buf) => {
                    let rate = buf.spec().rate();
                    let channels = buf.spec().channels().count() as u32;
                    if self.info.sample_rate == 0 {
                        self.info.sample_rate = rate;
                        self.info.channels = channels;
                    } else if rate != self.info.sample_rate || channels != self.info.channels {
                        return Err(DecodeError::StreamChanged);
                    }
                    if buf.frames() == 0 {
                        continue;
                    }
                    buf.copy_to_vec_interleaved(&mut self.pending);
                    self.pending_pos = 0;
                    if self.skip_samples > 0 {
                        let n = (self.skip_samples as usize).min(self.pending.len());
                        self.pending_pos = n;
                        self.skip_samples -= n as u64;
                        if self.pending_pos >= self.pending.len() {
                            continue; // celý blok je před cílem seeku
                        }
                    }
                    return Ok(true);
                }
                // Poškozený paket: přeskočíme, ale ne donekonečna.
                Err(SymError::DecodeError(_)) | Err(SymError::IoError(_)) => {
                    errors += 1;
                    if errors > MAX_CONSECUTIVE_DECODE_ERRORS {
                        return Err(DecodeError::Failed("příliš mnoho poškozených paketů".into()));
                    }
                }
                Err(e) => return Err(DecodeError::Failed(e.to_string())),
            }
        }
    }
}
