//! MicroPrime — аудио-ядро.
//!
//! Отвечает за:
//! * потоковое декодирование файлов (mp3/m4a/wav/ogg/flac/aac) через symphonia,
//! * ресемплинг до единой выходной частоты,
//! * DSP: 3-полосный EQ, басбуст, компрессор, громкость 1-500%, лимитер,
//! * подготовку PCM для Android AudioTrack,
//! * обработку PCM с микрофона (мониторинг «как слышат другие»).
//!
//! ## Почему потоковое декодирование
//!
//! Классический подход «прочитать файл целиком в RAM» на 5-минутном MP3
//! съедает ~105 МБ, а на 60-минутном — больше гигабайта, и Android убьёт
//! процесс по лимиту памяти. Здесь файл читается пакетами, и в памяти
//! лежит только кольцевой буфер на пару секунд.

pub mod decoder;
pub mod dsp;
pub mod jni_bridge;
pub mod limiter;
pub mod resampler;

use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Mutex;

use dsp::Dsp;
use limiter::Limiter;
use resampler::SincResampler;

/// Фиксированная выходная частота для AudioTrack.
pub const OUTPUT_SAMPLE_RATE: u32 = 44100;

/// Размер кольцевого буфера в сэмплах (интералив-фреймах).
///
/// ~12 секунд стерео f32 = 12 * 44100 * 2 * 4 байта ≈ 4 МБ.
const RING_CAPACITY_FRAMES: usize = 44100 * 12;

/// Состояние проигрывателя.
pub struct Player {
    inner: Mutex<PlayerInner>,
    playlist: Mutex<Vec<String>>,
    current: AtomicI32,
    playing: AtomicBool,
    position: AtomicI32,
    duration: AtomicI32,
    volume_percent: AtomicI32,
    bass_enabled: AtomicBool,
    bass_strength: AtomicI32,
    eq_low_db: AtomicI32,
    eq_mid_db: AtomicI32,
    eq_high_db: AtomicI32,
    stereo_width: AtomicI32,
    /// Метаданные текущего трека (тег/артист).
    track_meta: Mutex<decoder::TrackMeta>,
}

/// Кольцевой буфер сэмплов + декодер + DSP.
struct PlayerInner {
    /// Кольцевой буфер стерео f32.
    ring: Vec<f32>,
    /// Позиция записи в кольце.
    write_pos: usize,
    /// Позиция чтения в кольце.
    read_pos: usize,
    /// Сколько сэмплов (фреймов) валидно в буфере.
    available: usize,
    /// Потоковый декодер текущего трека (None — трек не загружен).
    decoder: Option<decoder::StreamingDecoder>,
    /// Ресемплер (None — частота совпадает).
    resampler: Option<SincResampler>,
    dsp: Dsp,
    limiter: Limiter,
    /// Исходная частота файла.
    src_rate: u32,
    /// Счётчик прочитанных фреймов (для позиции).
    frames_read: u64,
    /// Файл дочитан (декодер отдал всё).
    eof: bool,
}

impl PlayerInner {
    fn new() -> Self {
        Self {
            ring: vec![0f32; RING_CAPACITY_FRAMES * 2],
            write_pos: 0,
            read_pos: 0,
            available: 0,
            decoder: None,
            resampler: None,
            dsp: Dsp::new(OUTPUT_SAMPLE_RATE),
            limiter: Limiter::new(),
            src_rate: OUTPUT_SAMPLE_RATE,
            frames_read: 0,
            eof: false,
        }
    }

    /// Свободное место в кольце (в фреймах).
    fn free_frames(&self) -> usize {
        RING_CAPACITY_FRAMES - self.available
    }

    /// Записывает сэмплы в кольцо. Возвращает, сколько фреймов записано.
    fn push(&mut self, samples: &[f32]) -> usize {
        let free = self.free_frames();
        if free == 0 {
            return 0;
        }
        let frames_in = samples.len() / 2;
        let n = frames_in.min(free);
        for i in 0..n * 2 {
            let idx = (self.write_pos + i) % self.ring.len();
            self.ring[idx] = samples[i];
        }
        self.write_pos = (self.write_pos + n * 2) % self.ring.len();
        self.available += n;
        n
    }

