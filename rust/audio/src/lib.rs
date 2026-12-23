//! MicroPrime — аудио-ядро.
//!
//! Отвечает за:
//! * потоковое декодирование файлов (mp3/m4a/wav/ogg/flac/aac) через symphonia,
//! * ресемплинг до единой выходной частоты,
//! * DSP: 3-полосный EQ, басбуст, компрессор, громкость 1-500%, лимитер,
//! * подготовку PCM для Android AudioTrack,
//! * обработку PCM с микрофона (мониторинг «как слышат другие»).
//!
//! ## Архитектура: два потока
//!
//! ```text
//!   [поток декодирования]                [поток аудио (Kotlin)]
//!   файл -> symphonia -> ресемплер
//!            -> кольцевой буфер (12 с)  -> read_pcm() -> DSP -> AudioTrack
//! ```
//!
//! Декодирование и вывод разнесены по потокам намеренно. Если декодировать
//! в том же потоке, что и писать в AudioTrack, любая задержка (чтение с
//! диска, расшифровка пакета) приводит к underrun — слышным «заиканию».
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
pub mod mic_normalizer;
pub mod normalizer;
pub mod resampler;
pub mod reverb;

use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use dsp::Dsp;
use limiter::Limiter;
use mic_normalizer::MicNormalizer;
use normalizer::TrackNormalizer;
use resampler::SincResampler;

/// Фиксированная выходная частота для AudioTrack.
pub const OUTPUT_SAMPLE_RATE: u32 = 44100;

/// Размер кольцевого буфера в сэмплах (интералив-фреймах).
///
/// ~12 секунд стерео f32 = 12 * 44100 * 2 * 4 байта ≈ 4 МБ.
const RING_CAPACITY_FRAMES: usize = 44100 * 12;

/// Сколько фреймов декодировать за один вызов.
const CHUNK_FRAMES: usize = 4096;

/// Сколько ждать данные, если кольцо пусто (максимум).
const MAX_READ_WAIT: Duration = Duration::from_millis(500);

/// Длина плавного перехода (fade) в фреймах.
///
/// ~46 мс при 44.1 кГц — достаточно, чтобы щелчок на границе треков
/// стал неслышным, и достаточно мало, чтобы не слышно было «разгона».
const FADE_FRAMES: usize = 2048;

/// Шаг изменения гейна перехода за один фрейм (линейная рампа).
const FADE_STEP: f32 = 1.0 / FADE_FRAMES as f32;

/// Пресеты 3-полосного эквалайзера (значения в десятых долях дБ).
///
/// Порядок совпадает с `AudioPlayer.EQ_PRESETS` в Kotlin.
pub const EQ_PRESETS: [(i32, i32, i32); 6] = [
    (0, 0, 0),     // Плоский
    (80, -20, 20), // Бас
    (-30, 70, 40), // Вокал
    (-20, 10, 90), // Воздух
    (60, 20, 50),  // Рок
    (40, 30, -50), // Ночь
];

/// Возвращает пресет по индексу.
pub fn eq_preset(index: i32) -> Option<(i32, i32, i32)> {
    if index < 0 {
        return None;
    }
    EQ_PRESETS.get(index as usize).copied()
}

/// Состояние проигрывателя.
pub struct Player {
    shared: Arc<Shared>,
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
    /// Реверберация включена.
    reverb_enabled: AtomicBool,
    /// Нормализация громкости между треками включена.
    normalize_enabled: AtomicBool,
    /// Размер «комнаты» реверберации (0..100).
    reverb_room_size: AtomicI32,
    /// Затухание верхов в реверберации (0..100).
    reverb_damping: AtomicI32,
    /// Доля реверберации в выходе (0..100).
    reverb_wet: AtomicI32,
    /// Метаданные текущего трека.
    track_meta: Mutex<decoder::TrackMeta>,
    /// DSP для мониторинга микрофона (создаётся один раз).
    mic_dsp: Mutex<Dsp>,
    /// Нормализатор громкости микрофона (AGC).
    mic_normalizer: Mutex<MicNormalizer>,
    /// Уровень сигнала (RMS) последнего блока — 0..100.
    level: AtomicI32,
}

/// Общее состояние: кольцо + условие переменная для потоков.
struct Shared {
    inner: Mutex<PlayerInner>,
    /// Сигнализирует: «появились данные» / «появилось место».
    signal: Condvar,
}

