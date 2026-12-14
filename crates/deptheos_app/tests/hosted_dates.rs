//! Auto sort dates frames the host opens (ADR-174), and the Library sizes
//! them, by the host's files, not by the empty stubs listed in their
//! place. Its own binary, since the opener is the process's.

use std::fs::File;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, SystemTime};

use deptheos_app::FrameOrder;
use deptheos_app::RawBackend;
use deptheos_app::frames::capture::CaptureInfo;
use deptheos_app::frames::folder::Source;
use deptheos_app::frames::sources::{Disk, Probe};
use deptheos_app::runs::batch::{self, Input, Plan, Split};
use deptheos_app::words::Words;

/// Opens a frame under `mirror` from the file of its name in `behind`,
/// leaving the mirror's folder to the file system, as Android's does.
struct Host {
    mirror: PathBuf,
    behind: PathBuf,
}

impl deptheos_open::Opener for Host {
    fn open(&self, path: &Path) -> Option<io::Result<File>> {
        let name = path.strip_prefix(&self.mirror).ok().filter(|n| !n.as_os_str().is_empty())?;
        Some(File::open(self.behind.join(name)))
    }
}

/// `folder`'s stacks by auto sort, with no EXIF time: each as its names.
fn stacks(folder: &Path) -> Vec<Vec<String>> {
    let words = Words::english(deptheos_app::Platform::Android);
    let plan: Plan = batch::plan(
        &[Input::Folder(folder.to_path_buf())],
        Split::AutoSort,
        Source::Raw,
        FrameOrder::Name,
        RawBackend::LibRaw,
        |_: &Path| CaptureInfo::default(),
        &words,
    );
    plan.jobs
        .iter()
        .map(|job| {
            job.frames.iter().map(|f| f.file_name().unwrap().to_string_lossy().into()).collect()
        })
        .collect()
}

#[test]
fn hosted_frames_autosort_by_the_hosts_dates() {
    let dir = tempfile::tempdir().unwrap();
    let behind = dir.path().join("behind");
    let mirror = dir.path().join("mirror");
    std::fs::create_dir(&behind).unwrap();
    std::fs::create_dir(&mirror).unwrap();
    // Two stacks of six, a second apart within each and an hour apart.
    let start = SystemTime::UNIX_EPOCH + Duration::from_secs(1_700_000_000);
    for i in 0..12u64 {
        let name = format!("f{i:02}.png");
        let at = behind.join(&name);
        std::fs::write(&at, b"png").unwrap();
        let gap = if i < 6 { 0 } else { 3600 };
        let file = File::options().write(true).open(&at).unwrap();
        file.set_modified(start + Duration::from_secs(i + gap)).unwrap();
        std::fs::write(mirror.join(&name), b"").unwrap();
    }

    let by_disk = stacks(&behind);
    assert_eq!(by_disk.len(), 2, "{by_disk:?}");
    assert_eq!(by_disk[0].len(), 6);
    // The stubs, all made now, are one stack by their own dates.
    assert_eq!(stacks(&mirror).len(), 1);

    deptheos_open::set_opener(Arc::new(Host { mirror: mirror.clone(), behind }));
    assert_eq!(stacks(&mirror), by_disk);
    let stat = Disk.stat(&mirror.join("f00.png")).unwrap().unwrap();
    assert_eq!((stat.folder, stat.size), (false, 3));
    assert!(Disk.stat(&mirror).unwrap().unwrap().folder);
}
