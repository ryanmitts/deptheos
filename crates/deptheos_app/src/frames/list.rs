//! The list: the images the next Stack is made from, one row per shot (a
//! RAW and its JPEG are one shot), each included or excluded. A render
//! records its list, which [`List::from_render`] loads back.

use std::collections::{BTreeSet, HashMap};
use std::hash::Hash;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::frames::capture::read_all_capture_info;
use crate::frames::folder::{self, Shot, Source};
use crate::frames::names::natural_path_cmp;
use crate::frames::order::{FrameOrder, TimeKey, capture_order};
use crate::frames::raw_backend::RawBackend;
use crate::fsutil::{StoreError, io_error};
use crate::library::history::{Moves, Render};
use crate::runs::session::check_same_kind;
use crate::words::explain::Platform;
use crate::words::{Words, say};

pub mod add;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct List {
    /// Every file, both of a pair, in [`Self::order`].
    #[serde(default)]
    pub files: Vec<PathBuf>,
    /// Excluded shots, by any of their files.
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    pub excluded: BTreeSet<PathBuf>,
    /// Which file of a pair is stacked.
    #[serde(default)]
    pub source: Source,
    /// How each folder's shots are ordered: always the order
    /// [`Self::files`] is in. Only [`Self::set_order`] makes it
    /// capture-time order, and a change that would need the disk to keep
    /// that order puts the list in name order.
    #[serde(default, skip_serializing_if = "FrameOrder::is_name")]
    pub order: FrameOrder,
}

/// What [`List::expand`] found: the image files, and the folders it
/// couldn't read (so they don't pass for empty).
#[derive(Debug, Default)]
pub struct Expanded {
    pub files: Vec<PathBuf>,
    pub unreadable: Vec<(PathBuf, std::io::Error)>,
}

impl List {
    /// The shots, by folder, then in [`Self::order`].
    pub fn shots(&self) -> Vec<Shot> {
        let shots = folder::shots(self.files.iter().cloned());
        match self.order {
            FrameOrder::Name => shots,
            FrameOrder::CaptureTime => {
                let position: std::collections::HashMap<&PathBuf, usize> =
                    self.files.iter().enumerate().map(|(i, f)| (f, i)).collect();
                let first =
                    |s: &Shot| s.files.iter().filter_map(|f| position.get(f)).min().copied();
                let mut shots = shots;
                shots.sort_by_key(|s| first(s));
                shots
            }
        }
    }

    /// Order each folder's shots by `order`. Capture-time order reads the
    /// stacked files' times from disk (a GUI does it off the UI thread); a
    /// folder whose times can't order it stays in name order
    /// ([`Self::order_notes`] says why). With a file that can't be read,
    /// the list stays as it is: its time may yet be known.
    pub fn set_order(&mut self, order: FrameOrder) -> Result<(), StoreError> {
        self.set_order_with(order, |path| {
            read_all_capture_info(path).map(TimeKey::from).map_err(io_error(path))
        })
    }

    pub(crate) fn set_order_with<E>(
        &mut self,
        order: FrameOrder,
        time: impl Fn(&Path) -> Result<TimeKey, E>,
    ) -> Result<(), E> {
        let mut sorted = self.clone();
        sorted.sort_by_name();
        if order == FrameOrder::CaptureTime {
            let mut files = Vec::with_capacity(sorted.files.len());
            for (_, shots) in sorted.folders() {
                let paths: Vec<PathBuf> =
                    shots.iter().map(|s| s.file(sorted.source).to_path_buf()).collect();
                let keys = paths.iter().map(|p| time(p)).collect::<Result<Vec<TimeKey>, E>>()?;
                for i in capture_order(&paths, &keys).0 {
                    files.extend(shots[i].files.iter().cloned());
                }
            }
            (sorted.files, sorted.order) = (files, order);
        }
        *self = sorted;
        Ok(())
    }

    /// Put the list in name order, which needs no disk read.
    fn sort_by_name(&mut self) {
        self.order = FrameOrder::Name;
        self.files.sort_by(|a, b| {
            let (fa, fb) = (a.parent().unwrap_or(a), b.parent().unwrap_or(b));
            natural_path_cmp(fa, fb).then_with(|| natural_path_cmp(a, b))
        });
    }

    /// "s036: …" lines: in capture order, why folders stayed in name order
    /// and tied times; in name order, folders shot out of name order (for
    /// the Sort by Capture Time banner). Reads the disk: off the UI thread.
    pub fn order_notes(&self, words: &Words) -> Vec<String> {
        self.order_notes_with(crate::frames::order::time_key, words)
    }