/// Кольцевой буфер сэмплов + DSP.
struct PlayerInner {
    /// Кольцевой буфер стерео f32.
    ring: Vec<f32>,
    /// Позиция записи в кольце.
    write_pos: usize,
    /// Позиция чтения в кольце.
    read_pos: usize,
    /// Сколько фреймов валидно в буфере.
    available: usize,
    dsp: Dsp,
    limiter: Limiter,
    /// Нормализатор громкости трека (выравнивает громкость между треками).
    normalizer: TrackNormalizer,
    /// Счётчик прочитанных фреймов (для позиции).
    frames_read: u64,
    /// Смещение позиции в миллисекундах (после перемотки).
    position_base_ms: i32,
    /// Декодер дошёл до конца файла.
    eof: bool,
    /// Текущий гейн плавного перехода (0..1).
    ///
    /// На старте трека поднимается с 0 до 1, в конце опускается до 0.
    /// Это убирает щелчок на границах треков.
    fade_gain: f32,
    /// К чему стремится гейн перехода (0.0 — тишина, 1.0 — полный).
    fade_target: f32,
    /// Насколько гейн меняется за один фрейм.
    fade_step: f32,
    /// Включена ли нормализация громкости между треками.
    normalize_enabled: bool,
    /// Номер поколения воркера: старый воркер выходит, когда поколение меняется.
    generation: u64,
    /// Флаг остановки текущего воркера.
    stop_flag: Arc<AtomicBool>,
}

