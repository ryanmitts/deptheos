//! What an open render keeps on the GPU while Adjust is open (ADR-114):
//! the full-size source, the reduced copy the drag preview draws from, and
//! the local tone's planes, all made for one generation of the stored
//! picture with paint ([`crate::engine::generation`]). Never saved; exports
//! and thumbnails draw from the stored pixels. The preview's two tiers
//! draw from them ([`GpuCopies::draw_preview`], ADR-138).

use deptheos_core::cancel::Cancel;
use deptheos_core::io;
use deptheos_gpu::PooledTexture;
use deptheos_gpu::gpu_utils::download_texture_with;
use deptheos_render::dng_render::{
    Also, ClipBits, ClipCounts, ClipTest, Constants, DngRenderPipeline, Encoding, FULL_STRIP,
    GridPlanes, KeptPlanes, KeptTables, PendingBins, PlanesKey, PreparedRender, REDUCED_FORMAT,
    Region, STRAIGHTENED_TILE, Source, TILE, reduced_size, straightened_reads,
};
use deptheos_render::{Adjustments, Draw, OutputSpace, Reframe};

use deptheos_render::reframe::{MAX_ANGLE, Rect, Size, Tilt};
use image::RgbImage;

use super::histogram::{Clipping, Counted, Histogram, SMALL_LONG, scaled_window};
use super::marks::{self, ClipView};
use super::preview::{Draft, FlatPicture, FlatSlot, Shown, Tier, fit_size, read_flat};
use crate::engine::Engine;
use crate::engine::generation::Generation;
use crate::engine::present::source_rgb;
use crate::library::render_file::THUMBNAIL_SIDE;
use crate::runs::session::CompletedStack;
use crate::{Error, Look, Result};

/// One open render's GPU copies.
pub struct GpuCopies {
    generation: Generation,
    /// Held so the profile is read and its decode table made once an open:
    /// every draw's constants share them.
    _constants: Box<Constants>,
    /// The stored picture with paint, as the draw takes it.
    source: wgpu::Texture,
    /// At most 4096 on the long side, linear, in 16-bit float.
    reduced: wgpu::Texture,
    /// How the reduced copy and its fit copy take their means.
    encoding: Encoding,
    planes: KeptPlanes,
    /// Every draw's tables, the same from tick to tick but for those the
    /// slider moves.
    tables: KeptTables,
    /// The fit tier's, at the size shown.
    fit: Fitted,
    /// The histogram's and the thumbnail's, at their sizes.
    small: Fitted,
    /// The local tone's values of the whole frame on a grid of the fit
    /// tier's largest size, gathered from the full-size pixels, and what
    /// their planes were made from.
    grid: Option<(PlanesKey, wgpu::Texture)>,
    /// The region tier's: the local tone's values of the region last
    /// drawn, or at an angle of the stored pixels it reads and those it
    /// turns onto ([`turning_region`]).
    region: Option<(Region, PlanesKey, PooledTexture)>,
    /// The last settled histogram and what it was drawn through and under:
    /// the settled view's is the full picture's. A tick's, which can read
    /// another value's planes, is never kept.
    settled: Option<(CountOf, Histogram)>,
}

/// What a settled histogram of one [`GpuCopies`] depends on.
#[derive(Clone, PartialEq)]
pub struct CountOf {
    constants: Constants,
    crop: Option<Rect>,
}

/// A histogram asked for ([`GpuCopies::start_histogram`]).
pub enum Counting {
    /// The settled one kept.
    Kept(Box<Histogram>),
    /// A settled one being counted, kept once read.
    Settled(Box<CountOf>, PendingBins),
    /// A tick's, being counted.
    Tick(PendingBins),
}

impl GpuCopies {
    /// The copies of `stack` with `pixels` (its own, or with paint) at
    /// `generation`.
    pub fn make(
        engine: &Engine,
        stack: &CompletedStack,
        pixels: &[u16],
        generation: Generation,
    ) -> Result<Self> {
        let constants = source_constants(stack)?;
        let source = engine.upload_for(&constants, pixels, stack.width, stack.height)?;
        let encoding = engine.color().encoding(engine.gpu(), &constants);
        let reduced = engine.color().reduce(engine.gpu(), &source, &constants, &encoding);
        engine.gpu().check().map_err(deptheos_core::CoreError::from)?;
        let copies = Self {
            generation,
            _constants: constants,
            source,
            reduced,
            encoding,
            planes: KeptPlanes::default(),
            tables: KeptTables::default(),
            fit: Fitted::default(),
            small: Fitted::default(),
            grid: None,
            region: None,
            settled: None,
        };
        tracing::debug!("adjust: GPU copies made, {}", copies.memory());
        Ok(copies)
    }

    /// Let go of the preview's copies at the sizes drawn and the region's
    /// values, keeping the source, the reduced copy and the planes: the
    /// next tick makes them again.
    pub fn trim_preview(&mut self) {
        self.fit = Fitted::default();
        self.small = Fitted::default();
        self.region = None;
    }

    /// The generation they were made for: copies of another are stale.
    pub fn generation(&self) -> Generation {
        self.generation
    }

