//! Laying a frame out (images per pane, visible tiles) and painting it.

use std::cell::Cell;
use std::rc::Rc;
use std::sync::Arc;
use std::time::Instant;

use gpui::{
    BorderStyle, Bounds, ContentMask, Context, Corners, CursorStyle, DispatchPhase, Entity, Hitbox,
    HitboxBehavior, Hsla, MouseButton, MouseDownEvent, MouseExitEvent, MouseMoveEvent,
    MouseUpEvent, PathBuilder, PinchEvent, Pixels, Point, RenderImage, ScrollWheelEvent, Window,
    fill, point, px, quad, rgb, size, transparent_black,
};

use deptheos_app::adjust::crop::{Area, Guide, Handle};

use super::input::{CROP_REACH, Gesture};
use super::transform::{PANE_GAP, SplitLayout, split_pane};

use super::{Layout, Main, Tool, Viewer};
use crate::images::{TileDraw, TiledImage};

/// Half-width of the strip that grabs the compare divider.
const DIVIDER_GRAB: f32 = 12.0;

/// One image painted into one pane.
struct Draw {
    /// The pane: what the image is clipped to, in window coordinates.
    clip: Bounds<Pixels>,
    /// Where the whole image lies, in window coordinates.
    rect: Bounds<Pixels>,
    /// Its visible tiles.
    tiles: Vec<TileDraw>,
}

/// Everything prepaint decided, handed to paint.
pub(super) struct Frame {
    draws: Vec<Draw>,
    /// Compare divider line.
    divider: Option<Bounds<Pixels>>,
    /// Side-by-side pane separators.
    separators: Vec<Bounds<Pixels>>,
    hitbox: Hitbox,
    divider_hitbox: Option<Hitbox>,
    divider_hovered: Rc<Cell<bool>>,
    divider_dragging: bool,
    dragging: bool,
    /// The Paint tool's crosshair.
    crosshair: bool,
    held: Rc<Cell<bool>>,
    tracking: Rc<Cell<bool>>,
    pointer: Rc<Cell<Option<Point<Pixels>>>>,
    /// Brush rings: center (window coordinates), radius (logical pixels),
    /// hardness, clip.
    rings: Vec<(Point<Pixels>, f32, f32, Bounds<Pixels>)>,
    preview: Option<Preview>,
    /// Adjust's flat picture or marks: its pane, where it lies, its image.
    flat: Option<(Bounds<Pixels>, Bounds<Pixels>, Arc<RenderImage>)>,
    /// The crop marked over each pane that marks it: the pane, the crop's
    /// corners in order around it.
    marks: Vec<(Bounds<Pixels>, [Point<Pixels>; 4])>,
    /// The crop tool's crop, its handles and guide drawn: the pane, the
    /// crop, the guide.
    handles: Option<(Bounds<Pixels>, Bounds<Pixels>, Guide)>,
    /// The crop tool's canvas past the picture, drawn as the backdrop over
    /// the dimming: the pane, the picture's corners, the backdrop.
    empty: Option<(Bounds<Pixels>, [Point<Pixels>; 4], Hsla)>,
    /// The crop tool's cursors, the last hovered winning: a hand outside
    /// the crop, where a drag turns the picture (there is no rotate
    /// cursor), an arrow inside, then each edge's and corner's.
    crop_grabs: Vec<(Hitbox, CursorStyle)>,
    /// The cursor of the crop drag or rotation going on.
    crop_dragging: Option<CursorStyle>,
}

/// The paint source under the brush's inner circle, drawn over the canvas
/// to show what the brush would lay down.
struct Preview {
    /// In window coordinates.
    center: Point<Pixels>,
    /// In logical pixels.
    radius: f32,
    /// The canvas pane.
    clip: Bounds<Pixels>,
    tiles: Vec<TileDraw>,
}

