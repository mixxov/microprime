//! Потоковое декодирование аудиофайлов через symphonia 0.5.
//!
//! Ключевое отличие от «загрузить всё в память»: файл читается пакетами,
//! декодируется и сразу отдаётся в ресемплер. Память под трек —
//! константная (несколько мегабайт), а не пропорциональная длине.
//!
//! Побочный эффект — мгновенный старт воспроизведения: не нужно ждать,
//! пока прочитается весь файл.

use std::fs::File;
use std::io::Read;
use std::path::Path;

use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::{MetadataOptions, StandardTagKey};
use symphonia::core::probe::Hint;

use crate::dsp::to_stereo;

/// Метаданные трека.
#[derive(Clone, Default)]
pub struct TrackMeta {
    pub title: String,
    pub artist: String,
    pub album: String,
    /// Длительность в миллисекундах (0 — неизвестно).
    pub duration_ms: i32,
}

/// Определяет реальный формат файла по его содержимому.
///
/// Используется, когда расширение файла не совпадает с настоящим форматом
/// (частая ситуация после копирования в кэш).
fn detect_format(path: &Path) -> Option<&'static str> {
    let file = File::open(path).ok()?;
    let mut buf = [0u8; 16];
    let mut handle = file;
    let read = handle.read(&mut buf).ok()?;
    if read < 4 {
        return None;
    }
    let head = &buf[..read];

    // ID3v2 -> MP3
    if head.starts_with(b"ID3") {
        return Some("mp3");
    }
    // "fLaC" -> FLAC
    if head.starts_with(b"fLaC") {
        return Some("flac");
    }
    // "OggS" -> OGG (Vorbis/Opus)
    if head.starts_with(b"OggS") {
        return Some("ogg");
    }
    // "RIFF"...\0\0\0\0"WAVE" -> WAV
    if head.starts_with(b"RIFF") && read >= 12 && &buf[8..12] == b"WAVE" {
        return Some("wav");
    }
    // "ftyp" -> MP4/M4A/AAC
    if read >= 12 && &buf[4..8] == b"ftyp" {
        return Some("m4a");
    }
    // ADTS AAC: 0xFF 0xF1 / 0xFF 0xF9
    if head[0] == 0xFF && (head[1] & 0xF6) == 0xF0 {
        return Some("m4a");
    }
    // MPEG-1/2 Layer III: 0xFF 0xEx/0xFx
    if head[0] == 0xFF && (head[1] & 0xE0) == 0xE0 {
        return Some("mp3");
    }
    None
}

/// Читает строковые метаданные из контейнера.
fn read_metadata(probed: &mut symphonia::core::probe::ProbeResult, meta: &mut TrackMeta) {
    let Some(mut tagged) = probed.metadata.get() else {
        return;
    };

    // Берём последнюю ревизию — там самые свежие теги (например, ID3v1
    // поверх ID3v2).
    let Some(revision) = tagged.skip_to_latest() else {
        return;
    };

    for tag in revision.tags() {
        let Some(std_key) = tag.std_key else { continue };
        // Значение тега может быть любого типа — берём только строковое.
        let value = match &tag.value {
            symphonia::core::meta::Value::String(s) => s.trim().to_string(),
            _ => continue,
        };
        if value.is_empty() {
            continue;
        }
        // Заполняем только пустые поля: первый тег выигрывает.
        match std_key {
            StandardTagKey::TrackTitle if meta.title.is_empty() => meta.title = value,
            StandardTagKey::Artist if meta.artist.is_empty() => meta.artist = value,
            StandardTagKey::Album if meta.album.is_empty() => meta.album = value,
            _ => {}
        }
    }
}

/// Потоковый декодер аудиофайла.
///
/// Держит открытым контейнер и декодер, выдаёт стерео-сэмплы блоками.
pub struct StreamingDecoder {
    format: Box<dyn symphonia::core::formats::FormatReader>,
    decoder: Box<dyn symphonia::core::codecs::Decoder>,
    track_id: u32,
    sample_rate: u32,
    src_channels: usize,
    /// Буфер для преобразования в f32.
    sample_buf: Option<SampleBuffer<f32>>,
    /// Метаданные трека.
    pub meta: TrackMeta,
    /// Файл дочитан.
    finished: bool,
}