    /// The full-size source.
    pub fn source(&self) -> Source<'_> {
        Source::whole(&self.source)
    }

    /// The reduced copy, drawn with [`Constants::reduced`].
    pub fn reduced(&self) -> Source<'_> {
        Source::whole(&self.reduced)
    }

    /// The whole picture at full size through `constants`, the local
    /// tone's planes kept for the next draw and its values gathered for the
    /// fit tier, so a drag after it starts from this draw's planes.
    pub fn draw_full(&mut self, engine: &Engine, constants: &Constants) -> PooledTexture {
        self.draw_full_until(engine, constants, &Cancel::root()).expect("a draw never canceled")
    }

    /// [`Self::draw_full`] until `cancel` is canceled, which is an error
    /// and keeps nothing of what it drew.
    pub fn draw_full_until(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        cancel: &Cancel,
    ) -> Result<PooledTexture> {
        self.draw_full_also(engine, constants, None, cancel)
    }

    /// [`Self::draw_full_until`], with the clipping of the picture as
    /// `counted` draws it, the sRGB constants a Display P3 screen's
    /// histogram counts: every pixel under `crop`, counted a strip at a
    /// time as the picture is drawn, and with `marks` the overlay's. Not
    /// for a picture at an angle, whose clipping is its canvas's.
    pub fn draw_full_counting(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        counted: &Constants,
        crop: Option<Rect>,
        marks: bool,
        cancel: &Cancel,
    ) -> Result<(PooledTexture, Clipping, Option<ClipBits>)> {
        let (color, ctx) = (engine.color(), engine.gpu());
        let [width, height] = self.frame();
        let whole = Region::whole(width, height);
        let window =
            crop.map_or(whole, |c| Region { x: c.x, y: c.y, width: c.width, height: c.height });
        let inside = u64::from(window.x) + u64::from(window.width) <= u64::from(width)
            && u64::from(window.y) + u64::from(window.height) <= u64::from(height);
        if window.width == 0 || window.height == 0 || !inside {
            return Err(Error::InvalidState(format!("crop {window:?} outside the picture")));
        }
        let counts = ClipCounts::new(ctx);
        let mut bits = marks.then(|| ClipBits::none(width, height));
        let prepared = PreparedRender::keeping(ctx, counted, &mut self.tables);
        let mut each = |strip: Region, drawn: &wgpu::Texture| -> deptheos_core::Result<()> {
            if let Some(part) = strip.overlap(window) {
                let part = Region { y: part.y - strip.y, ..part };
                color.clip_into(ctx, drawn, part, &counts);
            }
            if let Some(bits) = &mut bits {
                let rows = Region::whole(strip.width, strip.height);
                bits.put([0, strip.y], &color.clip_bits(ctx, drawn, rows, ClipTest::Either)?);
            }
            Ok(())
        };
        let also = Also { prepared: &prepared, each: &mut each };
        let full = self.draw_full_also(engine, constants, Some(also), cancel)?;
        let clipped = counts.read(ctx).map_err(|e| Error::Core(e.into()))?;
        let clipping = Clipping {
            shadows: clipped.shadows.map(u64::from),
            highlights: clipped.highlights.map(u64::from),
            counted: Counted::Full,
        };
        Ok((full, clipping, bits))
    }

    fn draw_full_also(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        also: Option<Also<'_>>,
        cancel: &Cancel,
    ) -> Result<PooledTexture> {
        let (color, ctx) = (engine.color(), engine.gpu());
        let frame = self.frame();
        let key = constants.planes_key(frame);
        // The region's values of these planes stay for the next tick, if
        // they fit; the rest go first, so the redraw has their memory.
        self.region = self.region.take().filter(|(_, made, values)| {
            let bytes = 16 * pixels(values.width(), values.height());
            Some(made) == key.as_ref() && bytes <= kept_by_redraw(frame)
        });
        let source = Source::whole(&self.source);
        let (planes, tables) = (&mut self.planes, &mut self.tables);
        let prepared = color.with_kept_planes(ctx, constants, source, planes, tables);
        let output = color_output(engine, frame[0], frame[1]);
        match key {
            Some(key) => {
                let grid = GridPlanes::new(ctx, frame, self.grid_size());
                color.draw_until(ctx, &prepared, source, &output, Some(&grid), also, cancel)?;
                // The last grid goes before this one's texture is made.
                self.grid = None;
                self.set_grid(key, color.grid_texture(ctx, &grid));
            }
            None => color.draw_until(ctx, &prepared, source, &output, None, also, cancel)?,
        }
        Ok(output)
    }

    /// One tick of the drag preview, or with [`Draft::Settled`] the
    /// picture it settles on, through `constants` (a look's for the
    /// screen, framed by the reframe in stored pixels), as one flat
    /// picture in a buffer from `slot`. At fit it is the whole picture at
    /// the size shown, from the reduced copy, without Texture and
    /// Sharpening; past [`super::preview::REGION_ZOOM`] the region on
    /// screen at full size.
    pub fn draw_preview(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        shown: Shown,
        draft: Draft,
        slot: &FlatSlot,
    ) -> Result<FlatPicture> {
        let (output, size, covers) = self.draw_shown(engine, constants, shown, draft);
        let picture = read_flat(engine.gpu(), &output, size, covers, constants.output(), slot);
        engine.gpu().check().map_err(deptheos_core::CoreError::from)?;
        picture
    }

    /// [`Self::draw_preview`] with clipping shown as `clips` says, found in
    /// a draw through `counted`, the sRGB constants the histogram counts:
    /// the same draw when they are `constants`.
    #[allow(clippy::too_many_arguments)]
    pub fn draw_clipped(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        counted: &Constants,
        shown: Shown,
        draft: Draft,
        clips: ClipView,
        slot: &FlatSlot,
    ) -> Result<FlatPicture> {
        let (ctx, space) = (engine.gpu(), constants.output());
        let find = |texture: &wgpu::Texture, [w, h]: [u32; 2], test| {
            let found = engine.color().clip_bits(ctx, texture, Region::whole(w, h), test);
            found.map_err(|e| Error::Core(e.into()))
        };
        match clips {
            ClipView::Off => self.draw_preview(engine, constants, shown, draft, slot),
            ClipView::Only { end, .. } => {
                let (output, size, covers) = self.draw_shown(engine, counted, shown, draft);
                let bits = find(&output, size, end.test())?;
                Ok(marks::only(end, &bits, covers, space, slot))
            }
            ClipView::Overlay => {
                let (mut output, size, covers) = self.draw_shown(engine, constants, shown, draft);
                let mut picture = read_flat(ctx, &output, size, covers, space, slot)?;
                if counted != constants {
                    // The first goes back to the pool for the second.
                    drop(output);
                    output = self.draw_shown(engine, counted, shown, draft).0;
                }
                match find(&output, size, ClipTest::Either) {
                    Ok(bits) => marks::paint(&bits, &mut picture),
                    Err(e) => {
                        slot.give_back(picture);
                        return Err(e);
                    }
                }
                Ok(picture)
            }
        }
    }

    /// The overlay's layer for `shown` over the settled picture, found in
    /// the settled view's own draw through `counted`, in `space`: what
    /// shows until [`Self::find_marks`] has looked at every pixel.
    pub(crate) fn quick_layer(
        &mut self,
        engine: &Engine,
        counted: &Constants,
        shown: Shown,
        space: OutputSpace,
        slot: &FlatSlot,
    ) -> Result<FlatPicture> {
        let (output, size, covers) = self.draw_shown(engine, counted, shown, Draft::Settled);
        let whole = Region::whole(size[0], size[1]);
        let bits = engine.color().clip_bits(engine.gpu(), &output, whole, ClipTest::Either);
        let bits = bits.map_err(|e| Error::Core(e.into()))?;
        let at = match Tier::of(shown.zoom) {
            Tier::Fit => size,
            Tier::Region => marks::shrunk(size, shown.zoom),
        };
        Ok(marks::overlay(&bits, whole, at, covers, space, slot))
    }

    /// The clipped pixels of `full`, a full redraw of the picture through
    /// the sRGB constants the histogram counts. With a `tilt` they are the
    /// straightened picture's, over its canvas.
    pub fn find_marks(
        engine: &Engine,
        full: &wgpu::Texture,
        tilt: Option<&Tilt>,
    ) -> Result<ClipBits> {
        let (color, ctx) = (engine.color(), engine.gpu());
        let find = |texture: &wgpu::Texture, window| {
            let bits = color.clip_bits(ctx, texture, window, ClipTest::Either);
            bits.map_err(|e| Error::Core(e.into()))
        };
        let Some(tilt) = tilt else {
            return find(full, Region::whole(full.width(), full.height()));
        };
        let Size { width, height } = tilt.canvas();
        let canvas = Rect { x: 0, y: 0, width, height };
        let mut found = Ok(ClipBits::none(width, height));
        color.render_straightened(ctx, full, None, tilt, canvas, |tile, drawn| {
            let Ok(bits) = &mut found else { return };
            match find(drawn, Region::whole(tile.width, tile.height)) {
                Ok(part) => bits.put([tile.x, tile.y], &part),
                Err(e) => found = Err(e),
            }
        });
        found
    }

    /// The draw of `shown` as its tier draws it, its size and the part of
    /// the stored picture it covers, or at an angle of its canvas, black
    /// past the picture.
    fn draw_shown(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        shown: Shown,
        draft: Draft,
    ) -> (PooledTexture, [u32; 2], Region) {
        let [w, h] = self.frame();
        let tilt = constants.tilt();
        match Tier::of(shown.zoom) {
            Tier::Fit => {
                let reduced = [self.reduced.width(), self.reduced.height()];
                let size = fit_size(w, h, shown.zoom, reduced);
                let output = self.draw_fitted(engine, constants, size, draft, Fit::Shown);
                let Some(tilt) = tilt else { return (output, size, Region::whole(w, h)) };
                let Size { width, height } = tilt.canvas();
                let covers = Rect { x: 0, y: 0, width, height };
                let size = scaled_size(covers, [w, h], size);
                let output =
                    engine.color().straighten_reduced(engine.gpu(), &output, tilt, covers, size);
                (output, size, Region::whole(width, height))
            }
            Tier::Region => {
                let frame = tilt.map_or([w, h], |t| [t.canvas().width, t.canvas().height]);
                let region = within(shown.visible, frame);
                let output = self.region_texture(engine, constants, region, draft);
                (output, [region.width, region.height], region)
            }
        }
    }

    /// The picture under `crop` from a `size` draw of the whole, at an
    /// angle straightened to the same scale: the texture it is drawn in
    /// and its part of it. `crop` is in stored pixels, or at an angle on
    /// the canvas.
    fn draw_small(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        crop: Option<Rect>,
        size: [u32; 2],
        draft: Draft,
    ) -> (PooledTexture, Region) {
        let frame = self.frame();
        let output = self.draw_fitted(engine, constants, size, draft, Fit::Small);
        let Some(tilt) = constants.tilt() else {
            return (output, scaled_window(crop, frame, size));
        };
        let crop = crop.unwrap_or_else(|| tilt.largest());
        let size = scaled_size(crop, frame, size);
        let turned = engine.color().straighten_reduced(engine.gpu(), &output, tilt, crop, size);
        (turned, Region::whole(size[0], size[1]))
    }

    /// The histogram of the picture through `constants` under `crop`
    /// (stored pixels, or at an angle on the canvas), counted from a draw of the reduced copy
    /// [`SMALL_LONG`] on its long side, so it doesn't change with zoom or
    /// pan. Its clipping is the small draw's; [`super::histogram::clipping`]
    /// counts it again over a full redraw.
    pub fn histogram(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        crop: Option<Rect>,
        draft: Draft,
    ) -> Result<Histogram> {
        let counting = self.start_histogram(engine, constants, crop, draft);
        self.finish_histogram(engine, counting)
    }

    /// Submit [`Self::histogram`]'s draw and count, without waiting for
    /// them; a settled one already counted is taken as it is.
    pub fn start_histogram(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        crop: Option<Rect>,
        draft: Draft,
    ) -> Counting {
        let of = (draft == Draft::Settled).then(|| CountOf { constants: constants.clone(), crop });
        if let (Some(of), Some((held, histogram))) = (&of, &self.settled)
            && held == of
        {
            return Counting::Kept(Box::new(histogram.clone()));
        }
        let [w, h] = self.frame();
        let zoom = SMALL_LONG as f32 / w.max(h) as f32;
        let size = fit_size(w, h, zoom, [self.reduced.width(), self.reduced.height()]);
        let (output, window) = self.draw_small(engine, constants, crop, size, draft);
        let bins = engine.color().count_bins(engine.gpu(), &output, window);
        match of {
            Some(of) => Counting::Settled(Box::new(of), bins),
            None => Counting::Tick(bins),
        }
    }

    /// Wait for the histogram `counting` asked for, and keep a settled one.
    pub fn finish_histogram(&mut self, engine: &Engine, counting: Counting) -> Result<Histogram> {
        let read = |bins: PendingBins| {
            bins.read(engine.gpu()).map(Histogram::of).map_err(|e| Error::Core(e.into()))
        };
        match counting {
            Counting::Kept(histogram) => Ok(*histogram),
            Counting::Tick(bins) => read(bins),
            Counting::Settled(of, bins) => {
                let histogram = read(bins)?;
                self.settled = Some((*of, histogram.clone()));
                Ok(histogram)
            }
        }
    }

    /// The picture through `constants` (a look's for a file, framed by
    /// its reframe) as a thumbnail: the reframe's window, flipped and
    /// turned, [`THUMBNAIL_SIDE`] on its long side or its full size if
    /// smaller. Drawn from the reduced copy, without Texture and
    /// Sharpening, unless the window is too small in it; then the window
    /// is drawn at full size with every slider and reduced on the CPU.
    pub fn thumbnail(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        reframe: Reframe,
    ) -> Result<RgbImage> {
        let [w, h] = self.frame();
        let picture = Size { width: w, height: h };
        let crop = reframe
            .window(picture)
            .map_err(|o| Error::InvalidState(format!("crop {:?} outside the picture", o.crop)))?;
        let long = crop.width.max(crop.height);
        let scale = (THUMBNAIL_SIDE as f32 / long as f32).min(1.0);
        let size = fit_size(w, h, scale, [self.reduced.width(), self.reduced.height()]);
        let reached = size[0].max(size[1]) as f32 / w.max(h) as f32;
        let (rgb, drawn) = if reached >= scale * 0.999 {
            let (output, window) =
                self.draw_small(engine, constants, Some(crop), size, Draft::Settled);
            (read_rgb8(engine, &output, window)?, [window.width, window.height])
        } else {
            let region = Region { x: crop.x, y: crop.y, width: crop.width, height: crop.height };
            let output = self.region_texture(engine, constants, region, Draft::Settled);
            let whole = Region::whole(crop.width, crop.height);
            (read_rgb8(engine, &output, whole)?, [crop.width, crop.height])
        };
        let image = RgbImage::from_raw(drawn[0], drawn[1], rgb).expect("rows of its size");
        let target = |v: u32| ((v as f32 * scale).round() as u32).max(1);
        let (tw, th) = (target(crop.width), target(crop.height));
        let image =
            if [tw, th] == drawn { image } else { image::imageops::thumbnail(&image, tw, th) };
        let turning = reframe.turning(Size { width: tw, height: th });
        let (pixels, out) = (turning.of(image.as_raw(), 3), turning.size());
        Ok(RgbImage::from_raw(out.width, out.height, pixels).expect("rows of its size"))
    }

    /// The whole picture through `constants` at `size`, from the reduced
    /// copy, without Texture and Sharpening, into `which` copies.
    fn draw_fitted(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        size: [u32; 2],
        draft: Draft,
        which: Fit,
    ) -> PooledTexture {
        let (color, ctx) = (engine.color(), engine.gpu());
        let [w, h] = self.frame();
        if self.fitted(which).copy.as_ref().is_none_or(|(s, _)| *s != size) {
            let copy = color.resample(ctx, &self.reduced, size, &self.encoding);
            self.fitted(which).copy = Some((size, copy));
        }
        let (sx, sy) = (size[0] as f32 / w as f32, size[1] as f32 / h as f32);
        let drawn = constants.clone().without_fine_detail().reduced().scaled(sx, sy);
        if drawn.has_local_tone() {
            self.fit_planes(engine, constants, size, draft, which);
        }
        let prepared = PreparedRender::keeping(ctx, &drawn, &mut self.tables);
        let fitted = self.fitted(which);
        let (_, copy) = fitted.copy.as_ref().expect("made above");
        let (output, whole) =
            (color_output(engine, size[0], size[1]), Region::whole(size[0], size[1]));
        match &fitted.planes {
            Some((_, _, planes)) if drawn.has_local_tone() => {
                color.draw_reading(ctx, &prepared, Source::whole(copy), whole, planes, &output);
            }
            _ => color.draw(ctx, &prepared, Source::whole(copy), whole, &output),
        }
        output
    }

    fn fitted(&mut self, which: Fit) -> &mut Fitted {
        match which {
            Fit::Shown => &mut self.fit,
            Fit::Small => &mut self.small,
        }
    }

    /// `region` of the picture (at an angle, of its canvas) through
    /// `constants` at full size, every slider.
    fn region_texture(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        region: Region,
        draft: Draft,
    ) -> PooledTexture {
        let (color, ctx) = (engine.color(), engine.gpu());
        let output = color_output(engine, region.width, region.height);
        let (prepared, made) = self.prepared(engine, constants, draft);
        let source = Source::whole(&self.source);
        let frame = self.frame();
        let key = constants.planes_key(frame);
        let fits = |held: &PlanesKey, key: &PlanesKey| {
            *held == *key || draft == Draft::Tick && held.same_sliders(key)
        };
        if let Some(tilt) = constants.tilt() {
            // The values are the stored pixels', so those kept are read
            // however the picture turns.
            let wanted = made.zip(key).zip(straightened_reads(tilt, region));
            let kept = self.region.as_ref().is_some_and(|(r, k, _)| {
                wanted.as_ref().is_some_and(|((_, key), reads)| r.contains(*reads) && fits(k, key))
            });
            if !kept {
                let most = self.memory().turning(turning_work(frame, &output));
                let last = self.region.take();
                self.region = wanted.and_then(|((made, _), reads)| {
                    let around = turning_region(tilt, region, reads, most)?;
                    // The same planes' values are moved along and copied,
                    // when both fit.
                    let count = |r: Region| pixels(r.width, r.height);
                    let last = last.filter(|(r, k, _)| {
                        *k == made
                            && r.overlap(reads).is_some()
                            && count(*r) + count(around) <= most
                    });
                    let held = last
                        .as_ref()
                        .map_or(around, |(r, ..)| moved_onto(*r, reads, around, frame));
                    let shared = last.as_ref().map(|(r, _, values)| (*r, &**values));
                    let values =
                        color.region_planes_by(ctx, &prepared, source, held, TURNING_STRIP, shared);
                    Some((held, made, values))
                });
            }
            let kept = self.region.as_ref().map(|(r, _, values)| (*r, &**values));
            color.draw_straightened(ctx, &prepared, source, tilt, region, kept, &output);
            return output;
        }
        match (made, key) {
            (Some(made), Some(key)) => {
                let kept =
                    self.region.as_ref().is_some_and(|(r, k, _)| *r == region && fits(k, &key));
                if !kept {
                    self.region = None;
                    let values = color.region_planes(ctx, &prepared, source, region);
                    self.region = Some((region, made, values));
                }
                let (_, _, values) = self.region.as_ref().expect("made above");
                color.draw_reading(ctx, &prepared, source, region, values, &output);
            }
            _ => color.draw(ctx, &prepared, source, region, &output),
        }
        output
    }

    /// `constants` prepared with the local tone's planes, and what those
    /// were made from: for a tick, planes kept from an earlier value of the
    /// same sliders; else made for exactly these.
    fn prepared(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        draft: Draft,
    ) -> (PreparedRender, Option<PlanesKey>) {
        let (color, ctx) = (engine.color(), engine.gpu());
        let frame = self.frame();
        let (planes, tables) = (&self.planes, &mut self.tables);
        if draft == Draft::Tick
            && let Some(prepared) = color.with_planes_like(ctx, constants, frame, planes, tables)
        {
            return (prepared, self.planes.key().cloned());
        }
        let source = Source::whole(&self.source);
        let (planes, tables) = (&mut self.planes, &mut self.tables);
        let prepared = color.with_kept_planes(ctx, constants, source, planes, tables);
        (prepared, self.planes.key().cloned().filter(|_| constants.has_local_tone()))
    }

    /// The local tone's values at the fit tier's `size`, from the grid,
    /// gathering it first unless it holds these planes (or, for a tick,
    /// planes of the same sliders).
    fn fit_planes(
        &mut self,
        engine: &Engine,
        constants: &Constants,
        size: [u32; 2],
        draft: Draft,
        which: Fit,
    ) {
        let (color, ctx) = (engine.color(), engine.gpu());
        let frame = self.frame();
        let Some(key) = constants.planes_key(frame) else { return };
        let fits =
            |held: &PlanesKey| *held == key || draft == Draft::Tick && held.same_sliders(&key);
        if !self.grid.as_ref().is_some_and(|(held, _)| fits(held)) {
            let (prepared, made) = self.prepared(engine, constants, draft);
            let grid = GridPlanes::new(ctx, frame, self.grid_size());
            color.gather_planes(ctx, &prepared, Source::whole(&self.source), &grid);
            self.grid = None;
            self.set_grid(made.unwrap_or(key), color.grid_texture(ctx, &grid));
        }
        let (grid_key, grid) = self.grid.as_ref().expect("gathered above");
        let held = match which {
            Fit::Shown => &self.fit.planes,
            Fit::Small => &self.small.planes,
        };
        if !held.as_ref().is_some_and(|(k, s, _)| k == grid_key && *s == size) {
            let resampled = (grid_key.clone(), size, color.resample_planes(ctx, grid, size));
            self.fitted(which).planes = Some(resampled);
        }
    }

    fn set_grid(&mut self, key: PlanesKey, grid: wgpu::Texture) {
        self.fit.planes = None;
        self.small.planes = None;
        self.grid = Some((key, grid));
    }

    /// The grid the fit tier's planes are gathered on: its largest size.
    fn grid_size(&self) -> [u32; 2] {
        let [w, h] = self.frame();
        fit_size(w, h, 1.0, [self.reduced.width(), self.reduced.height()])
    }

    fn frame(&self) -> [u32; 2] {
        [self.source.width(), self.source.height()]
    }

    /// What they hold now and what a full redraw adds.
    pub fn memory(&self) -> RenderMemory {
        let (width, height) = (self.source.width(), self.source.height());
        let texel = |t: &wgpu::Texture| u64::from(t.format().block_copy_size(None).unwrap_or(16));
        RenderMemory {
            source: texel(&self.source) * pixels(width, height),
            reduced: texel(&self.reduced) * pixels(self.reduced.width(), self.reduced.height()),
            planes: self.planes.bytes(),
            fit: [&self.fit, &self.small]
                .into_iter()
                .flat_map(|f| {
                    [f.copy.as_ref().map(|(_, t)| t), f.planes.as_ref().map(|(_, _, t)| t)]
                })
                .chain([self.grid.as_ref().map(|(_, t)| t)])
                .flatten()
                .map(|t| texel(t) * pixels(t.width(), t.height()))
                .sum(),
            ..RenderMemory::of(width, height, texel(&self.source))
        }
    }

    /// Whether a tick of `constants` drawn for `shown` reads the planes
    /// they make, so it is the settled picture there: else the session
    /// draws the full picture first, which makes them (ADR-138).
    pub fn is_settled(&self, constants: &Constants, shown: Shown) -> bool {
        let Some(key) = constants.planes_key(self.frame()) else { return true };
        match Tier::of(shown.zoom) {
            Tier::Fit if !constants.clone().without_fine_detail().has_local_tone() => true,
            Tier::Fit => self.grid.as_ref().is_some_and(|(held, _)| *held == key),
            Tier::Region => self.planes.key() == Some(&key),
        }
    }
}