    pub(crate) fn order_notes_with(
        &self,
        time: impl Fn(&Path) -> TimeKey,
        words: &Words,
    ) -> Vec<String> {
        let mut notes = Vec::new();
        for (folder, shots) in self.folders() {
            let paths: Vec<PathBuf> =
                shots.iter().map(|s| s.file(self.source).to_path_buf()).collect();
            let name = folder
                .file_name()
                .map_or_else(|| folder.display().to_string(), |n| n.to_string_lossy().into_owned());
            notes.extend(
                crate::frames::order::order_stack(&name, paths, self.order, &time, words).1,
            );
        }
        notes
    }

    /// Shots by folder, all in natural name order.
    fn folders(&self) -> Vec<(PathBuf, Vec<Shot>)> {
        let mut folders: Vec<(PathBuf, Vec<Shot>)> = Vec::new();
        for shot in folder::shots(self.files.iter().cloned()) {
            let dir = shot.files[0].parent().unwrap_or(Path::new("")).to_path_buf();
            match folders.last_mut() {
                Some((d, shots)) if *d == dir => shots.push(shot),
                _ => folders.push((dir, vec![shot])),
            }
        }
        folders
    }

    pub fn is_empty(&self) -> bool {
        self.files.is_empty()
    }

    pub fn is_included(&self, shot: &Shot) -> bool {
        !shot.files.iter().any(|f| self.excluded.contains(f))
    }

    /// Add image files and the images directly inside folders, ignoring
    /// anything else and files already listed. Returns how many were added.
    pub fn add(&mut self, paths: impl IntoIterator<Item = PathBuf>) -> usize {
        let expanded = Self::expand(paths);
        for (folder, e) in &expanded.unreadable {
            tracing::warn!("couldn't read {}: {e}", folder.display());
        }
        self.add_files(expanded.files)
    }

    /// The image files `paths` stand for. Reads the disk (seconds on a
    /// share or card): a GUI runs it off the UI thread, then
    /// [`Self::add_files`].
    pub fn expand(paths: impl IntoIterator<Item = PathBuf>) -> Expanded {
        let mut expanded = Expanded::default();
        for path in paths {
            if path.is_dir() {
                match folder::list_folder(&path) {
                    Ok(files) => expanded.files.extend(files),
                    Err(e) => expanded.unreadable.push((path, e)),
                }
            } else if folder::is_image(&path) {
                expanded.files.push(path);
            }
        }
        expanded
    }

    /// Add unlisted files in the list's order, which may read the disk (a
    /// GUI uses [`Self::add_files_unsorted`]); with one that can't be read,
    /// the list is left in name order. Returns how many were added.
    pub fn add_files(&mut self, files: Vec<PathBuf>) -> usize {
        let order = self.order;
        let added = self.add_files_unsorted(files);
        if self.order != order
            && let Err(e) = self.set_order(order)
        {
            tracing::warn!("the list stays in name order: {e}");
        }
        added
    }

    /// Add unlisted files without reading the disk, which puts the list in
    /// name order if any is added. Returns how many were added.
    pub fn add_files_unsorted(&mut self, files: Vec<PathBuf>) -> usize {
        let mut listed: BTreeSet<PathBuf> = self.files.iter().cloned().collect();
        let before = self.files.len();
        for file in files {
            if listed.insert(file.clone()) {
                self.files.push(file);
            }
        }
        let added = self.files.len() - before;
        if added > 0 {
            self.sort_by_name();
        }
        added
    }

    /// Take `shots` out of the list. Its order may need the times of the
    /// frames left in their folders (one without a time kept its folder in
    /// name order), so a folder left in part puts the list in name order.
    pub fn remove(&mut self, shots: &[Shot]) {
        let gone: BTreeSet<&PathBuf> = shots.iter().flat_map(|s| &s.files).collect();
        let (out, left): (Vec<PathBuf>, Vec<PathBuf>) =
            std::mem::take(&mut self.files).into_iter().partition(|f| gone.contains(f));
        self.files = left;
        self.excluded.retain(|f| !gone.contains(f));
        let from: BTreeSet<Option<&Path>> = out.iter().map(|f| f.parent()).collect();
        if !self.order.is_name() && self.files.iter().any(|f| from.contains(&f.parent())) {
            self.sort_by_name();
        }
    }

    /// Stack the `source` file of each pair. Its time may differ from the
    /// other's, so with pairs the list is put in name order.
    pub fn set_source(&mut self, source: Source) {
        if source == self.source {
            return;
        }
        self.source = source;
        if !self.order.is_name() && self.shots().iter().any(Shot::is_pair) {
            self.sort_by_name();
        }
    }

    pub fn clear(&mut self) {
        *self = Self { source: self.source, order: self.order, ..Self::default() };
    }

    /// Include or exclude `shot`.
    pub fn set_included(&mut self, shot: &Shot, included: bool) {
        for file in &shot.files {
            if included {
                self.excluded.remove(file);
            } else {
                self.excluded.insert(file.clone());
            }
        }
    }

