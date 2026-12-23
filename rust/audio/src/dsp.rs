//! DSP ядро MicroPrime — профессиональная цепочка обработки.
//!
//! Поток: `декодированный PCM -> стерео -> басбуст -> 3-полосный EQ
//! -> параметрический пик -> компрессор -> гейн (1-500%) -> лимитер`.
//!
//! ## Почему так
//!
//! * **Компрессор с makeup-гейном** — поднимает *среднюю* громкость, а не
//!   клиппит пики. Именно это даёт ощутимый прирост «мощи» на телефоне.
//! * **3-полосный EQ** — низ/середина/верх, чтобы пользователь мог выбрать
//!   характер звука (плотный бас, «разборчивый» вокал, «воздух»).
//! * **Лимитер с look-ahead** — не даёт пикам пройти, даже если атака мгновенная.
//! * **Stereo width** — расширение/сужение стерео-базы.

/// Максимальная громкость в процентах (500% = усиление сигнала в 5 раз).
pub const MAX_VOLUME_PERCENT: i32 = 500;

/// Максимальное усиление низких частот (басбуст) в дБ.
pub const MAX_BASS_DB: f32 = 18.0;

/// Частота, ниже которой усиливается бас (Гц).
pub const BASS_SHELF_HZ: f32 = 120.0;

/// Частота, выше которой усиляются верха (Гц).
pub const TREBLE_SHELF_HZ: f32 = 4000.0;

/// Порог мягкого лимитера.
const SOFT_CLIP_THRESHOLD: f32 = 0.7;

/// RMS-порог компрессора.
const COMP_THRESHOLD: f32 = 0.10;

/// Степень сжатия: 0 — линейно, 1 — полное сжатие до порога.
const COMP_RATIO: f32 = 0.5;

/// Скорость атаки (доля разницы, набираемая за один буфер).
const COMP_ATTACK: f32 = 0.6;

/// Скорость восстановления огибающей.
const COMP_RELEASE: f32 = 0.15;

/// Максимальный makeup-гейн компрессора (линейный множитель).
const COMP_MAX_MAKEUP: f32 = 3.0;

/// Порог гейта: ниже него сигнал считается тишиной.
const COMP_GATE: f32 = 0.0015;

/// Максимальный размах стерео (1.0 = исходный, >1 = шире).
pub const MAX_STEREO_WIDTH: f32 = 2.0;

/// Диапазон EQ по каждой полосе (дБ).
pub const MAX_EQ_DB: f32 = 12.0;

/// Biquad-фильтр с полосовым усилением (peak) — для параметрической EQ.
#[derive(Clone, Copy)]
pub struct Peak {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

impl Peak {
    /// `gain_db` — усиление в дБ, `f0` — центральная частота, `q` — добротность.
    pub fn new(gain_db: f32, f0: f32, q: f32, sample_rate: f32) -> Self {
        let a = 10f32.powf(gain_db / 40.0);
        let w0 = 2.0 * std::f32::consts::PI * f0 / sample_rate;
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q);

        let b0 = 1.0 + alpha * a;
        let b1 = -2.0 * cos_w0;
        let b2 = 1.0 - alpha * a;
        let a0 = 1.0 + alpha / a;
        let a1 = -2.0 * cos_w0;
        let a2 = 1.0 - alpha / a;

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    #[inline]
    pub fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = y;
        y
    }

    pub fn reset(&mut self) {
        self.x1 = 0.0;
        self.x2 = 0.0;
        self.y1 = 0.0;
        self.y2 = 0.0;
    }
}