/// The reduced copy at one size, and the local tone's values at it.
#[derive(Default)]
struct Fitted {
    copy: Option<([u32; 2], wgpu::Texture)>,
    planes: Option<(PlanesKey, [u32; 2], wgpu::Texture)>,
}

/// Which [`Fitted`] a draw uses: the fit tier's, or the small draws'.
#[derive(Clone, Copy)]
enum Fit {
    Shown,
    Small,
}

/// `window` of `texture`, a drawn output, as 8-bit RGB rows.
fn read_rgb8(engine: &Engine, texture: &wgpu::Texture, window: Region) -> Result<Vec<u8>> {
    let texel = match texture.format() {
        wgpu::TextureFormat::Rgba16Unorm => 8,
        wgpu::TextureFormat::Rgba32Float => 16,
        other => return Err(Error::InvalidState(format!("cannot read a {other:?} texture"))),
    };
    let mut rgb = Vec::with_capacity(window.width as usize * window.height as usize * 3);
    let (origin, size) = ([window.x, window.y], [window.width, window.height]);
    download_texture_with(engine.gpu(), texture, origin, size, |row| {
        for t in row.chunks_exact(texel) {
            rgb.extend(source_rgb(t).map(io::u16_to_u8));
        }
    })
    .map_err(|e| Error::Core(e.into()))?;
    Ok(rgb)
}

