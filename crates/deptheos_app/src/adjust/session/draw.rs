//! The session's draws on the pool: previews, full pictures, histograms,
//! the overlay's marks, the eyedropper and thumbnails.

use std::sync::Arc;
use std::sync::atomic::Ordering;

use deptheos_core::cancel::Cancel;
use deptheos_render::Adjustments;
use deptheos_render::reframe::Tilt;

use super::{Core, Drawing, Drawn, Inner, Kept, Laid, Laps, Opened, Rewrite, Update, size_of};
use crate::adjust::copies::GpuCopies;
use crate::adjust::eyedropper;
use crate::adjust::histogram::{self, Histogram};
use crate::adjust::machine::{Event, Phase, RequestId};
use crate::adjust::marks::{ClipView, Marks};
use crate::adjust::preview::{Draft, FlatPicture, Shown, Tier};
use crate::adjust::timing::{FullDraw, Timing, ViewDraw};
use crate::engine::orient::Orient;
use crate::engine::present::ToDisplay;
use crate::engine::straightened;
use crate::engine::work::{self, Key, Lane};
use crate::library::adjustments::RenderAdjustments;
use crate::library::thumbnails::rewrite::Rewrote;
use crate::words::say;
use crate::{CompletedStack, RenderId};

impl Inner {
    /// Keep `laid`'s marks, for the next views' layers, and return its
    /// layer to show; neither if the overlay is off by now.
    pub(super) fn keep(&self, core: &mut Core, Laid { kept, layer }: Laid) -> Option<FlatPicture> {
        if core.machine.clips() != ClipView::Overlay {
            self.slot.give_back(layer);
            return None;
        }
        core.let_go_of_marks();
        core.kept = Some(kept);
        // The view may have moved since.
        self.lay(core);
        Some(layer)
    }

    /// Let go of drawing `id` if it wasn't shown: it is stale.
    fn discard(&self, core: &mut Core, id: RequestId) {
        match core.drawn.remove(&id) {
            Some(Drawn::Preview { picture, .. } | Drawn::OnScreen { picture, .. }) => {
                self.slot.give_back(picture)
            }
            Some(Drawn::Settled { laid: Some(laid), .. } | Drawn::Marks(laid)) => {
                self.slot.give_back(laid.layer)
            }
            _ => {}
        }
    }

