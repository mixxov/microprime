//! Реверберация — эффект «зала».
//!
//! ## Зачем
//!
//! Голый трек звучит «сухо»: голос и инструменты находятся прямо у
//! микрофона, без какой-либо «комнаты». Добавление лёгкой реверберации
//! даёт ощущение объёма и делает звук заметно приятнее — это один из
//! главных приёмов в звукозаписи.
//!
//! ## Как это работает
//!
//! Классическая свёрточная реверберация требует импульсного отклика
//! помещения (IR) длиной в секунды. Хранить и считать свёртку с таким
//! IR дорого, а IR ещё нужно где-то взять.
//!
//! Здесь используется **алгоритм Шума Шрёдера** (Freeverb): он
//! синтезирует реверберацию из:
//!
//!  * набора полосовых фильтров (8 штук), каждая со своим временем
//!    затухания — они дают разные «цвета» хвоста;
//!  * 4-х канальной матрицы обратной связи, которая рассеивает энергию
//!    между фильтрами и создаёт объём.
//!
//! Эффект не требует внешних данных, считается за O(1) на сэмпл и
//! звучит вполне прилично.
//!
//! ## Параметры
//!
//! * `room_size` (0..1) — размер «комнаты»: больше → длиннее хвост;
//! * `damping` (0..1) — затухание верхов: больше → темнее хвост;
//! * `wet` (0..1) — сколько реверберации подмешивать к сухому сигналу.

/// Количество полосовых фильтров в сети Шума Шрёдера.
const NUM_COMB: usize = 8;

/// Количество каналов в матрице обратной связи.
const NUM_ALLPASS: usize = 4;

/// Задержка полосового фильтра в сэмплах (при 44.1 кГц).
///
/// Разные значения дают разную «окраску» хвоста — как у настоящих
/// помещений, где ранние отражения приходят с разных расстояний.
const COMB_TUNING: [usize; NUM_COMB] = [1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617];

/// Задержка всепропускающего фильтра в сэмплах.
const ALLPASS_TUNING: [usize; NUM_ALLPASS] = [556, 441, 341, 225];

/// Стерео-разница в задержках (в сэмплах) — даёт ширину.
const STEREO_SPREAD: usize = 23;

/// Предыдущие значения фильтров (для полосового).
#[derive(Clone)]
struct Comb {
    buffer: Vec<f32>,
    index: usize,
    filter_store: f32,
}

impl Comb {
    fn new(size: usize) -> Self {
        Self {
            buffer: vec![0.0; size],
            index: 0,
            filter_store: 0.0,
        }
    }

    /// Обрабатывает один сэмпл. `feedback` — коэффициент обратной связи.
    fn process(&mut self, input: f32, feedback: f32, damp1: f32, damp2: f32) -> f32 {
        let output = self.buffer[self.index];
        self.filter_store = output * damp2 + self.filter_store * damp1;
        self.buffer[self.index] = input + self.filter_store * feedback;
        self.index = (self.index + 1) % self.buffer.len();
        output
    }

    fn reset(&mut self) {
        for v in self.buffer.iter_mut() {
            *v = 0.0;
        }
        self.index = 0;
        self.filter_store = 0.0;
    }
}

/// Всепропускающий фильтр (создаёт диффузию).
#[derive(Clone)]
struct AllPass {
    buffer: Vec<f32>,
    index: usize,
}

impl AllPass {
    fn new(size: usize) -> Self {
        Self {
            buffer: vec![0.0; size],
            index: 0,
        }
    }

    fn process(&mut self, input: f32, feedback: f32) -> f32 {
        let output = self.buffer[self.index];
        let buffered = self.buffer[self.index];
        self.buffer[self.index] = input + output * feedback;
        self.index = (self.index + 1) % self.buffer.len();
        output - buffered
    }

    fn reset(&mut self) {
        for v in self.buffer.iter_mut() {
            *v = 0.0;
        }
        self.index = 0;
    }
}

