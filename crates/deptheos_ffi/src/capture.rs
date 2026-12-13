//! The phones' shooting and adding rules (`deptheos_app::capture`).

use deptheos_app::capture::{self, Format, Pick, Resolution};

/// What a burst's photos are saved as.
#[uniffi::remote(Enum)]
#[uniffi(name = "CaptureFormat")]
pub enum Format {
    Raw,
    Heic,
    Jpeg,
}

/// A burst's photo size: about 12 MP, or the camera's largest.
#[uniffi::remote(Enum)]
#[uniffi(name = "CaptureResolution")]
pub enum Resolution {
    Twelve,
    Largest,
}

/// The most frames a second a sweep takes while stacked as it is shot.
#[uniffi::export]
pub fn capture_live_rate(format: Format, resolution: Resolution) -> u32 {
    capture::live_rate(format, resolution)
}

/// The rate a sweep takes: `chosen` (0 for as fast as it can) held to
/// `live`; `None` is as fast as it can.
#[uniffi::export]
pub fn capture_sweep_rate(chosen: u32, live: Option<u32>) -> Option<u32> {
    capture::sweep_rate(chosen, live)
}

/// The Burst Rate menu's rates under `live`.
#[uniffi::export]
pub fn capture_offered_rates(live: Option<u32>) -> Vec<u32> {
    capture::offered_rates(live)
}

/// The room a bracket of `frames` needs, with the reserve it leaves.
#[uniffi::export]
pub fn capture_bracket_bytes(frames: u32, format: Format, resolution: Resolution) -> u64 {
    capture::bracket_bytes(frames, format, resolution)
}

/// Free space a burst leaves: a sweep stops below it.
#[uniffi::export]
pub fn capture_space_reserve() -> u64 {
    capture::SPACE_RESERVE
}

/// What was picked to add, as far as asking first goes.
#[uniffi::remote(Record)]
#[uniffi(name = "AddingPick")]
pub struct Pick {
    /// Folders picked that are off the device.
    pub folders_off_device: u32,
    /// Single images to be copied.
    pub loose: u32,
    /// The loose images are all in one folder.
    pub loose_in_one_folder: bool,
    /// The loose images' bytes from off the device.
    pub loose_off_device_bytes: u64,
}

/// Adding `pick` has something to choose or say first.
#[uniffi::export]
pub fn adding_asks(pick: Pick) -> bool {
    capture::asks(pick)
}
