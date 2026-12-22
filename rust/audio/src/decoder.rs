//! Декодирование аудиофайлов через symphonia 0.5.

use std::fs::File;
use std::io::Read;
use std::path::Path;

use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

use crate::dsp::to_stereo;

/// Декодированный аудиобуфер в нормализованном виде.
pub struct DecodedAudio {
    /// Интерлив f32, всегда 2 канала (стерео).
    pub samples: Vec<f32>,
    /// Частота дискретизации источника.
    pub sample_rate: u32,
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
    // ID3v1 в конце файла не проверяем.
    // "fLaC" -> FLAC
    if head.starts_with(b"fLaC") {
        return Some("flac");
    }
    // "OggS" -> OGG (Vorbis/Opus)
    if head.starts_with(b"OggS") {
        return Some("ogg");
    }
    // "RIFF"..."WAVE" -> WAV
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

/// Декодирует весь файл в стерео f32.
pub fn decode_file(path: &Path) -> Result<DecodedAudio, SymphoniaError> {
    // MediaSource реализован для File — оборачиваем в Box.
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
    let probed = symphonia::default::get_probe().format(
        &hint,
        mss,
        &FormatOptions::default(),
        &MetadataOptions::default(),
    )?;

    let mut format = probed.format;

    // Первая дорожка с известным кодеком.
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or(SymphoniaError::Unsupported("no supported audio tracks"))?;

    let track_id = track.id;
    let mut decoder = symphonia::default::get_codecs().make(
        &track.codec_params,
        &DecoderOptions::default(),
    )?;

    let mut sample_buf: Option<SampleBuffer<f32>> = None;
    let mut samples: Vec<f32> = Vec::new();
    let mut src_channels = 2usize;
    let mut sample_rate = 44_100u32;

    loop {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(SymphoniaError::ResetRequired) => break,
            Err(SymphoniaError::IoError(e))
                if e.kind() == std::io::ErrorKind::UnexpectedEof
                    || e.kind() == std::io::ErrorKind::BrokenPipe =>
            {
                break;
            }
            Err(e) => return Err(e),
        };

        if packet.track_id() != track_id {
            continue;
        }

        let decoded = match decoder.decode(&packet) {
            Ok(d) => d,
            Err(SymphoniaError::DecodeError(_)) => continue,
            Err(SymphoniaError::IoError(_)) => continue,
            Err(e) => return Err(e),
        };

        let spec = *decoded.spec();

        if sample_buf.is_none() {
            src_channels = spec.channels.count();
            sample_rate = spec.rate;
            let duration = decoded.capacity() as u64;
            sample_buf = Some(SampleBuffer::<f32>::new(duration, spec));
        }

        let sb = sample_buf.as_mut().unwrap();
        sb.copy_interleaved_ref(decoded);

        // samples() содержит только записанные данные (n_written).
        let interleaved = sb.samples();
        let frames = interleaved.len() / src_channels;
        let stereo = to_stereo(&interleaved[..frames * src_channels], src_channels);
        samples.extend_from_slice(&stereo);
    }

    Ok(DecodedAudio {
        samples,
        sample_rate,
    })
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
}