/// Сеть реверберации Шума Шрёдера.
pub struct Reverb {
    /// Полосовые фильтры для левого канала.
    combs_l: Vec<Comb>,
    /// Полосовые фильтры для правого канала.
    combs_r: Vec<Comb>,
    /// Всепропускающие фильтры для левого канала.
    allpass_l: Vec<AllPass>,
    /// Всепропускающие фильтры для правого канала.
    allpass_r: Vec<AllPass>,
    /// Предыдущее значение правого канала (для матрицы обратной связи).
    tap_l: f32,
    tap_r: f32,
    /// Размер комнаты (0..1).
    room_size: f32,
    /// Затухание верхов (0..1).
    damping: f32,
    /// Желаемая доля реверберации в выходе (0..1).
    wet_target: f32,
    /// Фактическая доля реверберации в выходе (0..1).
    wet: f32,
    /// Включён ли эффект.
    enabled: bool,
    /// Коэффициент обратной связи полосовых фильтров.
    feedback: f32,
}

impl Reverb {
    /// Создаёт сеть с настройками по умолчанию.
    pub fn new(sample_rate: u32) -> Self {
        let scale = sample_rate as f32 / 44_100.0;

        let mut combs_l = Vec::with_capacity(NUM_COMB);
        let mut combs_r = Vec::with_capacity(NUM_COMB);
        for &tuning in COMB_TUNING.iter() {
            let size = ((tuning as f32 * scale) as usize).max(1);
            combs_l.push(Comb::new(size));
            let size_r = ((tuning as f32 * scale) as usize + STEREO_SPREAD).max(1);
            combs_r.push(Comb::new(size_r));
        }

        let mut allpass_l = Vec::with_capacity(NUM_ALLPASS);
        let mut allpass_r = Vec::with_capacity(NUM_ALLPASS);
        for &tuning in ALLPASS_TUNING.iter() {
            let size = ((tuning as f32 * scale) as usize).max(1);
            allpass_l.push(AllPass::new(size));
            let size_r = ((tuning as f32 * scale) as usize + STEREO_SPREAD).max(1);
            allpass_r.push(AllPass::new(size_r));
        }

        Self {
            combs_l,
            combs_r,
            allpass_l,
            allpass_r,
            tap_l: 0.0,
            tap_r: 0.0,
            room_size: 0.7,
            damping: 0.4,
            wet_target: 0.25,
            wet: 0.0,
            enabled: false,
            feedback: 0.7 + 0.7 * 0.28,
        }
    }

