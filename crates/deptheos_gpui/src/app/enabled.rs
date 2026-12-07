//! What Export, Retouch and Adjust can do now, in the engine's rules
//! (`deptheos_app::enabled`, ADR-144), as the phones' `AppModel+Enabled`:
//! the window says what it holds, the engine says what is blocked and why.

use deptheos_app::enabled::{
    self, AppNow, Blocks, LibraryRead, OpeningKind, RenderShown, RunState, WorkMode,
};
use gpui::App;

use super::mode::Mode;
use super::{AppView, Running, Sheet};
use crate::words::Wording as _;

impl AppView {
    /// What the window holds that decides what is enabled. Delete
    /// Library… has the desktop's own states (`library_delete.rs`), so
    /// `library` is left unread.
    fn now(&self, cx: &App) -> AppNow {
        let stacker = self.stacking.read(cx).is_running();
        let sequence = self.sequences.read(cx).is_running();
        let shown = if !self.has_result(cx) {
            RenderShown::Nothing
        } else if self.result_doc(cx).is_some() {
            RenderShown::Landed
        } else if self.renders.read(cx).is_saving() {
            RenderShown::Saving
        } else {
            RenderShown::Unsaved
        };
        let run = match &self.running {
            // A stack's end lands a moment after it stops: it runs until then.
            Running::Idle if stacker => RunState::Stacking,
            Running::Idle if sequence => RunState::Sequence,
            Running::Idle => RunState::Idle,
            Running::Stack(_) => RunState::Stacking,
            Running::Sequence { .. } => RunState::Sequence,
            Running::Batch(_) if stacker => RunState::BatchStacking,
            Running::Batch(_) => RunState::BatchBetween,
        };
        let opening = if self.list_save.is_switching() {
            OpeningKind::Stack
        } else if self.renders.read(cx).is_pending() {
            OpeningKind::Render
        } else {
            OpeningKind::None
        };
        let mode = match self.mode {
            Mode::Viewing => WorkMode::Viewing,
            Mode::Retouch(_) => WorkMode::Retouching,
            Mode::Adjust(_) => WorkMode::Adjusting,
        };
        AppNow {
            shown,
            run,
            opening,
            mode,
            adding: self.sample_open.copying().is_some(),
            covered: !matches!(self.sheet, Sheet::None) || self.picker.is_open(),
            exporting: self.is_exporting(),
            library: LibraryRead::Unread,
        }
    }

    /// Why Export, Retouch or Adjust can't start now.
    fn blocks(&self, cx: &App) -> Blocks {
        enabled::blocks(&self.now(cx))
    }

    /// Why Retouch or Adjust can't open, for its tooltip; `None` when it
    /// can, from viewing or from the other. Only a saved render is
    /// edited, so its paint and adjustments are saved with it.
    pub(crate) fn paint_blocked(&self, cx: &App) -> Option<String> {
        let blocked = self.blocks(cx).edit?;
        Some(blocked.text(cx.wording().shared()))
    }

    pub(crate) fn can_paint(&self, cx: &App) -> bool {
        self.blocks(cx).edit.is_none()
    }

    /// The result on screen can be exported now.
    pub(crate) fn can_export(&self, cx: &App) -> bool {
        self.blocks(cx).export.is_none()
    }

    /// Why Export is dimmed, for its tooltip; `None` when it isn't, or
    /// when there is nothing to export.
    pub(crate) fn export_blocked(&self, cx: &App) -> Option<String> {
        match self.blocks(cx).export? {
            enabled::Blocked::NothingShown => None,
            blocked => Some(blocked.text(cx.wording().shared())),
        }
    }

    /// Why a run dims a button (Retouch, New Stack, Open…), as its
    /// tooltip says it; `None` while nothing runs.
    pub(crate) fn busy_reason(&self, cx: &App) -> Option<String> {
        let run = self.now(cx).run.run()?;
        Some(enabled::Blocked::Running(run).text(cx.wording().shared()))
    }
}
