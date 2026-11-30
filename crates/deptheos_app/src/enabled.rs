//! What the phones' commands can do now: Export, a comparison, Retouch
//! and Adjust, and Delete Library…. One pure function of what each app
//! holds, so the two apps enable the same things.

/// The render on screen.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RenderShown {
    Nothing,
    /// A picture shows, but not yet the one asked for.
    Held,
    Landed,
}

/// What runs.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RunState {
    Idle,
    /// A stack, alone or a batch's.
    Stacking,
    /// A batch paused or between its stacks.
    BatchBetween,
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
    /// A sheet is presented over the screen.
    pub covered: bool,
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

/// What `now` enables.
pub fn enabled(now: &AppNow) -> Enabled {
    let viewing = now.mode == WorkMode::Viewing;
    let landed = now.shown == RenderShown::Landed;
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
        export: landed
            && now.run != RunState::Stacking
            && now.opening == OpeningKind::None
            && !now.covered,
        compare: now.shown != RenderShown::Nothing && viewing && now.run != RunState::Stacking,
        edit: landed && viewing && !busy && !now.covered,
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
}
