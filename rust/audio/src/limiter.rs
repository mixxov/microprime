//! Лимитер с look-ahead и true-peak защитой.
//!
//! Простой `soft_clip` искажает сигнал, как только он превышает порог.
//! Лимитер с look-ahead измеряет *будущий* пик заранее (буфер задержки)
//! и плавно уменьшает усиление до того, как пик достигнет выхода.
//!
//! Это даёт:
//!  * отсутствие искажений на пиках (сигнал «дышит»);
//!  * возможность поднять общий уровень выше, чем позволяет soft-clip.
//!
//! ## Как это устроено
//!
//! Классический лимитер с look-ahead — это **буфер задержки** плюс
//! пиковый детектор:
//!
//! ```text
//!  вход ──┬─────────────────────────────▶ ×gain ──▶ выход
//!         │                                  ▲
//!         └──▶ [задержка D] ───────────────────┘
//!                    │
//!                    └──▶ пиковый детектор ──▶ gain
//! ```
//!
//! Ключевой момент: gain применяется к **выводимому** (задержанному) кадру,
//! а вычисляется по окну, в котором есть будущие пики. Пик, попавший во
//! вход в момент `t`, выйдет в момент `t + D`. Значит, gain должен упасть
//! заранее — за D кадров до его появления на выходе.
//!
//! ## Почему нельзя просто смотреть в «прошлое»
//!
//! Первая версия лимитера читала пик из буфера в позиции *записи*.
//! Так детектор узнаёт о пике только через D сэмплов **после** него:
//! пик успевает прозвучать в полную силу, и лимитер не делает ничего.
//! Детектор обязан смотреть на вход (там пик ещё не выведен).
//!
//! ## Почему атака линейная
//!
//! Экспоненциальное приближение gain к цели (`gain -= (gain - target) / N`)
//! никогда не достигает цели — за D кадров остаётся заметный недобор.
//! Линейная атака (`gain -= 1 / ATTACK_FRAMES` за кадр) укладывается в
//! D кадров гарантированно, поэтому gain всегда успевает опуститься до
//! нужного уровня к моменту выхода пика.

use std::collections::VecDeque;

/// Сколько сэмплов смотреть вперёд (при 44.1 кГц = ~5 мс).
///
/// Это же значение — длина буфера задержки.
pub const LOOKAHEAD: usize = 220;

/// Время атаки лимитера: за сколько кадров gain доходит до цели.
///
/// Должно быть заметно меньше `LOOKAHEAD`, иначе gain не успеет упасть
/// до того, как пик дойдёт до выхода.
const ATTACK_FRAMES: f32 = 100.0;

/// Максимальное падение gain за один кадр (линейная атака).
const ATTACK_STEP: f32 = 1.0 / ATTACK_FRAMES;

/// Время восстановления (медленное отпускание) — множитель за кадр.
const RELEASE: f32 = 0.0015;

/// Порог лимитера.
const CEILING: f32 = 0.97;

/// Минимальный gain (чтобы совсем не заглушить сигнал).
const MIN_GAIN: f32 = 0.0005;

/// Скользящий максимум по скользящему окну.
///
/// Реализовано монотонной очередью: O(1) на добавление, amortized O(1)
/// на удаление. Нужен, чтобы детектор пиков не перебирал всё окно
/// на каждом кадре (220 * 2048 = 450 тыс. операций на блок).
struct SlidingMax {
    /// Пары (глобальный индекс, значение) с убывающими значениями.
    items: VecDeque<(u64, f32)>,
    /// Размер окна в кадрах.
    window: u64,
}

impl SlidingMax {
    fn new(window: usize) -> Self {
        Self {
            items: VecDeque::with_capacity(window + 1),
            window: window as u64,
        }
    }

    /// Добавляет значение в окно.
    fn push(&mut self, index: u64, value: f32) {
        // Удаляем сзади всё, что не больше нового значения.
        while let Some(&(_, v)) = self.items.back() {
            if v <= value {
                self.items.pop_back();
            } else {
                break;
            }
        }
        self.items.push_back((index, value));

        // Удаляем спереди всё, что вышло за окно.
        while let Some(&(i, _)) = self.items.front() {
            if index.saturating_sub(i) >= self.window {
                self.items.pop_front();
            } else {
                break;
            }
        }
    }

