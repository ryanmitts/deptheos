//! What the apps' commands can do now: Export, a comparison, Retouch
//! and Adjust, and Delete Library…. One pure function of what each app
//! holds, so the apps enable the same things (ADR-144). [`blocks`] says
//! why Export, Retouch or Adjust can't start, for the desktop's tooltips;
//! [`enabled`] is the phones' yes or no.

use crate::Words;
use crate::words::say;

/// The render on screen.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RenderShown {
    Nothing,
    /// A picture shows, but not yet the one asked for.
    Held,
    /// A stack's result shows while it is saved as a render: the desktop
    /// shows a result before it is saved.
    Saving,
    /// A stack's result shows that wasn't saved as a render.
    Unsaved,
    Landed,
}

/// What runs.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RunState {
    Idle,
    /// A stack: alone, or on the phones a batch's too.
    Stacking,
    /// A batch's stack, on the desktop.
    BatchStacking,
    /// A batch paused or between its stacks.
    BatchBetween,
    /// A grow or turntable sequence being written, on the desktop.
    Sequence,
}

impl RunState {
    /// The run holding the app, if any.
    pub fn run(self) -> Option<Run> {
        match self {
            Self::Idle => None,
            Self::Stacking => Some(Run::Stack),
            Self::BatchStacking | Self::BatchBetween => Some(Run::Batch),
            Self::Sequence => Some(Run::Sequence),
        }
    }

    /// The run whose stack is at work, if any: what Export waits for.
    fn stacking(self) -> Option<Run> {
        match self {
            Self::Stacking => Some(Run::Stack),
            Self::BatchStacking => Some(Run::Batch),
            Self::Idle | Self::BatchBetween | Self::Sequence => None,
        }
    }
}

/// What is opening.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OpeningKind {
    None,
    /// Another render of the stack shown: the stack stays.
    Render,
    /// A stack, a sample, a revert: what is on screen is replaced.
    Stack,
}

/// What is being done to the render shown.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WorkMode {
    Viewing,
    Retouching,
    Adjusting,
}

/// The Library as last read.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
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
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AppNow {
    pub shown: RenderShown,
    pub run: RunState,
    pub opening: OpeningKind,
    pub mode: WorkMode,
    /// Frames being picked or copied in, or a sample's copy.
    pub adding: bool,
    /// A sheet is presented over the screen, or a dialog over the window.
    pub covered: bool,
    /// Another export is being read or written: the desktop's one at a time.
    pub exporting: bool,
    pub library: LibraryRead,
}

/// Whether Delete Library… can run now, and if not why.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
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

/// A run holding the app.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Run {
    Stack,
    Batch,
    Sequence,
}

/// Why Export, Retouch or Adjust can't start now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Blocked {
    NothingShown,
    /// The result shown is being saved as a render.
    Saving,
    /// The result shown wasn't saved as a render.
    Unsaved,
    Running(Run),
    /// A render or stack is opening, or the render asked for isn't shown yet.
    Opening,
    /// Frames are being added.
    Adding,
    /// A sheet or dialog is over the window.
    Covered,
    /// Another export is under way.
    Exporting,
}

impl Blocked {
    /// Why, as a dimmed button's tooltip says it.
    pub fn text(self, words: &Words) -> String {
        match self {
            Self::NothingShown => say!(words, "blocked-nothing-shown"),
            Self::Saving => say!(words, "blocked-saving"),
            Self::Unsaved => say!(words, "blocked-unsaved"),
            Self::Running(Run::Stack) => say!(words, "blocked-stack"),
            Self::Running(Run::Batch) => say!(words, "blocked-batch"),
            Self::Running(Run::Sequence) => say!(words, "blocked-sequence"),
            Self::Opening => say!(words, "blocked-opening"),
            Self::Adding => say!(words, "blocked-adding"),
            Self::Covered => say!(words, "blocked-covered"),
            Self::Exporting => say!(words, "blocked-exporting"),
        }
    }
}

/// Why each command that can be blocked can't start now; `None` when it can.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Blocks {
    /// Export of the render shown.
    pub export: Option<Blocked>,
    /// Retouch or Adjust on the render shown, from viewing or from the
    /// other, which the desktop switches between; the phones' `edit` asks
    /// for viewing too.
    pub edit: Option<Blocked>,
}

