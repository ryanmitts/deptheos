//! A host decoder that names its formats (Android's, with no TIFF) leaves
//! the rest to the engine's own decoders: its own test binary, since the
//! host decoder is the process's.

use std::path::Path;
use std::sync::Arc;

use deptheos_core::io::{self, CameraRaw, HostDecoder, OpenFrame};

/// Reads JPEG and WebP only, and fails any file it is handed.
struct Host;

impl HostDecoder for Host {
    fn open(&self, path: &Path) -> deptheos_core::Result<Box<dyn OpenFrame>> {
        Err(deptheos_core::CoreError::Decode { path: path.to_path_buf(), message: "host".into() })
    }

    fn extensions(&self) -> &'static [&'static str] {
        &["jpg", "jpeg", "webp"]
    }
}

#[test]
fn formats_the_host_doesnt_name_go_to_the_engines_decoders() {
    io::set_host_decoder(Arc::new(Host));
    let dir = tempfile::tempdir().unwrap();
    let tiff = dir.path().join("frame.TIF");
    image::RgbImage::from_pixel(9, 4, image::Rgb([10, 20, 30])).save(&tiff).unwrap();
    let image = io::load_image(&tiff, CameraRaw::LibRaw).unwrap();
    assert_eq!((image.width(), image.height()), (9, 4));

    // What it names goes to it, even a file it then can't read.
    let jpeg = dir.path().join("frame.jpg");
    image::RgbImage::from_pixel(9, 4, image::Rgb([10, 20, 30])).save(&jpeg).unwrap();
    assert!(io::load_image(&jpeg, CameraRaw::LibRaw).is_err());

    let all = io::supported_extensions();
    assert!(all.contains(&"webp") && all.contains(&"tif"));
    assert_eq!(all.iter().filter(|e| **e == "jpg").count(), 1);
}