    /// Include and exclude shots as `choice` does on those that have any of
    /// `files` ([`Choice::apply`]).
    pub fn choose(&mut self, choice: Choice, files: &[PathBuf]) {
        for (shot, included) in self.chosen(choice, files) {
            self.set_included(&shot, included);
        }
    }

    /// Whether [`Self::choose`] would change anything.
    pub fn can_choose(&self, choice: Choice, files: &[PathBuf]) -> bool {
        !self.chosen(choice, files).is_empty()
    }

    /// The shots [`Self::choose`] changes, each with what it becomes.
    fn chosen(&self, choice: Choice, files: &[PathBuf]) -> Vec<(Shot, bool)> {
        let files: BTreeSet<&PathBuf> = files.iter().collect();
        let shots = self.shots();
        let included: Vec<bool> = shots.iter().map(|s| self.is_included(s)).collect();
        let targets: Vec<bool> =
            shots.iter().map(|s| s.files.iter().any(|f| files.contains(f))).collect();
        let after = choice.apply(&included, &targets);
        let changed = shots.into_iter().zip(included).zip(after);
        changed.filter(|((_, was), now)| was != now).map(|((shot, _), now)| (shot, now)).collect()
    }

    /// Each shot's file to stack, in order, and whether it is included.
    pub fn frames(&self) -> Vec<(PathBuf, bool)> {
        self.shots()
            .iter()
            .map(|shot| (shot.file(self.source).to_path_buf(), self.is_included(shot)))
            .collect()
    }

    /// The list `render` was made from: a shot excluded when none of its
    /// files was stacked, pairs stacking their RAW when RAW was stacked.
    pub fn from_render(render: &Render) -> Self {
        let stacked: BTreeSet<&PathBuf> = render.stacked().collect();
        let raw = render.stacked().any(|f| folder::is_raw_file(f));
        let mut list = Self::of_files(render.frames.clone(), raw, render.options.order);
        for shot in list.shots() {
            if !shot.files.iter().any(|f| stacked.contains(f)) {
                list.excluded.extend(shot.files);
            }
        }
        list
    }

    /// `frames`, all included, pairs stacking their RAW when any frame is
    /// RAW. In capture-time `order` they are taken as already ordered.
    pub fn of_frames(frames: &[PathBuf], order: FrameOrder) -> Self {
        let raw = frames.iter().any(|f| folder::is_raw_file(f));
        Self::of_files(frames.to_vec(), raw, order)
    }

    /// `files`, all included. In capture-time order they are taken as
    /// already ordered (a render's transforms parallel them), so no capture
    /// time is read.
    fn of_files(files: Vec<PathBuf>, raw: bool, order: FrameOrder) -> Self {
        let source = if raw { Source::Raw } else { Source::Standard };
        let mut list = Self { files, excluded: BTreeSet::new(), source, order };
        if order == FrameOrder::Name {
            list.sort_by_name();
        }
        list
    }

    /// Follow moved folders ([`Moves`]) without reading capture times
    /// ([`Self::moved_from`]). Returns each moved file's old and new path.
    pub fn follow(&mut self, moves: &Moves) -> HashMap<PathBuf, PathBuf> {
        let was: Vec<Option<PathBuf>> =
            self.files.iter().map(|f| f.parent().map(Path::to_path_buf)).collect();
        let mut moved = HashMap::new();
        for file in self.files.iter_mut() {
            if let Some(to) = moves.path(file) {
                moved.insert(file.clone(), to.clone());
                *file = to;
            }
        }
        if !moved.is_empty() {
            self.excluded =
                self.excluded.iter().map(|p| moves.path(p).unwrap_or_else(|| p.clone())).collect();
            self.moved_from(&was);
            match self.order {
                FrameOrder::Name => self.sort_by_name(),
                FrameOrder::CaptureTime => self.files.sort_by(|a, b| {
                    natural_path_cmp(a.parent().unwrap_or(a), b.parent().unwrap_or(b))
                }),
            }
        }
        moved
    }

    /// The files moved, `was` naming the folder each was in. A whole folder
    /// keeps its frames' order; one merged or split would need their times,
    /// so a list in capture-time order is put in name order.
    pub(crate) fn moved_from<K: Eq + Hash>(&mut self, was: &[K]) {
        let (mut to, mut from) = (HashMap::new(), HashMap::new());
        let whole = was.iter().zip(&self.files).all(|(was, file)| {
            let now = file.parent();
            *to.entry(was).or_insert(now) == now && *from.entry(now).or_insert(was) == was
        });
        if !whole && !self.order.is_name() {
            self.sort_by_name();
        }
    }
}