fn color_output(engine: &Engine, width: u32, height: u32) -> PooledTexture {
    DngRenderPipeline::pooled_output(engine.gpu(), width, height)
}

/// The size of `part` at the scale `size` draws a `frame`-sized picture.
fn scaled_size(part: Rect, frame: [u32; 2], size: [u32; 2]) -> [u32; 2] {
    let side = |part: u32, i: usize| {
        let scale = f64::from(size[i]) / f64::from(frame[i]);
        ((f64::from(part) * scale).round() as u32).max(1)
    };
    [side(part.width, 0), side(part.height, 1)]
}

/// How far past what the view reads at every angle its values are kept, in
/// pixels: turning around a crop moves the stored point under a view not
/// centered on it. Small, so the values that point moves onto are few
/// enough to make in a tick.
const TURNING_MARGIN: u32 = 32;

/// The rows of those values made at a time.
const TURNING_STRIP: u32 = 256;

/// What a straightened region tick of a `frame`-sized picture into
/// `output` takes beside the values it keeps: its output, the part drawn
/// for a tile, and the passes over a strip of values as they are made
/// into the texture kept ([`STRIP_WORK`] less the values).
fn turning_work([w, h]: [u32; 2], output: &wgpu::Texture) -> u64 {
    let texel = u64::from(output.format().block_copy_size(None).unwrap_or(16));
    let part = STRAIGHTENED_TILE * 3 / 2;
    texel * (pixels(output.width(), output.height()) + pixels(w.min(part), h.min(part)))
        + (STRIP_WORK - 16) * pixels(w, h.min(TURNING_STRIP))
}