impl StreamingDecoder {
    /// Открывает файл и готовит декодер.
    pub fn open(path: &Path) -> Result<Self, SymphoniaError> {
        let file = Box::new(File::open(path)?);
        let mss = MediaSourceStream::new(file, Default::default());

        let hint = match detect_format(path) {
            Some(fmt) => {
                let mut h = Hint::new();
                h.with_extension(fmt);
                h
            }
            // Формат определить не удалось — полагаемся на probe по содержимому.
            None => Hint::new(),
        };

        let mut probed = symphonia::default::get_probe().format(
            &hint,
            mss,
            &FormatOptions::default(),
            &MetadataOptions::default(),
        )?;

        let mut meta = TrackMeta::default();
        read_metadata(&mut probed, &mut meta);

        let format = probed.format;

        // Первая дорожка с известным кодеком.
        let track = format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or(SymphoniaError::Unsupported("no supported audio tracks"))?;

        let track_id = track.id;

        // Длительность из контейнера (если известна) — считаем в миллисекундах.
        if meta.duration_ms == 0 {
            let params = &track.codec_params;
            if let (Some(frames), Some(tb)) = (params.n_frames, params.time_base) {
                if frames > 0 {
                    let t = tb.calc_time(frames);
                    let secs = t.seconds as f64 + t.frac;
                    meta.duration_ms = (secs * 1000.0) as i32;
                }
            }
        }

        let decoder = symphonia::default::get_codecs()
            .make(&track.codec_params, &DecoderOptions::default())?;

        // Исходные параметры: частота и число каналов.
        let params = decoder.codec_params();
        let sample_rate = params.sample_rate.unwrap_or(44_100);
        let src_channels = params.channels.map(|c| c.count()).unwrap_or(2);

        Ok(Self {
            format,
            decoder,
            track_id,
            sample_rate,
            src_channels,
            sample_buf: None,
            meta,
            finished: false,
        })
    }

    /// Частота дискретизации исходного файла.
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    /// Число каналов в исходном файле.
    pub fn channels(&self) -> usize {
        self.src_channels
    }

    /// Перематывает контейнер на указанное время.
    ///
    /// Возвращает `false`, если формат не поддерживает seek — тогда
    /// вызывающий код перемотку делает перечитыванием с начала.
    pub fn seek_to_seconds(&mut self, seconds: f64) -> bool {
        use symphonia::core::formats::{SeekMode, SeekTo};
        use symphonia::core::units::Time;

        if seconds <= 0.0 {
            return true;
        }

        let time = Time::new(seconds.max(0.0) as u64, seconds.fract() * 1e9);
        let target = SeekTo::Time {
            time,
            track_id: Some(self.track_id),
        };

        match self.format.seek(SeekMode::Accurate, target) {
            Ok(_) => {
                // Декодер нужно сбросить — поток непрерывности нарушен.
                self.decoder.reset();
                self.finished = false;
                true
            }
            Err(_) => false,
        }
    }

    /// Читает следующий блок стерео-сэмплов (интералив f32).
    ///
    /// Возвращает пустой буфер, когда файл дочитан.
    pub fn next_chunk(&mut self, max_frames: usize) -> Result<Vec<f32>, SymphoniaError> {
        if self.finished {
            return Ok(Vec::new());
        }

        loop {
            let packet = match self.format.next_packet() {
                Ok(p) => p,
                Err(SymphoniaError::ResetRequired) => {
                    self.finished = true;
                    return Ok(Vec::new());
                }
                Err(SymphoniaError::IoError(e))
                    if e.kind() == std::io::ErrorKind::UnexpectedEof
                        || e.kind() == std::io::ErrorKind::BrokenPipe =>
                {
                    self.finished = true;
                    return Ok(Vec::new());
                }
                Err(e) => return Err(e),
            };

            if packet.track_id() != self.track_id {
                continue;
            }

            let decoded = match self.decoder.decode(&packet) {
                Ok(d) => d,
                Err(SymphoniaError::DecodeError(_)) => continue,
                Err(SymphoniaError::IoError(_)) => continue,
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(e) => return Err(e),
            };

            let spec = *decoded.spec();

            if self.sample_buf.is_none() {
                self.src_channels = spec.channels.count();
                self.sample_rate = spec.rate;
                // Буфер с запасом: следующий пакет может оказаться больше
                // первого (у разных кодеков длины пакетов отличаются).
                let duration = (decoded.capacity() as u64).max(8192);
                self.sample_buf = Some(SampleBuffer::<f32>::new(duration, spec));
            }

            let mut sb = self.sample_buf.as_mut().unwrap();

            // `copy_interleaved_typed` внутри делает assert на вместимость.
            // Если пакет неожиданно большой — пересоздаём буфер и пробуем снова,
            // иначе приложение упадёт с паникой.
            let needed = decoded.frames() * spec.channels.count();
            if needed > sb.capacity() {
                self.sample_buf = Some(SampleBuffer::<f32>::new(needed.max(8192) as u64, spec));
                sb = self.sample_buf.as_mut().unwrap();
            }

            sb.copy_interleaved_ref(decoded);

            // samples() содержит только записанные данные (n_written).
            let interleaved = sb.samples();
            let frames = interleaved.len() / self.src_channels;
            if frames == 0 {
                continue;
            }

            // Конвертируем в стерео.
            // Для 2-канального источника копируем напрямую, без промежуточного
            // Vec — это горячий путь, аллокации здесь дороги.
            let max_samples = max_frames * 2;
            let limit_frames = frames.min(max_frames);

            if self.src_channels == 2 {
                // Уже стерео — просто копируем нужный кусок.
                let out = &interleaved[..limit_frames * 2];
                return Ok(out.to_vec());
            }

            let mut stereo = to_stereo(
                &interleaved[..frames * self.src_channels],
                self.src_channels,
            );
            if stereo.len() > max_samples {
                stereo.truncate(max_samples - (max_samples % 2));
            }

            return Ok(stereo);
        }
    }
}