impl PlayerInner {
    fn new() -> Self {
        Self {
            ring: vec![0f32; RING_CAPACITY_FRAMES * 2],
            write_pos: 0,
            read_pos: 0,
            available: 0,
            dsp: Dsp::new(OUTPUT_SAMPLE_RATE),
            limiter: Limiter::new(),
            normalizer: TrackNormalizer::new(),
            frames_read: 0,
            position_base_ms: 0,
            eof: false,
            fade_gain: 0.0,
            fade_target: 1.0,
            fade_step: FADE_STEP,
            normalize_enabled: true,
            generation: 0,
            stop_flag: Arc::new(AtomicBool::new(false)),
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
        for (i, s) in samples.iter().take(n * 2).enumerate() {
            let idx = (self.write_pos + i) % self.ring.len();
            self.ring[idx] = *s;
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
    fn reset_ring(&mut self) {
        self.read_pos = 0;
        self.write_pos = 0;
        self.available = 0;
        self.frames_read = 0;
        self.position_base_ms = 0;
        self.eof = false;
        self.limiter.reset();
        // Переход начинаем заново — с нуля, сигнал не должен «прыгнуть».
        self.fade_gain = 0.0;
        self.fade_target = 1.0;
        // Нормализатор — тоже: новый трек имеет свою громкость.
        self.normalizer.reset();
    }

    /// Применяет плавный переход к блоку.
    ///
    /// Переход идёт к `fade_target`: 1.0 в начале трека (подъём),
    /// 0.0 в конце (спуск). Гейн меняется на `fade_step` за фрейм
    /// и не выходит за цель.
    fn apply_fade(&mut self, buf: &mut [f32], target: f32) {
        let frames = buf.len() / 2;
        if frames == 0 {
            return;
        }

        // Уже на месте — ничего не делаем.
        if (self.fade_gain - self.fade_target).abs() < 1e-6 {
            return;
        }

        for i in 0..frames {
            let gain = self.fade_gain;
            buf[i * 2] *= gain;
            buf[i * 2 + 1] *= gain;

            // Направление — к цели.
            let direction = if target > self.fade_gain { 1.0 } else { -1.0 };
            let next = self.fade_gain + self.fade_step * direction;

            // Не перешагиваем цель.
            if (target - self.fade_gain).signum() != (target - next).signum() {
                self.fade_gain = target;
            } else {
                self.fade_gain = next;
            }
            self.fade_gain = self.fade_gain.clamp(0.0, 1.0);
        }
    }
}

impl Player {
    pub fn new() -> Self {
        Self {
            shared: Arc::new(Shared {
                inner: Mutex::new(PlayerInner::new()),
                signal: Condvar::new(),
            }),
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
            reverb_enabled: AtomicBool::new(false),
            normalize_enabled: AtomicBool::new(true),
            reverb_room_size: AtomicI32::new(70),
            reverb_damping: AtomicI32::new(40),
            reverb_wet: AtomicI32::new(25),
            track_meta: Mutex::new(decoder::TrackMeta::default()),
            mic_dsp: Mutex::new(Dsp::new(44_100)),
            mic_normalizer: Mutex::new(MicNormalizer::new()),
            level: AtomicI32::new(0),
        }
    }

    /// Уровень сигнала последнего блока (0..100).
    pub fn level(&self) -> i32 {
        self.level.load(Ordering::Relaxed)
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
        if let Ok(mut inner) = self.shared.inner.lock() {
            inner.dsp.set_volume_percent(p);
        }
    }

    pub fn volume_percent(&self) -> i32 {
        self.volume_percent.load(Ordering::Relaxed)
    }

    pub fn set_bass_boost(&self, enabled: bool, strength: i32) {
        self.bass_enabled.store(enabled, Ordering::Relaxed);
        self.bass_strength
            .store(strength.clamp(0, 100), Ordering::Relaxed);
        if let Ok(mut inner) = self.shared.inner.lock() {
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
        self.eq_low_db
            .store(low.clamp(-120, 120), Ordering::Relaxed);
        self.eq_mid_db
            .store(mid.clamp(-120, 120), Ordering::Relaxed);
        self.eq_high_db
            .store(high.clamp(-120, 120), Ordering::Relaxed);
        if let Ok(mut inner) = self.shared.inner.lock() {
            inner
                .dsp
                .set_eq(low as f32 / 10.0, mid as f32 / 10.0, high as f32 / 10.0);
        }
    }

    /// Применяет пресет эквалайзера по индексу.
    ///
    /// Пресеты живут в Rust, чтобы не гонять три int через JNI и не
    /// рассинхронизировать значения между слоями.
    pub fn set_eq_preset(&self, index: i32) -> bool {
        let Some((low, mid, high)) = eq_preset(index) else {
            return false;
        };
        self.set_eq(low, mid, high);
        true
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
        self.stereo_width
            .store(width.clamp(0, 200), Ordering::Relaxed);
        if let Ok(mut inner) = self.shared.inner.lock() {
            inner.dsp.set_stereo_width(width as f32 / 100.0);
        }
    }

    pub fn stereo_width(&self) -> i32 {
        self.stereo_width.load(Ordering::Relaxed)
    }

    /// Настройки реверберации задаются одним вызовом — так меньше
    /// рассинхронизации между слоями.
    pub fn set_reverb(&self, enabled: bool, room_size: i32, damping: i32, wet: i32) {
        let room = room_size.clamp(0, 100) as f32 / 100.0;
        let damp = damping.clamp(0, 100) as f32 / 100.0;
        let w = wet.clamp(0, 100) as f32 / 100.0;

        self.reverb_enabled.store(enabled, Ordering::Relaxed);
        self.reverb_room_size
            .store(room_size.clamp(0, 100), Ordering::Relaxed);
        self.reverb_damping
            .store(damping.clamp(0, 100), Ordering::Relaxed);
        self.reverb_wet.store(wet.clamp(0, 100), Ordering::Relaxed);

        if let Ok(mut inner) = self.shared.inner.lock() {
            inner.dsp.set_reverb_enabled(enabled);
            inner.dsp.set_reverb_room_size(room);
            inner.dsp.set_reverb_damping(damp);
            inner.dsp.set_reverb_wet(w);
        }
    }

    /// Включена ли реверберация.
    pub fn reverb_enabled(&self) -> bool {
        self.reverb_enabled.load(Ordering::Relaxed)
    }

    /// Размер «комнаты» (0..100).
    pub fn reverb_room_size(&self) -> i32 {
        self.reverb_room_size.load(Ordering::Relaxed)
    }

    /// Затухание верхов (0..100).
    pub fn reverb_damping(&self) -> i32 {
        self.reverb_damping.load(Ordering::Relaxed)
    }

    /// Доля реверберации в выходе (0..100).
    pub fn reverb_wet(&self) -> i32 {
        self.reverb_wet.load(Ordering::Relaxed)
    }

    /// Включает/выключает нормализацию громкости между треками.
    pub fn set_normalize(&self, enabled: bool) {
        self.normalize_enabled.store(enabled, Ordering::Relaxed);
        if let Ok(mut inner) = self.shared.inner.lock() {
            inner.normalize_enabled = enabled;
            if !enabled {
                inner.normalizer.reset();
            }
        }
    }

    /// Включена ли нормализация громкости.
    pub fn normalize_enabled(&self) -> bool {
        self.normalize_enabled.load(Ordering::Relaxed)
    }

    pub fn is_playing(&self) -> bool {
        self.playing.load(Ordering::Relaxed)
    }

    pub fn set_playing(&self, playing: bool) {
        self.playing.store(playing, Ordering::Relaxed);
    }

    /// Декодер дошёл до конца файла — следующий блок будет пустым.
    pub fn is_eof(&self) -> bool {
        self.shared.inner.lock().map(|i| i.eof).unwrap_or(false)
    }

    /// Загружает трек по индексу и запускает потоковое декодирование.
    pub fn load_track(&self, index: i32) -> Result<(), String> {
        let paths = self.playlist.lock().unwrap().clone();
        if index < 0 || index as usize >= paths.len() {
            return Err(format!("index out of range: {index}"));
        }
        let path = paths[index as usize].clone();

        let dec = decoder::StreamingDecoder::open(Path::new(&path))
            .map_err(|e| format!("decode failed: {e}"))?;

        let meta = dec.meta.clone();
        let src_rate = dec.sample_rate();

        {
            let mut m = self.track_meta.lock().unwrap();
            m.title = meta.title;
            m.artist = meta.artist;
            m.album = meta.album;
            m.duration_ms = meta.duration_ms;
        }
        self.duration
            .store(meta.duration_ms.max(0), Ordering::Relaxed);

        self.start_worker(dec, src_rate);
        self.current.store(index, Ordering::Relaxed);
        self.position.store(0, Ordering::Relaxed);
        Ok(())
    }

    /// Останавливает текущий воркер и запускает новый с указанным декодером.
    fn start_worker(&self, dec: decoder::StreamingDecoder, src_rate: u32) {
        let stop = Arc::new(AtomicBool::new(false));
        let generation = {
            let mut inner = match self.shared.inner.lock() {
                Ok(i) => i,
                Err(_) => return,
            };
            // Убиваем прежнего воркера.
            inner.generation += 1;
            inner.stop_flag.store(true, Ordering::Relaxed);
            inner.stop_flag = stop.clone();
            inner.reset_ring();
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
            inner
                .dsp
                .set_stereo_width(self.stereo_width() as f32 / 100.0);
            inner.dsp.set_reverb_enabled(self.reverb_enabled());
            inner
                .dsp
                .set_reverb_room_size(self.reverb_room_size() as f32 / 100.0);
            inner
                .dsp
                .set_reverb_damping(self.reverb_damping() as f32 / 100.0);
            inner.dsp.set_reverb_wet(self.reverb_wet() as f32 / 100.0);
            inner.normalize_enabled = self.normalize_enabled();
            inner.generation
        };

        // Будим старый воркер, чтобы он вышел из ожидания.
        self.shared.signal.notify_all();

        let shared = self.shared.clone();
        let worker_stop = stop.clone();
        let spawned = std::thread::Builder::new()
            .name("MicroPrime-Decode".into())
            .spawn(move || decode_worker(shared, dec, src_rate, generation, worker_stop));

        if spawned.is_err() {
            // Не смогли создать поток — отмечаем конец, чтобы UI не завис.
            if let Ok(mut inner) = self.shared.inner.lock() {
                inner.eof = true;
            }
        }
    }

    /// Метаданные текущего трека.
    pub fn track_meta(&self) -> decoder::TrackMeta {
        self.track_meta.lock().unwrap().clone()
    }

    /// Возвращает следующий блок PCM (i16, стерео) для AudioTrack.
    /// `frames` — количество фреймов. Пустой буфер = конец трека.
    pub fn read_pcm(&self, frames: usize) -> Vec<i16> {
        if frames == 0 {
            return Vec::new();
        }

        let mut inner = match self.shared.inner.lock() {
            Ok(i) => i,
            Err(_) => return Vec::new(),
        };

        // Кольцо пусто — ждём, пока декодер подкинет данные.
        if inner.available == 0 && !inner.eof {
            let deadline = std::time::Instant::now() + MAX_READ_WAIT;
            loop {
                if inner.available > 0 || inner.eof {
                    break;
                }
                let now = std::time::Instant::now();
                if now >= deadline {
                    break;
                }
                let left = deadline - now;
                let guard = match self.shared.signal.wait_timeout(inner, left) {
                    Ok((g, _)) => g,
                    Err(e) => {
                        inner = e.into_inner().0;
                        break;
                    }
                };
                inner = guard;
            }
        }

        if inner.available == 0 {
            // Декодер отдал всё и буфер пуст — это конец трека.
            return Vec::new();
        }

        let mut buf = vec![0f32; frames * 2];
        let n = inner.pop(&mut buf, frames);
        buf.truncate(n * 2);

        // Плавный переход: в начале трека сигнал плавно поднимается,
        // в конце — плавно опускается. Без этого на границах слышен щелчок.
        let at_end = inner.eof && inner.available == 0;
        let fade_target = if at_end { 0.0 } else { 1.0 };
        inner.fade_target = fade_target;
        inner.apply_fade(&mut buf, fade_target);

        inner.dsp.process_buffer(&mut buf);

        // Нормализация громкости трека — выравнивает громкость между
        // разными записями. Делаем ДО лимитера: если усиление оказалось
        // слишком сильным, лимитер ещё может поймать пик.
        if inner.normalize_enabled {
            inner.normalizer.process(&mut buf);
        }

        inner.limiter.process(&mut buf);

        // Уровень сигнала (RMS) — для визуального индикатора в окне.
        if !buf.is_empty() {
            let mut sum = 0f64;
            for s in &buf {
                sum += (*s as f64) * (*s as f64);
            }
            let rms = (sum / buf.len() as f64).sqrt();
            // Масштабируем: RMS 0.1 -> ~50%, 0.3 -> 100%.
            let pct = ((rms / 0.3) * 100.0).clamp(0.0, 100.0) as i32;
            self.level.store(pct, Ordering::Relaxed);
        }

        let secs = inner.frames_read as f64 / OUTPUT_SAMPLE_RATE as f64;
        let pos_ms = inner.position_base_ms + (secs * 1000.0) as i32;
        self.position.store(pos_ms, Ordering::Relaxed);

        // Освободилось место — разбудим декодер.
        drop(inner);
        self.shared.signal.notify_all();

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
        let inner = match self.shared.inner.lock() {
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
        let path = {
            let list = self.playlist.lock().unwrap();
            match list.get(index as usize) {
                Some(p) => p.clone(),
                None => return,
            }
        };

        let Ok(mut dec) = decoder::StreamingDecoder::open(Path::new(&path)) else {
            return;
        };
        let src_rate = dec.sample_rate();

        let target = seconds.max(0.0) as f64;
        if !dec.seek_to_seconds(target) {
            // Формат не умеет seek — перечитываем с начала и пропускаем.
            let target_frames = (target * OUTPUT_SAMPLE_RATE as f64) as u64;
            let mut skipped_src = 0u64;
            while let Ok(chunk) = dec.next_chunk(CHUNK_FRAMES) {
                if chunk.is_empty() {
                    break;
                }
                skipped_src += (chunk.len() / 2) as u64;
                let skipped_out = skipped_src * OUTPUT_SAMPLE_RATE as u64 / src_rate.max(1) as u64;
                if skipped_out >= target_frames {
                    break;
                }
            }
        }

        self.start_worker(dec, src_rate);

        // Позиция отсчитывается от точки перемотки.
        {
            let mut inner = match self.shared.inner.lock() {
                Ok(i) => i,
                Err(_) => return,
            };
            inner.position_base_ms = (target * 1000.0) as i32;
        }
        self.position
            .store((target * 1000.0) as i32, Ordering::Relaxed);
    }

    /// Обрабатывает PCM с микрофона: нормализация + гейн + басбуст.
    /// Используется для мониторинга «как слышат другие».
    ///
    /// Вход — **моно** (как отдаёт `AudioRecord` в моно-режиме).
    /// DSP в ядре работает со стерео, поэтому сигнал разворачивается в
    /// два канала, обрабатывается и снова сводится в моно.
    ///
    /// Компрессор и EQ здесь отключены: для мониторинга важна честность
    /// сигнала, а не «продавливание» громкости.
    ///
    /// Нормализация (AGC) — обязательна: микрофон телефона выдаёт тихий
    /// сигнал, и без неё мониторинг невозможно услышать.
    pub fn process_mic_pcm(&self, input: &[i16]) -> Vec<i16> {
        let Ok(mut dsp) = self.mic_dsp.lock() else {
            return input.to_vec();
        };
        dsp.set_compressor_enabled(false);
        // Для микрофона лимитера нет — soft-clip здесь единственная защита.
        dsp.set_clip_enabled(true);
        dsp.set_volume_percent(self.volume_percent());
        dsp.set_bass_boost(
            self.bass_enabled.load(Ordering::Relaxed),
            self.bass_strength.load(Ordering::Relaxed),
        );

        // Моно -> стерео (дублируем в оба канала).
        let mut stereo: Vec<f32> = Vec::with_capacity(input.len() * 2);
        for &s in input {
            let v = s as f32 / 32767.0;
            stereo.push(v);
            stereo.push(v);
        }

        // Нормализация громкости: тихий голос поднимается до слышимого.
        if let Ok(mut norm) = self.mic_normalizer.lock() {
            norm.process(&mut stereo);
        }

        dsp.process_buffer(&mut stereo);

        // Стерео -> моно (берём среднее каналов — они идентичны после
        // развёртки, но фильтры могут слегка различать их по фазе).
        let mut out = Vec::with_capacity(stereo.len() / 2);
        let mut i = 0;
        while i + 1 < stereo.len() {
            let v = (stereo[i] + stereo[i + 1]) * 0.5;
            out.push((v.clamp(-1.0, 1.0) * 32767.0) as i16);
            i += 2;
        }
        out
    }
}

/// Поток декодирования: читает файл, ресемплит, кладёт в кольцо.
fn decode_worker(
    shared: Arc<Shared>,
    mut dec: decoder::StreamingDecoder,
    src_rate: u32,
    generation: u64,
    stop: Arc<AtomicBool>,
) {
    let mut resampler = if src_rate == OUTPUT_SAMPLE_RATE {
        None
    } else {
        Some(SincResampler::new(src_rate, OUTPUT_SAMPLE_RATE, 2))
    };

    let reached_eof = loop {
        if stop.load(Ordering::Relaxed) {
            return;
        }

        // Декодируем вне блокировки — это самая долгая операция.
        let chunk = match dec.next_chunk(CHUNK_FRAMES) {
            Ok(c) => c,
            Err(_) => break true,
        };
        if chunk.is_empty() {
            break true;
        }

        // Ресемплинг в выходную частоту.
        let ready = match resampler.as_mut() {
            None => chunk,
            Some(rs) => {
                let in_frames = chunk.len() / 2;
                let estimate =
                    in_frames * OUTPUT_SAMPLE_RATE as usize / src_rate.max(1) as usize + 256;
                let mut out = vec![0f32; estimate * 2];
                let n = rs.process(&chunk, &mut out);
                out.truncate(n * 2);
                out
            }
        };
        if ready.is_empty() {
            break true;
        }

        let needed = ready.len() / 2;

        // Ждём свободного места в кольце.
        {
            let mut inner = match shared.inner.lock() {
                Ok(i) => i,
                Err(_) => return,
            };
            while inner.free_frames() < needed && !stop.load(Ordering::Relaxed) {
                let guard = match shared
                    .signal
                    .wait_timeout(inner, Duration::from_millis(100))
                {
                    Ok((g, _)) => g,
                    Err(e) => {
                        inner = e.into_inner().0;
                        break;
                    }
                };
                inner = guard;
            }
            if stop.load(Ordering::Relaxed) || inner.generation != generation {
                return;
            }
            inner.push(&ready);
        }

        // Данные появились — будим поток аудио.
        shared.signal.notify_all();
    };

    // Помечаем конец файла (только если трек всё ещё актуален).
    {
        let mut inner = match shared.inner.lock() {
            Ok(i) => i,
            Err(_) => return,
        };
        if inner.generation == generation {
            inner.eof = reached_eof;
        }
    }
    shared.signal.notify_all();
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
    fn mic_pcm_preserves_length_and_range() {
        let p = Player::new();
        p.set_volume_percent(500);
        // Синусоида средней громкости.
        let input: Vec<i16> = (0..2048)
            .map(|i| ((i as f32 * 0.05).sin() * 8000.0) as i16)
            .collect();
        let out = p.process_mic_pcm(&input);

        assert_eq!(out.len(), input.len(), "длина не должна меняться");
        assert!(
            out.iter()
                .all(|s| (*s as i32) >= -32768 && (*s as i32) <= 32767),
            "выход должен помещаться в i16"
        );
    }

    #[test]
    fn mic_pcm_amplifies_quiet_signal() {
        let p = Player::new();
        p.set_volume_percent(100);
        // Тихий сигнал (RMS ~0.01).
        let input: Vec<i16> = (0..4096)
            .map(|i| ((i as f32 * 0.02).sin() * 300.0) as i16)
            .collect();

        let rms = |buf: &[i16]| -> f64 {
            let sum: f64 = buf.iter().map(|s| (*s as f64) * (*s as f64)).sum();
            (sum / buf.len() as f64).sqrt()
        };

        let before = rms(&input);
        let out = p.process_mic_pcm(&input);
        let after = rms(&out);

        assert!(
            after > before * 1.5,
            "AGC должен усилить тихий сигнал: {} -> {}",
            before,
            after
        );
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
    fn empty_playlist_reports_eof() {
        let p = Player::new();
        // Без загруженного трека поток данных пуст — конец.
        assert!(p.read_pcm(512).is_empty());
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

    #[test]
    fn ring_buffer_is_fifo() {
        let mut inner = PlayerInner::new();
        inner.push(&[0.1, 0.1, 0.2, 0.2, 0.3, 0.3]);
        let mut out = vec![0f32; 4];
        let n = inner.pop(&mut out, 2);
        assert_eq!(n, 2);
        assert!((out[0] - 0.1).abs() < 1e-6);
        assert!((out[2] - 0.2).abs() < 1e-6);
    }

    #[test]
    fn fade_in_starts_from_zero_and_reaches_one() {
        let mut inner = PlayerInner::new();
        let mut buf = vec![1.0f32; 200];
        inner.fade_target = 1.0;
        inner.apply_fade(&mut buf, 1.0);

        // Первый фрейм почти нулевой — так и должно быть.
        assert!(buf[0] < 0.01, "первый фрейм должен быть почти нулевым");

        // После полного перехода гейн равен единице.
        let mut inner2 = PlayerInner::new();
        let mut buf2 = vec![1.0f32; (FADE_FRAMES + 100) * 2];
        inner2.fade_target = 1.0;
        inner2.apply_fade(&mut buf2, 1.0);
        assert!(
            (buf2[(FADE_FRAMES - 1) * 2] - 1.0).abs() < 0.01,
            "к концу перехода гейн должен стать единицей, got {}",
            buf2[(FADE_FRAMES - 1) * 2]
        );
    }

    #[test]
    fn fade_out_reaches_zero() {
        let mut inner = PlayerInner::new();
        // Сначала поднимаем до единицы.
        let mut up = vec![1.0f32; FADE_FRAMES * 2];
        inner.fade_target = 1.0;
        inner.apply_fade(&mut up, 1.0);
        assert!(
            (up[up.len() - 2] - 1.0).abs() < 0.01,
            "подъём должен дойти до 1.0"
        );

        // Теперь опускаем.
        inner.fade_target = 0.0;
        let mut down = vec![1.0f32; FADE_FRAMES * 2];
        inner.apply_fade(&mut down, 0.0);
        assert!(
            down[down.len() - 2].abs() < 0.01,
            "в конце перехода вниз сигнал должен быть почти нулевым, got {}",
            down[down.len() - 2]
        );
    }

    #[test]
    fn fade_is_monotonic_up() {
        let mut inner = PlayerInner::new();
        let mut buf = vec![1.0f32; 500];
        inner.fade_target = 1.0;
        inner.apply_fade(&mut buf, 1.0);

        let mut prev = -1.0f32;
        for s in buf.iter().step_by(2) {
            assert!(*s >= prev, "гейн перехода должен расти монотонно");
            prev = *s;
        }
    }

    #[test]
    fn fade_never_exceeds_unity() {
        let mut inner = PlayerInner::new();
        let mut buf = vec![1.0f32; FADE_FRAMES * 3];
        inner.fade_target = 1.0;
        inner.apply_fade(&mut buf, 1.0);
        for s in buf.iter() {
            assert!(*s <= 1.0001, "переход не должен превышать единицу");
        }
    }

    // --- Интеграционные тесты с настоящим аудиофайлом ---

    /// Пишет WAV-файл с синусоидой (44.1 кГц, 16 бит).
    fn write_test_wav(path: &std::path::Path, seconds: f32) {
        write_test_wav_channels(path, seconds, 2);
    }

    /// Пишет WAV-файл с синусоидой заданным числом каналов.
    fn write_test_wav_channels(path: &std::path::Path, seconds: f32, channels: u16) {
        let sample_rate = 44_100u32;
        let total = (sample_rate as f32 * seconds) as u32;
        let bits = 16u16;
        let block_align = channels * bits / 8;
        let data_bytes = total * block_align as u32;

        let mut data = Vec::with_capacity(data_bytes as usize);
        for i in 0..total {
            let v = (2.0 * std::f32::consts::PI * 440.0 * i as f32 / sample_rate as f32).sin();
            let s = (v * 20000.0) as i16;
            for _ in 0..channels {
                data.extend_from_slice(&s.to_le_bytes());
            }
        }

        let mut wav = Vec::new();
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(36 + data_bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVE");
        wav.extend_from_slice(b"fmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes()); // PCM
        wav.extend_from_slice(&channels.to_le_bytes());
        wav.extend_from_slice(&sample_rate.to_le_bytes());
        wav.extend_from_slice(&(sample_rate * block_align as u32).to_le_bytes());
        wav.extend_from_slice(&block_align.to_le_bytes());
        wav.extend_from_slice(&bits.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&data_bytes.to_le_bytes());
        wav.extend_from_slice(&data);

        std::fs::write(path, wav).unwrap();
    }

    #[test]
    fn player_streams_a_real_wav_file() {
        let path = std::env::temp_dir().join("mp_stream_test.wav");
        write_test_wav(&path, 2.0);

        let p = Player::new();
        p.set_playlist(vec![path.to_string_lossy().to_string()]);
        assert!(p.load_track(0).is_ok(), "трек должен загрузиться");

        // Первый блок должен прийти сразу (декодер уже набил кольцо).
        let first = p.read_pcm(1024);
        assert!(!first.is_empty(), "первый блок PCM не должен быть пустым");
        assert_eq!(first.len(), 2048, "блок должен быть стерео");

        // Суммарно читаем больше, чем есть в файле (2 с = 88200 фреймов).
        let mut total = first.len() / 2;
        let mut empty = 0;
        while total < 200_000 {
            let block = p.read_pcm(4096);
            if block.is_empty() {
                empty += 1;
                if empty > 3 {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
                continue;
            }
            empty = 0;
            total += block.len() / 2;
        }

        // Должно быть примерно 88200 фреймов (2 секунды).
        let expected = 88_200;
        let diff = (total as i64 - expected as i64).abs();
        assert!(
            diff < 2000,
            "ожидалось ~{} фреймов, получено {}",
            expected,
            total
        );

        // Позиция должна соответствовать прочитанному.
        assert!(p.position_ms() > 1900, "позиция: {}", p.position_ms());

        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn eq_presets_are_applied() {
        let p = Player::new();
        for (index, (low, mid, high)) in EQ_PRESETS.iter().enumerate() {
            assert!(p.set_eq_preset(index as i32));
            assert_eq!(p.eq_low_db(), *low);
            assert_eq!(p.eq_mid_db(), *mid);
            assert_eq!(p.eq_high_db(), *high);
        }
    }

    #[test]
    fn invalid_eq_preset_index_is_rejected() {
        let p = Player::new();
        assert!(!p.set_eq_preset(-1));
        assert!(!p.set_eq_preset(999));
    }

    #[test]
    fn mono_file_is_upmixed_to_stereo() {
        let path = std::env::temp_dir().join("mp_mono_test.wav");
        write_test_wav_channels(&path, 1.0, 1);

        let p = Player::new();
        p.set_playlist(vec![path.to_string_lossy().to_string()]);
        assert!(p.load_track(0).is_ok(), "моно-трек должен загрузиться");

        let block = p.read_pcm(2048);
        assert!(!block.is_empty(), "моно должен превратиться в стерео");
        assert_eq!(block.len() % 2, 0, "размер блока должен быть чётным");

        // В моно-файле оба канала одинаковые.
        let mut identical = true;
        let mut i = 0;
        while i + 1 < block.len() {
            if block[i] != block[i + 1] {
                identical = false;
                break;
            }
            i += 2;
        }
        assert!(identical, "моно должен быть развёрнут в одинаковые каналы");

        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn seeking_restarts_the_stream_at_new_position() {
        let path = std::env::temp_dir().join("mp_seek_test.wav");
        write_test_wav(&path, 5.0);

        let p = Player::new();
        p.set_playlist(vec![path.to_string_lossy().to_string()]);
        assert!(p.load_track(0).is_ok());

        p.seek_seconds(3.0);
        assert_eq!(p.position_ms(), 3000, "позиция после перемотки");

        // Данные должны продолжаться.
        let block = p.read_pcm(4096);
        assert!(!block.is_empty(), "после перемотки должен идти звук");

        let _ = std::fs::remove_file(&path);
    }
}