impl Viewer {
    /// Lay the frame out: size, zoom animation, images per pane, visible
    /// tiles. Hitboxes go here since GPUI accepts them only in prepaint.
    pub(super) fn prepaint(
        &mut self,
        bounds: Bounds<Pixels>,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) -> Frame {
        self.atlas.begin_frame(window, cx);
        self.atlas.set_crisp(self.tool != Tool::Paint);
        self.bounds = bounds;
        let (w, h) = (f32::from(bounds.size.width), f32::from(bounds.size.height));
        self.view.set_pixel_ratio(window.scale_factor());
        self.view.set_container_size(w, h);

        // Wall-clock step, capped so a long pause doesn't teleport the zoom.
        let now = Instant::now();
        let dt = self
            .last_frame
            .map(|last| now.duration_since(last).as_secs_f32().min(0.1))
            .unwrap_or(0.0);
        self.last_frame = Some(now);
        if self.view.tick(dt) {
            window.request_animation_frame();
        }

        let hitbox = window.insert_hitbox(bounds, HitboxBehavior::Normal);
        let mut frame = Frame {
            draws: Vec::new(),
            divider: None,
            separators: Vec::new(),
            hitbox,
            divider_hitbox: None,
            divider_hovered: self.divider_hovered.clone(),
            divider_dragging: matches!(self.gesture, Gesture::Divider(_)),
            dragging: matches!(self.gesture, Gesture::Pan(_)),
            crosshair: self.tool == Tool::Paint
                || self.adjust_tool() == deptheos_app::view::Tool::Eyedropper,
            held: self.held.clone(),
            tracking: self.tracking.clone(),
            pointer: self.pointer.clone(),
            rings: Vec::new(),
            preview: None,
            flat: None,
            marks: Vec::new(),
            handles: None,
            empty: None,
            crop_grabs: Vec::new(),
            crop_dragging: None,
        };

        self.layout(bounds, window, &mut frame);
        self.panes = frame.draws.iter().map(|d| (d.clip, d.rect)).collect();
        frame.marks =
            self.panes.iter().filter_map(|&(c, r)| Some((c, self.crop_mark(r)?))).collect();
        // The crop tool draws its crop, whole picture or not, with handles.
        if self.crop_aspect().is_some()
            && let (Some(&(clip, rect)), Some(area)) = (self.panes.last(), self.crop_area())
        {
            let (per, on) = (self.per_pixel(rect), self.crop_offset());
            let at = |x: f64, y: f64| {
                let (x, y) = ((x + on.0) as f32, (y + on.1) as f32);
                point(rect.origin.x + px(x * per), rect.origin.y + px(y * per))
            };
            let mark = Bounds::from_corners(at(area.left, area.top), at(area.right, area.bottom));
            frame.marks = vec![(
                clip,
                [mark.origin, mark.top_right(), mark.bottom_right(), mark.bottom_left()],
            )];
            frame.handles = Some((clip, mark, crate::prefs::prefs(cx).crop.guide));
            if let Some(f) = self.crop_frame() {
                let backdrop = rgb(crate::color::brand().viewer_background).into();
                frame.empty = Some((clip, f.picture_corners().map(|(x, y)| at(x, y)), backdrop));
            }
            match self.gesture {
                Gesture::Crop { handle, .. } => frame.crop_dragging = resize_cursor(handle),
                Gesture::RotatePress { .. } | Gesture::Rotate { .. } => {
                    frame.crop_dragging = Some(CursorStyle::ClosedHand)
                }
                Gesture::Idle if !self.held_keys.space => {
                    // Outside the crop a drag turns the picture.
                    let area = |b: Bounds<Pixels>, window: &mut Window| {
                        window.insert_hitbox(b, HitboxBehavior::Normal)
                    };
                    frame.crop_grabs.push((area(clip, window), CursorStyle::OpenHand));
                    let inside = mark.intersect(&clip);
                    if inside.size.width > px(0.0) && inside.size.height > px(0.0) {
                        frame.crop_grabs.push((area(inside, window), CursorStyle::Arrow));
                    }
                    for (b, style) in crop_grabs(clip, mark) {
                        frame.crop_grabs.push((area(b, window), style));
                    }
                }
                _ => {}
            }
        }
        if let Some(&(clip, rect)) = self.panes.last() {
            self.sync_adjust_view(clip, rect, cx);
            self.follow_flat();
            frame.flat = self.flat().map(|f| (clip, self.flat_rect(f, rect), f.image.clone()));
        }
        // No brush over the depth map or while picking the sharpest frame.
        if self.tool == Tool::Paint && !self.pick_sharpest && !self.state.now().is_map() {
            self.place_rings(&mut frame);
            self.place_preview(&mut frame);
        }
        let Self { primary, level, map, lit_map, secondary, before, atlas, .. } = self;
        atlas.evict(
            [
                primary.as_mut(),
                level.image_mut(),
                map.image_mut(),
                lit_map.as_mut(),
                secondary.as_mut(),
                before.as_mut(),
            ]
            .into_iter()
            .flatten(),
        );
        self.make_crisp(cx);
        frame
    }

    /// Make this frame's requested enlarged tiles off the UI thread, each
    /// taken by its image if still wanted, drawn next frame.
    fn make_crisp(&mut self, cx: &mut Context<Self>) {
        let jobs = self.atlas.take_jobs();
        if jobs.is_empty() {
            return;
        }
        tracing::debug!("enlarging {} tiles", jobs.len());
        cx.spawn(async move |this, cx| {
            for job in jobs {
                let made = crate::work::background("crisp-tile", move || {
                    let made = job.make();
                    (made, job)
                })
                .await;
                let (made, job) = match made {
                    Ok(made) => made,
                    Err(e) => {
                        tracing::warn!("a tile couldn't be enlarged: {e}");
                        continue;
                    }
                };
                let taken = this.update(cx, |this, cx| {
                    let Self { primary, level, map, lit_map, secondary, before, .. } = this;
                    let taken = [
                        primary.as_mut(),
                        level.image_mut(),
                        map.image_mut(),
                        lit_map.as_mut(),
                        secondary.as_mut(),
                        before.as_mut(),
                    ]
                    .into_iter()
                    .flatten()
                    .any(|image| image.take_crisp(&job, made.clone()));
                    if taken {
                        cx.notify();
                    }
                });
                if taken.is_err() {
                    return;
                }
            }
        })
        .detach();
    }