    /// Make the kept marks' layer for the view on the pool, unless it goes
    /// where the last one does. It shows if it is still the latest.
    pub(super) fn lay(&self, core: &mut Core) {
        let (Some(kept), Some(viewed)) = (core.kept.as_mut(), core.shown) else { return };
        let placed = kept.marks.placed(viewed.on(&kept.framing));
        if placed == kept.placed {
            return;
        }
        kept.placed = placed;
        let marks = Arc::downgrade(&kept.marks);
        core.layers += 1;
        let (token, me) = (core.layers, self.me.clone());
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-layer", token), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                if crate::lock(&inner.core).layers != token {
                    return;
                }
                let Some(marks) = marks.upgrade() else { return };
                let layer = marks.layer(placed, &inner.slot);
                drop(marks);
                inner.show_layer(layer, |core| core.layers == token);
            })
            .detach();
    }

    /// Show `layer` if `current`, queued under the lock so no newer update
    /// goes before it.
    fn show_layer(&self, layer: FlatPicture, current: impl FnOnce(&Core) -> bool) {
        let core = crate::lock(&self.core);
        if current(&core) {
            crate::lock(&self.outbox).queue.push_back(Update::Marks(Some(layer)));
            drop(core);
            self.deliver();
        } else {
            drop(core);
            tracing::debug!("adjust: a stale layer of marks dropped");
            self.slot.give_back(layer);
        }
    }

    /// `marks` of `value` of `open`, with their layer for the view as it
    /// is now.
    fn laid(&self, open: &Opened, value: &RenderAdjustments, marks: Marks) -> Laid {
        let (shown, framing) = {
            let core = crate::lock(&self.core);
            (core.shown_on(open, value), core.framing(open, value))
        };
        let placed = marks.placed(shown);
        let layer = marks.layer(placed, &self.slot);
        Laid { kept: Kept { marks: Arc::new(marks), framing, placed }, layer }
    }

    /// Find marks `id` over the full picture of `value` of `open` on the
    /// pool, those of the view first, from its own draw.
    pub(super) fn mark(
        &self,
        id: RequestId,
        open: Opened,
        value: RenderAdjustments,
        cancel: Cancel,
    ) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-marks", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let found = match inner.marks(id, &open, &value, &cancel) {
                    Err(_) if cancel.is_canceled() => {
                        return tracing::debug!("adjust: marks canceled");
                    }
                    Ok(None) => return tracing::debug!("adjust: stale marks not found"),
                    Ok(Some(laid)) => Ok(laid),
                    Err(e) => Err(e),
                };
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let event = match found {
                        Ok(laid) => {
                            core.drawn.insert(id, Drawn::Marks(laid));
                            Event::Marked(id)
                        }
                        Err(e) => {
                            tracing::warn!("adjust: {}'s marks not found: {e}", open.key.as_str());
                            Event::MarkFailed(id)
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    inner.discard(&mut core, id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
            })
            .detach();
    }

    /// Marks `id`, the view's own shown on the way; `None` once the machine
    /// no longer wants them.
    fn marks(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        cancel: &Cancel,
    ) -> crate::Result<Option<Laid>> {
        let engine = &self.engine;
        let orient = Self::orient(open, value);
        let shown = {
            let core = crate::lock(&self.core);
            if !core.machine.is_marking(id) {
                return Ok(None);
            }
            core.shown_on(open, value)
        };
        let quick = {
            let mut gpu = crate::lock(&self.copies);
            let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
            let space = drawing.shown.output();
            copies.quick_layer(engine, &drawing.counted, shown, space, &self.slot)?
        };
        let quick = quick.oriented(&orient, &self.slot);
        self.show_layer(quick, |core| core.machine.is_marking(id));
        if !crate::lock(&self.core).machine.is_marking(id) {
            return Ok(None);
        }
        let marks = {
            let mut gpu = crate::lock(&self.copies);
            let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
            let full = copies.draw_full_until(engine, &drawing.counted, cancel)?;
            let bits = GpuCopies::find_marks(engine, &full, drawing.counted.tilt())?;
            Marks { bits, space: drawing.shown.output(), orient }
        };
        Ok(Some(self.laid(open, value, marks)))
    }

    /// Draw a preview tick of `value` of `open` at `shown` on the pool, its
    /// clipping shown as `clips` says.
    pub(super) fn draw(
        &self,
        id: RequestId,
        open: Opened,
        value: RenderAdjustments,
        shown: Shown,
        clips: ClipView,
    ) {
        let me = self.me.clone();
        let mut laps = Laps::start();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-draw", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let queued = laps.lap();
                let shown = match inner.hot.load(Ordering::Relaxed) {
                    true => shown.hot(open.stack.width, open.stack.height),
                    false => shown,
                };
                let drawn = inner.drawing_shown(&open, &value, shown, Draft::Tick, clips);
                let drew = laps.lap();
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let ok = drawn.is_ok();
                    let event = match drawn {
                        Ok((picture, histogram)) => {
                            core.drawn.insert(id, Drawn::Preview { picture, histogram });
                            Event::PreviewDrawn(id)
                        }
                        Err(e) => {
                            tracing::warn!("adjust: a draw of {} failed: {e}", open.key.as_str());
                            let why = say!(inner.engine.words(), "adjust-draw-failed");
                            Event::DrawFailed { id, why }
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    let shown = ok && !core.drawn.contains_key(&id);
                    inner.observer.timed(Timing::Tick { value: &value, queued, drew, shown });
                    inner.discard(&mut core, id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
                tracing::debug!(queued, drew, delivered = laps.lap(), "adjust: a tick, ms");
            })
            .detach();
    }

    /// Draw full picture `id` on the pool, the view on screen first
    /// ([`Update::OnScreen`], while `id` is still the one settled on), so
    /// the screen settles within its budget though the whole takes longer
    /// (ADR-138). With `marks`, both have the overlay's.
    pub(super) fn settle(
        &self,
        id: RequestId,
        open: Opened,
        value: RenderAdjustments,
        shown: Option<Shown>,
        marks: bool,
        cancel: Cancel,
    ) {
        let me = self.me.clone();
        let mut laps = Laps::start();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-settle", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let queued = laps.lap();
                if let Some(shown) = shown {
                    inner.on_screen(id, &open, &value, shown, marks);
                }
                let on_screen = laps.lap();
                let drawn = match inner.drawing(id, &open, &value, marks, &cancel) {
                    Err(_) if cancel.is_canceled() => {
                        inner.observer.timed(Timing::FullDropped);
                        return tracing::debug!("adjust: a full picture canceled");
                    }
                    Ok(None) => {
                        inner.observer.timed(Timing::FullDropped);
                        return tracing::debug!("adjust: a stale full picture not drawn");
                    }
                    Ok(Some(drawn)) => Ok(drawn),
                    Err(e) => Err(e),
                };
                let full = laps.lap();
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let event = match drawn {
                        Ok(drawn) => {
                            core.drawn.insert(id, drawn);
                            Event::FullDrawn(id)
                        }
                        Err(e) => {
                            tracing::warn!("adjust: a draw of {} failed: {e}", open.key.as_str());
                            let why = say!(inner.engine.words(), "adjust-draw-failed");
                            Event::DrawFailed { id, why }
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    inner.discard(&mut core, id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
                let delivered = laps.lap();
                tracing::debug!(queued, on_screen, full, delivered, "adjust: a settle, ms");
            })
            .detach();
    }

    /// Count the histogram of `value` of `open` on the pool, from the
    /// reduced copy.
    pub(super) fn count(&self, id: RequestId, open: Opened, value: RenderAdjustments) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-count", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let counted = {
                    let mut gpu = crate::lock(&inner.copies);
                    Self::copies_for(&mut gpu, &open, &value).and_then(|(copies, drawing)| {
                        copies.histogram(
                            &inner.engine,
                            &drawing.counted,
                            value.reframe.crop,
                            Draft::Settled,
                        )
                    })
                };
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let event = match counted {
                        Ok(histogram) => {
                            core.drawn
                                .insert(id, Drawn::Histogram { key: open.key.clone(), histogram });
                            Event::Counted(id)
                        }
                        Err(e) => {
                            tracing::warn!(
                                "adjust: {}'s histogram not counted: {e}",
                                open.key.as_str()
                            );
                            Event::CountFailed(id)
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    core.drawn.remove(&id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
            })
            .detach();
    }

    /// The settled picture of `shown`, handed over at once if full picture
    /// `id` is still the one settled on; a failure waits for the full draw.
    fn on_screen(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        shown: Shown,
        marks: bool,
    ) {
        if !crate::lock(&self.core).machine.is_settling(id) {
            return;
        }
        let clips = if marks { ClipView::Overlay } else { ClipView::Off };
        let drawn = self.drawing_shown(open, value, shown, Draft::Settled, clips);
        self.drawn_on_screen(id, drawn);
    }

    /// The view on screen of full picture `id`, drawn or failed, to the
    /// machine.
    fn drawn_on_screen(&self, id: RequestId, drawn: crate::Result<(FlatPicture, Histogram)>) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            let event = match drawn {
                Ok((picture, histogram)) => {
                    core.drawn.insert(id, Drawn::OnScreen { picture, histogram });
                    Event::OnScreenDrawn(id)
                }
                Err(e) => {
                    tracing::warn!("adjust: a view on screen not drawn: {e}");
                    Event::OnScreenFailed(id)
                }
            };
            self.feed(&mut core, event, &mut updates);
            self.discard(&mut core, id);
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
    }

    /// Full picture `id` of `value` of `open`, its clipping counted over
    /// every pixel; `None` once the machine no longer wants it. On a
    /// Display P3 screen the clipping is that of its sRGB values, counted a
    /// strip at a time as the picture is drawn; at an angle, over a second
    /// full draw in sRGB once the first is presented and let go. With
    /// `marks`, the overlay's are found where the clipping is counted.
    fn drawing(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        marks: bool,
        cancel: &Cancel,
    ) -> crate::Result<Option<Drawn>> {
        let engine = &self.engine;
        let crop = value.reframe.crop;
        if !crate::lock(&self.core).machine.wants_full(id) {
            tracing::debug!("adjust: a stale full picture not drawn");
            return Ok(None);
        }
        let count = |full: &wgpu::Texture, tilt: Option<&Tilt>| {
            histogram::clipping_and_marks(engine, full, tilt, crop, marks)
        };
        let mut laps = Laps::start();
        let mut gpu = crate::lock(&self.copies);
        let waited = laps.lap();
        self.observer.timed(Timing::FullBegan);
        let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
        let (shown, counted) = (&drawing.shown, &drawing.counted);
        let tilt = shown.tilt();
        let same = counted == shown;
        let (full, along) = match same || tilt.is_some() {
            true => (copies.draw_full_until(engine, shown, cancel)?, None),
            false => {
                let (full, clipping, bits) =
                    copies.draw_full_counting(engine, shown, counted, crop, marks, cancel)?;
                (full, Some((clipping, bits)))
            }
        };
        let drew = laps.lap();
        let to = ToDisplay::drawn(shown.output());
        let picture = match tilt {
            None => engine.present_until(&full, &to, cancel)?,
            Some(_) => {
                let window = straightened::canvas(value.reframe, size_of(&open.stack));
                let limit = crate::engine::memory::limit();
                let reframe = value.reframe;
                straightened::present_until(engine, &full, &to, reframe, window, limit, cancel)?
            }
        };
        let presented = laps.lap();
        let (clipping, bits) = match along {
            Some(along) => along,
            None if same => count(&full, tilt)?,
            None => {
                // The first draw goes before the second is made.
                drop(full);
                let full = copies.draw_full_until(engine, counted, cancel)?;
                count(&full, counted.tilt())?
            }
        };
        let clipped = laps.lap();
        let orient = Self::orient(open, value);
        // At an angle it was turned and flipped as it was straightened.
        let picture = match tilt {
            None => orient.presented(picture),
            Some(_) => picture,
        };
        let histogram =
            copies.histogram(engine, counted, crop, Draft::Settled)?.with_clipping(clipping);
        let histogram_ms = laps.lap();
        tracing::debug!(
            width = open.stack.width,
            height = open.stack.height,
            waited,
            drew,
            presented,
            clipped,
            histogram = histogram_ms,
            "adjust: the full picture drawn, ms"
        );
        self.observer.timed(Timing::Full(FullDraw {
            waited,
            drew,
            presented,
            clipped,
            histogram: histogram_ms,
        }));
        let space = shown.output();
        drop(gpu);
        let laid = bits.map(|bits| self.laid(open, value, Marks { bits, space, orient }));
        Ok(Some(Drawn::Settled { key: open.key.clone(), picture, histogram, laid }))
    }

    /// `value` of `open` drawn for `shown` as one flat picture, with the
    /// small draw's histogram, its clipping shown as `clips` says.
    fn drawing_shown(
        &self,
        open: &Opened,
        value: &RenderAdjustments,
        shown: Shown,
        draft: Draft,
        clips: ClipView,
    ) -> crate::Result<(FlatPicture, Histogram)> {
        let engine = &self.engine;
        let sent = deptheos_gpu::Traffic::now();
        let mut laps = Laps::start();
        let mut gpu = crate::lock(&self.copies);
        let waited = laps.lap();
        let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
        let resolved = laps.lap();
        let Drawing { shown: constants, counted } = &drawing;
        // Submitted first, so it is counted by the time the picture is read.
        let counting = copies.start_histogram(engine, counted, value.reframe.crop, draft);
        let submitted = laps.lap();
        let picture =
            copies.draw_clipped(engine, constants, counted, shown, draft, clips, &self.slot)?;
        let drew = laps.lap();
        let picture = picture.oriented(&Self::orient(open, value), &self.slot);
        let turned = laps.lap();
        let histogram = copies.finish_histogram(engine, counting)?;
        let counted = laps.lap();
        let sent = sent.since();
        tracing::debug!(
            ?draft,
            tier = ?Tier::of(shown.zoom),
            ?clips,
            width = picture.width,
            height = picture.height,
            waited,
            resolved,
            submitted,
            drew,
            turned,
            histogram = counted,
            uploaded_bytes = sent.uploaded,
            read_back_bytes = sent.read_back,
            "adjust: a view drawn, ms"
        );
        self.observer.timed(Timing::View(ViewDraw {
            draft,
            waited,
            resolved,
            drew,
            histogram: counted,
            uploaded: sent.uploaded,
            read_back: sent.read_back,
        }));
        Ok((picture, histogram))
    }

    /// How `value` turns and flips `open`'s pictures at the hand-off.
    fn orient(open: &Opened, value: &RenderAdjustments) -> Orient {
        Orient::canvas(value.reframe, size_of(&open.stack))
    }

    pub(super) fn eyedrop(&self, at: (f64, f64)) {
        let (token, open) = {
            let mut core = crate::lock(&self.core);
            let Some(status) = core.machine.status().filter(|s| s.phase == Phase::Ready) else {
                return;
            };
            let Some(open) = core.opened.get(&status.key).cloned() else { return };
            core.eyedrops += 1;
            (core.eyedrops, open)
        };
        let rect = match eyedropper::patch(size_of(&open.stack), at) {
            Ok(rect) => rect,
            Err(refused) => return self.eyedropped(token, &open.key, Err(refused)),
        };
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-eyedrop", token), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                // Only the patch is read, with its paint if any.
                let library = inner.history.root();
                let asked =
                    crate::paint::worker::read(library, open.key.clone(), open.stack.clone(), rect);
                let painted = crate::paint::wait_painted(asked).unwrap_or_else(|e| {
                    tracing::warn!("adjust: the eyedropper read without paint: {e}");
                    None
                });
                let patch = painted
                    .unwrap_or_else(|| eyedropper::cut(&open.stack, &open.stack.pixels, rect));
                let white = eyedropper::white(&open.stack, &patch);
                inner.eyedropped(token, &open.key, white);
            })
            .detach();
    }

    /// The eyedropper's white is in: set and committed, if it is still the
    /// latest asked on the render adjusted.
    fn eyedropped(
        &self,
        token: u64,
        key: &RenderId,
        white: Result<deptheos_render::WhiteBalance, super::eyedropper::Refused>,
    ) {
        let current = |core: &Core| core.eyedrops == token && core.machine.adjusting() == Some(key);
        match white {
            Ok(white_balance) => self.change_if(current, true, |current, _| RenderAdjustments {
                adjustments: Adjustments { white_balance, ..current.adjustments.clone() },
                ..current.clone()
            }),
            Err(refused) => {
                let core = crate::lock(&self.core);
                if !current(&core) {
                    return;
                }
                let text = refused.say(self.engine.words());
                crate::lock(&self.outbox).queue.push_back(Update::Notice(text));
                drop(core);
                self.deliver();
            }
        }
    }

    /// Draw `key`'s thumbnail again under what it was left with, as rewrite
    /// `ask`.
    pub(super) fn rewrite(&self, key: RenderId, stack: Arc<CompletedStack>, ask: u64) {
        let painted = self.painted(&key, &stack);
        let done = self.rewritten(key.clone(), ask);
        self.history.rewrite_thumbnail_then(self.engine.clone(), key, stack, painted, done);
    }

    /// Ask again each rewrite refused, its render read from the Library on
    /// the pool.
    pub(super) fn rewrite_refused(&self) {
        let asked: Vec<(RenderId, u64)> = {
            let mut core = crate::lock(&self.core);
            let refused: Vec<RenderId> = core
                .rewrites
                .iter()
                .filter(|(_, r)| **r == Rewrite::Refused)
                .map(|(key, _)| key.clone())
                .collect();
            refused.into_iter().map(|key| (key.clone(), core.ask_rewrite(&key))).collect()
        };
        for (key, ask) in asked {
            let me = self.me.clone();
            let read = move || {
                let Some(inner) = me.upgrade() else { return };
                match inner.history.load_render(&key) {
                    Ok(stack) => inner.rewrite(key, Arc::new(stack), ask),
                    Err(e) => inner.rewritten(key, ask)(Err(e.into())),
                }
            };
            work::pool()
                .run(Lane::Background, Key::kind("thumbnail-rewrite"), &work::must_finish(), read)
                .detach();
        }
    }

    /// What rewrite `ask` of `key`'s thumbnail does when done: the app
    /// hears it was written; one not written, while still the last asked,
    /// is asked again by [`AdjustSession::back`].
    pub(super) fn rewritten(
        &self,
        key: RenderId,
        ask: u64,
    ) -> impl FnOnce(crate::Result<Rewrote>) + Send + 'static {
        let me = self.me.clone();
        move |rewrote| {
            let Some(inner) = me.upgrade() else { return };
            let written = match rewrote {
                Ok(Rewrote::Written) => true,
                Ok(Rewrote::Overtaken) => false,
                Err(e) => {
                    tracing::warn!("adjust: render {}'s thumbnail: {e}", key.as_str());
                    false
                }
            };
            {
                let mut core = crate::lock(&inner.core);
                if core.rewrites.get(&key) == Some(&Rewrite::Asked(ask)) {
                    let to = if written { "written" } else { "refused" };
                    tracing::debug!("adjust: render {} rewrite {ask} {to}", key.as_str());
                    if written {
                        core.rewrites.remove(&key);
                    } else {
                        core.rewrites.insert(key.clone(), Rewrite::Refused);
                    }
                }
                if written {
                    crate::lock(&inner.outbox).queue.push_back(Update::Rewritten(key));
                }
            }
            inner.deliver();
        }
    }
}