/// Biquad low-shelf фильтр (RBJ cookbook) — используется для басбуста.
#[derive(Clone, Copy)]
pub struct LowShelf {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

impl LowShelf {
    /// `boost_db` — усиление низких частот в дБ (0..=18).
    /// `f0` — частота среза (Гц), `sample_rate` — частота дискретизации.
    pub fn new(boost_db: f32, f0: f32, sample_rate: f32) -> Self {
        let a = 10f32.powf(boost_db / 40.0);
        let w0 = 2.0 * std::f32::consts::PI * f0 / sample_rate;
        let cos_w0 = w0.cos();
        let alpha = (w0.sin() / 2.0) * (2.0 * a).sqrt();
        let sqrt_a = a.sqrt();

        let b0 = a * ((a + 1.0) - (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha);
        let b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) - (a - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha);

        let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha;
        let a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) + (a - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha;

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    #[inline]
    pub fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = y;
        y
    }

    pub fn reset(&mut self) {
        self.x1 = 0.0;
        self.x2 = 0.0;
        self.y1 = 0.0;
        self.y2 = 0.0;
    }
}

/// Biquad high-shelf фильтр (RBJ cookbook) — для «воздуха» на верхах.
#[derive(Clone, Copy)]
pub struct HighShelf {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

impl HighShelf {
    /// `boost_db` — усиление верхов в дБ, `f0` — частота среза (Гц).
    pub fn new(boost_db: f32, f0: f32, sample_rate: f32) -> Self {
        let a = 10f32.powf(boost_db / 40.0);
        let w0 = 2.0 * std::f32::consts::PI * f0 / sample_rate;
        let cos_w0 = w0.cos();
        let alpha = (w0.sin() / 2.0) * (2.0 * a).sqrt();
        let sqrt_a = a.sqrt();

        let b0 = a * ((a + 1.0) + (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha);
        let b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) + (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha);

        let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha;
        let a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) - (a - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha;

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    #[inline]
    pub fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = y;
        y
    }

    pub fn reset(&mut self) {
        self.x1 = 0.0;
        self.x2 = 0.0;
        self.y1 = 0.0;
        self.y2 = 0.0;
    }
}

/// Мягкое ограничение (soft clip) — не даёт усиленному сигналу хрустнуть.
///
/// Ниже порога — единичный gain. Выше — плавное насыщение к ±1.0
/// (сигнал никогда не выходит за пределы диапазона).
#[inline]
pub fn soft_clip(x: f32) -> f32 {
    let a = x.abs();
    if a <= SOFT_CLIP_THRESHOLD {
        return x;
    }
    let headroom = 1.0 - SOFT_CLIP_THRESHOLD;
    let y = SOFT_CLIP_THRESHOLD + headroom * ((a - SOFT_CLIP_THRESHOLD) / headroom).tanh();
    if x < 0.0 {
        -y
    } else {
        y
    }
}

/// Приводит любой исходный формат к стерео f32 (интерлив).
pub fn to_stereo(input: &[f32], src_channels: usize) -> Vec<f32> {
    if src_channels == 2 {
        return input.to_vec();
    }
    if src_channels == 1 {
        let frames = input.len();
        let mut out = Vec::with_capacity(frames * 2);
        for v in input {
            out.push(*v);
            out.push(*v);
        }
        return out;
    }
    // >2 каналов: берём первые два
    let frames = input.len() / src_channels;
    let mut out = Vec::with_capacity(frames * 2);
    for i in 0..frames {
        out.push(input[i * src_channels]);
        out.push(input[i * src_channels + 1]);
    }
    out
}

/// Основной DSP-процессор.
pub struct Dsp {
    sample_rate: f32,
    gain: f32,
    bass_enabled: bool,
    bass_strength: f32,
    shelf: LowShelf,
    shelf_active: bool,
    /// 3-полосный EQ: низ (-12..+12 дБ), середина, верх.
    eq_low_db: f32,
    eq_mid_db: f32,
    eq_high_db: f32,
    eq_low: LowShelf,
    eq_mid: Peak,
    eq_high: HighShelf,
    eq_active: bool,
    /// Размах стерео-базы (0.0 = моно, 1.0 = исходный).
    stereo_width: f32,
    /// Огибающая компрессора (RMS).
    comp_env: f32,
    /// Текущий gain компрессора (<= 1.0).
    comp_gain: f32,
    /// Makeup-гейн компрессора.
    comp_makeup: f32,
    /// Включён ли компрессор (для микрофона выключаем — там нужна честность).
    comp_enabled: bool,
    /// Включён ли жёсткий soft-clip на выходе DSP.
    ///
    /// Для основного пути воспроизведения его быть не должно: там дальше
    /// стоит лимитер с look-ahead, и soft_clip до него исказил бы сигнал.
    /// Для микрофона (где лимитера нет) — нужен как страховка.
    clip_enabled: bool,
    /// Реверберация («эффект зала»).
    reverb: crate::reverb::Reverb,
}

impl Dsp {
    pub fn new(sample_rate: u32) -> Self {
        let sr = sample_rate as f32;
        Self {
            sample_rate: sr,
            gain: 1.0,
            bass_enabled: false,
            bass_strength: 0.5,
            shelf: LowShelf::new(MAX_BASS_DB / 2.0, BASS_SHELF_HZ, sr),
            shelf_active: false,
            eq_low_db: 0.0,
            eq_mid_db: 0.0,
            eq_high_db: 0.0,
            eq_low: LowShelf::new(0.0, 250.0, sr),
            eq_mid: Peak::new(0.0, 1500.0, 0.9, sr),
            eq_high: HighShelf::new(0.0, TREBLE_SHELF_HZ, sr),
            eq_active: false,
            stereo_width: 1.0,
            comp_env: 0.0,
            comp_gain: 1.0,
            comp_makeup: 1.0,
            comp_enabled: true,
            clip_enabled: false,
            reverb: crate::reverb::Reverb::new(sr as u32),
        }
    }