    /// The panes and their tiles, into `frame`.
    fn layout(&mut self, bounds: Bounds<Pixels>, window: &mut Window, frame: &mut Frame) {
        let (w, h) = (f32::from(bounds.size.width), f32::from(bounds.size.height));
        // A lone frame or peeked paint source flickers on its source side.
        // The Paint tool never swaps: the canvas stays the last pane, where
        // `place_preview` looks.
        let drawn = self.drawn_comparing(true);
        let layout = drawn.map(|(layout, _)| layout);
        let swapped = drawn.is_some_and(|(_, swapped)| swapped) && self.tool != Tool::Paint;
        let Some(which) = self.main() else { return };
        let Some(image) = self.picture_of(which) else { return };
        let (shown, angle) = ((image.width, image.height), image.angle());
        // The framing, the crop's window and the view's image size; the
        // view keeps its place when only the framing changed.
        self.frame(shown, angle);
        let on_image = self.framed.window;
        let full = self.framed.shown;
        let Self { primary, level, map, lit_map, secondary, before, atlas, view, split, .. } = self;
        let (main, other) = match which {
            Main::Result => (primary.as_mut(), secondary.as_mut()),
            Main::Level => (level.image_mut(), secondary.as_mut()),
            Main::Source => (secondary.as_mut(), None),
            Main::Before => (before.as_mut(), secondary.as_mut()),
            Main::Map => (map.image_mut(), secondary.as_mut()),
            Main::LitMap => (lit_map.as_mut(), secondary.as_mut()),
        };
        let Some(main) = main else { return };
        // A compare source is drawn into the main picture's rect, so one of
        // another canvas would stretch: draw the main picture alone.
        let compare = other.filter(|c| layout.is_some() && c.covers_as(main));
        // Panes follow what is drawn: an unloaded source lays out as one pane.
        view.set_split(match (layout, compare.is_some()) {
            (Some(Layout::SideBySide), true) => SplitLayout::Horizontal,
            (Some(Layout::TopAndBottom), true) => SplitLayout::Vertical,
            _ => SplitLayout::None,
        });

        let device_scale = view.device_scale();
        let (ix, iy, iw, ih) = view.image_rect();
        let mut draw = |pane: Bounds<Pixels>, clip: Bounds<Pixels>, image: &mut TiledImage| {
            let rect = Bounds {
                origin: point(pane.origin.x + px(ix), pane.origin.y + px(iy)),
                size: size(px(iw), px(ih)),
            };
            // The result's crop is a window over the whole picture, and a
            // picture of another angle lies off the crop tool's canvas.
            let (clip, rect) = match on_image {
                Some(w) => {
                    let per = iw / w.size.0.max(1) as f32;
                    let whole = Bounds {
                        origin: point(
                            rect.origin.x + px(w.at.0 as f32 * per),
                            rect.origin.y + px(w.at.1 as f32 * per),
                        ),
                        size: size(px(full.0 as f32 * per), px(full.1 as f32 * per)),
                    };
                    (if w.clips { clip.intersect(&rect) } else { clip }, whole)
                }
                None => (clip, rect),
            };
            Draw { clip, rect, tiles: image.draws(atlas, rect, clip, device_scale) }
        };

        // Left (or top) and right (or bottom): the compare source first.
        match (layout, compare) {
            (Some(Layout::Flicker { source }), Some(other)) => {
                frame.draws.push(draw(bounds, bounds, if source { other } else { main }));
            }
            (Some(Layout::Split), Some(other)) => {
                let (first, second) = sides(swapped, main, other);
                let split_x = bounds.origin.x + px(w * *split);
                let left = Bounds::from_corners(bounds.origin, point(split_x, bounds.bottom()));
                let right = Bounds::from_corners(
                    point(split_x, bounds.origin.y),
                    point(bounds.right(), bounds.bottom()),
                );
                frame.draws.push(draw(bounds, left, first));
                frame.draws.push(draw(bounds, right, second));
                let divider = Bounds {
                    origin: point(split_x - px(1.5), bounds.origin.y),
                    size: size(px(3.0), bounds.size.height),
                };
                frame.divider = Some(divider);
                frame.divider_hitbox = Some(window.insert_hitbox(
                    Bounds {
                        origin: point(split_x - px(DIVIDER_GRAB), bounds.origin.y),
                        size: size(px(2.0 * DIVIDER_GRAB), bounds.size.height),
                    },
                    HitboxBehavior::Normal,
                ));
            }
            (Some(Layout::SideBySide), Some(other)) => {
                let (first, last) = sides(swapped, main, other);
                let (pane, second) = split_pane(w);
                let left = Bounds { origin: bounds.origin, size: size(px(pane), px(h)) };
                let right = Bounds {
                    origin: point(bounds.origin.x + px(second), bounds.origin.y),
                    size: size(px(pane), px(h)),
                };
                frame.draws.push(draw(left, left, first));
                frame.draws.push(draw(right, right, last));
                frame.separators.push(Bounds {
                    origin: point(bounds.origin.x + px(pane), bounds.origin.y),
                    size: size(px(2.0 * PANE_GAP), px(h)),
                });
            }
            (Some(Layout::TopAndBottom), Some(other)) => {
                let (first, last) = sides(swapped, main, other);
                let (pane, second) = split_pane(h);
                let top = Bounds { origin: bounds.origin, size: size(px(w), px(pane)) };
                let bottom = Bounds {
                    origin: point(bounds.origin.x, bounds.origin.y + px(second)),
                    size: size(px(w), px(pane)),
                };
                frame.draws.push(draw(top, top, first));
                frame.draws.push(draw(bottom, bottom, last));
                frame.separators.push(Bounds {
                    origin: point(bounds.origin.x, bounds.origin.y + px(pane)),
                    size: size(px(w), px(2.0 * PANE_GAP)),
                });
            }
            _ => frame.draws.push(draw(bounds, bounds, main)),
        }
    }