/// The stored pixels whose values are kept for `region` of the canvas,
/// which reads `reads` of them: what it reads at any angle, turned around
/// its middle, if those are at most `most` pixels, else `reads`, if they
/// are.
fn turning_region(tilt: &Tilt, region: Region, reads: Region, most: u64) -> Option<Region> {
    let half = |v: u32| f64::from(v) / 2.0;
    let (w, h) = (half(region.width), half(region.height));
    let middle = tilt.to_stored((f64::from(region.x) + w, f64::from(region.y) + h));
    // Always as large for a view, so its textures are reused as it moves.
    let reach = w.hypot(h).ceil() as u32 + TURNING_MARGIN;
    let span = |middle: f64, side: u32| {
        let len = (2 * reach).min(side);
        ((middle.max(0.0) as u32).saturating_sub(reach).min(side - len), len)
    };
    let picture = tilt.picture();
    let ((x, width), (y, height)) = (span(middle.0, picture.width), span(middle.1, picture.height));
    [Region { x, y, width, height }, reads]
        .into_iter()
        .find(|r| r.contains(reads) && pixels(r.width, r.height) <= most)
}

/// `last` moved just far enough to hold `reads` and half the margin past
/// them, as large as `around` and within the `frame`-sized picture: each
/// tick makes only what the view moved onto. `around` where `reads` is as
/// large.
fn moved_onto(last: Region, reads: Region, around: Region, [w, h]: [u32; 2]) -> Region {
    let span = |last: (u32, u32), reads: (u32, u32), len: u32, side: u32| {
        let from = reads.0.saturating_sub(TURNING_MARGIN / 2);
        let to = (reads.0 + reads.1 + TURNING_MARGIN / 2).min(side);
        let least = to.saturating_sub(len);
        last.0.clamp(least.min(from), from).min(side - len)
    };
    let held = Region {
        x: span((last.x, last.width), (reads.x, reads.width), around.width, w),
        y: span((last.y, last.height), (reads.y, reads.height), around.height, h),
        ..around
    };
    if held.contains(reads) { held } else { around }
}