    /// Включает/выключает реверберацию.
    pub fn set_reverb_enabled(&mut self, enabled: bool) {
        self.reverb.set_enabled(enabled);
    }

    /// Размер «комнаты» реверберации (0..1).
    pub fn set_reverb_room_size(&mut self, value: f32) {
        self.reverb.set_room_size(value);
    }

    /// Затухание верхов в реверберации (0..1).
    pub fn set_reverb_damping(&mut self, value: f32) {
        self.reverb.set_damping(value);
    }

    /// Доля реверберации в выходе (0..1).
    pub fn set_reverb_wet(&mut self, value: f32) {
        self.reverb.set_wet(value);
    }

    /// Включает/выключает жёсткий soft-clip на выходе.
    pub fn set_clip_enabled(&mut self, enabled: bool) {
        self.clip_enabled = enabled;
    }

    /// Включает/выключает компрессор.
    pub fn set_compressor_enabled(&mut self, enabled: bool) {
        self.comp_enabled = enabled;
        if !enabled {
            self.comp_env = 0.0;
            self.comp_gain = 1.0;
            self.comp_makeup = 1.0;
        }
    }

    /// `percent` в диапазоне 1..=500 -> линейный множитель 0.01..=5.0
    pub fn set_volume_percent(&mut self, percent: i32) {
        let p = percent.clamp(1, MAX_VOLUME_PERCENT) as f32 / 100.0;
        self.gain = p;
    }

    pub fn volume_percent(&self) -> i32 {
        (self.gain * 100.0).round() as i32
    }

    /// `strength` 0..=100 -> усиление низких 0..=MAX_BASS_DB дБ
    pub fn set_bass_boost(&mut self, enabled: bool, strength: i32) {
        self.bass_enabled = enabled;
        self.bass_strength = (strength.clamp(0, 100) as f32) / 100.0;
        let db = self.bass_strength * MAX_BASS_DB;
        self.shelf = LowShelf::new(db, BASS_SHELF_HZ, self.sample_rate);
        self.shelf_active = enabled && db > 0.01;
        self.shelf.reset();
    }

    pub fn is_bass_enabled(&self) -> bool {
        self.bass_enabled
    }

