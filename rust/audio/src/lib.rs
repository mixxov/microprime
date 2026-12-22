//! MicroPrime — аудио-ядро.
//!
//! Отвечает за:
//! * декодирование файлов (mp3/m4a/wav/ogg/flac/aac) через symphonia,
//! * ресемплинг до единой выходной частоты,
//! * DSP: громкость 1-500%, басбуст, компрессор, мягкий лимитер,
//! * подготовку PCM для Android AudioTrack,
//! * обработку PCM с микрофона (мониторинг «как слышат другие»).

pub mod decoder;
pub mod dsp;
pub mod jni_bridge;
pub mod resampler;

use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Mutex;

use dsp::Dsp;
use resampler::SincResampler;

/// Фиксированная выходная частота для AudioTrack.
pub const OUTPUT_SAMPLE_RATE: u32 = 44_100;

/// Состояние проигрывателя.
pub struct Player {
    inner: Mutex<PlayerInner>,
    playlist: Mutex<Vec<String>>,
    current: AtomicI32,
    playing: AtomicBool,
    position: AtomicI32,
    volume_percent: AtomicI32,
    bass_enabled: AtomicBool,
    bass_strength: AtomicI32,
}

struct PlayerInner {
    /// Сэмплы текущего трека (стерео f32, уже ресемплировано).
    samples: Vec<f32>,
    sample_rate: u32,
    /// Позиция в сэмплах.
    cursor: usize,
    dsp: Dsp,
}

