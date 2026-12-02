//! The phones' rules for shooting and adding frames, as plain arithmetic:
//! the rates a sweep offers, the room a bracket needs and when adding
//! picked files asks first.

/// What a burst's photos are saved as.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Format {
    Raw,
    Heic,
    Jpeg,
}

/// A burst's photo size: about 12 MP, or the camera's largest (48 MP).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Resolution {
    Twelve,
    Largest,
}

/// The Burst Rate menu's frames a second; 0 is as fast as the camera can.
pub const RATES: [u32; 4] = [5, 10, 15, 0];

/// Free space a burst leaves: a sweep stops below it, and a bracket needs
/// it beside its frames.
pub const SPACE_RESERVE: u64 = 500_000_000;

/// The most frames a second a sweep takes while stacked as it is shot. At
/// 12 MP a RAW frame takes about 170 ms to stack and a HEIC about 80; a
/// 48 MP one about 240. Faster, a hand-held sweep moves too far between
/// frames for them to align.
pub fn live_rate(format: Format, resolution: Resolution) -> u32 {
    match (format, resolution) {
        (Format::Raw, _) => 5,
        (_, Resolution::Twelve) => 10,
        (_, Resolution::Largest) => 5,
    }
}

/// The rate a sweep takes: `chosen` (0 for as fast as it can) held to
/// `live`, the most while stacked as shot. `None` is as fast as it can.
pub fn sweep_rate(chosen: u32, live: Option<u32>) -> Option<u32> {
    let chosen = (chosen > 0).then_some(chosen);
    match live {
        Some(most) => Some(chosen.map_or(most, |c| c.min(most))),
        None => chosen,
    }
}

/// The Burst Rate menu's rates under `live`, or `live` alone when it is
/// under them all.
pub fn offered_rates(live: Option<u32>) -> Vec<u32> {
    let Some(most) = live else {
        return RATES.to_vec();
    };
    let within: Vec<u32> = RATES.iter().copied().filter(|&r| r > 0 && r <= most).collect();
    if within.is_empty() { vec![most] } else { within }
}

/// About how large one frame is saved.
pub fn frame_bytes(format: Format, resolution: Resolution) -> u64 {
    let megabytes = match (format, resolution) {
        (Format::Raw, _) => 26,
        (Format::Heic, Resolution::Twelve) => 4,
        (Format::Heic, Resolution::Largest) => 12,
        (Format::Jpeg, Resolution::Twelve) => 6,
        (Format::Jpeg, Resolution::Largest) => 16,
    };
    megabytes * 1_000_000
}

/// The room a bracket of `frames` needs, with the reserve it leaves.
pub fn bracket_bytes(frames: u32, format: Format, resolution: Resolution) -> u64 {
    u64::from(frames) * frame_bytes(format, resolution) + SPACE_RESERVE
}

/// Above this, copying single images from off the device asks first.
pub const LARGE_COPY: u64 = 1 << 30;

/// From this many single images in one folder, their copy asks first,
/// offering to use them in place.
pub const MANY_LOOSE: u32 = 10;

/// What was picked to add, as far as asking first goes.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Pick {
    /// Folders picked that are off the device.
    pub folders_off_device: u32,
    /// Single images no folder Deptheos reads holds, to be copied.
    pub loose: u32,
    /// The loose images are all in one folder.
    pub loose_in_one_folder: bool,
    /// The loose images' bytes from off the device.
    pub loose_off_device_bytes: u64,
}

/// Adding `pick` has something to choose or say first: a folder off the
/// device, many single images from one folder, or a large copy from off
/// the device.
pub fn asks(pick: Pick) -> bool {
    pick.folders_off_device > 0
        || (pick.loose_in_one_folder && pick.loose >= MANY_LOOSE)
        || pick.loose_off_device_bytes > LARGE_COPY
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn live_rates() {
        assert_eq!(live_rate(Format::Raw, Resolution::Twelve), 5);
        assert_eq!(live_rate(Format::Heic, Resolution::Twelve), 10);
        assert_eq!(live_rate(Format::Jpeg, Resolution::Twelve), 10);
        assert_eq!(live_rate(Format::Heic, Resolution::Largest), 5);
    }

    #[test]
    fn sweep_rates() {
        assert_eq!(sweep_rate(0, None), None);
        assert_eq!(sweep_rate(15, None), Some(15));
        assert_eq!(sweep_rate(0, Some(5)), Some(5));
        assert_eq!(sweep_rate(15, Some(10)), Some(10));
        assert_eq!(sweep_rate(5, Some(10)), Some(5));
    }

    #[test]
    fn offered() {
        assert_eq!(offered_rates(None), vec![5, 10, 15, 0]);
        assert_eq!(offered_rates(Some(10)), vec![5, 10]);
        assert_eq!(offered_rates(Some(3)), vec![3]);
    }

    #[test]
    fn bracket_room() {
        assert_eq!(bracket_bytes(10, Format::Raw, Resolution::Largest), 760_000_000);
        assert_eq!(bracket_bytes(10, Format::Heic, Resolution::Twelve), 540_000_000);
        assert_eq!(bracket_bytes(0, Format::Jpeg, Resolution::Twelve), SPACE_RESERVE);
    }

    #[test]
    fn asking_first() {
        assert!(!asks(Pick::default()));
        assert!(asks(Pick { folders_off_device: 1, ..Pick::default() }));
        let loose = Pick { loose: MANY_LOOSE, loose_in_one_folder: true, ..Pick::default() };
        assert!(asks(loose));
        assert!(!asks(Pick { loose_in_one_folder: false, ..loose }));
        assert!(!asks(Pick { loose: MANY_LOOSE - 1, ..loose }));
        assert!(!asks(Pick { loose_off_device_bytes: LARGE_COPY, ..Pick::default() }));
        assert!(asks(Pick { loose_off_device_bytes: LARGE_COPY + 1, ..Pick::default() }));
    }
}