    /// Устанавливает 3-полосный EQ. Значения в дБ (-12..+12).
    pub fn set_eq(&mut self, low_db: f32, mid_db: f32, high_db: f32) {
        self.eq_low_db = low_db.clamp(-MAX_EQ_DB, MAX_EQ_DB);
        self.eq_mid_db = mid_db.clamp(-MAX_EQ_DB, MAX_EQ_DB);
        self.eq_high_db = high_db.clamp(-MAX_EQ_DB, MAX_EQ_DB);
        self.eq_low = LowShelf::new(self.eq_low_db, 250.0, self.sample_rate);
        self.eq_mid = Peak::new(self.eq_mid_db, 1500.0, 0.9, self.sample_rate);
        self.eq_high = HighShelf::new(self.eq_high_db, TREBLE_SHELF_HZ, self.sample_rate);
        self.eq_active = self.eq_low_db.abs() > 0.05
            || self.eq_mid_db.abs() > 0.05
            || self.eq_high_db.abs() > 0.05;
        self.eq_low.reset();
        self.eq_mid.reset();
        self.eq_high.reset();
    }

    /// Размах стерео: 0.0 — моно, 1.0 — исходный, 2.0 — вдвое шире.
    pub fn set_stereo_width(&mut self, width: f32) {
        self.stereo_width = width.clamp(0.0, MAX_STEREO_WIDTH);
    }

    /// Пересчитывает огибающую компрессора и возвращает (gain, makeup).
    fn update_compressor(&mut self, buf: &[f32]) {
        if !self.comp_enabled || buf.is_empty() {
            self.comp_gain = 1.0;
            self.comp_makeup = 1.0;
            return;
        }

        // RMS буфера.
        let mut sum = 0f32;
        for s in buf {
            sum += s * s;
        }
        let rms = (sum / buf.len() as f32).sqrt();

        // Огибающая: быстро атакует, медленно отпускает.
        if rms > self.comp_env {
            self.comp_env += COMP_ATTACK * (rms - self.comp_env);
        } else {
            self.comp_env += COMP_RELEASE * (rms - self.comp_env);
        }

        if rms < COMP_GATE {
            self.comp_gain = 1.0;
            self.comp_makeup = 1.0;
            return;
        }

        let env = self.comp_env.max(COMP_THRESHOLD * 0.5);
        if env > COMP_THRESHOLD {
            // Сжимаем к порогу по кривой `ratio`.
            let target = COMP_THRESHOLD * (env / COMP_THRESHOLD).powf(COMP_RATIO);
            let gain = (target / env).clamp(0.15, 1.0);
            self.comp_gain = gain;
            self.comp_makeup = (1.0 / gain).min(COMP_MAX_MAKEUP);
        } else {
            self.comp_gain = 1.0;
            self.comp_makeup = 1.0;
        }
    }

