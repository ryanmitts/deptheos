//! Frames the host opens (ADR-174): files that can be listed and sized but
//! not opened by path, as Android's mirror links are, read by every
//! decoder through the host's descriptors. Its own test binary, since the
//! opener is the process's.
#![cfg(unix)]

use std::fs::File;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use deptheos_core::io::{CameraRaw, FileCache, Target};

/// Opens a frame under `mirror` from its fixture.
struct Host {
    mirror: PathBuf,
    opened: Mutex<Vec<String>>,
}

impl deptheos_open::Opener for Host {
    fn open(&self, path: &Path) -> Option<io::Result<File>> {
        let name = path.strip_prefix(&self.mirror).ok()?.to_str()?.to_owned();
        let file = File::open(fixture(&name));
        self.opened.lock().unwrap().push(name);
        Some(file)
    }
}

fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
}

#[test]
fn every_decoder_reads_through_the_hosts_descriptor() {
    let dir = tempfile::tempdir().unwrap();
    let mirror = dir.path().join("mirror");
    std::fs::create_dir(&mirror).unwrap();
    // Each a copy no one may open, though its size can be read.
    let names = ["chart-p3.jpg", "chart-16.tif", "chart-16.png", "mosaic.dng", "converter.dng"];
    for name in names {
        let at = mirror.join(name);
        std::fs::copy(fixture(name), &at).unwrap();
        std::fs::set_permissions(&at, std::fs::Permissions::from_mode(0o000)).unwrap();
    }
    let frame = |name: &str| mirror.join(name);
    if File::open(frame("chart-p3.jpg")).is_ok() {
        // As root, a mode doesn't stop an open: nothing to prove.
        return;
    }
    assert!(deptheos_core::io::load_image(&frame("chart-p3.jpg"), CameraRaw::LibRaw).is_err());

    let host = Arc::new(Host { mirror: mirror.clone(), opened: Mutex::default() });
    deptheos_open::set_opener(host.clone());
    let opened = |name: &str| host.opened.lock().unwrap().iter().filter(|n| *n == name).count();

    // The engine's decoders.
    for name in ["chart-p3.jpg", "chart-16.tif", "chart-16.png"] {
        let loaded = deptheos_core::io::load_frame(
            &frame(name),
            FileCache::Use,
            CameraRaw::LibRaw,
            Target::Own,
        );
        assert!(loaded.is_ok(), "{name}: {:?}", loaded.err());
        assert!(opened(name) > 0, "{name}: not through the host");
    }
    // The DNG SDK, a mosaic's metadata and then LibRaw's demosaic.
    assert!(deptheos_core::io::is_mosaic_dng(&frame("mosaic.dng")));
    assert!(deptheos_core::io::header_info(&frame("mosaic.dng"), CameraRaw::LibRaw).is_some());
    let before = opened("mosaic.dng");
    let mosaic = deptheos_core::io::decode_linear(&frame("mosaic.dng")).unwrap();
    assert!(mosaic.image.width() > 0);
    assert!(opened("mosaic.dng") >= before + 2, "the SDK's read and LibRaw's");
    assert!(deptheos_raw::read_size(&frame("mosaic.dng")).is_ok());
    assert!(deptheos_raw::read_metadata(&frame("mosaic.dng")).is_ok());
    // The DNG SDK's pixels.
    let linear = deptheos_core::io::decode_linear(&frame("converter.dng")).unwrap();
    assert!(linear.image.width() > 0);

    // A frame the host can't open fails as the host said, in both native
    // readers.
    let gone = frame("gone.dng");
    let raw = deptheos_raw::read_metadata(&gone).err();
    assert!(
        matches!(&raw, Some(deptheos_raw::RawError::Open { source, .. }) if source.kind() == io::ErrorKind::NotFound),
        "{raw:?}"
    );
    let dng = deptheos_dng::DngImage::read_metadata(&gone).err();
    assert!(
        matches!(&dng, Some(deptheos_dng::DngError::Open { source, .. }) if source.kind() == io::ErrorKind::NotFound),
        "{dng:?}"
    );
}
