//! A host decoder that names its formats (Android's, with WebP) leaves
//! the rest to the engine's own decoders: its own test binary, since the
//! host decoder is the process's.

use std::path::Path;
use std::sync::Arc;

use deptheos_core::io::{self, CameraRaw, HostDecoder, OpenFrame};

/// Reads HEIF and WebP only, and fails any file it is handed.
struct Host;

impl HostDecoder for Host {
    fn open(&self, path: &Path) -> deptheos_core::Result<Box<dyn OpenFrame>> {
        Err(deptheos_core::CoreError::Decode { path: path.to_path_buf(), message: "host".into() })
    }

    fn extensions(&self) -> &'static [&'static str] {
        &["heic", "heif", "webp"]
    }
}

#[test]
fn formats_the_host_doesnt_name_go_to_the_engines_decoders() {
    io::set_host_decoder(Arc::new(Host));
    let dir = tempfile::tempdir().unwrap();
    let picture = image::RgbImage::from_pixel(9, 4, image::Rgb([10, 20, 30]));
    for name in ["frame.TIF", "frame.jpg", "frame.png"] {
        let path = dir.path().join(name);
        picture.save(&path).unwrap();
        let image = io::load_image(&path, CameraRaw::LibRaw).unwrap();
        assert_eq!((image.width(), image.height()), (9, 4), "{name}");
    }

    // What it names goes to it, even a file it then can't read.
    let webp = dir.path().join("frame.webp");
    std::fs::copy(dir.path().join("frame.jpg"), &webp).unwrap();
    assert!(io::load_image(&webp, CameraRaw::LibRaw).is_err());

    let all = io::supported_extensions();
    assert!(all.contains(&"webp") && all.contains(&"heic") && all.contains(&"tif"));
    assert_eq!(all.iter().filter(|e| **e == "jpg").count(), 1);
}