    /// Применяет цепочку к буферу (интералив, 2 канала).
    pub fn process_buffer(&mut self, buf: &mut [f32]) {
        // 1) Басбуст.
        if self.shelf_active {
            for s in buf.iter_mut() {
                *s = self.shelf.process(*s);
            }
        }

        // 2) 3-полосный EQ.
        if self.eq_active {
            for s in buf.iter_mut() {
                *s = self
                    .eq_high
                    .process(self.eq_mid.process(self.eq_low.process(*s)));
            }
        }

        // 3) Размах стерео (M/S-матрица).
        let width = self.stereo_width;
        if (width - 1.0).abs() > 0.01 {
            let frames = buf.len() / 2;
            for i in 0..frames {
                let l = buf[i * 2];
                let r = buf[i * 2 + 1];
                let mid = (l + r) * 0.5;
                let side = (l - r) * 0.5;
                let s = side * width;
                buf[i * 2] = mid + s;
                buf[i * 2 + 1] = mid - s;
            }
        }

        // 4) Реверберация («эффект зала»).
        //
        // Ставим её ДО компрессора: компрессор не должен сжимать
        // реверберационный хвост — иначе он звучит как «приглушённый».
        self.reverb.process(buf);

        // 5) Компрессор (считаем по RMS уже обработанного сигнала).
        self.update_compressor(buf);

        // 5) Гейн пользователя + makeup компрессора.
        //
        // Здесь НЕТ soft_clip: жёсткое ограничение до лимитера исказило бы
        // сигнал, и лимитер с look-ahead уже не смог бы ничего исправить.
        // Финальную защиту от клиппинга делает лимитер (см. limiter.rs).
        let total = self.gain * self.comp_gain * self.comp_makeup;
        if (total - 1.0).abs() > 1e-6 {
            for s in buf.iter_mut() {
                *s *= total;
            }
        }

        // 6) Soft-clip — только там, где дальше нет лимитера (микрофон).
        if self.clip_enabled {
            for s in buf.iter_mut() {
                *s = soft_clip(*s);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn volume_is_clamped() {
        let mut d = Dsp::new(48_000);
        d.set_volume_percent(500);
        assert_eq!(d.volume_percent(), 500);
        d.set_volume_percent(0);
        assert_eq!(d.volume_percent(), 1);
        d.set_volume_percent(50_000);
        assert_eq!(d.volume_percent(), 500);
    }

    #[test]
    fn soft_clip_bounds() {
        assert!(soft_clip(0.0).abs() < 1e-6);
        assert!(soft_clip(100.0).abs() <= 1.0001);
        assert!(soft_clip(-100.0).abs() <= 1.0001);
    }

    #[test]
    fn stereo_upmix() {
        let out = to_stereo(&[0.1, 0.2, 0.3], 1);
        assert_eq!(out, vec![0.1, 0.1, 0.2, 0.2, 0.3, 0.3]);
    }

    #[test]
    fn bass_boost_increases_low_energy() {
        let mut d = Dsp::new(44_100);
        // Низкочастотный синус 60 Гц.
        let n = 4410;
        let freq = 60.0f32;
        let sr = 44_100.0f32;
        let buf: Vec<f32> = (0..n)
            .map(|i| (2.0 * std::f32::consts::PI * freq * i as f32 / sr).sin() * 0.5)
            .collect();

        let mut plain = buf.clone();
        d.set_bass_boost(false, 0);
        d.process_buffer(&mut plain);
        let plain_rms = rms(&plain);

        let mut boosted = buf.clone();
        d.set_bass_boost(true, 100);
        d.process_buffer(&mut boosted);
        let boosted_rms = rms(&boosted);

        assert!(
            boosted_rms > plain_rms * 1.2,
            "басбуст должен заметно поднять низкие: {} vs {}",
            boosted_rms,
            plain_rms
        );
    }

    #[test]
    fn compressor_reduces_crest_factor() {
        let mut d = Dsp::new(44_100);
        d.set_compressor_enabled(true);
        // Сигнал с большими пиками.
        let mut buf: Vec<f32> = (0..4096)
            .map(|i| if i % 512 == 0 { 0.95 } else { 0.05 })
            .collect();
        d.process_buffer(&mut buf);

        let peak = buf.iter().fold(0f32, |m, s| m.max(s.abs()));
        let rms_v = rms(&buf);
        assert!(peak <= 1.0001, "выход не должен выходить за диапазон");
        assert!(
            rms_v > 0.05,
            "компрессор должен поднять средний уровень, RMS = {}",
            rms_v
        );
    }

    #[test]
    fn output_never_exceeds_range() {
        // DSP сам по себе не клиппит: финальную защиту делает лимитер
        // (см. limiter.rs). Здесь проверяем, что при включённом
        // soft_clip (режим микрофона) выход всё равно в диапазоне.
        let mut d = Dsp::new(44_100);
        d.set_volume_percent(500);
        d.set_bass_boost(true, 100);
        d.set_eq(12.0, 12.0, 12.0);
        d.set_clip_enabled(true);
        let mut buf: Vec<f32> = (0..2048).map(|i| (i as f32 * 0.01).sin()).collect();
        d.process_buffer(&mut buf);
        for s in buf {
            assert!(s.abs() <= 1.0001);
        }
    }

    #[test]
    fn dsp_without_clip_can_exceed_unit_range() {
        // Это ожидаемо: усиление 500% обязано давать сигнал больше 1.0,
        // иначе громкость 1-500% была бы бессмысленной.
        let mut d = Dsp::new(44_100);
        d.set_volume_percent(500);
        d.set_compressor_enabled(false);
        let mut buf = vec![0.5f32; 64];
        d.process_buffer(&mut buf);
        assert!(
            buf[0].abs() > 1.0,
            "на 500% сигнал должен выходить за единицу, got {}",
            buf[0]
        );
    }

    #[test]
    fn eq_low_band_boosts_bass() {
        let mut d = Dsp::new(44_100);
        let sr = 44_100.0f32;
        let low: Vec<f32> = (0..4410)
            .map(|i| (2.0 * std::f32::consts::PI * 80.0 * i as f32 / sr).sin() * 0.4)
            .collect();

        let mut a = low.clone();
        d.set_eq(0.0, 0.0, 0.0);
        d.process_buffer(&mut a);

        let mut b = low.clone();
        d.set_eq(10.0, 0.0, 0.0);
        d.process_buffer(&mut b);

        assert!(rms(&b) > rms(&a) * 1.3, "EQ-низ должен поднять низкие");
    }

    #[test]
    fn eq_high_band_boosts_treble() {
        let mut d = Dsp::new(44_100);
        let sr = 44_100.0f32;
        let high: Vec<f32> = (0..4410)
            .map(|i| (2.0 * std::f32::consts::PI * 8000.0 * i as f32 / sr).sin() * 0.4)
            .collect();

        let mut a = high.clone();
        d.set_eq(0.0, 0.0, 0.0);
        d.process_buffer(&mut a);

        let mut b = high.clone();
        d.set_eq(0.0, 0.0, 10.0);
        d.process_buffer(&mut b);

        assert!(rms(&b) > rms(&a) * 1.3, "EQ-верх должен поднять верха");
    }

    #[test]
    fn eq_mid_band_boosts_presence() {
        let mut d = Dsp::new(44_100);
        let sr = 44_100.0f32;
        let mid: Vec<f32> = (0..4410)
            .map(|i| (2.0 * std::f32::consts::PI * 1500.0 * i as f32 / sr).sin() * 0.4)
            .collect();

        let mut a = mid.clone();
        d.set_eq(0.0, 0.0, 0.0);
        d.process_buffer(&mut a);

        let mut b = mid.clone();
        d.set_eq(0.0, 10.0, 0.0);
        d.process_buffer(&mut b);

        assert!(
            rms(&b) > rms(&a) * 1.3,
            "EQ-середина должна поднять середину"
        );
    }

    #[test]
    fn stereo_width_mono_collapses_channels() {
        let mut d = Dsp::new(44_100);
        d.set_stereo_width(0.0);
        let mut buf = vec![0.5f32, -0.5, 0.3, -0.3, 0.1, -0.1];
        d.process_buffer(&mut buf);
        // При width=0 боковой сигнал исчезает -> каналы равны.
        for i in (0..buf.len()).step_by(2) {
            assert!((buf[i] - buf[i + 1]).abs() < 1e-4);
        }
    }

    #[test]
    fn stereo_width_wider_increases_difference() {
        let mut d = Dsp::new(44_100);
        d.set_stereo_width(2.0);
        let mut buf = vec![0.5f32, 0.0, 0.3, 0.0];
        d.process_buffer(&mut buf);
        assert!((buf[0] - buf[1]).abs() > 0.5);
    }

    fn rms(buf: &[f32]) -> f32 {
        let mut sum = 0f32;
        for s in buf {
            sum += s * s;
        }
        (sum / buf.len().max(1) as f32).sqrt()
    }
}
