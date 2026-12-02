//! A burst stacked as it is shot: the camera pushes each frame's file to a
//! [`LiveFeed`], and [`Engine::live_stack`] returns the stack once the feed
//! has finished.

use std::path::PathBuf;
use std::sync::Arc;

use deptheos_app::Adjustments;
pub use deptheos_app::LiveStep;
use deptheos_app::preferences::{AlignmentPreferences, StackingPreferences};

use crate::request::on_thread;
use crate::{
    DisplayImage, Engine, Request, Result, StackResult, StackSettings, Told, level_image,
    stack_options,
};

/// The frames of a burst on their way to a live stack
/// (`deptheos_app::LiveFeed`). Its calls never block.
#[derive(uniffi::Object)]
pub struct LiveFeed {
    feed: Arc<deptheos_app::LiveFeed>,
}

#[uniffi::export]
impl LiveFeed {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self { feed: deptheos_app::LiveFeed::new() })
    }

    /// The next frame, written whole to `path`, in the order shot.
    pub fn push(&self, path: PathBuf) {
        self.feed.push(path);
    }

    /// No frame comes after those pushed: the stack finishes with them.
    pub fn finish(&self) {
        self.feed.finish();
    }
}

/// Where a live stack is (`deptheos_app::LiveStep`).
#[uniffi::remote(Enum)]
pub enum LiveStep {
    Waiting,
    Taking { taken: u32, left_out: u32, waiting: u32 },
    Finishing { taken: u32, left_out: u32 },
    Completed,
}

/// The app's view of a live stack, called from the stack thread (steps) and
/// a readback thread (previews), never the main thread.
#[uniffi::export(foreign)]
pub trait LiveStackObserver: Send + Sync {
    /// After each change of step, and each frame taken in.
    fn step(&self, step: LiveStep);
    /// The stack so far, at the stack's `preview_side`; never without one.
    fn preview(&self, image: DisplayImage);
}

#[uniffi::export]
impl Engine {
    /// Stack the frames `feed` brings as they are shot, with Pyramid, in
    /// the order shot, on a stack thread of its own; returns once the feed
    /// has finished and its last frame is in, or `request` is canceled.
    /// `most_frames` is the most the burst can bring. Without a
    /// `preview_side` the stack so far isn't made.
    #[allow(clippy::too_many_arguments)]
    pub async fn live_stack(
        &self,
        feed: Arc<LiveFeed>,
        most_frames: u32,
        settings: StackSettings,
        alignment: AlignmentPreferences,
        stacking: StackingPreferences,
        preview_side: Option<u32>,
        request: Arc<Request>,
        observer: Arc<dyn LiveStackObserver>,
    ) -> Result<Arc<StackResult>> {
        let options = stack_options(&settings, alignment, stacking);
        let config = settings.algorithm.config();
        let engine = self.engine.clone();
        let feed = feed.feed.clone();
        on_thread(self.engine.words(), "stack", &request, move |cancel| {
            let side = preview_side.map(|side| side.max(64));
            let presented = engine
                .live_stack(
                    &feed,
                    most_frames,
                    config,
                    options,
                    &Adjustments::NEUTRAL,
                    side,
                    cancel,
                    |step| observer.step(step),
                    |picture| {
                        if let Some(image) = side.and_then(|side| level_image(&picture, side)) {
                            observer.preview(image);
                        }
                    },
                )
                .told(engine.words())?;
            Ok(StackResult::new(engine, presented))
        })
        .await
    }
}
