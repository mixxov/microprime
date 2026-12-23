//! Нормализация громкости между треками.
//!
//! ## Зачем
//!
//! Разные записи сделаны с разной громкостью: один трек записан на
//! -6 дБ, другой «выжат» до 0 дБ. При переключении громкость прыгает —
//! то тихо, то оглушительно. Это раздражает и не даёт нормально
//! работать усилению: если трек и так тихий, «500%» не вытягивает его.
//!
//! Здесь реализована **нормализация на основе пиков** (peak
//! normalization) с задержкой — классический подход, который:
//!
//!  * не требует предварительного анализа всего файла (важно: треки
//!    читаются потоково, целиком в памяти их нет);
//!  * выравнивает громкость между треками;
//!  * не «съедает» динамику, как это делает RMS-нормализация с
//!    компрессором.
//!
//! ## Как это работает
//!
//! 1. Считаем пик (максимум абсолютных значений) в скользящем окне.
//! 2. Если пик выше целевого — убавляем гейн (быстро).
//! 3. Если пик ниже целевого — поднимаем гейн (медленно, и только до
//!    предела, иначе тишина превратится в шум).
//!
//! Гейн применяется к уже обработанному сигналу, но **до** лимитера —
//! так лимитер всё ещё может поймать пики, если усиление оказалось
//! слишком сильным.

/// Целевой пик нормализованного сигнала.
///
/// 0.89 ≈ -1 дБ — стандартное значение для нормализации: оставляет
/// небольшой запас, чтобы лимитеру было что делать.
const TARGET_PEAK: f32 = 0.89;

/// Минимальное усиление (тишину не поднимаем).
const MIN_GAIN: f32 = 0.5;

/// Максимальное усиление (+12 дБ).
const MAX_GAIN: f32 = 4.0;

/// Скорость убавления гейна (за блок).
const ATTACK_DOWN: f32 = 0.5;

/// Скорость повышения гейна (за блок).
const ATTACK_UP: f32 = 0.08;

/// Нормализатор громкости трека.
pub struct TrackNormalizer {
    /// Текущее усиление.
    gain: f32,
    /// Пик текущего блока.
    peak: f32,
    /// Накопленный (медленный) пик — устойчивый ориентир громкости.
    peak_avg: f32,
    /// Сколько блоков прошло (мягкий старт).
    warmup: u32,
}

impl TrackNormalizer {
    pub fn new() -> Self {
        Self {
            gain: 1.0,
            peak: 0.0,
            peak_avg: 0.0,
            warmup: 0,
        }
    }

    /// Сбрасывает состояние (новый трек).
    pub fn reset(&mut self) {
        self.gain = 1.0;
        self.peak = 0.0;
        self.peak_avg = 0.0;
        self.warmup = 0;
    }

    /// Текущее усиление.
    pub fn gain(&self) -> f32 {
        self.gain
    }

    /// Обрабатывает блок на месте.
    pub fn process(&mut self, buf: &mut [f32]) {
        if buf.is_empty() {
            return;
        }

        // Пик блока.
        let mut peak = 0f32;
        for s in buf.iter() {
            let a = s.abs();
            if a > peak {
                peak = a;
            }
        }
        self.peak = peak;

        // Первые блоки пропускаем — они содержат «щелчок» старта.
        if self.warmup < 3 {
            self.warmup += 1;
            return;
        }

        // Усреднённый пик — медленный ориентир, чтобы гейн не дёргался
        // на каждом отдельном громком фрагменте.
        if self.peak_avg <= 0.0 {
            self.peak_avg = peak;
        } else {
            self.peak_avg = self.peak_avg * 0.95 + peak * 0.05;
        }

        // Тишина — гейн не трогаем.
        if self.peak_avg < 0.001 {
            return;
        }

        let target = (TARGET_PEAK / self.peak_avg).clamp(MIN_GAIN, MAX_GAIN);

        if target < self.gain {
            // Трек громче нужного — убавляем быстро.
            self.gain += (target - self.gain) * ATTACK_DOWN;
        } else {
            // Трек тише нужного — поднимаем медленно.
            self.gain += (target - self.gain) * ATTACK_UP;
        }
        self.gain = self.gain.clamp(MIN_GAIN, MAX_GAIN);

        for s in buf.iter_mut() {
            *s *= self.gain;
        }
    }
}

impl Default for TrackNormalizer {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn peak(buf: &[f32]) -> f32 {
        buf.iter().fold(0f32, |acc, s| acc.max(s.abs()))
    }

    #[test]
    fn quiet_track_is_amplified() {
        let mut n = TrackNormalizer::new();
        let mut buf: Vec<f32> = (0..1024).map(|i| (i as f32 * 0.01).sin() * 0.05).collect();
        let before = peak(&buf);

        for _ in 0..20 {
            let mut b = buf.clone();
            n.process(&mut b);
            buf = b;
        }
        assert!(
            peak(&buf) > before * 1.5,
            "тихий трек должен усиливаться: {} -> {}",
            before,
            peak(&buf)
        );
    }

    #[test]
    fn loud_track_is_attenuated() {
        let mut n = TrackNormalizer::new();
        let mut buf: Vec<f32> = (0..1024).map(|i| (i as f32 * 0.01).sin() * 0.95).collect();
        let before = peak(&buf);

        for _ in 0..20 {
            let mut b = buf.clone();
            n.process(&mut b);
            buf = b;
        }
        assert!(
            peak(&buf) < before * 0.8,
            "громкий трек должен приглушаться: {} -> {}",
            before,
            peak(&buf)
        );
    }

    #[test]
    fn silence_is_not_amplified() {
        let mut n = TrackNormalizer::new();
        let mut buf = vec![0.0f32; 1024];
        for _ in 0..30 {
            n.process(&mut buf);
        }
        assert!(
            buf.iter().all(|s| s.abs() == 0.0),
            "тишина не должна превратиться в шум"
        );
    }

    #[test]
    fn gain_stays_within_bounds() {
        let mut n = TrackNormalizer::new();
        let mut loud = vec![1.0f32; 1024];
        for _ in 0..50 {
            n.process(&mut loud);
        }
        assert!(n.gain() >= MIN_GAIN && n.gain() <= MAX_GAIN);

        let mut n2 = TrackNormalizer::new();
        let mut quiet = vec![0.001f32; 1024];
        for _ in 0..50 {
            n2.process(&mut quiet);
        }
        assert!(n2.gain() >= MIN_GAIN && n2.gain() <= MAX_GAIN);
    }

    #[test]
    fn normalizer_does_not_clip() {
        let mut n = TrackNormalizer::new();
        let mut buf: Vec<f32> = (0..1024).map(|i| (i as f32 * 0.01).sin() * 0.5).collect();
        for _ in 0..30 {
            let mut b = buf.clone();
            n.process(&mut b);
            buf = b;
        }
        assert!(
            peak(&buf) <= 1.001,
            "нормализатор не должен выводить за единицу, got {}",
            peak(&buf)
        );
    }
}
