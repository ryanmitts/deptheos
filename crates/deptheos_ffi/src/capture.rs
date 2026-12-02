//! The phones' shooting and adding rules (`deptheos_app::capture`).

use deptheos_app::capture;

/// What a burst's photos are saved as.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CaptureFormat {
    Raw,
    Heic,
    Jpeg,
}

/// A burst's photo size: about 12 MP, or the camera's largest.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CaptureResolution {
    Twelve,
    Largest,
}

impl From<CaptureFormat> for capture::Format {
    fn from(f: CaptureFormat) -> Self {
        match f {
            CaptureFormat::Raw => Self::Raw,
            CaptureFormat::Heic => Self::Heic,
            CaptureFormat::Jpeg => Self::Jpeg,
        }
    }
}

impl From<CaptureResolution> for capture::Resolution {
    fn from(r: CaptureResolution) -> Self {
        match r {
            CaptureResolution::Twelve => Self::Twelve,
            CaptureResolution::Largest => Self::Largest,
        }
    }
}

/// The most frames a second a sweep takes while stacked as it is shot.
#[uniffi::export]
pub fn capture_live_rate(format: CaptureFormat, resolution: CaptureResolution) -> u32 {
    capture::live_rate(format.into(), resolution.into())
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
pub fn capture_bracket_bytes(
    frames: u32,
    format: CaptureFormat,
    resolution: CaptureResolution,
) -> u64 {
    capture::bracket_bytes(frames, format.into(), resolution.into())
}

/// Free space a burst leaves: a sweep stops below it.
#[uniffi::export]
pub fn capture_space_reserve() -> u64 {
    capture::SPACE_RESERVE
}

/// What was picked to add, as far as asking first goes.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AddingPick {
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
pub fn adding_asks(pick: AddingPick) -> bool {
    capture::asks(capture::Pick {
        folders_off_device: pick.folders_off_device,
        loose: pick.loose,
        loose_in_one_folder: pick.loose_in_one_folder,
        loose_off_device_bytes: pick.loose_off_device_bytes,
    })
}