/// A command that chooses which frames are included, by where the frames it
/// acts on (its targets: a selection, or one frame) are in the list.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Choice {
    /// Include Only These: the targets, and no others.
    Only,
    /// Exclude Frames Before This: those above the first target.
    Before,
    /// Exclude Frames After This: those below the last target.
    After,
    /// Keep Every Nth: of the included frames, the first and every Nth one
    /// after it. With two or more targets, only those change; else all do.
    /// Below 2 it changes nothing.
    EveryNth(usize),
}

impl Choice {
    /// Which frames are included after it, from which are `included` and
    /// which are its `targets`, both in list order. Only [`Self::Only`]
    /// includes a frame; without targets, only [`Self::EveryNth`] changes
    /// any.
    pub fn apply(self, included: &[bool], targets: &[bool]) -> Vec<bool> {
        let mut after = included.to_vec();
        let first = targets.iter().position(|t| *t);
        let last = targets.iter().rposition(|t| *t);
        match (self, first, last) {
            (Self::Only, Some(_), _) => after.copy_from_slice(targets),
            (Self::Before, Some(first), _) => after[..first].fill(false),
            (Self::After, _, Some(last)) => after[last + 1..].fill(false),
            (Self::EveryNth(n), ..) if n >= 2 => {
                let within = targets.iter().filter(|t| **t).count() >= 2;
                let candidates =
                    (0..after.len()).filter(|&i| included[i] && (!within || targets[i]));
                for (k, i) in candidates.enumerate() {
                    after[i] = k % n == 0;
                }
            }
            (Self::Only | Self::Before | Self::After | Self::EveryNth(_), ..) => {}
        }
        after
    }
}

/// What the frame order check found, for the banner over the list.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OrderWarning {
    pub text: String,
    /// Offer Sort by Capture Time: the list is in name order.
    pub offers_capture_time: bool,
}

impl OrderWarning {
    /// The warning for a list in `order` whose [`List::order_notes`] are
    /// `notes`; `None` without any.
    pub fn of(notes: &[String], order: FrameOrder, words: &Words) -> Option<Self> {
        let (note, more) = (notes.first()?.as_str(), notes.len() - 1);
        let by_name = order.is_name();
        let text = match (more > 0, by_name) {
            (true, true) => say!(words, "order-more-wrong", note = note, more = more),
            (true, false) => say!(words, "order-more", note = note, more = more),
            (false, true) => say!(words, "order-wrong", note = note),
            (false, false) => note.to_owned(),
        };
        Some(Self { text, offers_capture_time: by_name })
    }
}

/// Why Stack can't run, shown under Stack or in its alert.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StackProblem {
    /// The list has no frames.
    Empty,
    /// Fewer than two frames are included.
    TooFew,
    /// Included frames missing or on a disconnected volume.
    Missing(usize),
    /// Kinds the engine won't stack together under this decoder
    /// (`check_same_kind`).
    MixedKinds(RawBackend),
}

impl StackProblem {
    /// The sentence that says it.
    pub fn text(self, words: &Words) -> String {
        match self {
            Self::Empty => match words.platform() {
                Platform::Ios | Platform::Android => say!(words, "stack-problem-empty-ios"),
                Platform::Desktop | Platform::CommandLine => say!(words, "stack-problem-empty"),
            },
            Self::TooFew => say!(words, "stack-problem-too-few"),
            Self::Missing(n) => say!(words, "stack-problem-missing", n = n),
            // Under Apple's decoder only a linear DNG stays linear (ADR-131).
            Self::MixedKinds(RawBackend::Apple) => say!(words, "stack-problem-mixed-linear-dng"),
            Self::MixedKinds(RawBackend::LibRaw | RawBackend::AdobeDng) => {
                say!(words, "stack-problem-mixed-raw")
            }
        }
    }
}