    /// The ring under the pointer, at the same image point in every pane.
    fn place_rings(&self, frame: &mut Frame) {
        let Some(at) = self.hover.and_then(|p| self.image_point(p)) else { return };
        for d in &frame.draws {
            // Logical pixels per image pixel in this pane.
            let scale = self.per_pixel(d.rect);
            let center =
                point(d.rect.origin.x + px(at.0 * scale), d.rect.origin.y + px(at.1 * scale));
            frame.rings.push((center, self.ring.radius * scale, self.ring.hardness, d.clip));
        }
    }

    /// The source's tiles under the inner circle in the canvas pane (last).
    /// Hardness near 0 has no inner circle.
    fn place_preview(&mut self, frame: &mut Frame) {
        let Some(at) = self.hover.and_then(|p| self.image_point(p)) else { return };
        let Some(canvas) = frame.draws.last() else { return };
        let (clip, rect) = (canvas.clip, canvas.rect);
        let device_scale = self.view.device_scale();
        let (image, angle) = (self.framed.shown, self.framed.angle);
        let Self { secondary, atlas, ring, .. } = self;
        let Some(source) =
            secondary.as_mut().filter(|s| (s.width, s.height) == image && s.angle() == angle)
        else {
            return;
        };
        let scale = f32::from(rect.size.width) / image.0.max(1) as f32;
        let inner = if ring.hardness >= 0.98 { 1.0 } else { ring.hardness.sqrt() };
        let radius = ring.radius * inner * scale;
        if radius < 1.0 {
            return;
        }
        let center = point(rect.origin.x + px(at.0 * scale), rect.origin.y + px(at.1 * scale));
        let circle = Bounds {
            origin: point(center.x - px(radius), center.y - px(radius)),
            size: size(px(2.0 * radius), px(2.0 * radius)),
        };
        if !circle.intersects(&clip) {
            return;
        }
        let tiles = source.draws(atlas, rect, circle.intersect(&clip), device_scale);
        frame.preview = Some(Preview { center, radius, clip, tiles });
    }

    /// Paint the frame and register its mouse handlers (re-registered every
    /// frame, GPUI's model, acting on the viewer entity).
    pub(super) fn paint(
        frame: Frame,
        view: &Entity<Viewer>,
        bounds: Bounds<Pixels>,
        window: &mut Window,
    ) {
        let separator_color: Hsla = gpui::opaque_grey(0.5, 0.5);

        window.with_content_mask(Some(ContentMask { bounds }), |window| {
            for d in &frame.draws {
                // One layer per pane, so its tiles batch together.
                window.with_content_mask(Some(ContentMask { bounds: d.clip }), |window| {
                    window.paint_layer(d.clip, |window| {
                        for tile in &d.tiles {
                            paint_tile(tile, window);
                        }
                    })
                });
            }
            if let Some((clip, rect, image)) = &frame.flat {
                window.with_content_mask(Some(ContentMask { bounds: *clip }), |window| {
                    let painted = window.paint_image(
                        *rect,
                        *rect,
                        Corners::default(),
                        image.clone(),
                        0,
                        false,
                    );
                    if let Err(e) = painted {
                        tracing::warn!("adjust's flat picture wasn't painted: {e}");
                    }
                });
            }
            for &(clip, mark) in &frame.marks {
                paint_crop_mark(window, clip, mark);
            }
            if let Some((clip, corners, backdrop)) = frame.empty {
                paint_past_picture(window, clip, corners, backdrop);
            }
            if let Some((clip, mark, guide)) = frame.handles {
                paint_crop_guide(window, clip, mark, guide);
                paint_crop_handles(window, clip, mark);
            }
            if let Some(p) = &frame.preview {
                paint_preview(p, window);
            }
            for s in &frame.separators {
                window.paint_quad(fill(*s, separator_color));
            }
            if let Some(d) = frame.divider {
                let active = frame.divider_dragging
                    || frame.divider_hovered.get()
                    || frame.divider_hitbox.as_ref().is_some_and(|h| h.is_hovered(window));
                paint_divider(window, d, active);
            }
            for &(center, radius, hardness, clip) in &frame.rings {
                window.with_content_mask(Some(ContentMask { bounds: clip }), |window| {
                    // Dark under light so the ring shows on any image; the
                    // inner one marks the hardness.
                    let dark: Hsla = gpui::opaque_grey(0.0, 0.7);
                    let light: Hsla = gpui::opaque_grey(1.0, 0.9);
                    let faint: Hsla = gpui::opaque_grey(1.0, 0.35);
                    paint_ring(window, center, radius + 1.0, dark);
                    paint_ring(window, center, radius, light);
                    if hardness > 0.02 && hardness < 0.98 {
                        paint_ring(window, center, radius * hardness.sqrt(), faint);
                    }
                });
            }
        });

        if frame.dragging {
            window.set_cursor_style(CursorStyle::ClosedHand, &frame.hitbox);
        } else if frame.crosshair {
            window.set_cursor_style(CursorStyle::Crosshair, &frame.hitbox);
        }
        if let Some(h) = &frame.divider_hitbox {
            window.set_cursor_style(CursorStyle::ResizeLeftRight, h);
        }
        for (h, style) in &frame.crop_grabs {
            window.set_cursor_style(*style, h);
        }
        if let Some(style) = frame.crop_dragging {
            window.set_cursor_style(style, &frame.hitbox);
        }
        Self::listen(&frame, view, window);
    }