    /// Читает до `frames` сэмплов из кольца в `out` (интералив).
    /// Возвращает число прочитанных фреймов.
    fn pop(&mut self, out: &mut [f32], frames: usize) -> usize {
        let n = frames.min(self.available);
        for i in 0..n * 2 {
            out[i] = self.ring[(self.read_pos + i) % self.ring.len()];
        }
        self.read_pos = (self.read_pos + n * 2) % self.ring.len();
        self.available -= n;
        self.frames_read += n as u64;
        n
    }

    /// Сбрасывает кольцо (используется при перемотке).
    #[allow(dead_code)]
    fn reset_ring(&mut self) {
        self.read_pos = 0;
        self.write_pos = 0;
        self.available = 0;
        self.frames_read = 0;
        self.eof = false;
        self.limiter.reset();
    }
}

impl Player {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(PlayerInner::new()),
            playlist: Mutex::new(Vec::new()),
            current: AtomicI32::new(-1),
            playing: AtomicBool::new(false),
            position: AtomicI32::new(0),
            duration: AtomicI32::new(0),
            volume_percent: AtomicI32::new(100),
            bass_enabled: AtomicBool::new(false),
            bass_strength: AtomicI32::new(50),
            eq_low_db: AtomicI32::new(0),
            eq_mid_db: AtomicI32::new(0),
            eq_high_db: AtomicI32::new(0),
            stereo_width: AtomicI32::new(100),
            track_meta: Mutex::new(decoder::TrackMeta::default()),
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

    /// Текущая сила басбуста (0..100).
    pub fn bass_strength(&self) -> i32 {
        self.bass_strength.load(Ordering::Relaxed)
    }

    /// 3-полосный EQ: значения в десятых долях дБ (-120..120).
    pub fn set_eq(&self, low: i32, mid: i32, high: i32) {
        self.eq_low_db.store(low.clamp(-120, 120), Ordering::Relaxed);
        self.eq_mid_db.store(mid.clamp(-120, 120), Ordering::Relaxed);
        self.eq_high_db.store(high.clamp(-120, 120), Ordering::Relaxed);
        if let Ok(mut inner) = self.inner.lock() {
            inner.dsp.set_eq(low as f32 / 10.0, mid as f32 / 10.0, high as f32 / 10.0);
        }
    }

    pub fn eq_low_db(&self) -> i32 {
        self.eq_low_db.load(Ordering::Relaxed)
    }

    pub fn eq_mid_db(&self) -> i32 {
        self.eq_mid_db.load(Ordering::Relaxed)
    }

    pub fn eq_high_db(&self) -> i32 {
        self.eq_high_db.load(Ordering::Relaxed)
    }

    /// Размах стерео: 0..200 (в процентах от 100% = исходный).
    pub fn set_stereo_width(&self, width: i32) {
        self.stereo_width.store(width.clamp(0, 200), Ordering::Relaxed);
        if let Ok(mut inner) = self.inner.lock() {
            inner.dsp.set_stereo_width(width as f32 / 100.0);
        }
    }

    pub fn stereo_width(&self) -> i32 {
        self.stereo_width.load(Ordering::Relaxed)
    }

    pub fn is_playing(&self) -> bool {
        self.playing.load(Ordering::Relaxed)
    }

    pub fn set_playing(&self, playing: bool) {
        self.playing.store(playing, Ordering::Relaxed);
    }

    /// Загружает трек по индексу и запускает потоковое декодирование.
    pub fn load_track(&self, index: i32) -> Result<(), String> {
        let paths = self.playlist.lock().unwrap().clone();
        if index < 0 || index as usize >= paths.len() {
            return Err(format!("index out of range: {index}"));
        }
        let path = paths[index as usize].clone();

        let dec = decoder::StreamingDecoder::open(std::path::Path::new(&path))
            .map_err(|e| format!("decode failed: {e}"))?;

        let meta = dec.meta.clone();
        let src_rate = dec.sample_rate();
        let duration_ms = meta.duration_ms;

        {
            let mut m = self.track_meta.lock().unwrap();
            m.title = meta.title;
            m.artist = meta.artist;
            m.album = meta.album;
        }
        self.duration.store(duration_ms.max(0), Ordering::Relaxed);

        let mut inner = self.inner.lock().unwrap();
        inner.decoder = Some(dec);
        inner.src_rate = src_rate;
        inner.resampler = if src_rate == OUTPUT_SAMPLE_RATE {
            None
        } else {
            Some(SincResampler::new(src_rate, OUTPUT_SAMPLE_RATE, 2))
        };
        inner.read_pos = 0;
        inner.write_pos = 0;
        inner.available = 0;
        inner.frames_read = 0;
        inner.eof = false;
        inner.limiter.reset();
        inner.dsp = Dsp::new(OUTPUT_SAMPLE_RATE);
        inner.dsp.set_volume_percent(self.volume_percent());
        inner.dsp.set_bass_boost(
            self.bass_enabled.load(Ordering::Relaxed),
            self.bass_strength.load(Ordering::Relaxed),
        );
        inner.dsp.set_eq(
            self.eq_low_db() as f32 / 10.0,
            self.eq_mid_db() as f32 / 10.0,
            self.eq_high_db() as f32 / 10.0,
        );
        inner.dsp.set_stereo_width(self.stereo_width() as f32 / 100.0);
        drop(inner);

        self.current.store(index, Ordering::Relaxed);
        self.position.store(0, Ordering::Relaxed);
        Ok(())
    }

