//! DSP ядро MicroPrime.
//!
//! Поток: декодированный PCM -> (upmix в стерео) -> ресемплинг -> гейн (1-300%)
//! -> басбуст -> мягкий лимитер -> выход в i16.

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
    /// `boost_db` — усиление низких частот в дБ (0..=12).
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
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2 - self.a1 * self.y1 - self.a2 * self.y2;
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

/// Порог, до которого сигнал проходит без изменений.
const SOFT_CLIP_THRESHOLD: f32 = 0.7;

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
        for i in 0..frames {
            let v = input[i];
            out.push(v);
            out.push(v);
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

/// Основной DSP-процессор: громкость 1-300% + басбуст + лимитер.
pub struct Dsp {
    sample_rate: f32,
    gain: f32,
    bass_enabled: bool,
    bass_strength: f32,
    shelf: LowShelf,
    shelf_active: bool,
}

impl Dsp {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            sample_rate: sample_rate as f32,
            gain: 1.0,
            bass_enabled: false,
            bass_strength: 0.5,
            shelf: LowShelf::new(6.0, 120.0, sample_rate as f32),
            shelf_active: false,
        }
    }

    /// `percent` в диапазоне 1..=300 -> линейный множитель 0.01..=3.0
    pub fn set_volume_percent(&mut self, percent: i32) {
        let p = percent.clamp(1, 300) as f32 / 100.0;
        self.gain = p;
    }

    pub fn volume_percent(&self) -> i32 {
        (self.gain * 100.0).round() as i32
    }

    /// `strength` 0..=100 -> усиление низких 0..=12 дБ
    pub fn set_bass_boost(&mut self, enabled: bool, strength: i32) {
        self.bass_enabled = enabled;
        self.bass_strength = (strength.clamp(0, 100) as f32) / 100.0;
        let db = self.bass_strength * 12.0;
        self.shelf = LowShelf::new(db, 120.0, self.sample_rate);
        self.shelf_active = enabled && db > 0.01;
        self.shelf.reset();
    }

    pub fn is_bass_enabled(&self) -> bool {
        self.bass_enabled
    }

    /// Применяет цепочку к буферу (интералив, 2 канала).
    pub fn process_buffer(&mut self, buf: &mut [f32]) {
        if self.shelf_active {
            for s in buf.iter_mut() {
                let v = *s * self.gain;
                *s = soft_clip(self.shelf.process(v));
            }
        } else {
            for s in buf.iter_mut() {
                let v = *s * self.gain;
                *s = soft_clip(v);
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
        d.set_volume_percent(300);
        assert_eq!(d.volume_percent(), 300);
        d.set_volume_percent(0);
        assert_eq!(d.volume_percent(), 1);
        d.set_volume_percent(50_000);
        assert_eq!(d.volume_percent(), 300);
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
}