/// The bytes of the region's values a full redraw of a `frame`-sized
/// picture may keep: what [`RenderMemory::strip`] counts, less what a
/// strip takes.
fn kept_by_redraw([w, h]: [u32; 2]) -> u64 {
    strip_share(w, h).saturating_sub(STRIP_WORK * pixels(w, h.min(FULL_STRIP)))
}

/// The bytes a pixel of a strip with local tone takes while it is made:
/// its values, and the log brightness and the passes over it.
const STRIP_WORK: u64 = 16 + 24;

/// What a redraw's strips and the region's values kept beside them may
/// take of a `w`×`h` render's GPU memory.
fn strip_share(w: u32, h: u32) -> u64 {
    (16 + 4) * pixels(w, h.min(TILE))
}

/// `region` within a `frame`-sized picture, at least one pixel.
pub(super) fn within(region: Region, [w, h]: [u32; 2]) -> Region {
    let x = region.x.min(w - 1);
    let y = region.y.min(h - 1);
    let width = region.width.clamp(1, w - x);
    let height = region.height.clamp(1, h - y);
    Region { x, y, width, height }
}

/// Constants that draw `stack` on the GPU: they name how its pixels are
/// uploaded, which only its profile decides.
fn source_constants(stack: &CompletedStack) -> Result<Box<Constants>> {
    let look = Look::redrawn(stack, &Adjustments::NEUTRAL, Reframe::NONE, OutputSpace::Srgb);
    match look.resolve() {
        Draw::Rendered(constants) => Ok(constants),
        Draw::Stored { .. } => Err(Error::InvalidState("a redrawn look draws on the GPU".into())),
    }
}