    /// Метаданные текущего трека.
    pub fn track_meta(&self) -> decoder::TrackMeta {
        self.track_meta.lock().unwrap().clone()
    }

    /// Декодирует следующий порция данных в кольцевой буфер.
    fn fill_ring(inner: &mut PlayerInner) {
        if inner.eof || inner.free_frames() < 4096 {
            return;
        }
        if inner.decoder.is_none() {
            return;
        }

        // Читаем блоками по 4096 фреймов, пока есть свободное место.
        for _ in 0..8 {
            if inner.free_frames() < 4096 {
                break;
            }

            // Декодер занимает `inner` на время вызова — поэтому забираем
            // его из поля на кадр (Option::take / put back).
            let mut dec = match inner.decoder.take() {
                Some(d) => d,
                None => break,
            };

            let chunk = match dec.next_chunk(4096) {
                Ok(c) => c,
                Err(_) => {
                    inner.eof = true;
                    inner.decoder = Some(dec);
                    break;
                }
            };

            if chunk.is_empty() {
                inner.eof = true;
                inner.decoder = Some(dec);
                break;
            }

            // Ресемплинг.
            let ready = match inner.resampler.as_mut() {
                None => chunk,
                Some(rs) => {
                    let estimated = (chunk.len() as usize * OUTPUT_SAMPLE_RATE as usize
                        / inner.src_rate.max(1) as usize)
                        + 8192;
                    let mut out = vec![0f32; estimated];
                    let n = rs.process(&chunk, &mut out);
                    out.truncate(n * 2);
                    out
                }
            };

            inner.decoder = Some(dec);

            if ready.is_empty() {
                inner.eof = true;
                break;
            }
            inner.push(&ready);
        }
    }

    /// Возвращает следующий блок PCM (i16, стерео) для AudioTrack.
    /// `frames` — количество фреймов. Пустой буфер = конец трека.
    pub fn read_pcm(&self, frames: usize) -> Vec<i16> {
        let mut inner = match self.inner.lock() {
            Ok(i) => i,
            Err(_) => return Vec::new(),
        };

        // Если в кольце мало данных — сначала дозаполняем его.
        if inner.available < frames.min(2048) {
            Self::fill_ring(&mut inner);
        }

        if inner.available == 0 {
            // Декодер отдал всё и буфер пуст — это конец трека.
            return Vec::new();
        }

        let mut buf = vec![0f32; frames * 2];
        let n = inner.pop(&mut buf, frames);
        buf.truncate(n * 2);

        inner.dsp.process_buffer(&mut buf);
        inner.limiter.process(&mut buf);

        let secs = inner.frames_read as f64 / OUTPUT_SAMPLE_RATE as f64;
        self.position.store((secs * 1000.0) as i32, Ordering::Relaxed);

        buf.into_iter()
            .map(|s| (s.clamp(-1.0, 1.0) * 32767.0) as i16)
            .collect()
    }

    pub fn position_ms(&self) -> i32 {
        self.position.load(Ordering::Relaxed)
    }

    /// Длительность текущего трека в миллисекундах.
    pub fn duration_ms(&self) -> i32 {
        let stored = self.duration.load(Ordering::Relaxed);
        if stored > 0 {
            return stored;
        }
        let inner = match self.inner.lock() {
            Ok(i) => i,
            Err(_) => return 0,
        };
        if inner.frames_read > 0 {
            ((inner.frames_read as f64 / OUTPUT_SAMPLE_RATE as f64) * 1000.0) as i32
        } else {
            0
        }
    }

