//! Adjust: a render's adjustment sliders and its reframe, set over the
//! stored picture and drawn under them, never written into it (ADR-152).

pub mod angle;
pub mod control;
pub mod copies;
pub mod crop;
pub mod eyedropper;
pub mod histogram;
pub mod machine;
pub mod marks;
pub mod preview;
#[cfg(any(test, feature = "examples"))]
pub mod replay;
pub mod scrub;
pub mod session;
pub mod sliders;
pub mod timing;

pub use control::Control;
pub use copies::{GpuCopies, RenderMemory};
pub use histogram::{Clipping, Counted, Histogram};
pub use machine::{AdjustClosed, Machine};
pub use marks::{ClipView, End, Resting};
pub use session::{AdjustSession, Observer, Update};
pub use sliders::{Group, Panel, Slider};
