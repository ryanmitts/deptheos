//! Split into N Stacks: what adding one folder offers when Batch's auto
//! sort would make several stacks of it (ADR-144). The count is [`plan`]'s
//! own, so it is what Batch then makes.

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use super::{Input, Split, plan};
use crate::RawBackend;
use crate::frames::capture::CaptureInfo;
use crate::frames::folder::{self, Source};
use crate::frames::list::List;
use crate::frames::order::FrameOrder;
use crate::words::{Words, say};

/// The fewest stacks worth offering to split a folder into.
const MIN_STACKS: usize = 2;

/// A folder just added that auto sort makes several stacks of.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SplitOffer {
    pub folder: PathBuf,
    /// How many stacks Batch plans for it.
    pub stacks: usize,
    /// The folder's frames.
    pub files: Vec<PathBuf>,
    /// What the count was planned with.
    pub source: Source,
    pub backend: RawBackend,
}

impl SplitOffer {
    /// Whether it still applies: `list` holds every frame of the folder,
    /// and Batch would plan with the same choices. Excluding a frame
    /// changes nothing, since Batch reads the folder.
    pub fn applies(&self, list: &List, backend: RawBackend) -> bool {
        let listed: BTreeSet<&PathBuf> = list.files.iter().collect();
        self.source == list.source
            && self.backend == backend
            && self.files.iter().all(|f| listed.contains(f))
    }

    /// Its sentence.
    pub fn text(&self, words: &Words) -> String {
        let folder = crate::frames::names::file_label(&self.folder);
        say!(words, "split-offer", folder = folder, n = self.stacks)
    }

    /// "Split into 3 Stacks": its button.
    pub fn button(&self, words: &Words) -> String {
        say!(words, "split-offer-button", n = self.stacks)
    }
}