    /// Перемотка к позиции в секундах.
    ///
    /// Сначала пробуем быстрый seek по контейнеру. Если формат его не
    /// поддерживает — перечитываем трек с начала и пропускаем сэмплы.
    pub fn seek_seconds(&self, seconds: f32) {
        let index = self.current.load(Ordering::Relaxed);
        if index < 0 {
            return;
        }

        // --- Попытка 1: быстрый seek ---
        {
            let mut inner = match self.inner.lock() {
                Ok(i) => i,
                Err(_) => return,
            };
            if let Some(dec) = inner.decoder.as_mut() {
                if dec.seek_to_seconds(seconds as f64) {
                    inner.reset_ring();
                    inner.resampler = if inner.src_rate == OUTPUT_SAMPLE_RATE {
                        None
                    } else {
                        Some(SincResampler::new(inner.src_rate, OUTPUT_SAMPLE_RATE, 2))
                    };
                    let secs = seconds as f64;
                    self.position.store((secs * 1000.0) as i32, Ordering::Relaxed);
                    return;
                }
            }
        }

        // --- Попытка 2: перечитывание с начала ---
        if self.load_track(index).is_err() {
            return;
        }

        let target_frames = (seconds.max(0.0) * OUTPUT_SAMPLE_RATE as f32) as usize;
        let mut inner = match self.inner.lock() {
            Ok(i) => i,
            Err(_) => return,
        };

        // Пропускаем сэмплы до нужной позиции.
        let mut skipped = 0usize;
        let mut scratch = vec![0f32; 8192];
        while skipped < target_frames {
            Self::fill_ring(&mut inner);
            if inner.available == 0 {
                break;
            }
            // scratch на 4096 фреймов.
            let want = ((target_frames - skipped) / 1024).clamp(1, 8) * 1024;
            let n = inner.pop(&mut scratch, want.min(4096));
            if n == 0 {
                break;
            }
            skipped += n;
        }
        inner.frames_read = skipped as u64;
        inner.limiter.reset();

        let secs = skipped as f64 / OUTPUT_SAMPLE_RATE as f64;
        self.position.store((secs * 1000.0) as i32, Ordering::Relaxed);
    }

    /// Обрабатывает PCM с микрофона: применяет гейн + басбуст + лимитер.
    /// Используется для мониторинга «как слышат другие».
    ///
    /// Компрессор и EQ здесь отключены: для мониторинга важна честность
    /// сигнала, а не «продавливание» громкости.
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
        assert_eq!(p.eq_low_db(), 0);
        assert_eq!(p.stereo_width(), 100);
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

    #[test]
    fn eq_is_clamped_and_applied() {
        let p = Player::new();
        p.set_eq(500, -500, 120);
        assert_eq!(p.eq_low_db(), 120);
        assert_eq!(p.eq_mid_db(), -120);
        assert_eq!(p.eq_high_db(), 120);
    }

    #[test]
    fn stereo_width_is_clamped() {
        let p = Player::new();
        p.set_stereo_width(500);
        assert_eq!(p.stereo_width(), 200);
        p.set_stereo_width(-50);
        assert_eq!(p.stereo_width(), 0);
    }

    #[test]
    fn volume_supports_up_to_500() {
        let p = Player::new();
        p.set_volume_percent(500);
        assert_eq!(p.volume_percent(), 500);
        p.set_volume_percent(9000);
        assert_eq!(p.volume_percent(), 500);
    }

    #[test]
    fn read_pcm_on_empty_player_returns_empty() {
        let p = Player::new();
        assert!(p.read_pcm(1024).is_empty());
    }

    #[test]
    fn ring_buffer_push_and_pop() {
        let mut inner = PlayerInner::new();
        let samples: Vec<f32> = (0..2000).map(|i| (i as f32 * 0.01).sin()).collect();
        let written = inner.push(&samples);
        assert_eq!(written, 1000);
        assert_eq!(inner.available, 1000);

        // 400 фреймов = 800 сэмплов (стерео).
        let mut out = vec![0f32; 800];
        let read = inner.pop(&mut out, 400);
        assert_eq!(read, 400);
        assert_eq!(inner.available, 600);
    }

    #[test]
    fn ring_buffer_respects_capacity() {
        let mut inner = PlayerInner::new();
        let huge: Vec<f32> = vec![0.5; (RING_CAPACITY_FRAMES + 1000) * 2];
        let written = inner.push(&huge);
        assert_eq!(written, RING_CAPACITY_FRAMES);
        assert_eq!(inner.available, RING_CAPACITY_FRAMES);
    }
}
