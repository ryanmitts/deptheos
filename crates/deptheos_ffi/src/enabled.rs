//! What the phones' commands can do now (`deptheos_app::enabled`): both
//! apps ask this one call rather than each writing the rules. What the
//! phones say about themselves is the engine's less the desktop's states,
//! so `RenderShown`, `RunState` and `AppNow` are this bridge's own.

use deptheos_app::enabled::{self, Enabled, LibraryDeletable, LibraryRead, OpeningKind, WorkMode};

/// The render on screen.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum RenderShown {
    Nothing,
    /// A picture shows, but not yet the one asked for.
    Held,
    Landed,
}

/// What runs.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum RunState {
    Idle,
    /// A stack, alone or a batch's.
    Stacking,
    /// A batch paused or between its stacks.
    BatchBetween,
}

/// What is opening.
#[uniffi::remote(Enum)]
pub enum OpeningKind {
    None,
    /// Another render of the stack shown: the stack stays.
    Render,
    /// A stack, a sample, a revert: what is on screen is replaced.
    Stack,
}

/// What is being done to the render shown.
#[uniffi::remote(Enum)]
pub enum WorkMode {
    Viewing,
    Retouching,
    Adjusting,
}

/// The Library as last read.
#[uniffi::remote(Enum)]
pub enum LibraryRead {
    Unread,
    /// `unreadable`: what it holds but can't list.
    Read {
        stacks: u32,
        renders: u32,
        unreadable: u32,
    },
}

/// What an app holds that decides what is enabled.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AppNow {
    pub shown: RenderShown,
    pub run: RunState,
    pub opening: OpeningKind,
    pub mode: WorkMode,
    /// Frames being picked or copied in, or a sample's copy.
    pub adding: bool,
    /// A sheet is presented over the screen.
    pub covered: bool,
    pub library: LibraryRead,
}

/// Whether Delete Library… can run now, and if not why.
#[uniffi::remote(Enum)]
pub enum LibraryDeletable {
    /// What the Library holds isn't known yet.
    Unread,
    Empty,
    /// A stack, batch, open, Retouch or Adjust holds the app.
    Busy,
    Ready {
        stacks: u32,
        renders: u32,
        unreadable: u32,
    },
}

/// What can be done now.
#[uniffi::remote(Record)]
pub struct Enabled {
    /// The render shown can be exported: between a batch's stacks too.
    pub export: bool,
    /// A comparison can show, while viewing.
    pub compare: bool,
    /// Retouch or Adjust can open on the render shown.
    pub edit: bool,
    pub delete_library: LibraryDeletable,
}

/// What `now` enables.
#[uniffi::export]
pub fn enabled_now(now: AppNow) -> Enabled {
    enabled::enabled(&now.into())
}

impl From<AppNow> for enabled::AppNow {
    fn from(now: AppNow) -> Self {
        let shown = match now.shown {
            RenderShown::Nothing => enabled::RenderShown::Nothing,
            RenderShown::Held => enabled::RenderShown::Held,
            RenderShown::Landed => enabled::RenderShown::Landed,
        };
        let run = match now.run {
            RunState::Idle => enabled::RunState::Idle,
            RunState::Stacking => enabled::RunState::Stacking,
            RunState::BatchBetween => enabled::RunState::BatchBetween,
        };
        Self {
            shown,
            run,
            opening: now.opening,
            mode: now.mode,
            adding: now.adding,
            covered: now.covered,
            exporting: false,
            library: now.library,
        }
    }
}
