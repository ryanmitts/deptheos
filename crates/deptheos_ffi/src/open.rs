//! Frames the app opens for the engine (ADR-174): Android's folders read
//! in place, whose links the engine can't open again by path.

use std::fs::File;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;

/// How the app opened a frame for one read.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FrameOpening {
    /// Not one of the app's: the engine opens the path.
    NotMine,
    /// A descriptor opened for this read alone, which the engine now owns
    /// and closes.
    Opened { descriptor: i32 },
    /// The app's, but gone.
    Missing,
    /// The app's, but it couldn't be opened, for the log.
    Failed { reason: String },
}

/// The app's opener of frames it knows better than the file system.
/// Called from any engine thread, several at once.
#[uniffi::export(foreign)]
pub trait FrameOpener: Send + Sync {
    /// The frame at `path` opened to read, with its own offset.
    fn open_to_read(&self, path: PathBuf) -> FrameOpening;
}

/// Install `opener` for every frame the engine reads from now on, before
/// the engine starts; a later one replaces it.
#[uniffi::export]
pub fn install_frame_opener(opener: Arc<dyn FrameOpener>) {
    deptheos_open::set_opener(Arc::new(Adapter(opener)));
}

struct Adapter(Arc<dyn FrameOpener>);

impl deptheos_open::Opener for Adapter {
    fn open(&self, path: &Path) -> Option<io::Result<File>> {
        match self.0.open_to_read(path.to_path_buf()) {
            FrameOpening::NotMine => None,
            FrameOpening::Opened { descriptor } => Some(owned(descriptor)),
            FrameOpening::Missing => Some(Err(io::ErrorKind::NotFound.into())),
            FrameOpening::Failed { reason } => Some(Err(io::Error::other(reason))),
        }
    }
}

#[cfg(unix)]
fn owned(descriptor: i32) -> io::Result<File> {
    use std::os::fd::FromRawFd;
    if descriptor < 0 {
        return Err(io::Error::other("no descriptor"));
    }
    // SAFETY: the app hands over a descriptor it opened and gave up.
    Ok(unsafe { File::from_raw_fd(descriptor) })
}

#[cfg(not(unix))]
fn owned(_descriptor: i32) -> io::Result<File> {
    Err(io::ErrorKind::Unsupported.into())
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::io::Read;

    struct App(PathBuf);

    impl FrameOpener for App {
        fn open_to_read(&self, path: PathBuf) -> FrameOpening {
            match path.file_name().and_then(|n| n.to_str()) {
                Some("mine.jpg") => {
                    use std::os::fd::IntoRawFd;
                    let file = File::open(&self.0).unwrap();
                    FrameOpening::Opened { descriptor: file.into_raw_fd() }
                }
                Some("gone.jpg") => FrameOpening::Missing,
                _ => FrameOpening::NotMine,
            }
        }
    }

    #[test]
    fn an_apps_descriptor_is_read_and_its_refusal_kept() {
        let dir = tempfile::tempdir().unwrap();
        let behind = dir.path().join("behind");
        std::fs::write(&behind, "the app's").unwrap();
        let adapter = Adapter(Arc::new(App(behind)));
        let mut text = String::new();
        let opened = deptheos_open::Opener::open(&adapter, &dir.path().join("mine.jpg"));
        opened.unwrap().unwrap().read_to_string(&mut text).unwrap();
        assert_eq!(text, "the app's");
        let gone = deptheos_open::Opener::open(&adapter, Path::new("/x/gone.jpg"));
        assert_eq!(gone.unwrap().unwrap_err().kind(), io::ErrorKind::NotFound);
        assert!(deptheos_open::Opener::open(&adapter, Path::new("/x/other.jpg")).is_none());
    }
}