    /// Register this frame's mouse handlers on the viewer `view`.
    fn listen(frame: &Frame, view: &Entity<Viewer>, window: &mut Window) {
        let hitbox = frame.hitbox.clone();
        let divider_hitbox = frame.divider_hitbox.clone();
        let divider_hovered = frame.divider_hovered.clone();
        let held = frame.held.clone();
        let tracking = frame.tracking.clone();
        let pointer = frame.pointer.clone();
        {
            let view = view.clone();
            let hitbox = hitbox.clone();
            let divider_hitbox = divider_hitbox.clone();
            window.on_mouse_event(move |event: &MouseDownEvent, phase, window, cx| {
                if phase != DispatchPhase::Bubble
                    || !matches!(event.button, MouseButton::Left | MouseButton::Right)
                    || !hitbox.is_hovered(window)
                {
                    return;
                }
                let on_divider = divider_hitbox.as_ref().is_some_and(|h| h.is_hovered(window));
                view.update(cx, |this, cx| {
                    if (event.modifiers.alt || this.pick_sharpest)
                        && event.button == MouseButton::Left
                        && this.tool == Tool::Paint
                        && !on_divider
                    {
                        this.pick_sharpest = false;
                        this.pick_at(event.position, cx);
                    } else if event.click_count == 2
                        && event.button == MouseButton::Left
                        && !on_divider
                        && this.tool != Tool::Paint
                    {
                        this.double_click(event.position);
                    } else {
                        this.mouse_down(event.position, event.button, on_divider, cx);
                    }
                    cx.notify();
                });
            });
        }
        {
            let view = view.clone();
            let hitbox = hitbox.clone();
            let divider_hitbox = divider_hitbox.clone();
            let divider_hovered = divider_hovered.clone();
            let pointer = pointer.clone();
            let tracking = tracking.clone();
            window.on_mouse_event(move |event: &MouseMoveEvent, phase, window, cx| {
                if phase != DispatchPhase::Bubble {
                    return;
                }
                let over = hitbox.is_hovered(window);
                let over_divider = divider_hitbox.as_ref().is_some_and(|h| h.is_hovered(window));
                if divider_hovered.replace(over_divider) != over_divider {
                    view.update(cx, |_, cx| cx.notify());
                }
                // A key zoom's anchor, set without touching the entity.
                pointer.set(over.then_some(event.position));
                if !(held.get() || tracking.get()) {
                    return;
                }
                view.update(cx, |this, cx| {
                    if this.mouse_move(event.position, over, cx) {
                        cx.notify();
                    }
                });
            });
        }
        {
            let view = view.clone();
            window.on_mouse_event(move |_: &MouseExitEvent, _, _, cx| {
                pointer.set(None);
                if divider_hovered.replace(false) {
                    view.update(cx, |_, cx| cx.notify());
                }
                // Off the depth map too, out of the window.
                if tracking.get() {
                    view.update(cx, |this, cx| this.point_at_map(None, cx));
                }
            });
        }
        {
            let view = view.clone();
            window.on_mouse_event(move |event: &MouseUpEvent, phase, _window, cx| {
                if phase != DispatchPhase::Bubble {
                    return;
                }
                view.update(cx, |this, cx| {
                    if this.mouse_up(event.button, cx) {
                        cx.notify();
                    }
                });
            });
        }
        {
            let view = view.clone();
            let hitbox = hitbox.clone();
            window.on_mouse_event(move |event: &ScrollWheelEvent, phase, window, cx| {
                if phase != DispatchPhase::Bubble || !hitbox.is_hovered(window) {
                    return;
                }
                let line_height = window.line_height();
                let zoom = event.modifiers.secondary();
                view.update(cx, |this, cx| {
                    if this.scroll(event.position, event.delta, line_height, zoom) {
                        cx.notify();
                    }
                });
            });
        }
        {
            let view = view.clone();
            window.on_mouse_event(move |event: &PinchEvent, phase, window, cx| {
                if phase != DispatchPhase::Bubble || !hitbox.is_hovered(window) {
                    return;
                }
                view.update(cx, |this, cx| {
                    if this.pinch(event.position, event.delta) {
                        cx.notify();
                    }
                });
            });
        }
    }
}

