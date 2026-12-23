//! Sinc-ресемплер (windowed-sinc, интерполяция произвольного отношения).
//!
//! Используется для приведения частоты декодированного файла к
//! фиксированной выходной частоте (44100 Гц), чтобы AudioTrack работал
//! с постоянным форматом.

/// Число фаз фильтра (качество/скорость).
const PHASES: usize = 64;
/// Число отсчётов фильтра на одну фазу (чётное). Полная длина = 2 * TAPS.
const TAPS: usize = 16;

fn sinc(x: f32) -> f32 {
    if x.abs() < 1e-6 {
        1.0
    } else {
        let px = std::f32::consts::PI * x;
        px.sin() / px
    }
}

/// Окно Блэкмана.
fn blackman(i: usize, len: usize) -> f32 {
    if len <= 1 {
        return 1.0;
    }
    let t = i as f32 / (len - 1) as f32;
    0.42 - 0.5 * (2.0 * std::f32::consts::PI * t).cos()
        + 0.08 * (4.0 * std::f32::consts::PI * t).cos()
}

/// Строит таблицу коэффициентов фильтра: `phases * (2 * TAPS)`.
fn build_filter(in_rate: u32, out_rate: u32) -> Vec<f32> {
    let len = 2 * TAPS;
    let ratio = out_rate as f64 / in_rate as f64;
    // Если повышаем частоту — срез по частоте источника не нужен (fc = 0.5).
    let fc = if ratio <= 1.0 {
        ratio as f32 * 0.5
    } else {
        0.5
    };

    let mut table = vec![0f32; PHASES * len];
    for p in 0..PHASES {
        let frac = p as f32 / PHASES as f32;
        let mut sum = 0f32;
        for j in 0..len {
            // Смещение относительно центра окна.
            let offset = j as f32 - (TAPS as f32 - 1.0) - frac;
            let s = 2.0 * fc * sinc(2.0 * fc * offset);
            let h = s * blackman(j, len);
            table[p * len + j] = h;
            sum += h;
        }
        // Нормируем к единичному усилению на постоянном сигнале.
        if sum.abs() > 1e-6 {
            let inv = 1.0 / sum;
            for j in 0..len {
                table[p * len + j] *= inv;
            }
        }
    }
    table
}

/// Ресемплер с сохранением истории между вызовами.
pub struct SincResampler {
    filter: Vec<f32>,
    len: usize,
    ratio: f64,
    channels: usize,
    /// Буфер входных сэмплов (интерлив), начиная с `start`.
    buf: Vec<f32>,
    /// Индекс первого «живого» сэмпла в `buf`.
    start: usize,
    /// Дробная позиция относительно `start`.
    pos: f64,
}

impl SincResampler {
    pub fn new(in_rate: u32, out_rate: u32, channels: usize) -> Self {
        Self {
            filter: build_filter(in_rate, out_rate),
            len: 2 * TAPS,
            ratio: in_rate as f64 / out_rate as f64,
            channels,
            buf: Vec::new(),
            start: 0,
            pos: 0.0,
        }
    }

    /// Пересэмплирует `input` в `output` (интерлив). Возвращает число фреймов.
    pub fn process(&mut self, input: &[f32], output: &mut [f32]) -> usize {
        let ch = self.channels;
        if ch == 0 || input.is_empty() || output.is_empty() {
            return 0;
        }
        self.buf.extend_from_slice(input);

        let max_out = output.len() / ch;
        let mut out_n = 0usize;

        loop {
            if out_n >= max_out {
                break;
            }
            let center = self.start + self.pos.floor() as usize;
            // Нужно полное окно поддержки: [center - TAPS + 1, center + TAPS].
            if center < TAPS - 1 {
                break;
            }
            if center + TAPS >= self.buf.len() / ch {
                break;
            }

            let frac = self.pos - self.pos.floor();
            let phase = ((frac * PHASES as f64) as usize).min(PHASES - 1);
            let base = phase * self.len;

            for c in 0..ch {
                let mut acc = 0f32;
                for j in 0..self.len {
                    let offset = center + j - (TAPS - 1);
                    let s = self.buf[offset * ch + c];
                    acc += s * self.filter[base + j];
                }
                output[out_n * ch + c] = acc;
            }
            out_n += 1;
            self.pos += self.ratio;
        }

        // Выкидываем из буфера то, что уже отработало.
        let consumed = self.start + self.pos.floor() as usize;
        let keep_from = consumed.saturating_sub(TAPS - 1);
        let drop = keep_from.saturating_sub(self.start);
        if drop > 0 {
            self.buf.drain(0..drop * ch);
            self.start += drop;
        }
        // Не позволяем буферу расти бесконечно.
        let max_buf = 64 * 1024 * ch;
        if self.buf.len() > max_buf {
            let extra = (self.buf.len() - max_buf) / ch;
            self.buf.drain(0..extra * ch);
            self.start += extra;
        }

        out_n
    }
}
