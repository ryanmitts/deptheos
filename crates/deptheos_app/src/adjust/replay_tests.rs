//! The replay's reading of a log, and short scripts through the session.

use super::*;

fn at(exposure: f64) -> Adjustments {
    Adjustments { exposure, ..Adjustments::NEUTRAL }
}

fn view(waited: f64) -> Entry {
    Entry::View(ViewDraw {
        draft: Draft::Tick,
        waited,
        resolved: 0.0,
        drew: 1.0,
        histogram: 0.0,
        uploaded: 0,
        read_back: 0,
    })
}

fn tick(exposure: f64, shown: bool) -> Entry {
    Entry::Tick { value: at(exposure), queued: 0.0, drew: 1.0, shown }
}

fn full() -> Entry {
    Entry::Full(FullDraw {
        waited: 0.0,
        drew: 1.0,
        presented: 1.0,
        clipped: 0.0,
        waited_again: 0.0,
        again: 0.0,
        histogram: 0.0,
    })
}

/// `entries`, 10 ms apart.
fn read(entries: Vec<Entry>) -> Replayed {
    let start = Instant::now();
    let timed = |(i, e)| (start + Duration::from_millis(10 * i as u64), e);
    Replayed::of(&entries.into_iter().enumerate().map(timed).collect::<Vec<_>>())
}

#[test]
fn a_preview_is_matched_by_its_ticks_value_and_the_rest_are_skipped() {
    let read = read(vec![
        Entry::Set(at(1.0), "a"),
        Entry::Set(at(2.0), "b"),
        Entry::Set(at(3.0), "c"),
        view(5.0),
        tick(1.0, true),
        // The next tick is in before the first's preview is delivered.
        view(7.0),
        tick(3.0, true),
        Entry::Preview,
        Entry::Preview,
    ]);
    let changes: Vec<_> =
        read.changes.iter().map(|c| (c.label, c.latency.round(), c.view.waited)).collect();
    assert_eq!(changes, [("a", 70.0, 5.0), ("c", 60.0, 7.0)]);
    assert_eq!(read.skipped, ["b"]);
}

#[test]
fn a_stale_tick_matches_no_preview_and_setup_is_left_out() {
    let read = read(vec![
        Entry::Set(at(1.0), SETUP),
        view(0.0),
        tick(1.0, true),
        Entry::Preview,
        Entry::Set(at(2.0), "stale"),
        view(1.0),
        tick(2.0, false),
        Entry::Set(at(3.0), "shown"),
        view(2.0),
        tick(3.0, true),
        Entry::Preview,
        Entry::Set(at(4.0), SETUP),
    ]);
    assert_eq!((read.changes.len(), read.stale), (1, 1));
    assert_eq!((read.changes[0].label, read.changes[0].view.waited), ("shown", 2.0));
    assert_eq!(read.skipped, ["stale"]);
}

#[test]
fn a_release_ends_at_the_next_change_and_a_full_picture_overlaps_until_done() {
    let read = read(vec![
        Entry::Commit("cut short"),
        Entry::OnScreen,
        Entry::FullBegan,
        Entry::Set(at(1.0), "during"),
        Entry::FullDropped,
        view(9.0),
        tick(1.0, true),
        Entry::Preview,
        Entry::Commit("whole"),
        Entry::OnScreen,
        Entry::FullBegan,
        Entry::Settled,
        Entry::Histogram(Counted::Small),
        full(),
        Entry::Histogram(Counted::Full),
        Entry::Set(at(2.0), "after"),
        view(0.0),
        tick(2.0, true),
        Entry::Preview,
    ]);
    let during: Vec<_> = read.changes.iter().map(|c| (c.label, c.during_full)).collect();
    assert_eq!(during, [("during", true), ("after", false)]);
    let released: Vec<_> =
        read.releases.iter().map(|r| (r.on_screen, r.settled, r.counted)).collect();
    let came: Vec<_> =
        released.iter().map(|(o, s, c)| [o.is_some(), s.is_some(), c.is_some()]).collect();
    assert_eq!(came, [[true, false, false], [true, true, true]]);
    assert_eq!((read.fulls.len(), read.dropped), (1, 1));
}

#[test]
fn every_changes_value_is_its_own() {
    for case in cases([7853, 4619]) {
        let mut seen: Vec<&Adjustments> = vec![&case.base];
        for step in &case.steps {
            if let Step::Set(value, _) = step {
                assert!(!seen.contains(&value), "{}: {value:?}", case.name);
                seen.push(value);
            }
        }
    }
}

/// The script's steps run in order on the real session, and the change
/// made once a full picture's draw begins is made during it.
#[test]
fn scripts_replay_through_the_session() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let size = [1200, 800];
    let replay = Replay::new(engine, dir.path(), size).unwrap();
    let [w, h] = size;
    let base = Adjustments { clarity: 20.0, texture: 20.0, ..Adjustments::NEUTRAL };
    let run = |steps| {
        let case = Case {
            name: "test".into(),
            screen: ScreenSpace::Srgb,
            shown: Shown { zoom: 1.0, visible: Region::whole(w, h) },
            base: base.clone(),
            steps,
        };
        replay.run(&case).unwrap()
    };
    let first = run(first_use(&at(0.0), &base, 2));
    assert_eq!((first.changes.len(), first.skipped.len()), (2, 0));
    assert!(first.releases.iter().all(|r| r.settled.is_some() && r.counted.is_some()), "{first:?}");
    let during = run(during(&base, 2));
    assert_eq!(during.changes.len(), 2);
    assert!(during.changes[0].during_full, "{during:?}");
    let dragged = run(drag(&base, 30));
    assert_eq!(dragged.changes.len() + dragged.skipped.len(), 30);
}