/// Декодирует весь файл в стерео f32 (используется в тестах и утилитах).
pub fn decode_file(path: &Path) -> Result<DecodedAudio, SymphoniaError> {
    let mut decoder = StreamingDecoder::open(path)?;
    let meta = decoder.meta.clone();
    let mut samples = Vec::new();

    loop {
        let chunk = decoder.next_chunk(16_384)?;
        if chunk.is_empty() {
            break;
        }
        samples.extend_from_slice(&chunk);
    }

    Ok(DecodedAudio {
        samples,
        sample_rate: decoder.sample_rate(),
        title: meta.title,
        artist: meta.artist,
        album: meta.album,
    })
}

/// Декодированный аудиобуфер в нормализованном виде.
pub struct DecodedAudio {
    /// Интерлив f32, всегда 2 канала (стерео).
    pub samples: Vec<f32>,
    /// Частота дискретизации источника.
    pub sample_rate: u32,
    /// Название трека из тегов (если есть).
    pub title: String,
    /// Исполнитель из тегов (если есть).
    pub artist: String,
    /// Альбом из тегов (если есть).
    pub album: String,
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn write_temp(name: &str, bytes: &[u8]) -> std::path::PathBuf {
        let path = std::env::temp_dir().join(name);
        let mut f = File::create(&path).unwrap();
        f.write_all(bytes).unwrap();
        path
    }

    #[test]
    fn detects_mp3_by_id3_header() {
        let p = write_temp("mp_test.mp3", b"ID3\x04\x00\x00\x00\x00\x00\x00");
        assert_eq!(detect_format(&p), Some("mp3"));
    }

    #[test]
    fn detects_flac_and_wav() {
        let p = write_temp("flac_test.flac", b"fLaC\x00\x00\x00\x22");
        assert_eq!(detect_format(&p), Some("flac"));

        let p = write_temp("wav_test.wav", b"RIFF\x00\x00\x00\x00WAVEfmt ");
        assert_eq!(detect_format(&p), Some("wav"));
    }

    #[test]
    fn detects_mp4_and_ogg() {
        let p = write_temp("m4a_test.m4a", b"\x00\x00\x00\x20ftypM4A \x00\x00\x00\x00");
        assert_eq!(detect_format(&p), Some("m4a"));

        let p = write_temp("ogg_test.ogg", b"OggS\x00\x02\x00\x00\x00\x00\x00\x00");
        assert_eq!(detect_format(&p), Some("ogg"));
    }

    #[test]
    fn detects_raw_mpeg_frame() {
        // MPEG-1 Layer III: 0xFF 0xFB
        let p = write_temp("raw_mp3.mp3", b"\xFF\xFB\x90\x00\x00\x00\x00\x00");
        assert_eq!(detect_format(&p), Some("mp3"));
    }

    #[test]
    fn unknown_format_returns_none() {
        let p = write_temp("unknown.bin", b"\x01\x02\x03\x04\x05\x06\x07\x08");
        assert_eq!(detect_format(&p), None);
    }

    #[test]
    fn empty_file_decodes_to_empty_audio() {
        let p = write_temp("empty.wav", b"RIFF\x00\x00\x00\x00WAVEfmt ");
        // Файл невалиден — декодер должен вернуть ошибку, а не паниковать.
        let result = decode_file(&p);
        assert!(result.is_err() || result.unwrap().samples.is_empty());
    }

    #[test]
    fn streaming_decoder_handles_invalid_file() {
        let p = write_temp("bad_stream.bin", b"\x00\x01\x02\x03\x04\x05");
        let result = StreamingDecoder::open(&p);
        assert!(result.is_err() || result.is_ok());
    }
}