fn pixels(width: u32, height: u32) -> u64 {
    u64::from(width) * u64::from(height)
}

/// One open render's memory in bytes (ADR-114): on the GPU, what it keeps
/// and what a full redraw adds while it runs; on the CPU, what the app
/// holds of it at the same moment. On a Mac or an iPhone both are the same
/// memory.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RenderMemory {
    pub source: u64,
    pub reduced: u64,
    /// The local tone's planes, kept between draws.
    pub planes: u64,
    /// The fit tier's copies: the reduced copy at the size shown, the
    /// local tone's values on their grid and at that size.
    pub fit: u64,
    /// A region tick past half zoom: its output and its local tone's
    /// values, which a full redraw keeps only within [`Self::strip`], or
    /// lets go first. At an angle it keeps more
    /// of them, within what a redraw takes ([`Self::turning`]).
    pub region: u64,
    /// A full redraw's output, in flight.
    pub redraw: u64,
    /// A redraw's strips with local tone: a strip of [`FULL_STRIP`] rows'
    /// values and the passes that make them, and the region's values kept
    /// beside them, which take at most the rest.
    pub strip: u64,
    /// The stack's pixels, RGB u16 (CPU).
    pub pixels: u64,
    /// The two flat pictures of the preview's slot, the largest region's,
    /// which the overlay's layers are made in too (CPU).
    pub flat: u64,
    /// The overlay's marks of the settled picture (CPU), those of the
    /// canvas of a picture straightened by 45°, the largest: found once a
    /// redraw's strips are done, with both displays of a swap held, and
    /// let go before the next, so never held with a strip.
    pub marks: u64,
    /// The frame map, u16 (CPU).
    pub frame_map: u64,
    /// The display's levels, 8-bit RGBA with its halves, two during a swap
    /// (CPU).
    pub display: u64,
    /// A turned or flipped picture's first level, read while its turned
    /// levels are made (CPU). Counted whether or not it is turned, since a
    /// turn can come at any time.
    pub turning: u64,
    /// What the two displays of a swap add when both are the canvas of a
    /// picture straightened by 45°, the largest, less `turning`, which
    /// they don't need (CPU). An open isn't refused for it: one that
    /// doesn't fit is handed over below full size.
    pub canvas: u64,
}

impl RenderMemory {
    /// `stack`'s render before its copies are made: its source and output
    /// in `format`, the GPU's source format, but a source with a
    /// table-based profile, linearized into 32-bit float.
    pub fn of_stack(stack: &CompletedStack, format: wgpu::TextureFormat) -> Self {
        let texel = u64::from(format.block_copy_size(None).unwrap_or(16));
        let memory = Self::of(stack.width, stack.height, texel);
        if stack.profile().is_some_and(crate::adjusted_in_srgb) {
            return Self { source: 16 * pixels(stack.width, stack.height), ..memory };
        }
        memory
    }

    /// A `width`×`height` render whose source and output take
    /// `texel` bytes a pixel, before its copies are made: the reduced copy
    /// at its size, no planes, the fit tier at its largest and a region
    /// tick just past half zoom on a [`VIEWPORT`] screen.
    pub fn of(width: u32, height: u32, texel: u64) -> Self {
        let n = pixels(width, height);
        let [rw, rh] = reduced_size(width, height);
        let reduced_texel = u64::from(REDUCED_FORMAT.block_copy_size(None).unwrap_or(8));
        let strip = strip_share(width, height);
        let [fw, fh] = fit_size(width, height, 1.0, [rw, rh]);
        let fitted = pixels(fw, fh);
        // Its copy and its values in 16-bit float, the grid in 32, its output.
        let fit = fitted * (reduced_texel * 2 + 16);
        let canvas = Tilt::of(Size { width, height }, MAX_ANGLE).canvas();
        let side = |screen: u32, frame: u32, canvas: u32| (screen * 2).min(frame.max(canvas));
        let region = pixels(
            side(VIEWPORT[0], width, canvas.width),
            side(VIEWPORT[1], height, canvas.height),
        );
        let display = |n: u64| 2 * (4 * n * 4 / 3);
        let straightened = display(pixels(canvas.width, canvas.height));
        Self {
            source: texel * n,
            reduced: reduced_texel * pixels(rw, rh),
            planes: 0,
            fit,
            region: region * (texel + 16),
            redraw: texel * n,
            strip,
            pixels: 6 * n,
            flat: 2 * 4 * region.max(fitted),
            marks: ClipBits::bytes(canvas.width, canvas.height),
            frame_map: 2 * n,
            display: display(n),
            turning: 4 * n,
            canvas: straightened.saturating_sub(display(n) + 4 * n),
        }
    }