/// What can be done now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Enabled {
    /// The render shown can be exported: between a batch's stacks too.
    pub export: bool,
    /// A comparison can show, while viewing.
    pub compare: bool,
    /// Retouch or Adjust can open on the render shown.
    pub edit: bool,
    pub delete_library: LibraryDeletable,
}

impl AppNow {
    /// Work that would replace the stack or picture on screen is under way.
    pub fn busy(&self) -> bool {
        self.run != RunState::Idle || self.adding || self.opening != OpeningKind::None
    }
}

/// Why Export, Retouch or Adjust can't start in `now`, the first reason of
/// each in the order a user would clear them.
pub fn blocks(now: &AppNow) -> Blocks {
    let shown = match now.shown {
        RenderShown::Nothing => Some(Blocked::NothingShown),
        RenderShown::Held => Some(Blocked::Opening),
        RenderShown::Saving | RenderShown::Unsaved | RenderShown::Landed => None,
    };
    let saved = match now.shown {
        RenderShown::Saving => Some(Blocked::Saving),
        RenderShown::Unsaved => Some(Blocked::Unsaved),
        RenderShown::Nothing | RenderShown::Held | RenderShown::Landed => None,
    };
    let opening = (now.opening != OpeningKind::None).then_some(Blocked::Opening);
    let covered = now.covered.then_some(Blocked::Covered);
    Blocks {
        export: shown
            .or(now.run.stacking().map(Blocked::Running))
            .or(opening)
            .or(covered)
            .or(now.exporting.then_some(Blocked::Exporting)),
        edit: shown
            .or(now.run.run().map(Blocked::Running))
            .or(opening)
            .or(now.adding.then_some(Blocked::Adding))
            .or(covered)
            .or(saved),
    }
}

