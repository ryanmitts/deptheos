//! Opening a source frame to read (ADR-174). Every read of a frame, by
//! the engine's decoders, LibRaw and the DNG SDK, opens it here: with
//! `File::open`, unless the host installed an [`Opener`] that claims the
//! path, which hands over a descriptor of its own. Android does, for a
//! folder read in place, whose frames can't be opened again by path.
//! A frame's size and dates are read here too ([`metadata`]).

use std::fs::File;
use std::io;
use std::path::Path;
use std::sync::{Arc, RwLock};

/// The most pixels a frame may have, for every decoder: 2^29, past any
/// camera's or stack's, so a damaged or hostile header is refused before
/// gigabytes are allocated for it.
pub const MAX_FRAME_PIXELS: u64 = 1 << 29;

/// The host's way to open frames it knows better than the file system.
/// Called from any engine thread, several at once.
pub trait Opener: Send + Sync {
    /// `None` for a path it doesn't claim, which then opens by path; else
    /// a file opened for this read alone (its own offset), or why not.
    fn open(&self, path: &Path) -> Option<io::Result<File>>;
}

static OPENER: RwLock<Option<Arc<dyn Opener>>> = RwLock::new(None);

/// Install the process's [`Opener`], replacing any before.
pub fn set_opener(opener: Arc<dyn Opener>) {
    *OPENER.write().unwrap_or_else(|e| e.into_inner()) = Some(opener);
}

/// The frame at `path` opened to read.
pub fn open(path: &Path) -> io::Result<File> {
    hosted(path).unwrap_or_else(|| File::open(path))
}

/// The size and dates of the frame at `path`, links followed: those of
/// the host's descriptor when it claims the path, else the file's.
pub fn metadata(path: &Path) -> io::Result<std::fs::Metadata> {
    match hosted(path) {
        Some(file) => file?.metadata(),
        None => std::fs::metadata(path),
    }
}

/// The frame at `path` as the host opened it, or `None` when no host
/// claims it.
fn hosted(path: &Path) -> Option<io::Result<File>> {
    let opener = OPENER.read().unwrap_or_else(|e| e.into_inner()).clone()?;
    opener.open(path)
}

/// What a native reader (LibRaw, the DNG SDK) reads a frame through: the
/// descriptor its host opened it with, or none, and the reader opens the
/// path itself, as it always does on the desktop and iOS.
pub struct Descriptor(#[cfg_attr(not(unix), allow(dead_code))] Option<File>);

impl Descriptor {
    /// The frame at `path` as its host opened it, if one claims it, or why
    /// the host couldn't.
    pub fn open(path: &Path) -> io::Result<Self> {
        hosted(path).transpose().map(Self)
    }

    /// The host's descriptor, or -1 to open the path.
    pub fn fd(&self) -> std::os::raw::c_int {
        #[cfg(unix)]
        {
            use std::os::fd::AsRawFd;
            self.0.as_ref().map_or(-1, |file| file.as_raw_fd())
        }
        #[cfg(not(unix))]
        {
            -1
        }
    }
}

/// The whole frame at `path`, read through [`open`].
pub fn read(path: &Path) -> io::Result<Vec<u8>> {
    use std::io::Read;
    let mut file = open(path)?;
    let mut bytes = Vec::new();
    file.read_to_end(&mut bytes)?;
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicUsize, Ordering};

    /// Claims the paths under `under`, opening `instead` for each.
    struct Host {
        under: PathBuf,
        instead: PathBuf,
        opened: AtomicUsize,
    }

    impl Opener for Host {
        fn open(&self, path: &Path) -> Option<io::Result<File>> {
            if !path.starts_with(&self.under) {
                return None;
            }
            self.opened.fetch_add(1, Ordering::Relaxed);
            if path.file_name().is_some_and(|n| n == "refused.jpg") {
                return Some(Err(io::Error::from(io::ErrorKind::PermissionDenied)));
            }
            Some(File::open(&self.instead))
        }
    }

    fn contents(mut file: File) -> String {
        let mut text = String::new();
        file.read_to_string(&mut text).unwrap();
        text
    }

    // One test: the opener is the process's, so tests in parallel would
    // see each other's.
    #[test]
    fn frames_open_by_path_unless_the_host_claims_them() {
        let dir = tempfile::tempdir().unwrap();
        let plain = dir.path().join("plain.jpg");
        std::fs::write(&plain, "on disk").unwrap();
        let mirror = dir.path().join("mirror");
        std::fs::create_dir(&mirror).unwrap();
        let instead = dir.path().join("instead");
        std::fs::write(&instead, "the host's").unwrap();

        // No host: by path, and nothing hosted.
        assert_eq!(contents(open(&plain).unwrap()), "on disk");
        assert!(hosted(&plain).is_none());
        assert_eq!(Descriptor::open(&plain).unwrap().fd(), -1);
        assert_eq!(open(&mirror.join("absent.jpg")).unwrap_err().kind(), io::ErrorKind::NotFound);
        assert_eq!(metadata(&plain).unwrap().len(), 7);

        let host = Arc::new(Host { under: mirror.clone(), instead, opened: AtomicUsize::new(0) });
        set_opener(host.clone());
        // A path it claims opens through it, though nothing is there.
        let frame = mirror.join("frame.jpg");
        assert_eq!(contents(open(&frame).unwrap()), "the host's");
        assert_eq!(read(&frame).unwrap(), b"the host's");
        assert_eq!(metadata(&frame).unwrap().len(), 10, "the host's file's size");
        assert!(hosted(&frame).is_some_and(|f| f.is_ok()));
        assert_eq!(
            open(&mirror.join("refused.jpg")).unwrap_err().kind(),
            io::ErrorKind::PermissionDenied,
            "the host's refusal is the read's"
        );
        #[cfg(unix)]
        assert!(Descriptor::open(&frame).unwrap().fd() >= 0);
        assert_eq!(
            Descriptor::open(&mirror.join("refused.jpg")).err().map(|e| e.kind()),
            Some(io::ErrorKind::PermissionDenied),
            "and a native reader's"
        );
        let opened = if cfg!(unix) { 7 } else { 6 };
        assert_eq!(host.opened.load(Ordering::Relaxed), opened);
        // Others still open by path.
        assert_eq!(contents(open(&plain).unwrap()), "on disk");
        assert!(hosted(&plain).is_none());
        assert_eq!(metadata(&plain).unwrap().len(), 7);
        assert_eq!(host.opened.load(Ordering::Relaxed), opened);
    }
}