/// Paint one tile whole, clipped to its core; on failure, the coarser
/// level's tiles under it.
fn paint_tile(tile: &TileDraw, window: &mut Window) {
    window.with_content_mask(Some(ContentMask { bounds: tile.mask }), |window| {
        let painted = window.paint_image(
            tile.image,
            tile.image,
            Corners::default(),
            tile.data.clone(),
            0,
            false,
        );
        if let Err(e) = painted {
            // Atlas allocation can fail (out of memory): log once, not per frame.
            static LOGGED: std::sync::atomic::AtomicBool =
                std::sync::atomic::AtomicBool::new(false);
            if !LOGGED.swap(true, std::sync::atomic::Ordering::Relaxed) {
                tracing::error!("paint_image failed: {e}");
            }
            for coarser in &tile.fallback {
                paint_tile(coarser, window);
            }
        }
    });
}

/// The preview's tiles cut to its circle, stacked from horizontal strips
/// since content masks are rectangles.
fn paint_preview(p: &Preview, window: &mut Window) {
    const MAX_STRIPS: f32 = 256.0;
    let r = p.radius;
    let strips = (2.0 * r).ceil().min(MAX_STRIPS);
    let h = 2.0 * r / strips;
    window.with_content_mask(Some(ContentMask { bounds: p.clip }), |window| {
        window.paint_layer(p.clip, |window| {
            for i in 0..strips as usize {
                let top = -r + i as f32 * h;
                let mid = top + 0.5 * h;
                let half = (r * r - mid * mid).max(0.0).sqrt();
                let strip = Bounds::from_corners(
                    point(p.center.x - px(half), p.center.y + px(top)),
                    point(p.center.x + px(half), p.center.y + px(top + h)),
                );
                window.with_content_mask(Some(ContentMask { bounds: strip }), |window| {
                    for tile in p.tiles.iter().filter(|t| t.mask.intersects(&strip)) {
                        paint_tile(tile, window);
                    }
                });
            }
        })
    });
}

/// A 1 px circle outline.
fn paint_ring(window: &mut Window, center: Point<Pixels>, radius: f32, color: Hsla) {
    let r = radius.max(1.0);
    let bounds = Bounds {
        origin: point(center.x - px(r), center.y - px(r)),
        size: size(px(2.0 * r), px(2.0 * r)),
    };
    window.paint_quad(quad(bounds, r, transparent_black(), 1.0, color, BorderStyle::default()));
}

/// The compare images, first (left or top) and last: the source first
/// unless `swapped`.
fn sides<'a, T>(swapped: bool, main: &'a mut T, other: &'a mut T) -> (&'a mut T, &'a mut T) {
    if swapped { (main, other) } else { (other, main) }
}

/// The rectangle `corners` go around, if its sides are upright.
fn upright(corners: [Point<Pixels>; 4]) -> Option<Bounds<Pixels>> {
    let [a, b, c, d] = corners;
    let near = |p: Pixels, q: Pixels| f32::from(p - q).abs() < 0.01;
    let wide = near(a.y, b.y) && near(b.x, c.x) && near(c.y, d.y) && near(d.x, a.x);
    let tall = near(a.x, b.x) && near(b.y, c.y) && near(c.x, d.x) && near(d.y, a.y);
    (wide || tall).then(|| Bounds::from_corners(a.min(&c), a.max(&c)))
}

/// The crop over a pane: the picture outside `corners` dimmed, its edge
/// drawn.
fn paint_crop_mark(window: &mut Window, clip: Bounds<Pixels>, corners: [Point<Pixels>; 4]) {
    let shade: Hsla = gpui::opaque_grey(0.0, 0.55);
    let edge: Hsla = gpui::opaque_grey(1.0, 0.85);
    let Some(mark) = upright(corners) else {
        // Filled between the two: a path's inner outline is a hole.
        let mut outside = PathBuilder::fill();
        let pane = [clip.origin, clip.top_right(), clip.bottom_right(), clip.bottom_left()];
        outside.add_polygon(&pane, true);
        outside.add_polygon(&corners, true);
        let mut outline = PathBuilder::stroke(px(1.0));
        outline.add_polygon(&corners, true);
        window.with_content_mask(Some(ContentMask { bounds: clip }), |window| {
            for (path, color) in [(outside, shade), (outline, edge)] {
                match path.build() {
                    Ok(path) => window.paint_path(path, color),
                    Err(e) => tracing::warn!("the crop's mark wasn't painted: {e}"),
                }
            }
        });
        return;
    };
    window.with_content_mask(Some(ContentMask { bounds: clip }), |window| {
        let (l, t, r, b) = (mark.origin.x, mark.origin.y, mark.right(), mark.bottom());
        let (cl, ct, cr, cb) = (clip.origin.x, clip.origin.y, clip.right(), clip.bottom());
        for side in [
            Bounds::from_corners(point(cl, ct), point(cr, t.max(ct))),
            Bounds::from_corners(point(cl, b.min(cb)), point(cr, cb)),
            Bounds::from_corners(point(cl, t), point(l.max(cl), b)),
            Bounds::from_corners(point(r.min(cr), t), point(cr, b)),
        ] {
            if side.size.width > px(0.0) && side.size.height > px(0.0) {
                window.paint_quad(fill(side, shade));
            }
        }
        window.paint_quad(quad(
            mark,
            0.0,
            transparent_black(),
            px(1.0),
            edge,
            BorderStyle::default(),
        ));
    });
}