/// The offer for adding `paths`: one folder that Batch's auto sort makes two
/// or more stacks of. Files picked one by one get none: Batch takes a folder
/// or the whole list. Reads the disk and, with [`super::capture_info`] as
/// `read`, every capture time: off the UI thread.
pub fn split_offer(
    paths: &[PathBuf],
    source: Source,
    backend: RawBackend,
    read: impl Fn(&Path) -> CaptureInfo,
    words: &Words,
) -> Option<SplitOffer> {
    let [folder] = paths else { return None };
    if !folder.is_dir() {
        return None;
    }
    let files = folder::list_folder(folder).ok()?;
    let inputs = [Input::Folder(folder.clone())];
    // The order within a stack doesn't change how many there are.
    let order = FrameOrder::Name;
    let stacks = plan(&inputs, Split::AutoSort, source, order, backend, read, words).jobs.len();
    tracing::debug!("split offer: {stacks} stacks in the folder added");
    (stacks >= MIN_STACKS).then(|| SplitOffer {
        folder: folder.clone(),
        stacks,
        files,
        source,
        backend,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::frames::capture::CaptureTime;

    fn words() -> Words {
        Words::english(crate::Platform::Desktop)
    }

    /// Shot at the seconds its name ends in.
    fn by_name(path: &Path) -> CaptureInfo {
        let stem = path.file_stem().unwrap().to_str().unwrap();
        let seconds = stem.trim_start_matches(|c: char| !c.is_ascii_digit()).parse().ok();
        CaptureInfo {
            time: seconds.map(|seconds| CaptureTime { seconds, micros: None }),
            ..CaptureInfo::default()
        }
    }

    fn burst(start: usize, n: usize, ext: &str) -> Vec<String> {
        (start..start + n).map(|s| format!("n{s:04}.{ext}")).collect()
    }

    fn folder(root: &Path, files: &[String]) -> PathBuf {
        let dir = root.join("Card");
        std::fs::create_dir_all(&dir).unwrap();
        for f in files {
            std::fs::write(dir.join(f), b"").unwrap();
        }
        dir
    }

    fn offer(paths: &[PathBuf], source: Source) -> Option<SplitOffer> {
        split_offer(paths, source, RawBackend::LibRaw, by_name, &words())
    }

    /// The count is Batch's jobs, and fewer than two offer nothing.
    #[test]
    fn the_offer_counts_what_batch_makes() {
        // One run of two kinds: Batch leaves the two JPEGs out of its stack.
        let mixed = [burst(500, 3, "orf"), burst(503, 2, "jpg")].concat();
        let cases: [(&str, Vec<String>, Option<usize>); 7] = [
            ("empty", vec![], None),
            ("one bracket", burst(100, 8, "jpg"), None),
            ("a bracket and strays", [burst(100, 8, "jpg"), burst(300, 3, "jpg")].concat(), None),
            ("two", [burst(100, 6, "jpg"), burst(300, 5, "jpg")].concat(), Some(2)),
            (
                "three and a stray",
                [
                    burst(100, 6, "jpg"),
                    burst(300, 1, "jpg"),
                    burst(500, 5, "jpg"),
                    burst(900, 7, "jpg"),
                ]
                .concat(),
                Some(3),
            ),
            ("a stack of mixed kinds", [burst(100, 6, "orf"), mixed].concat(), Some(2)),
            ("too few to sort", burst(100, 4, "jpg"), None),
        ];
        for (name, files, want) in cases {
            let root = tempfile::tempdir().unwrap();
            let dir = folder(root.path(), &files);
            for order in FrameOrder::ALL {
                let inputs = [Input::Folder(dir.clone())];
                let (split, raw) = (Split::AutoSort, RawBackend::LibRaw);
                let jobs = plan(&inputs, split, Source::Raw, order, raw, by_name, &words());
                let found = offer(std::slice::from_ref(&dir), Source::Raw);
                assert_eq!(found.as_ref().map(|o| o.stacks), want, "{name}");
                if let Some(found) = found {
                    assert_eq!(found.stacks, jobs.jobs.len(), "{name}, {order:?}");
                } else {
                    assert!(jobs.jobs.len() < MIN_STACKS, "{name}, {order:?}");
                }
            }
        }
    }

    #[test]
    fn only_one_folder_gets_an_offer() {
        let root = tempfile::tempdir().unwrap();
        let dir = folder(root.path(), &[burst(100, 6, "jpg"), burst(300, 5, "jpg")].concat());
        let files = folder::list_folder(&dir).unwrap();
        assert!(offer(std::slice::from_ref(&dir), Source::Raw).is_some());
        assert_eq!(offer(&[], Source::Raw), None);
        assert_eq!(offer(&files, Source::Raw), None, "files");
        assert_eq!(offer(&files[..1], Source::Raw), None, "one file");
        assert_eq!(offer(&[dir.clone(), dir.clone()], Source::Raw), None, "two folders");
        assert_eq!(offer(&[root.path().join("gone")], Source::Raw), None, "not there");
    }

    #[test]
    fn an_offer_lapses_when_the_list_or_the_choices_no_longer_match() {
        let root = tempfile::tempdir().unwrap();
        let dir = folder(root.path(), &[burst(100, 6, "jpg"), burst(300, 5, "jpg")].concat());
        let found = offer(std::slice::from_ref(&dir), Source::Raw).unwrap();
        let mut list = List::default();
        assert!(!found.applies(&list, RawBackend::LibRaw), "not listed");
        list.add_files_unsorted(found.files.clone());
        assert!(found.applies(&list, RawBackend::LibRaw));
        assert!(!found.applies(&list, RawBackend::AdobeDng), "another decoder");

        let shots = list.shots();
        list.set_included(&shots[0], false);
        assert!(found.applies(&list, RawBackend::LibRaw), "excluded, still in the folder");
        list.add_files_unsorted(vec!["/elsewhere/a.jpg".into()]);
        assert!(found.applies(&list, RawBackend::LibRaw), "more frames added");

        let other = List { source: Source::Standard, ..list.clone() };
        assert!(!found.applies(&other, RawBackend::LibRaw), "the other file of pairs");
        list.remove(&shots[..1]);
        assert!(!found.applies(&list, RawBackend::LibRaw), "a frame removed");
    }

    #[test]
    fn it_is_worded_with_its_folder_and_count() {
        let found = SplitOffer {
            folder: "/cards/canon1".into(),
            stacks: 3,
            files: Vec::new(),
            source: Source::Raw,
            backend: RawBackend::LibRaw,
        };
        assert_eq!(found.text(&words()), "\"canon1\" looks like 3 stacks.");
        assert_eq!(found.button(&words()), "Split into 3 Stacks");
    }
}
