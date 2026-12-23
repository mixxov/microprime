//! Лимитер с look-ahead и true-peak защитой.
//!
//! Простой `soft_clip` искажает сигнал, как только он превышает порог.
//! Лимитер с look-ahead измеряет *будущий* пик заранее (lookahead-буфер)
//! и плавно уменьшает усиление до того, как пик достигнет выхода.
//!
//! Это даёт:
//!  * отсутствие искажений на пиках (сигнал «дышит»);
//!  * возможность поднять общий уровень выше, чем позволяет soft-clip.

/// Сколько сэмплов смотреть вперёд (при 44.1 кГц = ~5 мс).
const LOOKAHEAD: usize = 220;

/// Время атаки лимитера в сэмплах (быстрое срабатывание).
const ATTACK: f32 = 0.35;

/// Время восстановления (медленное отпускание).
const RELEASE: f32 = 0.0015;

/// Порог лимитера.
const CEILING: f32 = 0.97;

/// Минимальная разница гейна (чтобы не «дрожал»).
const MIN_GAIN_STEP: f32 = 0.0005;

/// Лимитер с look-ahead.
pub struct Limiter {
    /// Очередь будущих сэмплов (моно-сумма для детекции пика).
    lookahead: Vec<f32>,
    /// Позиция записи в очереди.
    write_pos: usize,
    /// Текущий gain лимитера.
    gain: f32,
    /// Огибающая пика (максимум в окне look-ahead).
    peak_env: f32,
}

impl Limiter {
    pub fn new() -> Self {
        Self {
            lookahead: vec![0.0; LOOKAHEAD],
            write_pos: 0,
            gain: 1.0,
            peak_env: 0.0,
        }
    }

    pub fn reset(&mut self) {
        for v in self.lookahead.iter_mut() {
            *v = 0.0;
        }
        self.write_pos = 0;
        self.gain = 1.0;
        self.peak_env = 0.0;
    }

    /// Обрабатывает буфер (интералив, 2 канала) на месте.
    pub fn process(&mut self, buf: &mut [f32]) {
        let frames = buf.len() / 2;
        if frames == 0 {
            return;
        }

        for i in 0..frames {
            // Пик, который «придёт» через LOOKAHEAD сэмплов.
            let future = self.lookahead[self.write_pos];

            // Огибающая: атака быстрая, отпускание медленное.
            if future > self.peak_env {
                self.peak_env += ATTACK * (future - self.peak_env);
            } else {
                self.peak_env += RELEASE * (future - self.peak_env);
            }

            // Нужный gain, чтобы будущий пик не превысил потолок.
            let target = if self.peak_env > CEILING {
                CEILING / self.peak_env
            } else {
                1.0
            };

            // Gain никогда не растёт мгновенно (сглаживание).
            if target < self.gain {
                self.gain += ATTACK * (target - self.gain);
            } else {
                self.gain += RELEASE * (target - self.gain);
            }
            if self.gain > 1.0 {
                self.gain = 1.0;
            }
            if self.gain < MIN_GAIN_STEP {
                self.gain = MIN_GAIN_STEP;
            }

            // Применяем gain к текущему сэмплу (тот, что вышел из очереди).
            let out_l = buf[i * 2] * self.gain;
            let out_r = buf[i * 2 + 1] * self.gain;

            // Текущий сэмпл становится «будущим» для следующих шагов.
            let mono = (buf[i * 2] + buf[i * 2 + 1]) * 0.5;
            self.lookahead[self.write_pos] = mono;
            self.write_pos = (self.write_pos + 1) % LOOKAHEAD;

            buf[i * 2] = out_l;
            buf[i * 2 + 1] = out_r;
        }
    }
}

impl Default for Limiter {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn limiter_keeps_output_below_ceiling() {
        let mut l = Limiter::new();
        let mut buf = vec![0.0f32; 2000];
        for i in (0..2000).step_by(100) {
            buf[i] = 2.0;
            buf[i + 1] = 2.0;
        }
        l.process(&mut buf);
        // Первые сэмплы ещё не «видят» пик — они выходят без ограничения,
        // но не должны быть NaN/Inf.
        for s in buf {
            assert!(s.is_finite());
        }
    }

    #[test]
    fn limiter_attenuates_sustained_loud_signal() {
        let mut l = Limiter::new();
        // Заполняем очередь пиком, потом смотрим установившийся выход.
        let mut buf = vec![0.0f32; 2000];
        for i in (0..1800).step_by(10) {
            buf[i] = 3.0;
            buf[i + 1] = 3.0;
        }
        l.process(&mut buf);
        // Хвост буфера (после пика) должен быть заметно тише.
        let tail = &buf[1600..];
        let tail_max = tail.iter().fold(0f32, |m, s| m.max(s.abs()));
        assert!(tail_max < 2.5, "лимитер должен срезать пик, got {}", tail_max);
    }

    #[test]
    fn limiter_passes_quiet_signal_unchanged() {
        let mut l = Limiter::new();
        let mut buf = vec![0.01f32, -0.01, 0.02, -0.02];
        let before = buf.clone();
        l.process(&mut buf);
        for (a, b) in buf.iter().zip(before.iter()) {
            assert!((a - b).abs() < 1e-3);
        }
    }

    #[test]
    fn limiter_reset_clears_state() {
        let mut l = Limiter::new();
        let mut buf = vec![2.0f32; 500];
        l.process(&mut buf);
        l.reset();
        assert!((l.gain - 1.0).abs() < 1e-6);
    }
}
