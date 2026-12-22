//! Декодирование аудиофайлов через symphonia 0.5.

use std::fs::File;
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

/// Расширение файла -> hint для symphonia (ускоряет probe).
fn hint_for(path: &Path) -> Hint {
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        match ext.to_ascii_lowercase().as_str() {
            "mp3" => {
                hint.with_extension("mp3");
            }
            "m4a" | "mp4" | "m4b" | "aac" => {
                hint.with_extension("m4a");
            }
            "wav" | "wave" => {
                hint.with_extension("wav");
            }
            "ogg" | "oga" | "opus" => {
                hint.with_extension("ogg");
            }
            "flac" => {
                hint.with_extension("flac");
            }
            _ => {}
        }
    }
    hint
}

/// Декодирует весь файл в стерео f32.
pub fn decode_file(path: &Path) -> Result<DecodedAudio, SymphoniaError> {
    // MediaSource реализован для File — оборачиваем в Box.
    let file = Box::new(File::open(path)?);
    let mss = MediaSourceStream::new(file, Default::default());

    let hint = hint_for(path);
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