    /// The GPU's share at its height: the copies, then a redraw and its
    /// strip or a region tick, whichever is larger, since the region's
    /// values a redraw keeps are counted in its strip. A fit tick's output is less than
    /// either.
    pub fn gpu(&self) -> u64 {
        let drawing = (self.redraw + self.strip).max(self.region);
        self.source + self.reduced + self.planes + self.fit + drawing
    }

    /// How many pixels' local tone values a straightened region tick that
    /// takes `drawing` bytes else may keep, so that [`Self::gpu`] covers
    /// it.
    fn turning(&self, drawing: u64) -> u64 {
        (self.redraw + self.strip).max(self.region).saturating_sub(drawing) / 16
    }

    /// What Adjust adds to the app's memory at its height, beyond the
    /// stack's pixels, frame map and display it already holds: the GPU's
    /// share, the marks, the preview's flat pictures, the second display
    /// of a swap and the picture it is turned from. On iOS, where the
    /// GPU's memory is the app's, an open is refused unless this fits what
    /// is left.
    pub fn added(&self) -> u64 {
        self.gpu() + self.marks + self.flat + self.display / 2 + self.turning
    }

    /// The CPU's share at the same moment.
    pub fn cpu(&self) -> u64 {
        self.marks
            + self.pixels
            + self.flat
            + self.frame_map
            + self.display
            + self.turning
            + self.canvas
    }
}

impl std::fmt::Display for RenderMemory {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let mb = |b: u64| b >> 20;
        write!(
            f,
            "GPU {} MB (source {}, reduced {}, planes {}, fit {}, redraw {}), CPU {} MB, {} MB added",
            mb(self.gpu()),
            mb(self.source),
            mb(self.reduced),
            mb(self.planes),
            mb(self.fit),
            mb(self.redraw),
            mb(self.cpu()),
            mb(self.added())
        )
    }
}

/// The screen a budget is counted for: the first days' 100% case.
pub const VIEWPORT: [u32; 2] = [2560, 1600];

/// An open 45-megapixel render's GPU memory may reach this (ADR-114): its
/// copies, the fit tier's, and one full redraw and its strip,
/// Rgba16Unorm.
pub const GPU_BUDGET_45MP: u64 = 1280 << 20;

#[cfg(test)]
mod tests {
    use super::*;

    /// A 45-megapixel render, as the R5 II writes it.
    const R5: [u32; 2] = [8256, 5504];

    #[test]
    fn an_open_45mp_render_stays_in_its_gpu_budget() {
        let memory = RenderMemory::of(R5[0], R5[1], 8);
        assert_eq!(memory.reduced, 4096 * 2731 * 8);
        assert!(memory.gpu() <= GPU_BUDGET_45MP, "{memory}");
    }

    /// What an open adds on iOS: under 2 GiB at 45 MP, past 3 GiB at
    /// 100 MP, which an 8 GB iPhone's live budget beside the stack may refuse.
    #[test]
    fn what_an_open_adds_counts_the_gpu_and_what_the_cpu_newly_holds() {
        let at_45 = RenderMemory::of(R5[0], R5[1], 8);
        assert!(at_45.added() > at_45.gpu() && at_45.added() < 2 << 30, "{at_45}");
        let at_100 = RenderMemory::of(12_240, 8_160, 8);
        assert!(at_100.added() > 3 << 30, "{at_100}");
    }

    /// A redraw keeps a phone's region values, and a whole screen's at
    /// 45 MP only within what its strips save.
    #[test]
    fn a_redraw_keeps_the_regions_values_within_a_strip() {
        assert!(16 * pixels(1336, 1732) <= kept_by_redraw([7853, 4619]));
        let memory = RenderMemory::of(R5[0], R5[1], 8);
        let strips = STRIP_WORK * pixels(R5[0], FULL_STRIP);
        assert_eq!(kept_by_redraw(R5) + strips, memory.strip);
        assert_eq!(kept_by_redraw([4000, 300]), 0);
    }

    /// The real copies of a synthetic stack: their size, and the budget's
    /// figures for what they hold.
    #[test]
    fn copies_hold_what_the_budget_counts() {
        let Some(engine) = crate::test_support::engine() else { return };
        let (w, h) = (5000u32, 300u32);
        let pixels: Vec<u16> = (0..w * h * 3).map(|i| (i % 65_536) as u16).collect();
        let stack = CompletedStack::srgb(w, h, pixels.clone(), Vec::new());
        let copies = GpuCopies::make(&engine, &stack, &pixels, Generation::ON_DISK).unwrap();
        assert_eq!([copies.reduced.width(), copies.reduced.height()], [4096, 246]);
        let memory = copies.memory();
        let texel = u64::from(engine.gpu().source_format().block_copy_size(None).unwrap());
        assert_eq!(memory.source, texel * u64::from(w * h));
        assert_eq!(memory.reduced, 8 * 4096 * 246);
        assert_eq!(memory.planes, 0, "no draw has needed planes yet");
    }
}

#[cfg(test)]
#[path = "preview_tests.rs"]
mod preview_tests;