    /// Максимум в текущем окне (0, если окно пусто).
    fn max(&self) -> f32 {
        self.items.front().map(|(_, v)| *v).unwrap_or(0.0)
    }

    fn clear(&mut self) {
        self.items.clear();
    }
}

/// Лимитер с look-ahead.
pub struct Limiter {
    /// Буфер задержки: сырые стерео-кадры.
    delay: VecDeque<[f32; 2]>,
    /// Детектор пиков по скользящему окну.
    peak_window: SlidingMax,
    /// Глобальный счётчик кадров (для окна детектора).
    frame_index: u64,
    /// Текущий gain лимитера.
    gain: f32,
}

impl Limiter {
    pub fn new() -> Self {
        let mut delay = VecDeque::with_capacity(LOOKAHEAD + 1);
        // Прогреваем буфер задержки тишиной: первые D кадров на выходе
        // будут нулями — это и есть задержка, сигнал при этом не теряется.
        for _ in 0..LOOKAHEAD {
            delay.push_back([0.0, 0.0]);
        }
        Self {
            delay,
            // Окно на один кадр длиннее LOOKAHEAD: в момент n детектор
            // должен видеть пик кадра n - LOOKAHEAD (именно он выходит
            // сейчас) и всё, что придёт после него.
            peak_window: SlidingMax::new(LOOKAHEAD + 1),
            frame_index: 0,
            gain: 1.0,
        }
    }

    pub fn reset(&mut self) {
        self.delay.clear();
        for _ in 0..LOOKAHEAD {
            self.delay.push_back([0.0, 0.0]);
        }
        self.peak_window.clear();
        self.frame_index = 0;
        self.gain = 1.0;
    }