/// What `now` enables.
pub fn enabled(now: &AppNow) -> Enabled {
    let viewing = now.mode == WorkMode::Viewing;
    let blocked = blocks(now);
    let busy = now.busy();
    let delete_library = match now.library {
        LibraryRead::Unread => LibraryDeletable::Unread,
        LibraryRead::Read { stacks: 0, unreadable: 0, .. } => LibraryDeletable::Empty,
        LibraryRead::Read { .. } if busy || !viewing => LibraryDeletable::Busy,
        LibraryRead::Read { stacks, renders, unreadable } => {
            LibraryDeletable::Ready { stacks, renders, unreadable }
        }
    };
    Enabled {
        export: blocked.export.is_none(),
        compare: now.shown != RenderShown::Nothing && viewing && now.run.stacking().is_none(),
        edit: viewing && blocked.edit.is_none(),
        delete_library,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const READ: LibraryRead = LibraryRead::Read { stacks: 3, renders: 5, unreadable: 1 };
    const READY: LibraryDeletable =
        LibraryDeletable::Ready { stacks: 3, renders: 5, unreadable: 1 };

    /// A landed render, viewing, nothing else.
    const IDLE: AppNow = AppNow {
        shown: RenderShown::Landed,
        run: RunState::Idle,
        opening: OpeningKind::None,
        mode: WorkMode::Viewing,
        adding: false,
        covered: false,
        exporting: false,
        library: READ,
    };

    /// Export, compare, edit, Delete Library.
    type Row = (bool, bool, bool, LibraryDeletable);

    fn row(now: AppNow) -> Row {
        let e = enabled(&now);
        (e.export, e.compare, e.edit, e.delete_library)
    }

    #[test]
    fn table() {
        use LibraryDeletable::{Busy, Empty, Unread};
        let cases: &[(&str, AppNow, Row)] = &[
            ("idle", IDLE, (true, true, true, READY)),
            (
                "nothing shown",
                AppNow { shown: RenderShown::Nothing, ..IDLE },
                (false, false, false, READY),
            ),
            (
                "another render on its way",
                AppNow { shown: RenderShown::Held, ..IDLE },
                (false, true, false, READY),
            ),
            ("stacking", AppNow { run: RunState::Stacking, ..IDLE }, (false, false, false, Busy)),
            (
                "between a batch's stacks",
                AppNow { run: RunState::BatchBetween, ..IDLE },
                (true, true, false, Busy),
            ),
            (
                "a render opening",
                AppNow { opening: OpeningKind::Render, ..IDLE },
                (false, true, false, Busy),
            ),
            (
                "a stack opening",
                AppNow { opening: OpeningKind::Stack, ..IDLE },
                (false, true, false, Busy),
            ),
            (
                "retouching",
                AppNow { mode: WorkMode::Retouching, ..IDLE },
                (true, false, false, Busy),
            ),
            ("adjusting", AppNow { mode: WorkMode::Adjusting, ..IDLE }, (true, false, false, Busy)),
            ("frames being added", AppNow { adding: true, ..IDLE }, (true, true, false, Busy)),
            ("a sheet over it", AppNow { covered: true, ..IDLE }, (false, true, false, READY)),
            (
                "the Library unread",
                AppNow { library: LibraryRead::Unread, ..IDLE },
                (true, true, true, Unread),
            ),
            (
                "the Library empty",
                AppNow {
                    library: LibraryRead::Read { stacks: 0, renders: 0, unreadable: 0 },
                    ..IDLE
                },
                (true, true, true, Empty),
            ),
            (
                "only what can't be read",
                AppNow {
                    library: LibraryRead::Read { stacks: 0, renders: 0, unreadable: 6 },
                    ..IDLE
                },
                (
                    true,
                    true,
                    true,
                    LibraryDeletable::Ready { stacks: 0, renders: 0, unreadable: 6 },
                ),
            ),
            (
                "the Library empty while stacking",
                AppNow {
                    run: RunState::Stacking,
                    library: LibraryRead::Read { stacks: 0, renders: 0, unreadable: 0 },
                    ..IDLE
                },
                (false, false, false, Empty),
            ),
        ];
        for (name, now, want) in cases {
            assert_eq!(row(*now), *want, "{name}");
        }
    }

    #[test]
    fn why_blocked() {
        use Blocked::*;
        let cases: &[(&str, AppNow, Option<Blocked>, Option<Blocked>)] = &[
            ("idle", IDLE, None, None),
            (
                "nothing shown",
                AppNow { shown: RenderShown::Nothing, ..IDLE },
                Some(NothingShown),
                Some(NothingShown),
            ),
            (
                "another render on its way",
                AppNow { shown: RenderShown::Held, ..IDLE },
                Some(Opening),
                Some(Opening),
            ),
            (
                "a result being saved",
                AppNow { shown: RenderShown::Saving, ..IDLE },
                None,
                Some(Saving),
            ),
            (
                "a result not saved",
                AppNow { shown: RenderShown::Unsaved, ..IDLE },
                None,
                Some(Unsaved),
            ),
            (
                "stacking",
                AppNow { run: RunState::Stacking, ..IDLE },
                Some(Running(Run::Stack)),
                Some(Running(Run::Stack)),
            ),
            (
                "a batch's stack",
                AppNow { run: RunState::BatchStacking, ..IDLE },
                Some(Running(Run::Batch)),
                Some(Running(Run::Batch)),
            ),
            (
                "between a batch's stacks",
                AppNow { run: RunState::BatchBetween, ..IDLE },
                None,
                Some(Running(Run::Batch)),
            ),
            (
                "a sequence",
                AppNow { run: RunState::Sequence, ..IDLE },
                None,
                Some(Running(Run::Sequence)),
            ),
            (
                "a stack opening",
                AppNow { opening: OpeningKind::Stack, ..IDLE },
                Some(Opening),
                Some(Opening),
            ),
            ("frames being added", AppNow { adding: true, ..IDLE }, None, Some(Adding)),
            ("a sheet over it", AppNow { covered: true, ..IDLE }, Some(Covered), Some(Covered)),
            ("another export", AppNow { exporting: true, ..IDLE }, Some(Exporting), None),
            (
                "retouching, to switch to Adjust",
                AppNow { mode: WorkMode::Retouching, ..IDLE },
                None,
                None,
            ),
            (
                "running beats not saved",
                AppNow { shown: RenderShown::Unsaved, run: RunState::Stacking, ..IDLE },
                Some(Running(Run::Stack)),
                Some(Running(Run::Stack)),
            ),
        ];
        for (name, now, export, edit) in cases {
            assert_eq!(blocks(now), Blocks { export: *export, edit: *edit }, "{name}");
        }
    }
}