    /// Включает/выключает эффект.
    pub fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled;
    }

    /// Включён ли эффект.
    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    /// Размер комнаты (0..1).
    pub fn set_room_size(&mut self, value: f32) {
        self.room_size = value.clamp(0.0, 1.0);
        self.update_feedback();
    }

    /// Затухание верхов (0..1).
    pub fn set_damping(&mut self, value: f32) {
        self.damping = value.clamp(0.0, 1.0);
    }

    /// Доля реверберации в выходе (0..1).
    pub fn set_wet(&mut self, value: f32) {
        self.wet_target = value.clamp(0.0, 1.0);
    }

    /// Текущая доля реверберации (текущее значение, а не цель).
    pub fn wet(&self) -> f32 {
        self.wet
    }

    /// Желаемая доля реверберации (0..1).
    pub fn wet_target(&self) -> f32 {
        self.wet_target
    }

    /// Пересчитывает коэффициент обратной связи из размера комнаты.
    fn update_feedback(&mut self) {
        // Стандартная формула Freeverb.
        self.feedback = 0.7 + self.room_size * 0.28;
    }

    /// Обрабатывает стерео-буфер на месте.
    pub fn process(&mut self, buf: &mut [f32]) {
        let frames = buf.len() / 2;
        if frames == 0 {
            return;
        }

        // Плавно переключаем wet/dry, чтобы включение эффекта не давало
        // щелчка и не меняло общую громкость рывком.
        let target_wet = if self.enabled { self.wet_target } else { 0.0 };
        // Уже settled — сигнал можно не трогать.
        if (self.wet - target_wet).abs() < 1e-5 && self.wet <= 0.0001 {
            return;
        }

        let damp1 = self.damping * 0.4;
        let damp2 = 1.0 - damp1;
        let feedback = self.feedback;
        // Скорость перехода: ~10 мс.
        let mix_step = 0.005;

        for i in 0..frames {
            let in_l = buf[i * 2];
            let in_r = buf[i * 2 + 1];

            // Вход в сеть: сумма каналов с перекрёстной связью.
            let input = (in_l + in_r) * 0.015;

            // Полосовые фильтры.
            let mut out_l = 0.0f32;
            let mut out_r = 0.0f32;
            for c in 0..NUM_COMB {
                out_l += self.combs_l[c].process(input, feedback, damp1, damp2);
                out_r += self.combs_r[c].process(input, feedback, damp1, damp2);
            }

            // Матрица обратной связи: смешиваем каналы.
            let mut tmp_l = out_l;
            let mut tmp_r = out_r;
            for ap in 0..NUM_ALLPASS {
                tmp_l += self.allpass_l[ap].process(tmp_l, 0.5);
                tmp_r += self.allpass_r[ap].process(tmp_r, 0.5);
            }

            // Стабилизация: ограничиваем рост обратной связи.
            out_l = tmp_l.clamp(-1.0, 1.0);
            out_r = tmp_r.clamp(-1.0, 1.0);

            // Плавно двигаем wet к цели.
            if self.wet < target_wet {
                self.wet = (self.wet + mix_step).min(target_wet);
            } else if self.wet > target_wet {
                self.wet = (self.wet - mix_step).max(target_wet);
            }
            let dry = 1.0 - self.wet;

            // Смешиваем с сухим сигналом.
            buf[i * 2] = in_l * dry + out_l * self.wet;
            buf[i * 2 + 1] = in_r * dry + out_r * self.wet;
        }
    }

    /// Сбрасывает состояние.
    pub fn reset(&mut self) {
        for c in self.combs_l.iter_mut() {
            c.reset();
        }
        for c in self.combs_r.iter_mut() {
            c.reset();
        }
        for a in self.allpass_l.iter_mut() {
            a.reset();
        }
        for a in self.allpass_r.iter_mut() {
            a.reset();
        }
        self.tap_l = 0.0;
        self.tap_r = 0.0;
        self.wet = 0.0;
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
    fn disabled_reverb_passes_signal_unchanged() {
        let mut r = Reverb::new(44_100);
        r.set_wet(0.5);
        r.set_enabled(false);
        let mut buf: Vec<f32> = (0..1000).map(|i| (i as f32 * 0.05).sin() * 0.3).collect();
        let before = buf.clone();
        r.process(&mut buf);
        for (a, b) in buf.iter().zip(before.iter()) {
            assert!(
                (a - b).abs() < 1e-6,
                "выключенный реверб не должен менять сигнал"
            );
        }
    }

    #[test]
    fn reverb_adds_tail_after_impulse() {
        let mut r = Reverb::new(44_100);
        r.set_wet(0.5);
        r.set_room_size(0.9);
        r.set_enabled(true);

        let mut buf = vec![0.0f32; 44_100];
        buf[0] = 1.0;
        buf[1] = 1.0;
        // Прокручиваем несколько блоков, чтобы wet успело вырасти.
        for _ in 0..10 {
            let mut block = std::mem::take(&mut buf);
            r.process(&mut block);
            buf = block;
        }

        // После импульса должен остаться хвост.
        let tail_rms = rms(&buf[2000..]);
        assert!(
            tail_rms > 0.001,
            "реверберация должна оставить хвост, got {}",
            tail_rms
        );
    }

    #[test]
    fn reverb_output_stays_finite() {
        let mut r = Reverb::new(44_100);
        r.set_wet(0.8);
        r.set_enabled(true);
        let mut buf = vec![0.0f32; 20_000];
        for i in (0..20_000).step_by(100) {
            buf[i] = 1.0;
        }
        r.process(&mut buf);
        assert!(
            buf.iter().all(|s| s.is_finite()),
            "выход не должен быть NaN/Inf"
        );
    }

    #[test]
    fn room_size_changes_tail_length() {
        let mut small = Reverb::new(44_100);
        small.set_wet(0.6);
        small.set_room_size(0.2);
        small.set_enabled(true);

        let mut large = Reverb::new(44_100);
        large.set_wet(0.6);
        large.set_room_size(0.95);
        large.set_enabled(true);

        let mut buf_s = vec![0.0f32; 44_100];
        buf_s[0] = 1.0;
        buf_s[1] = 1.0;
        small.process(&mut buf_s);

        let mut buf_l = vec![0.0f32; 44_100];
        buf_l[0] = 1.0;
        buf_l[1] = 1.0;
        large.process(&mut buf_l);

        // Большая «комната» даёт более длинный хвост.
        let tail_s = rms(&buf_s[10_000..]);
        let tail_l = rms(&buf_l[10_000..]);
        assert!(
            tail_l > tail_s,
            "большая комната должна давать длинный хвост: {} vs {}",
            tail_l,
            tail_s
        );
    }
}