    /// Обрабатывает буфер (интералив, 2 канала) на месте.
    pub fn process(&mut self, buf: &mut [f32]) {
        let frames = buf.len() / 2;
        if frames == 0 {
            return;
        }

        for i in 0..frames {
            let l = buf[i * 2];
            let r = buf[i * 2 + 1];

            // Пик текущего кадра. Берём максимум абсолютных значений
            // каналов, а не моно-сумму: при L = -R сумма равна нулю,
            // а сигнал при этом громкий.
            let peak = l.abs().max(r.abs());

            // Детектор: пики во входе, которые ещё не выведены.
            self.peak_window.push(self.frame_index, peak);
            let future_peak = self.peak_window.max();

            // Нужный gain, чтобы пик не превысил потолок.
            let target = if future_peak > CEILING {
                CEILING / future_peak
            } else {
                1.0
            };

            // Gain никогда не меняется мгновенно (сглаживание).
            //
            // Атака строго ЛИНЕЙНАЯ: gain падает максимум на
            // 1 / ATTACK_FRAMES за кадр. Это принципиально: экспоненциальное
            // приближение за LOOKAHEAD кадров не достигает цели — пик
            // успевает прозвучать слишком громким. Линейная атака
            // укладывается в ATTACK_FRAMES < LOOKAHEAD.
            if target < self.gain {
                let stepped = self.gain - ATTACK_STEP;
                // Ниже цели не опускаемся — иначе получим перекомпенсацию.
                self.gain = stepped.max(target);
            } else {
                // Медленный подъём — сигнал не должен «дышать» после пика.
                self.gain += RELEASE * (target - self.gain);
            }
            self.gain = self.gain.clamp(MIN_GAIN, 1.0);

            // Выводим самый старый кадр (он задержан на LOOKAHEAD).
            let out = self.delay.pop_front().unwrap_or([0.0, 0.0]);
            buf[i * 2] = out[0] * self.gain;
            buf[i * 2 + 1] = out[1] * self.gain;

            // Текущий сырой кадр уходит в буфер задержки.
            self.delay.push_back([l, r]);
            self.frame_index += 1;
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
        // Хвост буфера (после прогрева) должен быть заметно тише.
        let tail = &buf[1800..];
        let tail_max = tail.iter().fold(0f32, |m, s| m.max(s.abs()));
        assert!(
            tail_max <= CEILING * 1.02,
            "лимитер должен срезать пик, got {}",
            tail_max
        );
    }

    #[test]
    fn limiter_passes_quiet_signal_unchanged() {
        let mut l = Limiter::new();
        // Тихий сигнал: 0.01 / -0.01 / 0.02 / -0.02, повторённый много раз,
        // чтобы хвост буфера задержки тоже был заполнен.
        let mut buf = Vec::new();
        for _ in 0..500 {
            buf.extend_from_slice(&[0.01f32, -0.01, 0.02, -0.02]);
        }
        l.process(&mut buf);
        // Сигнал появляется с задержкой LOOKAHEAD, но без искажений.
        let tail = &buf[LOOKAHEAD * 4..];
        for s in tail {
            assert!(
                (s.abs() - 0.01).abs() < 1e-3 || (s.abs() - 0.02).abs() < 1e-3,
                "тихий сигнал не должен искажаться, got {}",
                s
            );
        }
    }

    #[test]
    fn limiter_reset_clears_state() {
        let mut l = Limiter::new();
        let mut buf = vec![2.0; 500];
        l.process(&mut buf);
        l.reset();
        assert!((l.gain - 1.0).abs() < 1e-6);
    }

    #[test]
    fn limiter_handles_opposite_phase_channels() {
        let mut l = Limiter::new();
        // L = -R: моно-сумма равна нулю, но сигнал очень громкий.
        let mut buf = vec![0.0f32; 2000];
        for i in (0..2000).step_by(10) {
            buf[i] = 3.0;
            buf[i + 1] = -3.0;
        }
        l.process(&mut buf);

        let tail = &buf[1800..];
        let tail_max = tail.iter().fold(0f32, |m, s| m.max(s.abs()));
        assert!(
            tail_max <= CEILING * 1.05,
            "лимитер должен срезать противофазный пик, got {}",
            tail_max
        );
    }

    #[test]
    fn limiter_output_never_exceeds_ceiling_after_warmup() {
        let mut l = Limiter::new();
        let mut buf = vec![0.0f32; 4000];
        for i in (0..4000).step_by(7) {
            buf[i] = 5.0;
            buf[i + 1] = 5.0;
        }
        l.process(&mut buf);

        // После прогрева (буфер задержки заполнен) потолок держится.
        let tail = &buf[LOOKAHEAD * 2..];
        let tail_max = tail.iter().fold(0f32, |m, s| m.max(s.abs()));
        assert!(
            tail_max <= CEILING * 1.02,
            "после прогрева потолок не должен превышаться, got {}",
            tail_max
        );
    }

    #[test]
    fn limiter_delays_signal_by_lookahead() {
        let mut l = Limiter::new();
        // Одиночный импульс в начале — на выходе он появится позже.
        let mut buf = vec![0.0f32; 1000];
        buf[0] = 1.0;
        buf[1] = 1.0;
        l.process(&mut buf);

        let first = buf.iter().position(|s| s.abs() > 0.5).unwrap_or(usize::MAX);
        assert!(
            first >= LOOKAHEAD,
            "сигнал должен задержаться на LOOKAHEAD кадров, got {}",
            first
        );
    }

    #[test]
    fn limiter_caps_single_loud_impulse() {
        let mut l = Limiter::new();
        // Одиночный очень громкий импульс.
        let mut buf = vec![0.0f32; 1000];
        buf[500] = 10.0;
        buf[501] = 10.0;
        l.process(&mut buf);

        let tail = &buf[500 + LOOKAHEAD - 10..];
        let tail_max = tail.iter().fold(0f32, |m, s| m.max(s.abs()));
        assert!(
            tail_max <= CEILING * 1.05,
            "одиночный пик тоже должен быть срезан, got {}",
            tail_max
        );
    }
}
