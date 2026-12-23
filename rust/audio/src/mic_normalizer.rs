//! Нормализация сигнала микрофона.
//!
//! ## Зачем
//!
//! Микрофон телефона выдаёт сигнал с громкостью, сильно зависящей от
//! расстояния до говорящего, от конкретной модели устройства и от
//! настроек чувствительности. Тихий голос может давать RMS 0.01 — такой
//! сигнал невозможно услышать в наушниках.
//!
//! При этом для мониторинга «как слышат другие» важна **разборчивость**,
//! а не абсолютная верность уровня. Поэтому применяется мягкая
//! нормализация: тихие фрагменты поднимаются, громкие — почти не
//! трогаются.
//!
//! ## Как это работает
//!
//! * Считается RMS блока.
//! * Если RMS ниже целевого — усиление растёт (с ограничением скорости,
//!   чтобы не было «накачки» между блоками).
//! * Если RMS выше целевого — усиление падает быстрее, чем растёт.
//! * Усиление ограничено диапазоном, иначе тишина в комнате усилилась бы
//!   до шума самонастройки.
//!
//! Это классическая разновидность AGC (automatic gain control) с
//! асимметричной скоростью реакции: атака быстрая, восстановление
//! медленное — как в настоящих микрофонных процессорах.

/// Целевой RMS нормализованного сигнала.
const TARGET_RMS: f32 = 0.12;

/// Минимальное усиление (не даём тишине превратиться в шум).
const MIN_GAIN: f32 = 0.5;

/// Максимальное усиление.
const MAX_GAIN: f32 = 12.0;

/// Насколько быстро усиление растёт (за блок).
const ATTACK_UP: f32 = 0.35;

/// Насколько быстро усиление падает (за блок).
const ATTACK_DOWN: f32 = 0.6;

/// Сколько фреймов в начале сеанса пропускаем.
///
/// Считается в фреймах, а не в блоках: размер блока может быть
/// любым, а «щелчок» старта — это первые миллисекунды сигнала.
/// 256 фреймов при 44.1 кГц — примерно 6 мс.
const WARMUP_FRAMES: usize = 256;

/// Нормализатор громкости микрофона.
pub struct MicNormalizer {
    /// Текущее усиление.
    gain: f32,
    /// Сколько фреймов прошло (для мягкого старта).
    warmup: usize,
}

impl MicNormalizer {
    pub fn new() -> Self {
        Self {
            gain: 1.0,
            warmup: 0,
        }
    }

    /// Сбрасывает состояние (новый сеанс записи).
    pub fn reset(&mut self) {
        self.gain = 1.0;
        self.warmup = 0;
    }

    /// Текущее усиление (для отладки/индикации).
    pub fn gain(&self) -> f32 {
        self.gain
    }

    /// Обрабатывает блок на месте.
    pub fn process(&mut self, buf: &mut [f32]) {
        if buf.is_empty() {
            return;
        }

        // Первые фреймы пропускаем: они содержат «щелчок» старта
        // и приводят к выбросу усиления. Сигнал при этом не
        // изменяется — просто не усиливается.
        let frames = buf.len() / 2;
        let skip = WARMUP_FRAMES.saturating_sub(self.warmup).min(frames);
        if skip > 0 {
            self.warmup += skip;
            if skip == frames {
                return;
            }
        }

        // RMS блока.
        let active = &buf[skip * 2..];
        let mut sum = 0f64;
        for s in active.iter() {
            sum += (*s as f64) * (*s as f64);
        }
        let rms = (sum / active.len() as f64).sqrt() as f32;

        // Тишина — усиление не трогаем, иначе поднимем собственный шум.
        if rms < 0.0008 {
            return;
        }

        let target = (TARGET_RMS / rms).clamp(MIN_GAIN, MAX_GAIN);

        if target < self.gain {
            // Сигнал громче нужного — убавляем быстро.
            self.gain += (target - self.gain) * ATTACK_DOWN;
        } else {
            // Сигнал тише нужного — поднимаем медленно.
            self.gain += (target - self.gain) * ATTACK_UP;
        }
        self.gain = self.gain.clamp(MIN_GAIN, MAX_GAIN);

        for s in buf[skip * 2..].iter_mut() {
            *s *= self.gain;
        }
    }
}

impl Default for MicNormalizer {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rms(buf: &[f32]) -> f32 {
        let sum: f64 = buf.iter().map(|s| (*s as f64) * (*s as f64)).sum();
        (sum / buf.len() as f64).sqrt() as f32
    }

    #[test]
    fn quiet_signal_is_amplified() {
        let mut n = MicNormalizer::new();
        // Тихий сигнал (RMS ~0.01).
        let mut buf: Vec<f32> = (0..1024).map(|i| (i as f32 * 0.01).sin() * 0.014).collect();
        let before = rms(&buf);

        // Прогреваем нормализатор.
        for _ in 0..10 {
            let mut b = buf.clone();
            n.process(&mut b);
            buf = b;
        }
        let after = rms(&buf);

        assert!(
            after > before * 2.0,
            "тихий сигнал должен усиливаться: {} -> {}",
            before,
            after
        );
    }

    #[test]
    fn loud_signal_is_attenuated() {
        let mut n = MicNormalizer::new();
        let mut buf: Vec<f32> = (0..1024).map(|i| (i as f32 * 0.01).sin() * 0.9).collect();
        let before = rms(&buf);

        for _ in 0..10 {
            let mut b = buf.clone();
            n.process(&mut b);
            buf = b;
        }
        let after = rms(&buf);

        assert!(
            after < before * 0.6,
            "громкий сигнал должен приглушаться: {} -> {}",
            before,
            after
        );
    }

    #[test]
    fn silence_is_not_amplified() {
        let mut n = MicNormalizer::new();
        let mut buf = vec![0.0f32; 1024];
        for _ in 0..20 {
            n.process(&mut buf);
        }
        assert!(
            buf.iter().all(|s| s.abs() == 0.0),
            "тишина не должна превращаться в шум"
        );
    }

    #[test]
    fn gain_stays_within_bounds() {
        let mut n = MicNormalizer::new();
        let mut loud = vec![1.0f32; 1024];
        for _ in 0..50 {
            n.process(&mut loud);
        }
        assert!(n.gain() >= MIN_GAIN && n.gain() <= MAX_GAIN);
    }
}