impl Player {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(PlayerInner {
                samples: Vec::new(),
                sample_rate: OUTPUT_SAMPLE_RATE,
                cursor: 0,
                dsp: Dsp::new(OUTPUT_SAMPLE_RATE),
            }),
            playlist: Mutex::new(Vec::new()),
            current: AtomicI32::new(-1),
            playing: AtomicBool::new(false),
            position: AtomicI32::new(0),
            volume_percent: AtomicI32::new(100),
            bass_enabled: AtomicBool::new(false),
            bass_strength: AtomicI32::new(50),
        }
    }

    pub fn set_playlist(&self, paths: Vec<String>) {
        *self.playlist.lock().unwrap() = paths;
    }

    pub fn playlist_len(&self) -> i32 {
        self.playlist.lock().unwrap().len() as i32
    }

    pub fn current_index(&self) -> i32 {
        self.current.load(Ordering::Relaxed)
    }

    pub fn set_volume_percent(&self, percent: i32) {
        let p = percent.clamp(1, dsp::MAX_VOLUME_PERCENT);
        self.volume_percent.store(p, Ordering::Relaxed);
        if let Ok(mut inner) = self.inner.lock() {
            inner.dsp.set_volume_percent(p);
        }
    }

    pub fn volume_percent(&self) -> i32 {
        self.volume_percent.load(Ordering::Relaxed)
    }

    pub fn set_bass_boost(&self, enabled: bool, strength: i32) {
        self.bass_enabled.store(enabled, Ordering::Relaxed);
        self.bass_strength.store(strength.clamp(0, 100), Ordering::Relaxed);
        if let Ok(mut inner) = self.inner.lock() {
            inner.dsp.set_bass_boost(enabled, strength);
        }
    }

    pub fn is_bass_enabled(&self) -> bool {
        self.bass_enabled.load(Ordering::Relaxed)
    }

    pub fn is_playing(&self) -> bool {
        self.playing.load(Ordering::Relaxed)
    }

    pub fn set_playing(&self, playing: bool) {
        self.playing.store(playing, Ordering::Relaxed);
    }

    /// Загружает трек по индексу и декодирует его целиком в память.
    pub fn load_track(&self, index: i32) -> Result<(), String> {
        let paths = self.playlist.lock().unwrap().clone();
        if index < 0 || index as usize >= paths.len() {
            return Err(format!("index out of range: {index}"));
        }
        let path = paths[index as usize].clone();

        let decoded =
            decoder::decode_file(std::path::Path::new(&path)).map_err(|e| format!("decode failed: {e}"))?;

        // Ресемплинг в фиксированную выходную частоту.
        let samples = if decoded.sample_rate == OUTPUT_SAMPLE_RATE {
            decoded.samples
        } else {
            let mut rs = SincResampler::new(decoded.sample_rate, OUTPUT_SAMPLE_RATE, 2);
            let estimated = (decoded.samples.len() as u64 * OUTPUT_SAMPLE_RATE as u64
                / decoded.sample_rate.max(1) as u64) as usize
                + 8192;
            let mut out = vec![0f32; estimated];
            let n = rs.process(&decoded.samples, &mut out);
            out.truncate(n * 2);
            out
        };

        let mut inner = self.inner.lock().unwrap();
        inner.samples = samples;
        inner.sample_rate = OUTPUT_SAMPLE_RATE;
        inner.cursor = 0;
        inner.dsp = Dsp::new(OUTPUT_SAMPLE_RATE);
        inner.dsp.set_volume_percent(self.volume_percent());
        inner.dsp.set_bass_boost(
            self.bass_enabled.load(Ordering::Relaxed),
            self.bass_strength.load(Ordering::Relaxed),
        );
        drop(inner);

        self.current.store(index, Ordering::Relaxed);
        self.position.store(0, Ordering::Relaxed);
        Ok(())
    }

    /// Возвращает следующий блок PCM (i16, стерео) для AudioTrack.
    /// `frames` — количество фреймов. Пустой буфер = конец трека.
    pub fn read_pcm(&self, frames: usize) -> Vec<i16> {
        let mut inner = match self.inner.lock() {
            Ok(i) => i,
            Err(_) => return Vec::new(),
        };

        let channels = 2usize;
        let total_frames = inner.samples.len() / channels;
        if inner.cursor >= total_frames {
            return Vec::new();
        }

        let avail = total_frames - inner.cursor;
        let n = frames.min(avail);

        let mut f32_buf: Vec<f32> =
            inner.samples[inner.cursor * channels..(inner.cursor + n) * channels].to_vec();
        inner.dsp.process_buffer(&mut f32_buf);

        inner.cursor += n;
        let secs = inner.cursor as f32 / inner.sample_rate as f32;
        self.position.store((secs * 1000.0) as i32, Ordering::Relaxed);

        let mut out = Vec::with_capacity(f32_buf.len());
        for s in f32_buf {
            let clamped = s.clamp(-1.0, 1.0);
            out.push((clamped * 32767.0) as i16);
        }
        out
    }

    pub fn position_ms(&self) -> i32 {
        self.position.load(Ordering::Relaxed)
    }

    pub fn duration_ms(&self) -> i32 {
        let inner = match self.inner.lock() {
            Ok(i) => i,
            Err(_) => return 0,
        };
        let frames = inner.samples.len() / 2;
        ((frames as f64 / inner.sample_rate as f64) * 1000.0) as i32
    }

    /// Перемотка к позиции в секундах.
    pub fn seek_seconds(&self, seconds: f32) {
        if let Ok(mut inner) = self.inner.lock() {
            let target = (seconds.max(0.0) * inner.sample_rate as f32) as usize;
            let total = inner.samples.len() / 2;
            inner.cursor = target.min(total.saturating_sub(1));
            self.position.store(
                ((inner.cursor as f64 / inner.sample_rate as f64) * 1000.0) as i32,
                Ordering::Relaxed,
            );
        }
    }

    /// Обрабатывает PCM с микрофона: применяет гейн + басбуст + лимитер.
    /// Используется для мониторинга «как слышат другие».
    ///
    /// Компрессор здесь отключён: для мониторинга важна честность сигнала,
    /// а не «продавливание» громкости.
    pub fn process_mic_pcm(&self, input: &[i16]) -> Vec<i16> {
        let mut dsp = Dsp::new(44_100);
        dsp.set_compressor_enabled(false);
        dsp.set_volume_percent(self.volume_percent());
        dsp.set_bass_boost(
            self.bass_enabled.load(Ordering::Relaxed),
            self.bass_strength.load(Ordering::Relaxed),
        );

        let mut buf: Vec<f32> = input.iter().map(|&s| s as f32 / 32767.0).collect();
        dsp.process_buffer(&mut buf);
        buf.into_iter()
            .map(|s| (s.clamp(-1.0, 1.0) * 32767.0) as i16)
            .collect()
    }
}

impl Default for Player {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn player_defaults() {
        let p = Player::new();
        assert_eq!(p.volume_percent(), 100);
        assert!(!p.is_bass_enabled());
        assert_eq!(p.current_index(), -1);
    }

    #[test]
    fn empty_playlist_load_fails() {
        let p = Player::new();
        assert!(p.load_track(0).is_err());
    }

    #[test]
    fn mic_pcm_processing_does_not_crash() {
        let p = Player::new();
        p.set_volume_percent(200);
        let input: Vec<i16> = (0..256).map(|i| (i as f32 * 100.0) as i16).collect();
        let out = p.process_mic_pcm(&input);
        assert_eq!(out.len(), input.len());
    }
}
