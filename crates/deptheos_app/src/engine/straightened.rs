//! Pictures straightened for the screen (ADR-136): a drawn picture
//! resampled onto the canvas its angle turns it on, a tile at a time, each
//! read back and written flipped and turned straight into the display's
//! levels. No second full-size texture and no second full-size picture are
//! made.

use deptheos_core::cancel::Cancel;
use deptheos_render::Reframe;
use deptheos_render::reframe::{Rect, Size};

use crate::engine::Engine;
use crate::engine::orient::Orient;
use crate::engine::present::{Canvas, PixelRect, PresentedImage, ToDisplay, read_display};
use crate::view::{Framing, Pane};
use crate::{Error, Result};

/// The part of `reframe` drawn on `picture`, as the apps frame it: its
/// turn and flip alone when its crop or angle doesn't fit.
pub(crate) fn shown(reframe: Reframe, picture: Size) -> Reframe {
    match reframe.angle == 0.0 {
        true => reframe,
        false => Framing::of(picture, reframe, Pane::Crop).reframe(),
    }
}

/// All of the canvas `reframe`'s angle turns `picture` on.
pub(crate) fn canvas(reframe: Reframe, picture: Size) -> Rect {
    let Size { width, height } = reframe.tilt(picture).canvas();
    Rect { x: 0, y: 0, width, height }
}

/// `window` of the canvas `reframe`'s angle turns `texture` on, flipped
/// and turned, black past the picture. `texture` is the whole stored
/// picture drawn, its values shown through `to`. The full-size level is
/// left out when the levels don't fit in `limit` bytes
/// ([`crate::engine::memory::limit`]).
pub(crate) fn present(
    engine: &Engine,
    texture: &wgpu::Texture,
    to: &ToDisplay,
    reframe: Reframe,
    window: Rect,
    limit: Option<u64>,
) -> Result<PresentedImage> {
    present_until(engine, texture, to, reframe, window, limit, &Cancel::root())
}

/// [`present`] until `cancel` is canceled, which is an error: looked at
/// before each tile.
pub(crate) fn present_until(
    engine: &Engine,
    texture: &wgpu::Texture,
    to: &ToDisplay,
    reframe: Reframe,
    window: Rect,
    limit: Option<u64>,
    cancel: &Cancel,
) -> Result<PresentedImage> {
    let ctx = engine.gpu();
    let tilt = reframe.tilt(Size { width: texture.width(), height: texture.height() });
    let orient = Orient::of(reframe, Size { width: window.width, height: window.height });
    let size = orient.size();
    let full = keeps_full(size, limit);
    if !full {
        tracing::info!("a straightened {}x{} display below full size", size.width, size.height);
    }
    let canvas = Canvas { space: to.space, angle: reframe.angle };
    PresentedImage::try_from_rows(size, full, canvas, |y0, rows| {
        let height = (rows.len() / (size.width as usize * 4)) as u32;
        let band = PixelRect { x: 0, y: y0 as u32, width: size.width, height };
        // The band's part of the window: rows of it, or columns turned.
        let from = orient.to_stored(band);
        let part = Rect {
            x: window.x + from.x,
            y: window.y + from.y,
            width: from.width,
            height: from.height,
        };
        cancel.check().map_err(Error::Core)?;
        let mut read = Ok(());
        engine.color().render_straightened(ctx, texture, None, &tilt, part, |tile, drawn| {
            // Once canceled or failed, the band's other tiles aren't read.
            if read.is_ok() {
                read = cancel.check().map_err(Error::Core);
            }
            if read.is_err() {
                return;
            }
            let (width, height) = (tile.width, tile.height);
            let at = PixelRect { x: from.x + tile.x, y: from.y + tile.y, width, height };
            let shown = orient.to_shown(at);
            let tile = Size { width, height };
            read = read_display(ctx, drawn, tile, to).map(|pixels| {
                orient.write_at(&pixels, tile, rows, size.width, [shown.x, shown.y - band.y]);
            });
        });
        read
    })
    .and_then(|image| {
        ctx.check().map_err(|e| Error::Core(e.into()))?;
        Ok(image)
    })
}

/// Whether a `size` display and its smaller levels fit in `limit` bytes.
fn keeps_full(size: Size, limit: Option<u64>) -> bool {
    let bytes = u64::from(size.width) * u64::from(size.height) * 4 * 4 / 3;
    limit.is_none_or(|limit| bytes <= limit)
}

#[cfg(test)]
#[path = "straightened_tests.rs"]
mod tests;