/// Why `included` (of `listed`, `missing` unreadable) can't be stacked
/// under `backend`. The kinds check, which reads DNG headers, runs last.
pub fn stack_problem(
    listed: usize,
    included: &[PathBuf],
    missing: usize,
    backend: RawBackend,
) -> Option<StackProblem> {
    if listed == 0 {
        Some(StackProblem::Empty)
    } else if included.len() < 2 {
        Some(StackProblem::TooFew)
    } else if missing > 0 {
        Some(StackProblem::Missing(missing))
    } else if check_same_kind(included, backend).is_err() {
        Some(StackProblem::MixedKinds(backend))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use std::time::SystemTime;

    use super::*;
    use crate::library::history::{Moves, Render};
    use crate::{PyramidConfig, RenderId, SessionOptions, StackerConfig};

    #[test]
    fn stack_says_what_stops_it_first() {
        use StackProblem::*;
        let raw = RawBackend::LibRaw;
        let paths = |names: &[&str]| names.iter().map(PathBuf::from).collect::<Vec<_>>();
        let two = paths(&["a.jpg", "b.jpg"]);
        assert_eq!(stack_problem(0, &[], 0, raw), Some(Empty));
        assert_eq!(stack_problem(3, &[], 0, raw), Some(TooFew));
        assert_eq!(stack_problem(3, &two[..1], 1, raw), Some(TooFew));
        assert_eq!(stack_problem(3, &two, 1, raw), Some(Missing(1)));
        assert_eq!(stack_problem(2, &two, 0, raw), None);
        let mixed = paths(&["a.cr2", "b.jpg"]);
        assert_eq!(stack_problem(2, &mixed, 0, raw), Some(MixedKinds(raw)));
        assert_eq!(stack_problem(2, &mixed, 2, raw), Some(Missing(2)), "missing comes first");
        let w = Words::english(Platform::Desktop);
        assert_eq!(Missing(2).text(&w), "2 included frames can't be found.");
        assert_eq!(Empty.text(&w), "Add frames to stack.");
        for phone in [Platform::Ios, Platform::Android] {
            assert_eq!(Empty.text(&Words::english(phone)), "Add frames, or take a burst.");
        }
    }

    fn touch(dir: &Path, names: &[&str]) -> Vec<PathBuf> {
        names
            .iter()
            .map(|n| {
                let path = dir.join(n);
                std::fs::write(&path, b"").unwrap();
                path
            })
            .collect()
    }

    #[test]
    fn folders_and_files_add_once_in_natural_order() {
        let root = tempfile::tempdir().unwrap();
        let (a, b) = (root.path().join("a"), root.path().join("b"));
        std::fs::create_dir_all(&a).unwrap();
        std::fs::create_dir_all(a.join("inner")).unwrap();
        std::fs::create_dir_all(&b).unwrap();
        touch(&a, &["P10.jpg", "P9.jpg", "notes.txt"]);
        touch(&a.join("inner"), &["X1.jpg"]);
        let b_files = touch(&b, &["B1.jpg"]);

        let mut list = List::default();
        assert_eq!(list.add([b_files[0].clone(), a.clone()]), 3);
        assert_eq!(list.add([a.join("P9.jpg"), a.join("notes.txt")]), 0);
        let names: Vec<_> =
            list.files.iter().map(|f| f.strip_prefix(root.path()).unwrap()).collect();
        assert_eq!(names, [Path::new("a/P9.jpg"), Path::new("a/P10.jpg"), Path::new("b/B1.jpg")]);
    }

    #[test]
    fn excluding_a_pair_excludes_both_files() {
        let mut list = List {
            files: vec!["/f/P1.ORF".into(), "/f/P1.JPG".into(), "/f/P2.ORF".into()],
            ..List::default()
        };
        let shots = list.shots();
        assert_eq!(shots.len(), 2);
        list.set_included(&shots[0], false);
        assert_eq!(list.frames(), [("/f/P1.ORF".into(), false), ("/f/P2.ORF".into(), true)]);
        list.source = Source::Standard;
        assert_eq!(list.frames()[0], ("/f/P1.JPG".into(), false));
        list.set_included(&shots[0], true);
        assert!(list.excluded.is_empty());

        list.remove(&list.shots()[..1]);
        assert_eq!(list.files, [PathBuf::from("/f/P2.ORF")]);
    }

    /// In each row: which frames are included and which are the command's
    /// targets ("x"), then which are included after it.
    #[test]
    fn each_choice_includes_and_excludes_by_place() {
        use Choice::*;
        let marks = |s: &str| s.chars().map(|c| c == 'x').collect::<Vec<_>>();
        let cases = [
            ("only the selection", Only, "xx.xx", ".xx..", ".xx.."),
            ("only, with no target", Only, "xx.x", "....", "xx.x"),
            ("before the first frame", Before, "xxxx", "x...", "xxxx"),
            ("before one in the middle", Before, "xxxx", "..x.", "..xx"),
            ("before the last frame", Before, "xxxx", "...x", "...x"),
            ("before several: above the first of them", Before, "xxxxx", "..x.x", "..xxx"),
            ("before an excluded frame, which stays so", Before, "xx.x", "..x.", "...x"),
            ("before, with no target", Before, "xxxx", "....", "xxxx"),
            ("after the first frame", After, "xxxx", "x...", "x..."),
            ("after the last frame", After, "xxxx", "...x", "xxxx"),
            ("after several: below the last of them", After, "xxxxx", "x.x..", "xxx.."),
            ("after, with excluded frames on both sides", After, ".xx.x", ".x...", ".x..."),
            ("after, with no target", After, "xxxx", "....", "xxxx"),
            ("every 2nd", EveryNth(2), "xxxxx", ".....", "x.x.x"),
            ("every 3rd", EveryNth(3), "xxxxxxx", ".......", "x..x..x"),
            (
                "every 2nd included, the excluded not counted",
                EveryNth(2),
                ".xx.xx",
                "......",
                ".x..x.",
            ),
            ("N as many as there are", EveryNth(3), "xxx", "...", "x.."),
            ("N larger than the count: the first only", EveryNth(9), ".xxx", "....", ".x.."),
            ("every 1st changes nothing", EveryNth(1), "x.xx", "....", "x.xx"),
            ("every 0th changes nothing", EveryNth(0), "x.xx", "....", "x.xx"),
            ("one target: the whole list", EveryNth(2), "xxxx", ".x..", "x.x."),
            ("several: only within them", EveryNth(2), "xxxxxx", ".xxxx.", "xx.x.x"),
            ("several, some excluded", EveryNth(2), "xx.xxx", ".xxxx.", "xx..xx"),
            ("none included", EveryNth(2), "...", "...", "..."),
            ("an empty list", EveryNth(2), "", "", ""),
        ];
        for (what, choice, included, targets, want) in cases {
            let after = choice.apply(&marks(included), &marks(targets));
            assert_eq!(after, marks(want), "{what}");
        }
    }

    #[test]
    fn a_choice_takes_a_pair_by_either_file_in_list_order() {
        let paths = |names: &[&str]| -> Vec<PathBuf> { names.iter().map(PathBuf::from).collect() };
        // In capture order, 3 was shot first.
        let mut list = List {
            files: paths(&["/f/P3.ORF", "/f/P1.ORF", "/f/P1.JPG", "/f/P2.ORF"]),
            order: FrameOrder::CaptureTime,
            ..List::default()
        };
        let first = paths(&["/f/P3.ORF"]);
        assert!(!list.can_choose(Choice::Before, &first), "nothing is above it");
        list.choose(Choice::Before, &paths(&["/f/P1.JPG"]));
        let included: Vec<bool> = list.frames().iter().map(|f| f.1).collect();
        assert_eq!(included, [false, true, true]);
        list.choose(Choice::Only, &first);
        assert_eq!(list.excluded.len(), 3, "both files of the pair, and P2");
        assert!(!list.can_choose(Choice::Only, &first));
    }

    #[test]
    fn the_order_warning_offers_capture_time_in_name_order() {
        let w = Words::english(Platform::Ios);
        let notes = ["a: one".to_owned(), "b: two".to_owned()];
        let warn = |notes: &[String], order| OrderWarning::of(notes, order, &w);
        assert_eq!(warn(&[], FrameOrder::Name), None);
        let by_name = warn(&notes, FrameOrder::Name).unwrap();
        assert!(by_name.offers_capture_time && by_name.text.contains("(and 1 more)"));
        assert!(by_name.text.ends_with("Sort by Capture Time to fix it."));
        let by_time = warn(&notes[..1], FrameOrder::CaptureTime).unwrap();
        assert_eq!((by_time.text.as_str(), by_time.offers_capture_time), ("a: one", false));
    }

    /// `name`'s time: the number after its dash, or none without one.
    fn dashed(p: &Path) -> Result<TimeKey, std::convert::Infallible> {
        use crate::frames::capture::CaptureTime;
        let n = p.file_stem().unwrap().to_str().unwrap().split('-').nth(1);
        let time = |n: &str| CaptureTime { seconds: 1, micros: Some(n.parse().unwrap()) };
        Ok(TimeKey { time: n.map(time), model: None, shot: None })
    }

    fn by_time(names: &[&str]) -> List {
        let order = FrameOrder::CaptureTime;
        List { files: names.iter().map(PathBuf::from).collect(), order, ..List::default() }
    }

    #[test]
    fn adding_leaves_name_order_until_the_list_is_sorted_again() {
        let paths = |names: &[&str]| -> Vec<PathBuf> { names.iter().map(PathBuf::from).collect() };
        let sorted = ["/a/b-1.jpg", "/a/a-2.jpg", "/c/x-1.jpg"];
        let mut list = by_time(&sorted);
        assert_eq!(list.add_files_unsorted(paths(&sorted[..1])), 0);
        assert_eq!(list, by_time(&sorted), "nothing new changes nothing");
        let added = list.add_files_unsorted(paths(&["/b/y-1.jpg", "/a/c-0.jpg", "/a/b-1.jpg"]));
        assert_eq!((added, list.order), (2, FrameOrder::Name));
        assert_eq!(
            list.files,
            paths(&["/a/a-2.jpg", "/a/b-1.jpg", "/a/c-0.jpg", "/b/y-1.jpg", "/c/x-1.jpg"])
        );
        list.set_order_with(FrameOrder::CaptureTime, dashed).unwrap();
        assert_eq!(list.order, FrameOrder::CaptureTime);
        assert_eq!(
            list.files,
            paths(&["/a/c-0.jpg", "/a/b-1.jpg", "/a/a-2.jpg", "/b/y-1.jpg", "/c/x-1.jpg"])
        );

        // In name order they go in their places at once.
        let mut list = List { files: paths(&["/a/2.jpg"]), ..List::default() };
        list.add_files_unsorted(paths(&["/a/10.jpg", "/a/1.jpg"]));
        assert_eq!(list.files, paths(&["/a/1.jpg", "/a/2.jpg", "/a/10.jpg"]));
    }

    /// A frame without a time keeps its folder in name order; without that
    /// frame, the folder's times order it.
    #[test]
    fn removing_part_of_a_folder_leaves_name_order() {
        let mut list = by_time(&["/a/a-2.jpg", "/a/b-1.jpg", "/a/c.jpg", "/b/y-2.jpg"]);
        let kept = list.clone();
        list.set_order_with(FrameOrder::CaptureTime, dashed).unwrap();
        assert_eq!(list, kept, "in its order");

        let mut whole = list.clone();
        whole.remove(&list.shots()[3..]);
        assert_eq!(whole.order, FrameOrder::CaptureTime, "a whole folder went");
        list.remove(&list.shots()[2..3]);
        assert_eq!(list.order, FrameOrder::Name);
        list.set_order_with(FrameOrder::CaptureTime, dashed).unwrap();
        assert_eq!(list, by_time(&["/a/b-1.jpg", "/a/a-2.jpg", "/b/y-2.jpg"]));
    }

    #[test]
    fn another_source_leaves_name_order_where_there_are_pairs() {
        let mut list = by_time(&["/a/2.ORF", "/a/1.ORF"]);
        list.set_source(Source::Standard);
        assert_eq!(list.order, FrameOrder::CaptureTime, "no pair: the same files are stacked");
        let mut list = by_time(&["/a/2.ORF", "/a/1.ORF", "/a/1.JPG"]);
        list.set_source(list.source);
        assert_eq!(list.order, FrameOrder::CaptureTime);
        list.set_source(Source::Standard);
        assert_eq!(list.order, FrameOrder::Name);
        assert_eq!(list.files.last(), Some(&PathBuf::from("/a/2.ORF")));
    }

    /// A file that can't be read isn't one without a time: it may have one.
    #[test]
    fn a_frame_that_cant_be_read_leaves_the_list_as_it_is() {
        let dir = tempfile::tempdir().unwrap();
        let mut files = touch(dir.path(), &["1.jpg", "2.jpg"]);
        let mut list = List::default();
        list.add_files(files.clone());
        files.push(dir.path().join("gone.jpg"));
        let mut missing = list.clone();
        missing.add_files(files.clone());
        let before = missing.clone();
        let error = missing.set_order(FrameOrder::CaptureTime).unwrap_err();
        assert!(matches!(error, StoreError::Io { path, .. } if path == files[2]));
        assert_eq!(missing, before);

        // Read, but without times.
        list.set_order(FrameOrder::CaptureTime).unwrap();
        assert_eq!((list.order, &list.files[..]), (FrameOrder::CaptureTime, &files[..2]));
        list.add_files(files.clone());
        assert_eq!((list.order, list.files), (FrameOrder::Name, files));
    }

    #[test]
    fn a_move_that_merges_or_splits_folders_leaves_name_order() {
        let moves = |folders: &[(&str, &str)]| {
            Moves::new(folders.iter().map(|(a, b)| (a.into(), b.into())).collect())
        };
        let sorted = ["/a/b-1.jpg", "/a/a-4.jpg", "/b/d-2.jpg", "/b/c-3.jpg"];
        for (what, moved, order) in [
            ("one onto another", moves(&[("/b", "/a")]), FrameOrder::Name),
            ("both onto a third", moves(&[("/a", "/c"), ("/b", "/c")]), FrameOrder::Name),
            ("each to its own", moves(&[("/a", "/y"), ("/b", "/x")]), FrameOrder::CaptureTime),
            ("swapped", moves(&[("/a", "/b"), ("/b", "/a")]), FrameOrder::CaptureTime),
        ] {
            let mut list = by_time(&sorted);
            list.follow(&moved);
            assert_eq!(list.order, order, "{what}");
            let mut again = list.clone();
            again.set_order_with(order, dashed).unwrap();
            assert_eq!(again, list, "{what}: its files are in its order");
            list.set_order_with(FrameOrder::CaptureTime, dashed).unwrap();
            assert_eq!(list.order, FrameOrder::CaptureTime, "{what}: sorted back");
        }
        // Two frames of one folder, now in two.
        let mut split = by_time(&["/a/b-1.jpg", "/c/a-2.jpg"]);
        split.moved_from(&["/a", "/a"]);
        assert_eq!(split.order, FrameOrder::Name);
    }

    #[test]
    fn following_a_move_takes_a_folder_whole_and_says_what_moved() {
        let (old, new, other) = (Path::new("/z-card"), Path::new("/a-Bee"), Path::new("/m"));
        // In capture order, 2 was shot before 1.
        let mut list = List {
            files: vec![other.join("1.jpg"), old.join("2.jpg"), old.join("1.jpg")],
            excluded: [old.join("1.jpg")].into(),
            order: FrameOrder::CaptureTime,
            ..List::default()
        };
        let moves = Moves::new(vec![(old.to_path_buf(), new.to_path_buf())]);
        let moved = list.follow(&moves);
        assert_eq!(moved.len(), 2);
        assert_eq!(moved[&old.join("2.jpg")], new.join("2.jpg"));
        assert_eq!(list.files, [new.join("2.jpg"), new.join("1.jpg"), other.join("1.jpg")]);
        assert_eq!(list.excluded, [new.join("1.jpg")].into());
        assert!(list.follow(&moves).is_empty());
    }

    #[test]
    fn a_render_of_pairs_loads_back_both_files_of_each() {
        let render = Render {
            frames: vec![
                "/f/P1.ORF".into(),
                "/f/P1.JPG".into(),
                "/f/P2.ORF".into(),
                "/f/P2.JPG".into(),
                "/f/P3.ORF".into(),
                "/f/P3.JPG".into(),
            ],
            included: vec![true, false, false, false, true, false],
            ..render_of(&[])
        };
        let list = List::from_render(&render);
        assert_eq!(list.files.len(), 6);
        assert_eq!(list.source, Source::Raw);
        assert_eq!(
            list.frames(),
            [("/f/P1.ORF".into(), true), ("/f/P2.ORF".into(), false), ("/f/P3.ORF".into(), true)]
        );
    }

    fn render_of(frames: &[(&str, bool)]) -> Render {
        Render {
            id: RenderId::parse(&"1".repeat(32)).unwrap(),
            created: SystemTime::UNIX_EPOCH,
            name: None,
            stack: crate::library::history::StackId::parse(&"1".repeat(32)).unwrap(),
            number: 1,
            config: StackerConfig::Pyramid(PyramidConfig::default()),
            options: SessionOptions::default(),
            frames: frames.iter().map(|(f, _)| PathBuf::from(f)).collect(),
            included: frames.iter().map(|(_, i)| *i).collect(),
            batch: None,
            picked: false,
            width: 1,
            height: 1,
            linear: false,
            left_out: Vec::new(),
        }
    }

    #[test]
    fn a_render_loads_back_its_frames_and_exclusions() {
        let render = render_of(&[("/f/2.jpg", true), ("/f/1.jpg", true), ("/f/3.jpg", false)]);
        let list = List::from_render(&render);
        assert_eq!(
            list.frames(),
            [("/f/1.jpg".into(), true), ("/f/2.jpg".into(), true), ("/f/3.jpg".into(), false)]
        );
        assert_eq!(list.source, Source::Standard);
    }

    #[test]
    fn capture_order_sorts_each_folder_and_a_render_keeps_its_order() {
        use crate::frames::capture::CaptureTime;
        let words = Words::english(crate::Platform::Desktop);
        // In each folder, 9 was shot last.
        let key = |p: &Path| {
            let n: u32 = p.file_stem().unwrap().to_str().unwrap().parse().unwrap();
            let micros = Some(if n == 9 { 999_999 } else { n });
            TimeKey { time: Some(CaptureTime { seconds: 1, micros }), model: None, shot: None }
        };
        let mut list = List {
            files: ["/a/9.jpg", "/a/10.jpg", "/a/11.jpg", "/b/9.jpg", "/b/10.jpg"]
                .iter()
                .map(PathBuf::from)
                .collect(),
            order: FrameOrder::CaptureTime,
            ..List::default()
        };
        list.set_order_with(FrameOrder::CaptureTime, |p| Ok::<_, ()>(key(p))).unwrap();
        let frames: Vec<PathBuf> = list.frames().into_iter().map(|(f, _)| f).collect();
        let want: Vec<PathBuf> = ["/a/10.jpg", "/a/11.jpg", "/a/9.jpg", "/b/10.jpg", "/b/9.jpg"]
            .iter()
            .map(PathBuf::from)
            .collect();
        assert_eq!(frames, want);
        assert!(list.order_notes_with(key, &words).is_empty());
        list.order = FrameOrder::Name;
        // b is exactly reversed, which the stacker handles: no note.
        assert_eq!(
            list.order_notes_with(key, &words),
            ["a: the frames were shot in a different order than their names"]
        );

        // A render made in that order loads back in it, not by name.
        let mut render = render_of(&[("/a/10.jpg", true), ("/a/11.jpg", true), ("/a/9.jpg", true)]);
        render.options.order = FrameOrder::CaptureTime;
        let list = List::from_render(&render);
        let frames: Vec<PathBuf> = list.frames().into_iter().map(|(f, _)| f).collect();
        assert_eq!(frames, &want[..3]);
        assert_eq!(list.order, FrameOrder::CaptureTime);
    }
}
