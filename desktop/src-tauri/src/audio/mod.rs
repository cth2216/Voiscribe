pub mod dsp;
pub mod recorder;

pub use dsp::{
    compute_rms_f32, encode_wav_16khz_mono, f32_to_i16_pcm, mixdown_to_mono, resample_linear,
    split_at_silence, trim_silence_vad, VadConfig, VadResult, TARGET_SAMPLE_RATE,
};
pub use recorder::{
    list_input_devices, AudioRecorder, LevelUpdate, MicStatus, RecordedAudio, VadAutoStopConfig,
};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum AudioError {
    #[error("사용 가능한 기본 마이크를 찾을 수 없습니다.")]
    NoInputDevice,
    #[error("마이크 설정을 읽을 수 없습니다: {0}")]
    DeviceConfig(String),
    #[error("마이크 녹음을 시작할 수 없습니다: {0}")]
    StreamBuild(String),
    #[error("녹음 중 오디오 장치 오류가 발생했습니다: {0}")]
    DeviceStream(String),
    #[error("녹음이 이미 진행 중입니다.")]
    AlreadyRecording,
    #[error("진행 중인 녹음이 없습니다.")]
    NotRecording,
    #[error("음성이 감지되지 않았습니다.")]
    NoSpeechDetected,
}