/// The pane outside the picture's `corners` in the backdrop: at an angle,
/// the canvas's empty corners.
fn paint_past_picture(
    window: &mut Window,
    clip: Bounds<Pixels>,
    corners: [Point<Pixels>; 4],
    backdrop: Hsla,
) {
    // Filled between the two: a path's inner outline is a hole.
    let mut past = PathBuilder::fill();
    past.add_polygon(
        &[clip.origin, clip.top_right(), clip.bottom_right(), clip.bottom_left()],
        true,
    );
    past.add_polygon(&corners, true);
    window.with_content_mask(Some(ContentMask { bounds: clip }), |window| match past.build() {
        Ok(path) => window.paint_path(path, backdrop),
        Err(e) => tracing::warn!("the canvas past the picture wasn't painted: {e}"),
    });
}

/// The resize cursor over a crop handle; none inside.
fn resize_cursor(handle: Handle) -> Option<CursorStyle> {
    Some(match handle {
        Handle::Top | Handle::Bottom => CursorStyle::ResizeUpDown,
        Handle::Left | Handle::Right => CursorStyle::ResizeLeftRight,
        Handle::TopLeft | Handle::BottomRight => CursorStyle::ResizeUpLeftDownRight,
        Handle::TopRight | Handle::BottomLeft => CursorStyle::ResizeUpRightDownLeft,
        Handle::Inside => return None,
    })
}

/// Where a press takes each of `mark`'s edges and corners, as
/// `CropFrame::handle_at` reaches, within the pane `clip`: edges first, so
/// the corners over them win.
fn crop_grabs(clip: Bounds<Pixels>, mark: Bounds<Pixels>) -> Vec<(Bounds<Pixels>, CursorStyle)> {
    let r = px(CROP_REACH);
    let (l, t, rt, b) = (mark.left(), mark.top(), mark.right(), mark.bottom());
    let span = |x0: Pixels, y0: Pixels, x1: Pixels, y1: Pixels| {
        Bounds::from_corners(point(x0, y0), point(x1.max(x0), y1.max(y0)))
    };
    let at = |x: Pixels, y: Pixels| span(x - r, y - r, x + r, y + r);
    [
        (span(l + r, t - r, rt - r, t + r), Handle::Top),
        (span(l + r, b - r, rt - r, b + r), Handle::Bottom),
        (span(l - r, t + r, l + r, b - r), Handle::Left),
        (span(rt - r, t + r, rt + r, b - r), Handle::Right),
        (at(l, t), Handle::TopLeft),
        (at(rt, t), Handle::TopRight),
        (at(rt, b), Handle::BottomRight),
        (at(l, b), Handle::BottomLeft),
    ]
    .into_iter()
    .filter_map(|(area, handle)| {
        let area = area.intersect(&clip);
        let style = resize_cursor(handle)?;
        (area.size.width > px(0.0) && area.size.height > px(0.0)).then_some((area, style))
    })
    .collect()
}

/// `guide`'s lines over `mark`: upright ones as 1 px quads, which stay
/// crisp, others as strokes.
fn paint_crop_guide(window: &mut Window, clip: Bounds<Pixels>, mark: Bounds<Pixels>, guide: Guide) {
    let color: Hsla = gpui::opaque_grey(1.0, 0.35);
    let area = Area {
        left: f64::from(f32::from(mark.left())),
        top: f64::from(f32::from(mark.top())),
        right: f64::from(f32::from(mark.right())),
        bottom: f64::from(f32::from(mark.bottom())),
    };
    let at = |(x, y): (f64, f64)| point(px(x as f32), px(y as f32));
    window.with_content_mask(Some(ContentMask { bounds: clip }), |window| {
        for line in guide.lines(area) {
            let (from, to) = (at(line.from), at(line.to));
            if from.x == to.x || from.y == to.y {
                let length = size((to.x - from.x).max(px(1.0)), (to.y - from.y).max(px(1.0)));
                window.paint_quad(fill(Bounds { origin: from, size: length }, color));
                continue;
            }
            let mut path = PathBuilder::stroke(px(1.0));
            path.move_to(from);
            path.line_to(to);
            match path.build() {
                Ok(path) => window.paint_path(path, color),
                Err(e) => tracing::warn!("a crop guide's line wasn't painted: {e}"),
            }
        }
    });
}

