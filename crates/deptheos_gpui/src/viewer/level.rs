//! Which picture the main one is, and the result made neither straightened
//! nor cropped for a compare of a straightened one (ADR-149). Its source
//! isn't straightened, so the two share no canvas.

use std::sync::Arc;

use deptheos_app::PresentedImage;
use deptheos_app::view::{Layout, Light, Mode, Pane};
use gpui::{Context, Task};

use super::{Viewer, ViewerEvent};
use crate::images::TiledImage;

/// Makes the result neither straightened nor cropped, turned and flipped
/// as it is; runs on a worker thread.
pub type MakeLevel = Arc<dyn Fn() -> Result<PresentedImage, deptheos_app::Error> + Send + Sync>;

/// The result neither straightened nor cropped.
///
/// Lifecycle: `Off`, `Asked`, `Making`, `Held` or `Failed`, held by the
/// [`Viewer`] and changed only by `set_level`. `Off` → `Asked` when a
/// compare shows a straightened result ([`ViewerEvent::WantsLevel`]);
/// `Asked` → `Making` as the app answers ([`Viewer::make_level`]), and
/// stays if it has no render; `Making` → `Held`, or `Failed`, which isn't
/// tried again. Any → `Off` when the compare ends, or the result or its
/// turn or flip changes; dropping `Making` cancels it.
pub(super) enum Level {
    Off,
    Asked,
    Making { _task: Task<()> },
    Held(TiledImage),
    Failed,
}

impl Level {
    fn name(&self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::Asked => "asked",
            Self::Making { .. } => "making",
            Self::Held(_) => "held",
            Self::Failed => "failed",
        }
    }

    pub(super) fn image_mut(&mut self) -> Option<&mut TiledImage> {
        match self {
            Self::Held(image) => Some(image),
            _ => None,
        }
    }
}

/// The picture the panes are laid out for, which a compare source is drawn
/// beside.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Main {
    /// The result, a preview or the canvas being painted.
    Result,
    /// [`Level::Held`].
    Level,
    /// The compare source alone, where the result isn't drawn.
    Source,
    Before,
    Map,
    LitMap,
}

impl Viewer {
    /// The one place the level result changes; the replaced one leaves the
    /// atlas.
    pub(super) fn set_level(&mut self, level: Level) {
        let (from, to) = (self.level.name(), level.name());
        if let Level::Held(image) = std::mem::replace(&mut self.level, level) {
            self.atlas.replace(&mut Some(image), None);
        }
        if from != to {
            tracing::debug!("viewer level result: {from} -> {to}");
        }
    }

    /// Ask for the level result when a compare needs it, and let go of one
    /// it doesn't.
    pub(super) fn sync_level(&mut self, cx: &mut Context<Self>) {
        let straightened = self.primary.as_ref().is_some_and(|p| p.angle() != 0.0);
        let wanted = straightened && self.state.pane() == Pane::Uncropped;
        match self.level {
            Level::Off if wanted => {
                self.set_level(Level::Asked);
                cx.emit(ViewerEvent::WantsLevel);
            }
            Level::Off => {}
            _ if wanted => {}
            _ => self.set_level(Level::Off),
        }
    }

    /// Make the level result asked for, off the UI thread.
    pub fn make_level(&mut self, make: MakeLevel, cx: &mut Context<Self>) {
        let Level::Asked = self.level else { return };
        let task = cx.spawn(async move |this, cx| {
            let made = crate::work::interactive("viewer-level", move || make()).await;
            let made = made.unwrap_or_else(|e| {
                Err(deptheos_app::Error::InvalidState(format!("level result {e}")))
            });
            // Dropped with its state, so it is still the one wanted.
            this.update(cx, |this, cx| {
                this.set_level(match made {
                    Ok(picture) => Level::Held(TiledImage::from_presented(picture)),
                    Err(e) => {
                        tracing::warn!("the result isn't compared without its angle: {e}");
                        Level::Failed
                    }
                });
                cx.notify();
            })
            .ok();
        });
        self.set_level(Level::Making { _task: task });
    }

    /// The main picture, none while there is nothing to show.
    pub(super) fn main(&self) -> Option<Main> {
        match self.state.now() {
            Mode::Map { light: Light::Lit { .. }, .. } if self.lit_map.is_some() => {
                return Some(Main::LitMap);
            }
            // The map can't be on without one ([`Viewer::toggle_map`]); the
            // result stands in while its picture is remade
            // (`MapPicture::Off`).
            Mode::Map { .. } => {
                let main = if self.map.image().is_some() { Main::Map } else { Main::Result };
                return self.picture_of(main).map(|_| main);
            }
            Mode::Result | Mode::Frame { .. } | Mode::Compare(_) => {}
        }
        if self.holding_before() && self.before.is_some() {
            return Some(Main::Before);
        }
        self.main_result().or_else(|| self.map.image().map(|_| Main::Map))
    }

    /// The main picture where it is of the result, none without one: a
    /// straightened one isn't beside a source that isn't.
    fn main_result(&self) -> Option<Main> {
        let primary = self.primary.as_ref()?;
        if primary.angle() == 0.0 || self.state.pane().straightened() {
            return Some(Main::Result);
        }
        let alone =
            matches!(self.drawn_comparing(true), Some((Layout::Flicker { source: true }, _)));
        Some(match self.level {
            _ if alone && self.secondary.is_some() => Main::Source,
            Level::Held(_) => Main::Level,
            _ => Main::Result,
        })
    }

    pub(super) fn picture_of(&self, main: Main) -> Option<&TiledImage> {
        match main {
            Main::Result => self.primary.as_ref(),
            Main::Level => match &self.level {
                Level::Held(image) => Some(image),
                _ => None,
            },
            Main::Source => self.secondary.as_ref(),
            Main::Before => self.before.as_ref(),
            Main::Map => self.map.image(),
            Main::LitMap => self.lit_map.as_ref(),
        }
    }

    /// The main picture is the result made neither straightened nor
    /// cropped.
    #[cfg(test)]
    pub fn shows_level(&self) -> bool {
        self.main() == Some(Main::Level)
    }
}
