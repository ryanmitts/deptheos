//! The session's GPU copies: made, held, trimmed and freed on the pool.

use deptheos_core::cancel::Cancel;

use super::{Drawing, Held, Inner, Opened, Thumbnail};
use crate::Look;
use crate::adjust::copies::{GpuCopies, RenderMemory};
use crate::adjust::machine::{Event, RequestId};
use crate::engine::work::{self, Key, Lane};
use crate::library::adjustments::RenderAdjustments;
use crate::library::thumbnails::rewrite::draw_from;
use crate::words::say;

impl Inner {
    /// Make `open`'s GPU copies on the pool, from its stored pixels with
    /// paint, unless what iOS has left can't hold them.
    /// Canceled with `upload`, its copies are dropped.
    pub(super) fn upload(&self, id: RequestId, open: Opened, upload: Cancel) {
        let me = self.me.clone();
        let token = upload.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-upload", id), &token, move || {
                let Some(inner) = me.upgrade() else { return };
                let event = match inner.make(&open) {
                    Ok(copies) => {
                        inner.install(Held { upload, key: open.key, copies });
                        Event::ReducedReady(id)
                    }
                    Err(why) => Event::ReducedFailed { id, why },
                };
                inner.on(event);
            })
            .detach();
    }

    /// Hold `held` in place of the copies before, unless its upload was
    /// canceled: a newer one asked for, or its copies freed.
    pub(super) fn install(&self, held: Held) {
        let mut gpu = crate::lock(&self.copies);
        if held.upload.is_canceled() {
            tracing::debug!("adjust: a stale upload's copies dropped");
        } else {
            *gpu = Some(held);
        }
    }

    pub(super) fn make(&self, open: &Opened) -> Result<GpuCopies, String> {
        let (engine, words) = (&self.engine, self.engine.words());
        let stack = &open.stack;
        let need = RenderMemory::of_stack(stack, engine.gpu().source_format());
        if let Some(limit) = crate::engine::memory::limit()
            && need.added() > limit
        {
            tracing::info!("adjust: {need} won't fit in {} MB", limit >> 20);
            return Err(say!(words, "adjust-no-memory"));
        }
        let painted = match self.painted(&open.key, stack).map(|rx| rx.recv()) {
            None | Some(Ok(Ok(None))) => None,
            Some(Ok(Ok(Some(pixels)))) => Some(pixels),
            Some(Ok(Err(e))) => {
                tracing::warn!("adjust: render {}'s paint not read: {e}", open.key.as_str());
                return Err(crate::words::explain::Explain::explain(&e, words).text(words));
            }
            Some(Err(_)) => {
                tracing::warn!("adjust: the paint worker stopped before flattening");
                return Err(say!(words, "adjust-open-failed"));
            }
        };
        let pixels = painted.as_deref().unwrap_or(&stack.pixels);
        let generation = engine.generations().of(&open.key);
        GpuCopies::make(engine, stack, pixels, generation).map_err(|e| {
            tracing::warn!("adjust: render {}'s copies not made: {e}", open.key.as_str());
            say!(words, "adjust-open-failed")
        })
    }

    /// [`Self::release`] on the pool, after any draw from the copies. Quit
    /// waits for a thumbnail.
    pub(super) fn free(&self, thumbnail: Option<Thumbnail>) {
        let me = self.me.clone();
        let cancel = match thumbnail {
            Some(_) => work::must_finish(),
            None => work::root().clone(),
        };
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-free", 0), &cancel, move || {
                if let Some(inner) = me.upgrade() {
                    inner.release(thumbnail);
                }
            })
            .detach();
    }

    /// Free the copies held if their upload was canceled, a newer upload's
    /// kept, and the preview's buffers, `thumbnail` drawn from the copies
    /// first.
    pub(super) fn release(&self, thumbnail: Option<Thumbnail>) {
        let mut held = crate::lock(&self.copies).take_if(|h| h.upload.is_canceled());
        self.slot.clear();
        if let Some(thumbnail) = thumbnail {
            self.thumbnail(thumbnail, held.as_mut());
        }
        if held.is_some() {
            drop(held);
            deptheos_gpu::trim_pools(0);
            tracing::debug!("adjust: GPU copies freed");
        }
    }

    /// Draw `thumbnail` from `held`, the copies being freed, and write it;
    /// from the stored pixels where they are another render's or of
    /// another generation, or the draw fails.
    fn thumbnail(&self, thumbnail: Thumbnail, held: Option<&mut Held>) {
        let Thumbnail { key, stack, value, sent } = thumbnail;
        let generation = self.engine.generations().of(&key);
        let copies = held.filter(|h| h.key == key && h.copies.generation() == generation);
        let drawn = copies.map(|held| draw_from(&self.engine, &stack, &mut held.copies, &value));
        let done = self.rewritten(key.clone());
        match drawn {
            Some(Ok(image)) => {
                let engine = self.engine.clone();
                self.history.write_thumbnail(engine, sent, stack, value, &image, done);
            }
            failed => {
                if let Some(Err(e)) = failed {
                    tracing::warn!("adjust: {}'s thumbnail not drawn: {e}", key.as_str());
                }
                let painted = self.painted(&key, &stack);
                self.history.rewrite_sent(self.engine.clone(), sent, stack, painted, done);
            }
        }
    }

    /// Let go of the preview's copies on the pool, after the draw in
    /// flight.
    pub(super) fn trim(&self) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-trim", 0), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                if let Some(held) = crate::lock(&inner.copies).as_mut() {
                    held.copies.trim_preview();
                }
                inner.slot.clear();
                deptheos_gpu::trim_pools(0);
                tracing::debug!("adjust: the preview's copies freed");
            })
            .detach();
    }

    /// The copies of `open` and the constants of `value` on them.
    pub(super) fn copies_for<'a>(
        gpu: &'a mut Option<Held>,
        open: &Opened,
        value: &RenderAdjustments,
    ) -> crate::Result<(&'a mut GpuCopies, Drawing)> {
        let copies = match gpu.as_mut() {
            Some(held) if held.key == open.key => &mut held.copies,
            _ => return Err(crate::Error::InvalidState("no GPU copies to draw from".into())),
        };
        let look = Look::adjusting(&open.stack, &value.adjustments, value.reframe);
        let Some(shown) = look.constants() else {
            return Err(crate::Error::InvalidState("Adjust draws on the GPU".into()));
        };
        let counted = match shown.output() {
            deptheos_render::OutputSpace::DisplayP3 => shown.clone().in_srgb(),
            _ => shown.clone(),
        };
        Ok((copies, Drawing { shown, counted }))
    }
}
