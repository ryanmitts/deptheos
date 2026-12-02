//! Settings ▸ Storage's unused copies: the folders of frames the app copied
//! in (Imports, and Android's Captures) that the Library uses nothing of.
//! Every phone counts them here; each deletes them itself, after checking
//! nothing started reading frames in meanwhile.

use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

/// A copy younger than this is kept: it may be on its way into the list.
pub const SETTLING: Duration = Duration::from_secs(10 * 60);

/// The unused folders and their size on disk.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct UnusedCopies {
    pub folders: Vec<PathBuf>,
    pub bytes: u64,
}

/// The folders directly in `roots` that no folder of `in_use` is, is in or
/// holds, made [`SETTLING`] or more before `now`. Hidden entries and files
/// are skipped; paths are compared with symlinks resolved (iOS names the
/// container `/var/…`, a listing `/private/var/…`).
pub fn unused(roots: &[PathBuf], in_use: &[PathBuf], now: SystemTime) -> UnusedCopies {
    let used: Vec<PathBuf> = in_use.iter().map(|p| resolved(p)).collect();
    let mut found = UnusedCopies::default();
    for root in roots {
        let Ok(entries) = std::fs::read_dir(root) else { continue };
        let mut folders: Vec<PathBuf> = entries
            .flatten()
            .filter(|e| !e.file_name().to_string_lossy().starts_with('.'))
            .filter(|e| e.file_type().is_ok_and(|t| t.is_dir()))
            .map(|e| e.path())
            .collect();
        folders.sort();
        for folder in folders {
            let path = resolved(&folder);
            let is_used =
                used.iter().any(|u| u == &path || u.starts_with(&path) || path.starts_with(u));
            if is_used || !settled(&folder, now) {
                continue;
            }
            found.bytes += size(&folder);
            found.folders.push(folder);
        }
    }
    found
}

/// Made `SETTLING` or more before `now`, by its creation time where the
/// system keeps one, else its last change. Unknown counts as new.
fn settled(folder: &Path, now: SystemTime) -> bool {
    let Ok(meta) = std::fs::metadata(folder) else { return false };
    let Ok(made) = meta.created().or_else(|_| meta.modified()) else { return false };
    now.duration_since(made).is_ok_and(|age| age >= SETTLING)
}

/// `path` with symlinks resolved as far as it exists.
fn resolved(path: &Path) -> PathBuf {
    let mut rest = Vec::new();
    let mut at = path;
    loop {
        if let Ok(real) = std::fs::canonicalize(at) {
            return rest.iter().rev().fold(real, |p, c| p.join(c));
        }
        match (at.parent(), at.file_name()) {
            (Some(parent), Some(name)) => {
                rest.push(name.to_owned());
                at = parent;
            }
            _ => return path.to_path_buf(),
        }
    }
}

/// Bytes on disk under `folder`, symlinks not followed.
fn size(folder: &Path) -> u64 {
    let Ok(entries) = std::fs::read_dir(folder) else { return 0 };
    entries
        .flatten()
        .map(|e| match e.file_type() {
            Ok(t) if t.is_dir() => size(&e.path()),
            Ok(t) if t.is_file() => e.metadata().map_or(0, |m| on_disk(&m)),
            _ => 0,
        })
        .sum()
}

#[cfg(unix)]
fn on_disk(meta: &std::fs::Metadata) -> u64 {
    std::os::unix::fs::MetadataExt::blocks(meta) * 512
}

#[cfg(not(unix))]
fn on_disk(meta: &std::fs::Metadata) -> u64 {
    meta.len()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn later() -> SystemTime {
        SystemTime::now() + SETTLING + Duration::from_secs(1)
    }

    /// A folder is used when an in-use folder is it, is in it or holds it;
    /// the rest are unused, with their size, and files and hidden folders
    /// are never listed.
    #[test]
    fn a_copy_is_unused_unless_a_folder_in_use_touches_it() {
        let dir = tempfile::tempdir().unwrap();
        let imports = dir.path().join("Imports");
        for name in ["same", "holds", "free", "other", ".hidden"] {
            std::fs::create_dir_all(imports.join(name).join("sub")).unwrap();
        }
        std::fs::write(imports.join("free/sub/1.jpg"), vec![7; 5000]).unwrap();
        std::fs::write(imports.join("loose.jpg"), b"x").unwrap();
        let in_use = [imports.join("same"), imports.join("holds/sub")];
        let found = unused(std::slice::from_ref(&imports), &in_use, later());
        assert_eq!(found.folders, [imports.join("free"), imports.join("other")]);
        assert!(found.bytes >= 5000);
        // A folder in use that holds them all keeps them all.
        let all = [imports];
        assert!(unused(&all, &all, later()).folders.is_empty());
    }

    /// A copy under ten minutes old is kept.
    #[test]
    fn a_new_copy_is_kept() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir(dir.path().join("new")).unwrap();
        let roots = [dir.path().to_path_buf()];
        assert!(unused(&roots, &[], SystemTime::now()).folders.is_empty());
        assert_eq!(unused(&roots, &[], later()).folders.len(), 1);
    }

    /// An in-use path that no longer exists still matches through a
    /// symlinked parent, and a missing root lists nothing.
    #[cfg(unix)]
    #[test]
    fn paths_match_through_symlinks() {
        let dir = tempfile::tempdir().unwrap();
        let real = dir.path().join("real");
        std::fs::create_dir_all(real.join("a")).unwrap();
        std::os::unix::fs::symlink(&real, dir.path().join("link")).unwrap();
        let in_use = [dir.path().join("link/a/gone.jpg")];
        assert!(unused(std::slice::from_ref(&real), &in_use, later()).folders.is_empty());
        assert!(unused(&[dir.path().join("missing")], &[], later()).folders.is_empty());
    }
}
