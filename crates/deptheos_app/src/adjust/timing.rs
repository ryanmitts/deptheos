//! What the session measured of its draws, for an observer that asks
//! ([`super::Observer::timed`]): the replay's numbers ([`super::replay`]).
//! Each is wall clock in milliseconds, waits for the GPU included.

use super::preview::Draft;
use crate::library::adjustments::RenderAdjustments;

/// One measurement, given on the thread that drew.
pub enum Timing<'a> {
    /// A view was drawn: a tick's, or the settled one on screen.
    View(ViewDraw),
    /// A tick of `value` was drawn. `queued` is its wait for a thread of
    /// the pool, `drew` the draw with its wait for the copies. Those
    /// `shown` are in the order of the previews.
    Tick { value: &'a RenderAdjustments, queued: f64, drew: f64, shown: bool },
    /// The full picture's first draw holds the copies and begins.
    FullBegan,
    /// The full picture was drawn and its clipping counted.
    Full(FullDraw),
    /// The full picture, or its clipping, was no longer wanted, and not
    /// finished.
    FullDropped,
}

/// The steps of a drawn view, as its log line has them.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ViewDraw {
    pub draft: Draft,
    /// Waiting for the copies.
    pub waited: f64,
    pub resolved: f64,
    /// Drawing the picture and reading it back.
    pub drew: f64,
    pub histogram: f64,
    /// What the drawing thread sent ([`deptheos_gpu::Traffic`]).
    pub uploaded: u64,
    pub read_back: u64,
}

/// The steps of a full picture, as its log line has them.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FullDraw {
    pub waited: f64,
    pub drew: f64,
    pub presented: f64,
    pub clipped: f64,
    pub waited_again: f64,
    pub again: f64,
    pub histogram: f64,
}