/// The crop tool's eight handles over `mark`, each white with a dark edge,
/// as the brush ring is, to show on any picture.
fn paint_crop_handles(window: &mut Window, clip: Bounds<Pixels>, mark: Bounds<Pixels>) {
    let handle: Hsla = gpui::white();
    let edge: Hsla = gpui::opaque_grey(0.0, 0.7);
    window.with_content_mask(Some(ContentMask { bounds: clip }), |window| {
        let (l, t, w, h) = (mark.origin.x, mark.origin.y, mark.size.width, mark.size.height);
        let side = px(8.0);
        let at = [
            (0.0, 0.0),
            (0.5, 0.0),
            (1.0, 0.0),
            (1.0, 0.5),
            (1.0, 1.0),
            (0.5, 1.0),
            (0.0, 1.0),
            (0.0, 0.5),
        ];
        for (fx, fy) in at {
            let c = point(l + w * fx, t + h * fy);
            let b = Bounds {
                origin: point(c.x - side / 2.0, c.y - side / 2.0),
                size: size(side, side),
            };
            window.paint_quad(fill(b.dilate(px(1.0)), edge));
            window.paint_quad(fill(b, handle));
        }
    });
}

/// Paint the split compare hairline (1.5 px white with a 1 px dark outline)
/// and a circular HUD handle with left/right arrows that brighten when
/// hovered or dragged.
fn paint_divider(window: &mut Window, d: Bounds<Pixels>, active: bool) {
    let cx = d.center().x;
    let shadow =
        Bounds { origin: point(cx - px(1.75), d.origin.y), size: size(px(3.5), d.size.height) };
    let hairline =
        Bounds { origin: point(cx - px(0.75), d.origin.y), size: size(px(1.5), d.size.height) };
    let shadow_color: Hsla = gpui::opaque_grey(0.0, if active { 0.55 } else { 0.42 });
    let line_color: Hsla = gpui::opaque_grey(1.0, if active { 1.0 } else { 0.92 });
    window.paint_quad(fill(shadow, shadow_color));
    window.paint_quad(fill(hairline, line_color));

    let c = d.center();
    let r = 14.0_f32;
    let knob =
        Bounds { origin: point(c.x - px(r), c.y - px(r)), size: size(px(r * 2.0), px(r * 2.0)) };
    let brand = crate::color::brand();
    let mut hud_fill: Hsla = gpui::rgba(brand.hud).into();
    let mut hud_border: Hsla = gpui::rgba(brand.hud_border).into();
    let mut arrow_color: Hsla = crate::look::hud_text();
    if active {
        hud_fill.l = (hud_fill.l + 0.08).min(1.0);
        hud_fill.a = (hud_fill.a + 0.1).min(0.96);
        hud_border.a = (hud_border.a + 0.28).min(0.85);
    } else {
        arrow_color = arrow_color.opacity(0.9);
    }
    window.paint_quad(quad(knob, r, hud_fill, 1.0, hud_border, BorderStyle::default()));

    let paint_arrow = |window: &mut Window, dir: f32| {
        let mut path = PathBuilder::fill();
        path.move_to(point(c.x + px(dir * 8.5), c.y));
        path.line_to(point(c.x + px(dir * 3.5), c.y - px(3.8)));
        path.line_to(point(c.x + px(dir * 3.5), c.y + px(3.8)));
        path.close();
        if let Ok(built) = path.build() {
            window.paint_path(built, arrow_color);
        }
    };
    paint_arrow(window, -1.0);
    paint_arrow(window, 1.0);
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The cursor over window point (`x`, `y`): the last grab there wins.
    fn cursor_at(grabs: &[(Bounds<Pixels>, CursorStyle)], x: f32, y: f32) -> Option<CursorStyle> {
        let p = point(px(x), px(y));
        grabs.iter().rev().find(|(b, _)| b.contains(&p)).map(|&(_, style)| style)
    }

    #[test]
    fn each_crop_edge_and_corner_shows_its_resize_cursor() {
        let clip = Bounds { origin: point(px(0.0), px(0.0)), size: size(px(400.0), px(300.0)) };
        let mark = Bounds { origin: point(px(50.0), px(50.0)), size: size(px(200.0), px(100.0)) };
        let grabs = crop_grabs(clip, mark);
        let cases = [
            ((52.0, 48.0), Some(CursorStyle::ResizeUpLeftDownRight)),
            ((248.0, 148.0), Some(CursorStyle::ResizeUpLeftDownRight)),
            ((250.0, 50.0), Some(CursorStyle::ResizeUpRightDownLeft)),
            ((50.0, 150.0), Some(CursorStyle::ResizeUpRightDownLeft)),
            ((150.0, 55.0), Some(CursorStyle::ResizeUpDown)),
            ((150.0, 145.0), Some(CursorStyle::ResizeUpDown)),
            ((45.0, 100.0), Some(CursorStyle::ResizeLeftRight)),
            ((255.0, 100.0), Some(CursorStyle::ResizeLeftRight)),
            ((150.0, 100.0), None),
            ((150.0, 20.0), None),
        ];
        for ((x, y), want) in cases {
            assert_eq!(cursor_at(&grabs, x, y), want, "at ({x}, {y})");
        }
    }

    #[test]
    fn crop_grabs_stay_inside_the_pane() {
        let clip = Bounds { origin: point(px(0.0), px(0.0)), size: size(px(200.0), px(100.0)) };
        let grabs = crop_grabs(clip, clip);
        assert!(grabs.iter().all(|(b, _)| clip.contains(&b.origin)), "{grabs:?}");
        assert_eq!(cursor_at(&grabs, 1.0, 1.0), Some(CursorStyle::ResizeUpLeftDownRight));
    }
}
