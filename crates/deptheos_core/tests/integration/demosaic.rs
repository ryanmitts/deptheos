//! A Bayer mosaic demosaiced on the GPU is the CPU reference's pixels,
//! which are LibRaw's own decode (ADR-179).

use std::path::Path;

use crate::common::download_texture;
use deptheos_core::upload::{FrameInput, ImageUploader, StagedUpload};
use deptheos_gpu::GpuContext;
use deptheos_raw::{Budget, RawPixels, read_mosaic, reference};

/// `staged` unpacked into a new source texture, its bytes read back.
fn unpacked(ctx: &GpuContext, staged: FrameInput<'_>) -> Vec<u8> {
    let mut uploader = ImageUploader::new(ctx);
    let prep = uploader.prepare_frame(ctx, staged).unwrap();
    let usage = wgpu::TextureUsages::STORAGE_BINDING | wgpu::TextureUsages::COPY_SRC;
    let texture =
        ctx.create_texture(prep.width, prep.height, ctx.source_format(), usage, "test_source");
    let mut encoder = ctx.encoder("test_demosaic");
    prep.dispatch_to_rgba(ctx, &mut encoder, &texture);
    ctx.submit(encoder);
    download_texture(ctx, &texture).unwrap()
}

#[test]
fn the_gpu_demosaic_is_libraw_s_in_every_orientation() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/mosaic.dng");
    let frame = read_mosaic(&path, Budget::unlimited()).unwrap();
    let RawPixels::Mosaic(mut mosaic) = frame.pixels else { panic!("a Bayer DNG reads as RGB") };
    for flip in 0..8 {
        mosaic.flip = flip;
        let (w, h) = mosaic.upright();
        let rgb = image::ImageBuffer::from_raw(w, h, reference::demosaic(&mosaic)).unwrap();
        let expected = image::DynamicImage::ImageRgb16(rgb);
        let staged = StagedUpload::mosaic(&ctx, &mosaic, None).unwrap();
        assert_eq!((staged.width(), staged.height()), (w, h));
        let gpu = unpacked(&ctx, FrameInput::Staged(&staged));
        let cpu = unpacked(&ctx, FrameInput::Image(&expected));
        assert!(gpu == cpu, "flip {flip}: the GPU's pixels differ");
    }
}
