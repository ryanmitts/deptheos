//! The Adjust machine's table tests: each state with the events that
//! matter in it, and the rule that a result counts only while current.

use super::*;
use crate::adjust::marks::Resting;
use deptheos_render::Adjustments;

fn key(n: u64) -> RenderId {
    RenderId::parse(&format!("{n:032x}")).unwrap()
}

/// Neutral but for its exposure.
fn at(exposure: f64) -> RenderAdjustments {
    RenderAdjustments {
        adjustments: Adjustments { exposure, ..Adjustments::NEUTRAL },
        ..RenderAdjustments::NONE
    }
}

fn uploads(actions: &[Action]) -> Vec<RequestId> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::UploadReduced(id) => Some(*id),
            _ => None,
        })
        .collect()
}

fn previews(actions: &[Action]) -> Vec<(RequestId, f64)> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::DrawPreview { id, value, .. } => Some((*id, value.adjustments.exposure)),
            _ => None,
        })
        .collect()
}

fn fulls(actions: &[Action]) -> Vec<(RequestId, f64)> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::DrawFull { id, value, .. } => Some((*id, value.adjustments.exposure)),
            _ => None,
        })
        .collect()
}

fn writes(actions: &[Action]) -> Vec<(RequestId, f64)> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::Write { id, value, .. } => Some((*id, value.adjustments.exposure)),
            _ => None,
        })
        .collect()
}

fn counts(actions: &[Action]) -> Vec<RequestId> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::CountHistogram { id, .. } => Some(*id),
            _ => None,
        })
        .collect()
}

fn shown(actions: &[Action]) -> Vec<RequestId> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::Show(id) => Some(*id),
            _ => None,
        })
        .collect()
}

fn closed(actions: &[Action]) -> Option<(RenderId, bool)> {
    actions.iter().find_map(|a| match a {
        Action::Report(Report::Closed { key, redraw }) => Some((key.clone(), *redraw)),
        _ => None,
    })
}

fn phase(m: &Machine) -> Option<Phase> {
    m.status().map(|s| s.phase)
}

/// Render `n` open at `value`, its reduced copy in, nothing drawing.
fn ready(n: u64, value: RenderAdjustments) -> Machine {
    let mut m = Machine::new();
    let a = m.on(Event::Open { key: key(n), value });
    let [upload] = uploads(&a)[..] else { panic!("{a:?}") };
    let a = m.on(Event::ReducedReady(upload));
    assert!(fulls(&a).is_empty(), "the viewer already shows it: {a:?}");
    m
}

/// Set `exposure` and commit it, with every draw and the write landing.
fn change(m: &mut Machine, n: u64, exposure: f64) {
    let a = m.on(Event::Set(at(exposure)));
    let a = [a, m.on(Event::Commit)].concat();
    let [(tick, _)] = previews(&a)[..] else { panic!("{a:?}") };
    let [(write, _)] = writes(&a)[..] else { panic!("{a:?}") };
    let a = m.on(Event::PreviewDrawn(tick));
    let [(full, _)] = fulls(&a)[..] else { panic!("{a:?}") };
    m.on(Event::FullDrawn(full));
    m.on(Event::Written { key: key(n), id: write });
}

#[test]
fn an_open_asks_for_the_reduced_copy_then_is_ready() {
    let mut m = Machine::new();
    let a = m.on(Event::Open { key: key(1), value: at(0.5) });
    assert_eq!(uploads(&a).len(), 1);
    assert_eq!(phase(&m), Some(Phase::Opening));
    assert!(m.closed(&[key(1)]).is_none(), "open: no delete");
    assert!(m.closed(&[key(2)]).is_some());
    m.on(Event::ReducedReady(uploads(&a)[0]));
    assert_eq!(phase(&m), Some(Phase::Ready));
    assert_eq!(m.status().unwrap().value, at(0.5));
}

#[test]
fn an_open_already_on_screen_counts_its_histogram_only() {
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(1), value: at(0.5) }))[0];
    let a = m.on(Event::ReducedReady(upload));
    assert!(fulls(&a).is_empty() && previews(&a).is_empty(), "{a:?}");
    let [count] = counts(&a)[..] else { panic!("{a:?}") };
    assert_eq!(shown(&m.on(Event::Counted(count))), [count]);
    // A drag before it lands makes it stale; the tick brings its own.
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(1), value: at(0.5) }))[0];
    let count = counts(&m.on(Event::ReducedReady(upload)))[0];
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    assert!(shown(&m.on(Event::Counted(count))).is_empty());
    assert_eq!(shown(&m.on(Event::PreviewDrawn(tick))), [tick]);
    // A failed count leaves Adjust ready.
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(1), value: at(0.5) }))[0];
    let count = counts(&m.on(Event::ReducedReady(upload)))[0];
    assert!(m.on(Event::CountFailed(count)).is_empty());
    assert_eq!(phase(&m), Some(Phase::Ready));
}

#[test]
fn a_drag_keeps_one_tick_in_flight_and_draws_the_newest_next() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let a = m.on(Event::Set(at(0.1)));
    let [(first, e)] = previews(&a)[..] else { panic!("{a:?}") };
    assert_eq!(e, 0.1);
    // Two more while it draws: only the newest follows it.
    assert!(previews(&m.on(Event::Set(at(0.2)))).is_empty());
    assert!(previews(&m.on(Event::Set(at(0.3)))).is_empty());
    let a = m.on(Event::PreviewDrawn(first));
    assert_eq!(shown(&a), [first]);
    let [(second, e)] = previews(&a)[..] else { panic!("{a:?}") };
    assert_eq!(e, 0.3);
    // Held still: the preview stays, nothing in flight, nothing written.
    let a = m.on(Event::PreviewDrawn(second));
    assert_eq!(shown(&a), [second]);
    assert!(previews(&a).is_empty() && fulls(&a).is_empty() && writes(&a).is_empty());
    assert_eq!(m.status().unwrap().undo, 1, "a change in progress undoes");
}

#[test]
fn a_commit_writes_once_and_draws_the_full_picture_after_the_tick() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let a = m.on(Event::Commit);
    assert_eq!(writes(&a).iter().map(|w| w.1).collect::<Vec<_>>(), [1.0]);
    assert!(fulls(&a).is_empty(), "waits for the tick in flight");
    let a = m.on(Event::PreviewDrawn(tick));
    let [(full, e)] = fulls(&a)[..] else { panic!("{a:?}") };
    assert_eq!(e, 1.0);
    assert_eq!(shown(&m.on(Event::FullDrawn(full))), [full]);
    // A commit with nothing moved writes nothing and draws nothing.
    let a = m.on(Event::Commit);
    assert!(writes(&a).is_empty() && fulls(&a).is_empty(), "{a:?}");
    assert_eq!(m.status().unwrap().undo, 1);
}

#[test]
fn a_change_from_rest_draws_in_full_when_committed_on_a_held_preview() {
    // A drag that pauses, then ends: the full picture follows the commit.
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(0.4))))[0].0;
    m.on(Event::PreviewDrawn(tick));
    let a = m.on(Event::Commit);
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [0.4]);
    assert_eq!(writes(&a).len(), 1);
}

#[test]
fn a_held_arrow_key_keeps_showing_previews() {
    // Each press is a set and a commit; a full picture never holds them up.
    let mut m = ready(1, RenderAdjustments::NONE);
    let mut tick = previews(&m.on(Event::Set(at(0.01))))[0].0;
    m.on(Event::Commit);
    for step in 2..6 {
        let e = f64::from(step) / 100.0;
        assert!(previews(&m.on(Event::Set(at(e)))).is_empty(), "one in flight");
        m.on(Event::Commit);
        let a = m.on(Event::PreviewDrawn(tick));
        assert_eq!(shown(&a), [tick]);
        let [(full, _)] = fulls(&a)[..] else { panic!("{a:?}") };
        // The next press lands before the full picture: a tick again.
        let a = m.on(Event::Set(at(e + 0.001)));
        tick = previews(&a)[0].0;
        m.on(Event::Commit);
        assert!(shown(&m.on(Event::FullDrawn(full))).is_empty(), "stale");
    }
    assert_eq!(m.stale(), 4);
}

#[test]
fn a_stale_result_is_dropped_and_counted() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let first = previews(&m.on(Event::Set(at(0.1))))[0].0;
    m.on(Event::Commit);
    let a = m.on(Event::PreviewDrawn(first));
    let full = fulls(&a)[0].0;
    // A new change starts while the full picture draws.
    let tick = previews(&m.on(Event::Set(at(0.2))))[0].0;
    assert!(shown(&m.on(Event::FullDrawn(full))).is_empty());
    assert!(shown(&m.on(Event::PreviewDrawn(first))).is_empty());
    let a = m.on(Event::DrawFailed { id: full, why: "gone".into() });
    assert_eq!(phase(&m), Some(Phase::Ready), "{a:?}");
    assert_eq!(m.stale(), 3);
    assert_eq!(shown(&m.on(Event::PreviewDrawn(tick))), [tick]);
}

#[test]
fn undo_and_redo_step_through_whole_values_and_each_writes() {
    let mut m = ready(1, RenderAdjustments::NONE);
    change(&mut m, 1, 1.0);
    change(&mut m, 1, 2.0);
    assert_eq!((m.status().unwrap().undo, m.status().unwrap().redo), (2, 0));
    let a = m.on(Event::Undo);
    assert_eq!(writes(&a).iter().map(|w| w.1).collect::<Vec<_>>(), [1.0]);
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [1.0]);
    assert_eq!(m.status().unwrap().value, at(1.0));
    m.on(Event::Undo);
    assert_eq!(m.status().unwrap().value, at(0.0));
    assert!(writes(&m.on(Event::Undo)).is_empty(), "nothing left to undo");
    m.on(Event::Redo);
    assert_eq!(m.status().unwrap().value, at(1.0));
    assert_eq!((m.status().unwrap().undo, m.status().unwrap().redo), (1, 1));
    // A new change clears redo.
    change(&mut m, 1, 5.0);
    assert_eq!(m.status().unwrap().redo, 0);
}

#[test]
fn undo_in_a_change_commits_it_then_takes_it_back() {
    let mut m = ready(1, at(0.5));
    m.on(Event::Set(at(3.0)));
    let a = m.on(Event::Undo);
    assert_eq!(writes(&a).iter().map(|w| w.1).collect::<Vec<_>>(), [3.0, 0.5]);
    assert_eq!(m.status().unwrap().value, at(0.5));
    m.on(Event::Redo);
    assert_eq!(m.status().unwrap().value, at(3.0));
}

#[test]
fn undo_lasts_the_launch_per_render_across_leaving() {
    let mut m = ready(1, RenderAdjustments::NONE);
    change(&mut m, 1, 1.0);
    m.on(Event::Leave);
    m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    assert_eq!(m.status().unwrap().undo, 0, "render 2 has its own");
    m.on(Event::Open { key: key(1), value: at(1.0) });
    assert_eq!(m.status().unwrap().undo, 1);
    m.on(Event::Undo);
    assert_eq!(m.status().unwrap().value, at(0.0));
}

#[test]
fn undo_keeps_the_newest_steps() {
    let mut m = ready(1, RenderAdjustments::NONE);
    for n in 1..=KEPT_STEPS + 3 {
        m.on(Event::Set(at(n as f64 / 1000.0)));
        m.on(Event::Commit);
    }
    assert_eq!(m.status().unwrap().undo, KEPT_STEPS);
}

#[test]
fn leaving_waits_for_its_write_then_closes() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let a = m.on(Event::Commit);
    let write = writes(&a)[0].0;
    let a = m.on(Event::PreviewDrawn(tick));
    let full = fulls(&a)[0].0;
    m.on(Event::FullDrawn(full));
    let a = m.on(Event::Leave);
    assert!(closed(&a).is_none(), "the write is still out");
    assert!(m.status().is_none() && m.adjusting().is_none());
    assert!(m.is_writing(&key(1)));
    assert!(m.closed(&[key(1)]).is_none());
    let a = m.on(Event::Written { key: key(1), id: write });
    assert_eq!(closed(&a), Some((key(1), false)));
    assert!(a.contains(&Action::FreeGpu));
    assert!(m.closed(&[key(1)]).is_some());
}

#[test]
fn leaving_mid_drag_commits_and_draws_the_full_picture() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(2.0))))[0].0;
    let a = m.on(Event::Leave);
    let [(write, 2.0)] = writes(&a)[..] else { panic!("{a:?}") };
    let [(full, 2.0)] = fulls(&a)[..] else { panic!("{a:?}") };
    assert!(shown(&m.on(Event::PreviewDrawn(tick))).is_empty(), "left: stale");
    m.on(Event::Written { key: key(1), id: write });
    let a = m.on(Event::FullDrawn(full));
    assert_eq!(shown(&a), [full]);
    assert_eq!(closed(&a), Some((key(1), false)));
}

#[test]
fn leaving_while_away_has_the_viewer_redraw() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(2.0)));
    m.on(Event::Away);
    let a = m.on(Event::Leave);
    assert!(fulls(&a).is_empty(), "no GPU copies to draw from");
    let write = writes(&a)[0].0;
    let a = m.on(Event::Written { key: key(1), id: write });
    assert_eq!(closed(&a), Some((key(1), true)));
}

#[test]
fn only_the_latest_write_of_a_render_counts() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(1.0)));
    let first = writes(&m.on(Event::Commit))[0].0;
    m.on(Event::Set(at(2.0)));
    let second = writes(&m.on(Event::Commit))[0].0;
    m.on(Event::Leave);
    m.on(Event::Written { key: key(1), id: first });
    assert!(m.is_writing(&key(1)));
    let a = m.on(Event::WriteFailed { key: key(1), id: second, why: "full disk".into() });
    assert!(
        a.contains(&Action::Report(Report::WriteFailed { key: key(1), why: "full disk".into() }))
    );
    assert!(!m.is_writing(&key(1)));
}

#[test]
fn opening_another_render_leaves_the_first() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(1.0)));
    let a = m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    let [(write, 1.0)] = writes(&a)[..] else { panic!("{a:?}") };
    assert!(fulls(&a).is_empty(), "render 1's full picture won't show");
    assert!(uploads(&a).is_empty(), "waits for render 1's write");
    assert!(m.is_on(&key(2)) && m.closed(&[key(2)]).is_none());
    let a = m.on(Event::Written { key: key(1), id: write });
    assert_eq!(closed(&a), Some((key(1), true)));
    assert_eq!(uploads(&a).len(), 1);
    assert_eq!(m.adjusting(), Some(&key(2)));
    assert!(m.closed(&[key(1)]).is_some());
    assert!(m.on(Event::Open { key: key(2), value: at(9.0) }).is_empty(), "already open");
}

#[test]
fn opening_another_render_while_one_settles_closes_it_first() {
    // Next or previous while a full picture draws: no explicit leave.
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let write = writes(&m.on(Event::Commit))[0].0;
    let full = fulls(&m.on(Event::PreviewDrawn(tick)))[0].0;
    let a = m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    assert!(uploads(&a).is_empty() && closed(&a).is_none(), "{a:?}");
    assert!(shown(&m.on(Event::FullDrawn(full))).is_empty(), "stale");
    let a = m.on(Event::Written { key: key(1), id: write });
    assert_eq!(closed(&a), Some((key(1), true)));
    let [upload] = uploads(&a)[..] else { panic!("{a:?}") };
    m.on(Event::ReducedReady(upload));
    assert_eq!(phase(&m), Some(Phase::Ready));
    assert_eq!(m.adjusting(), Some(&key(2)));
}

#[test]
fn opening_while_leaving_closes_the_one_left_first() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(2.0)));
    let a = m.on(Event::Leave);
    let [(write, _)] = writes(&a)[..] else { panic!("{a:?}") };
    let [(full, _)] = fulls(&a)[..] else { panic!("{a:?}") };
    m.on(Event::Written { key: key(1), id: write });
    let a = m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    assert_eq!(closed(&a), Some((key(1), true)), "its full picture dropped");
    assert_eq!(uploads(&a).len(), 1);
    assert!(shown(&m.on(Event::FullDrawn(full))).is_empty(), "stale");
    assert_eq!(m.adjusting(), Some(&key(2)));
}

#[test]
fn opening_the_render_left_again_draws_it_and_isnt_closed() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(2.0)));
    let a = m.on(Event::Leave);
    let [(write, _)] = writes(&a)[..] else { panic!("{a:?}") };
    let [(full, _)] = fulls(&a)[..] else { panic!("{a:?}") };
    let a = m.on(Event::Open { key: key(1), value: at(2.0) });
    assert!(uploads(&a).is_empty(), "waits for its write");
    assert!(m.is_on(&key(1)) && m.adjusting().is_none());
    let a = m.on(Event::Written { key: key(1), id: write });
    assert!(closed(&a).is_none(), "{a:?}");
    let [upload] = uploads(&a)[..] else { panic!("{a:?}") };
    assert!(shown(&m.on(Event::FullDrawn(full))).is_empty(), "stale");
    // The screen still shows a preview: the full picture is drawn.
    let a = m.on(Event::ReducedReady(upload));
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [2.0]);
    assert_eq!(m.status().unwrap().undo, 1, "its undo kept");
}

#[test]
fn leaving_drops_an_open_waiting_on_the_one_left() {
    let mut m = ready(1, RenderAdjustments::NONE);
    m.on(Event::Set(at(1.0)));
    let a = m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    let write = writes(&a)[0].0;
    m.on(Event::Leave);
    assert!(!m.is_on(&key(2)) && m.closed(&[key(2)]).is_some());
    let a = m.on(Event::Written { key: key(1), id: write });
    assert_eq!(closed(&a), Some((key(1), true)));
    assert!(uploads(&a).is_empty(), "{a:?}");
    assert!(m.closed(&[key(1), key(2)]).is_some());
}

#[test]
fn away_frees_the_gpu_and_back_makes_the_reduced_copy_again() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let a = m.on(Event::Away);
    assert_eq!(a.first(), Some(&Action::FreeGpu));
    assert_eq!(phase(&m), Some(Phase::Away));
    // A change while away is kept and written, drawn once back.
    m.on(Event::Set(at(1.5)));
    assert_eq!(writes(&m.on(Event::Commit)).len(), 1);
    let a = m.on(Event::Back);
    let [upload] = uploads(&a)[..] else { panic!("{a:?}") };
    let a = m.on(Event::ReducedReady(upload));
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [1.5]);
    // A second away while away changes nothing.
    m.on(Event::Away);
    assert!(m.on(Event::Away).is_empty());
}

#[test]
fn away_mid_drag_draws_in_full_once_back() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    m.on(Event::Away);
    m.on(Event::Set(at(0.0)));
    let upload = uploads(&m.on(Event::Back))[0];
    assert!(shown(&m.on(Event::PreviewDrawn(tick))).is_empty());
    let a = m.on(Event::ReducedReady(upload));
    assert_eq!(fulls(&a).len(), 1, "a preview was on screen");
}

#[test]
fn a_failed_upload_or_draw_fails_and_retry_opens_again() {
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(1), value: at(0.0) }))[0];
    m.on(Event::ReducedFailed { id: upload, why: "out of memory".into() });
    assert_eq!(phase(&m), Some(Phase::Failed("out of memory".into())));
    let upload = uploads(&m.on(Event::Retry))[0];
    m.on(Event::ReducedReady(upload));
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let a = m.on(Event::DrawFailed { id: tick, why: "device lost".into() });
    assert!(a.contains(&Action::FreeGpu));
    assert_eq!(phase(&m), Some(Phase::Failed("device lost".into())));
    // Failed keeps the value; a commit still writes it.
    assert_eq!(writes(&m.on(Event::Commit)).len(), 1);
    assert!(m.on(Event::Retry).iter().any(|a| matches!(a, Action::UploadReduced(_))));
}

#[test]
fn a_changed_stored_picture_makes_the_copy_and_the_picture_again() {
    let mut m = ready(1, at(1.0));
    let a = m.on(Event::StoredChanged);
    let [upload] = uploads(&a)[..] else { panic!("{a:?}") };
    let a = m.on(Event::ReducedReady(upload));
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [1.0]);
    // An upload result from before the change is stale.
    let mut m = Machine::new();
    let old = uploads(&m.on(Event::Open { key: key(1), value: at(0.0) }))[0];
    let new = uploads(&m.on(Event::StoredChanged))[0];
    m.on(Event::ReducedReady(old));
    assert_eq!(phase(&m), Some(Phase::Opening));
    m.on(Event::ReducedReady(new));
    assert_eq!(phase(&m), Some(Phase::Ready));
}

#[test]
fn closed_events_do_nothing() {
    let mut m = Machine::new();
    for event in [
        Event::Set(at(1.0)),
        Event::Commit,
        Event::Undo,
        Event::Redo,
        Event::Retry,
        Event::Leave,
        Event::Away,
        Event::Back,
        Event::StoredChanged,
    ] {
        assert!(m.on(event.clone()).is_empty(), "{event:?}");
    }
    assert!(m.closed(&[key(1)]).is_some());
}

#[test]
fn status_is_reported_once_per_change() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let statuses =
        |a: &[Action]| a.iter().filter(|a| matches!(a, Action::Report(Report::Status(_)))).count();
    assert_eq!(statuses(&m.on(Event::Set(at(1.0)))), 1);
    assert_eq!(statuses(&m.on(Event::Set(at(1.0)))), 0, "the same value");
}

#[test]
fn a_moderate_shed_trims_the_preview_and_a_critical_one_goes_away() {
    let mut m = ready(1, RenderAdjustments::NONE);
    assert_eq!(m.on(Event::Shed(Shed::Moderate)), [Action::TrimPreview]);
    assert_eq!(phase(&m), Some(Phase::Ready), "still drawing");
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let a = m.on(Event::Shed(Shed::Critical));
    assert_eq!(a.first(), Some(&Action::FreeGpu));
    assert_eq!(phase(&m), Some(Phase::Away));
    // Away, a moderate shed has nothing to trim; the drag's value is kept.
    assert!(m.on(Event::Shed(Shed::Moderate)).is_empty());
    let upload = uploads(&m.on(Event::Back))[0];
    assert!(shown(&m.on(Event::PreviewDrawn(tick))).is_empty(), "stale");
    let a = m.on(Event::ReducedReady(upload));
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [1.0]);
}

#[test]
fn a_moderate_shed_while_opening_or_away_does_nothing() {
    let mut m = Machine::new();
    m.on(Event::Open { key: key(1), value: at(0.0) });
    assert!(m.on(Event::Shed(Shed::Moderate)).is_empty());
    assert_eq!(phase(&m), Some(Phase::Opening));
}

#[test]
fn undo_while_the_full_picture_draws_settles_on_the_undone_value() {
    let mut m = ready(1, RenderAdjustments::NONE);
    change(&mut m, 1, 1.0);
    let tick = previews(&m.on(Event::Set(at(2.0))))[0].0;
    m.on(Event::Commit);
    let [(first, 2.0)] = fulls(&m.on(Event::PreviewDrawn(tick)))[..] else { panic!() };
    // Undo before it lands: 1.0 is drawn, 2.0's picture is stale.
    let a = m.on(Event::Undo);
    let [(second, 1.0)] = fulls(&a)[..] else { panic!("{a:?}") };
    assert!(shown(&m.on(Event::FullDrawn(first))).is_empty(), "stale");
    assert_eq!(shown(&m.on(Event::FullDrawn(second))), [second]);
    assert!(fulls(&m.on(Event::Commit)).is_empty(), "settled on 1.0");
    // Redo, then undo and redo before it lands: each step draws its value.
    let [(third, 2.0)] = fulls(&m.on(Event::Redo))[..] else { panic!() };
    let [(_, 1.0)] = fulls(&m.on(Event::Undo))[..] else { panic!() };
    let [(fifth, 2.0)] = fulls(&m.on(Event::Redo))[..] else { panic!() };
    assert!(shown(&m.on(Event::FullDrawn(third))).is_empty(), "stale");
    assert_eq!(shown(&m.on(Event::FullDrawn(fifth))), [fifth]);
    assert!(fulls(&m.on(Event::Commit)).is_empty(), "settled on 2.0");
}

#[test]
fn undo_while_the_first_full_picture_draws_settles_on_the_undone_value() {
    let mut m = ready(1, RenderAdjustments::NONE);
    change(&mut m, 1, 1.0);
    // The stored picture changed: once its copy is in, 1.0 is drawn in full.
    let upload = uploads(&m.on(Event::StoredChanged))[0];
    let [(first, 1.0)] = fulls(&m.on(Event::ReducedReady(upload)))[..] else { panic!() };
    let [(second, 0.0)] = fulls(&m.on(Event::Undo))[..] else { panic!() };
    assert!(shown(&m.on(Event::FullDrawn(first))).is_empty(), "stale");
    assert_eq!(shown(&m.on(Event::FullDrawn(second))), [second]);
    assert!(fulls(&m.on(Event::Commit)).is_empty(), "settled on 0.0");
}

#[test]
fn a_full_picture_is_wanted_while_settled_on_or_left_on() {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    m.on(Event::Commit);
    let full = fulls(&m.on(Event::PreviewDrawn(tick)))[0].0;
    assert!(m.wants_full(full) && m.is_settling(full));
    m.on(Event::Set(at(2.0)));
    assert!(!m.wants_full(full), "a drag made it stale");
    let a = m.on(Event::Leave);
    let [(last, 2.0)] = fulls(&a)[..] else { panic!("{a:?}") };
    assert!(m.wants_full(last) && !m.is_settling(last), "leaving: no view on screen");
    m.on(Event::Open { key: key(2), value: RenderAdjustments::NONE });
    assert!(!m.wants_full(last), "another render opened");
}

/// Full picture of 1.0, on screen with its clipping being counted.
fn clipping() -> (Machine, RequestId) {
    let mut m = ready(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    let write = writes(&m.on(Event::Commit))[0].0;
    let full = fulls(&m.on(Event::PreviewDrawn(tick)))[0].0;
    assert_eq!(shown(&m.on(Event::PictureDrawn(full))), [full]);
    m.on(Event::Written { key: key(1), id: write });
    (m, full)
}

#[test]
fn a_picture_shows_before_its_clipping_is_counted() {
    let (mut m, full) = clipping();
    assert!(m.wants_full(full) && !m.is_settling(full));
    assert!(fulls(&m.on(Event::Commit)).is_empty(), "on screen already");
    assert_eq!(shown(&m.on(Event::Clipped(full))), [full]);
    assert!(!m.wants_full(full));
    assert!(shown(&m.on(Event::Clipped(full))).is_empty(), "once");
}

#[test]
fn a_change_undo_or_leave_ends_the_clipping_count() {
    // Back at the same value it is drawn and counted again.
    let (mut m, full) = clipping();
    let tick = previews(&m.on(Event::Set(at(2.0))))[0].0;
    assert!(!m.wants_full(full));
    assert!(shown(&m.on(Event::Clipped(full))).is_empty(), "stale");
    m.on(Event::Set(at(1.0)));
    let next = previews(&m.on(Event::PreviewDrawn(tick)))[0].0;
    m.on(Event::Commit);
    assert_eq!(fulls(&m.on(Event::PreviewDrawn(next)))[0].1, 1.0);

    let (mut m, full) = clipping();
    assert_eq!(fulls(&m.on(Event::Undo))[0].1, 0.0);
    assert!(!m.wants_full(full));

    // The screen shows the value, so nothing is drawn to leave.
    let (mut m, full) = clipping();
    let a = m.on(Event::Leave);
    assert!(fulls(&a).is_empty() && !m.wants_full(full));
    assert_eq!(closed(&a), Some((key(1), false)));
}

#[test]
fn the_overlay_turned_on_while_clipping_is_counted_previews_then_settles() {
    let (mut m, full) = clipping();
    let a = m.on(Event::ToggleClipping);
    assert_eq!(drawn_as(&a), Some(ClipView::Overlay));
    assert!(!m.wants_full(full));
    let a = m.on(Event::PreviewDrawn(previews(&a)[0].0));
    assert_eq!((full_marks(&a), fulls(&a)[0].1), (Some(true), 1.0));
}

fn clips_counted(actions: &[Action]) -> Vec<(RequestId, f64)> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::CountClipping { id, value } => Some((*id, value.adjustments.exposure)),
            _ => None,
        })
        .collect()
}

/// Once the copies are made again, the clipping of the picture on screen
/// is counted, and only that: the picture isn't drawn or shown again.
fn counts_the_clipping_again(m: &mut Machine, full: RequestId, upload: RequestId) {
    let a = m.on(Event::ReducedReady(upload));
    assert!(fulls(&a).is_empty() && counts(&a).is_empty() && shown(&a).is_empty(), "{a:?}");
    let [(clip, 1.0)] = clips_counted(&a)[..] else { panic!("{a:?}") };
    assert!(m.wants_full(clip) && !m.is_settling(clip));
    assert!(shown(&m.on(Event::Clipped(full))).is_empty(), "the first count is stale");
    assert!(shown(&m.on(Event::PictureDrawn(full))).is_empty(), "shown once");
    assert_eq!(shown(&m.on(Event::Clipped(clip))), [clip]);
    assert!(!m.wants_full(clip));
    // Counted, it is settled: a commit or another open of the copies
    // counts nothing more.
    assert!(m.on(Event::Commit).is_empty());
    m.on(Event::Away);
    let upload = uploads(&m.on(Event::Back))[0];
    let a = m.on(Event::ReducedReady(upload));
    assert!(clips_counted(&a).is_empty() && counts(&a).len() == 1, "{a:?}");
}

#[test]
fn a_clipping_count_that_fails_fails_adjust_and_counts_again_on_retry() {
    let (mut m, full) = clipping();
    m.on(Event::DrawFailed { id: full, why: "lost".into() });
    assert_eq!(phase(&m), Some(Phase::Failed("lost".into())));
    let upload = uploads(&m.on(Event::Retry))[0];
    counts_the_clipping_again(&mut m, full, upload);
    // A recount that fails fails again, and counts again on retry.
    let (mut m, full) = clipping();
    m.on(Event::DrawFailed { id: full, why: "lost".into() });
    let upload = uploads(&m.on(Event::Retry))[0];
    let clip = clips_counted(&m.on(Event::ReducedReady(upload)))[0].0;
    m.on(Event::DrawFailed { id: clip, why: "lost".into() });
    assert_eq!(phase(&m), Some(Phase::Failed("lost".into())));
    let upload = uploads(&m.on(Event::Retry))[0];
    assert_eq!(clips_counted(&m.on(Event::ReducedReady(upload))).len(), 1);
}

#[test]
fn away_while_clipping_is_counted_counts_it_once_back() {
    let (mut m, full) = clipping();
    let a = m.on(Event::Away);
    assert_eq!(a.first(), Some(&Action::FreeGpu));
    assert!(!m.wants_full(full));
    let upload = uploads(&m.on(Event::Back))[0];
    counts_the_clipping_again(&mut m, full, upload);
}

#[test]
fn a_critical_shed_while_clipping_is_counted_counts_it_once_back() {
    let (mut m, full) = clipping();
    let a = m.on(Event::Shed(Shed::Critical));
    assert_eq!(a.first(), Some(&Action::FreeGpu));
    assert_eq!(phase(&m), Some(Phase::Away));
    let upload = uploads(&m.on(Event::Back))[0];
    counts_the_clipping_again(&mut m, full, upload);
}

#[test]
fn a_change_while_away_from_a_clipping_count_draws_in_full_once_back() {
    let (mut m, _) = clipping();
    m.on(Event::Away);
    m.on(Event::Set(at(2.0)));
    m.on(Event::Commit);
    let upload = uploads(&m.on(Event::Back))[0];
    let a = m.on(Event::ReducedReady(upload));
    assert!(clips_counted(&a).is_empty(), "{a:?}");
    assert_eq!(fulls(&a).iter().map(|f| f.1).collect::<Vec<_>>(), [2.0]);
    // A changed stored picture draws in full too.
    let (mut m, _) = clipping();
    m.on(Event::Away);
    m.on(Event::StoredChanged);
    let upload = uploads(&m.on(Event::Back))[0];
    let a = m.on(Event::ReducedReady(upload));
    assert!(clips_counted(&a).is_empty() && fulls(&a).len() == 1, "{a:?}");
}

#[test]
fn a_clipping_count_once_back_ends_with_a_change() {
    let (mut m, _) = clipping();
    m.on(Event::Away);
    let upload = uploads(&m.on(Event::Back))[0];
    let clip = clips_counted(&m.on(Event::ReducedReady(upload)))[0].0;
    m.on(Event::Set(at(2.0)));
    assert!(!m.wants_full(clip));
    assert!(shown(&m.on(Event::Clipped(clip))).is_empty(), "stale");
    // With the overlay turned on while away, its marks follow the count.
    let (mut m, _) = clipping();
    m.on(Event::Away);
    m.on(Event::ToggleClipping);
    let upload = uploads(&m.on(Event::Back))[0];
    let clip = clips_counted(&m.on(Event::ReducedReady(upload)))[0].0;
    let a = m.on(Event::Clipped(clip));
    assert_eq!((shown(&a), marking(&a).len()), (vec![clip], 1));
}

fn marking(actions: &[Action]) -> Vec<RequestId> {
    actions
        .iter()
        .filter_map(|a| match a {
            Action::DrawMarks { id, .. } => Some(*id),
            _ => None,
        })
        .collect()
}

/// How the first preview drawn shows clipping.
fn drawn_as(actions: &[Action]) -> Option<ClipView> {
    actions.iter().find_map(|a| match a {
        Action::DrawPreview { clips, .. } => Some(*clips),
        _ => None,
    })
}

/// Whether the first full picture drawn finds the overlay's marks.
fn full_marks(actions: &[Action]) -> Option<bool> {
    actions.iter().find_map(|a| match a {
        Action::DrawFull { marks, .. } => Some(*marks),
        _ => None,
    })
}

fn clips(m: &Machine) -> ClipView {
    m.status().unwrap().clips
}

/// [`ready`], its histogram in.
fn idle(n: u64, value: RenderAdjustments) -> Machine {
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(n), value }))[0];
    let count = counts(&m.on(Event::ReducedReady(upload)))[0];
    m.on(Event::Counted(count));
    m
}

const ONLY_HIGHLIGHTS: ClipView = ClipView::Only { end: End::Highlights, then: Resting::Off };

#[test]
fn the_overlay_at_rest_finds_its_marks_and_takes_them_off() {
    let mut m = idle(1, at(0.5));
    let a = m.on(Event::ToggleClipping);
    let [id] = marking(&a)[..] else { panic!("{a:?}") };
    assert!(previews(&a).is_empty() && fulls(&a).is_empty() && writes(&a).is_empty(), "{a:?}");
    assert_eq!(clips(&m), ClipView::Overlay);
    assert!(m.is_marking(id));
    // Off and on again: only the latest marks show.
    assert!(m.on(Event::ToggleClipping).contains(&Action::ClearMarks));
    assert!(!m.is_marking(id));
    let [again] = marking(&m.on(Event::ToggleClipping))[..] else { panic!() };
    assert!(shown(&m.on(Event::Marked(id))).is_empty(), "stale");
    assert_eq!(shown(&m.on(Event::Marked(again))), [again]);
    let a = m.on(Event::ToggleClipping);
    assert!(a.contains(&Action::ClearMarks) && marking(&a).is_empty(), "{a:?}");
    // A failure leaves Adjust ready, the overlay on.
    let id = marking(&m.on(Event::ToggleClipping))[0];
    assert!(m.on(Event::MarkFailed(id)).is_empty());
    assert_eq!((phase(&m), clips(&m)), (Some(Phase::Ready), ClipView::Overlay));
    assert_eq!(m.status().unwrap().undo, 0, "nothing to undo");
}

#[test]
fn the_overlay_turned_on_while_the_histogram_counts_waits_for_it() {
    let mut m = Machine::new();
    let upload = uploads(&m.on(Event::Open { key: key(1), value: at(0.5) }))[0];
    let count = counts(&m.on(Event::ReducedReady(upload)))[0];
    assert!(marking(&m.on(Event::ToggleClipping)).is_empty());
    let a = m.on(Event::Counted(count));
    assert_eq!((shown(&a), marking(&a).len()), (vec![count], 1));
}

#[test]
fn the_overlay_follows_a_drag_and_its_settle() {
    let mut m = idle(1, RenderAdjustments::NONE);
    let mark = marking(&m.on(Event::ToggleClipping))[0];
    let a = m.on(Event::Set(at(1.0)));
    assert_eq!(drawn_as(&a), Some(ClipView::Overlay));
    assert!(shown(&m.on(Event::Marked(mark))).is_empty(), "stale");
    m.on(Event::PreviewDrawn(previews(&a)[0].0));
    // Off and on over a preview held still: it is drawn again each time.
    let a = m.on(Event::ToggleClipping);
    assert_eq!(drawn_as(&a), Some(ClipView::Off));
    let tick = previews(&a)[0].0;
    assert!(previews(&m.on(Event::ToggleClipping)).is_empty(), "one in flight");
    let a = m.on(Event::PreviewDrawn(tick));
    assert_eq!(drawn_as(&a), Some(ClipView::Overlay));
    m.on(Event::PreviewDrawn(previews(&a)[0].0));
    let a = m.on(Event::Commit);
    assert_eq!(full_marks(&a), Some(true));
    let a = m.on(Event::FullDrawn(fulls(&a)[0].0));
    assert!(marking(&a).is_empty(), "found with the full picture: {a:?}");
    assert_eq!(m.status().unwrap().undo, 1);
}

#[test]
fn the_overlay_turned_on_while_settling_draws_a_preview_then_settles_again() {
    let mut m = idle(1, RenderAdjustments::NONE);
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    m.on(Event::Commit);
    let a = m.on(Event::PreviewDrawn(tick));
    assert_eq!(full_marks(&a), Some(false));
    let first = fulls(&a)[0].0;
    let a = m.on(Event::ToggleClipping);
    assert_eq!(drawn_as(&a), Some(ClipView::Overlay));
    assert!(shown(&m.on(Event::FullDrawn(first))).is_empty(), "stale");
    let a = m.on(Event::PreviewDrawn(previews(&a)[0].0));
    assert_eq!((full_marks(&a), fulls(&a)[0].1), (Some(true), 1.0));
    m.on(Event::FullDrawn(fulls(&a)[0].0));
    assert_eq!(m.status().unwrap().undo, 1, "one change");
}

#[test]
fn a_clip_only_view_draws_at_once_and_ends_with_the_change() {
    let mut m = idle(1, RenderAdjustments::NONE);
    // Before the value moves.
    let a = m.on(Event::ClipOnly(Some(End::Highlights)));
    assert_eq!(drawn_as(&a), Some(ONLY_HIGHLIGHTS));
    let first = previews(&a)[0].0;
    assert!(m.on(Event::ClipOnly(Some(End::Highlights))).is_empty(), "no change");
    assert!(previews(&m.on(Event::Set(at(1.0)))).is_empty(), "one in flight");
    let a = m.on(Event::PreviewDrawn(first));
    assert_eq!((shown(&a), drawn_as(&a)), (vec![first], Some(ONLY_HIGHLIGHTS)));
    // Let go while it draws: it isn't shown, and the picture is next.
    let second = previews(&a)[0].0;
    m.on(Event::ClipOnly(None));
    let a = m.on(Event::PreviewDrawn(second));
    assert!(shown(&a).is_empty(), "{a:?}");
    assert_eq!(drawn_as(&a), Some(ClipView::Off));
    m.on(Event::PreviewDrawn(previews(&a)[0].0));
    // Held still, then pressed again: drawn with no set.
    let a = m.on(Event::ClipOnly(Some(End::Shadows)));
    m.on(Event::PreviewDrawn(previews(&a)[0].0));
    let a = m.on(Event::Commit);
    assert_eq!((clips(&m), fulls(&a).len(), writes(&a).len()), (ClipView::Off, 1, 1));
    assert_eq!(m.status().unwrap().undo, 1);
}

#[test]
fn a_clip_only_view_rests_on_the_overlay_and_needs_adjust_ready() {
    let mut m = idle(1, RenderAdjustments::NONE);
    m.on(Event::ToggleClipping);
    let a = m.on(Event::ClipOnly(Some(End::Shadows)));
    assert!(a.contains(&Action::ClearMarks), "the marks aren't over it: {a:?}");
    let tick = previews(&a)[0].0;
    m.on(Event::PreviewDrawn(tick));
    // Toggled twice under it: nothing is drawn.
    for _ in 0..2 {
        let a = m.on(Event::ToggleClipping);
        assert!(previews(&a).is_empty() && marking(&a).is_empty(), "{a:?}");
    }
    let a = m.on(Event::Undo);
    assert_eq!(drawn_as(&a), Some(ClipView::Overlay), "nothing to undo, the picture back");
    assert_eq!(clips(&m), ClipView::Overlay);

    m.on(Event::ClipOnly(Some(End::Shadows)));
    m.on(Event::Away);
    assert_eq!(clips(&m), ClipView::Overlay, "ends when Adjust isn't ready");
    m.on(Event::ClipOnly(Some(End::Shadows)));
    assert_eq!(clips(&m), ClipView::Overlay, "and doesn't start");
}

#[test]
fn the_overlay_lasts_across_renders_and_leaving_finds_no_marks() {
    let mut m = idle(1, RenderAdjustments::NONE);
    m.on(Event::ToggleClipping);
    m.on(Event::Set(at(1.0)));
    let a = m.on(Event::Leave);
    assert_eq!(full_marks(&a), Some(false));
    assert!(m.on(Event::ToggleClipping).is_empty(), "only in Adjust");
    let (write, full) = (writes(&a)[0].0, fulls(&a)[0].0);
    m.on(Event::Written { key: key(1), id: write });
    m.on(Event::FullDrawn(full));
    let upload = uploads(&m.on(Event::Open { key: key(2), value: at(0.5) }))[0];
    assert_eq!(clips(&m), ClipView::Overlay);
    let count = counts(&m.on(Event::ReducedReady(upload)))[0];
    assert_eq!(marking(&m.on(Event::Counted(count))).len(), 1);
}

/// How many times what is marked on screen is dropped.
fn drops(actions: &[Action]) -> usize {
    actions.iter().filter(|a| **a == Action::DropMarked).count()
}

/// [`idle`], the preview of a change on screen, the overlay on if
/// `overlay`.
fn previewed(overlay: bool) -> Machine {
    let mut m = idle(1, RenderAdjustments::NONE);
    if overlay {
        m.on(Event::ToggleClipping);
    }
    let tick = previews(&m.on(Event::Set(at(1.0))))[0].0;
    assert_eq!(shown(&m.on(Event::PreviewDrawn(tick))), [tick]);
    m
}

/// [`previewed`], the preview showing only what clips.
fn only_on_screen() -> Machine {
    let mut m = previewed(false);
    let tick = previews(&m.on(Event::ClipOnly(Some(End::Highlights))))[0].0;
    assert_eq!(shown(&m.on(Event::PreviewDrawn(tick))), [tick]);
    m
}

#[test]
fn nothing_marked_stays_on_screen_once_adjust_isnt_ready() {
    // The view's own marks may show before all of them are found.
    let marking_now = || {
        let mut m = idle(1, RenderAdjustments::NONE);
        m.on(Event::ToggleClipping);
        m
    };
    let at_rest = || {
        let mut m = idle(1, RenderAdjustments::NONE);
        let mark = marking(&m.on(Event::ToggleClipping))[0];
        m.on(Event::Marked(mark));
        m
    };
    let starts: [(&str, &dyn Fn() -> Machine); 4] = [
        ("only", &only_on_screen),
        ("marking", &marking_now),
        ("overlay at rest", &at_rest),
        ("overlay in a drag", &|| previewed(true)),
    ];
    let ends = [
        (Event::Away, Some(Phase::Away)),
        (Event::Shed(Shed::Critical), Some(Phase::Away)),
        (Event::StoredChanged, Some(Phase::Opening)),
        (Event::Leave, None),
        (Event::Open { key: key(2), value: at(0.0) }, None),
    ];
    for (name, start) in starts {
        for (end, to) in &ends {
            let mut m = start();
            let a = m.on(end.clone());
            assert_eq!(a.first(), Some(&Action::DropMarked), "{name}, {end:?}: {a:?}");
            assert_eq!(drops(&a), 1, "{name}, {end:?}");
            if to.is_some() {
                assert_eq!(phase(&m), *to, "{name}, {end:?}");
            }
            assert_eq!(drops(&m.on(Event::Away)), 0, "{name}, {end:?}: once");
        }
    }
    // Dropped already when the copy made again fails.
    let mut m = only_on_screen();
    let upload = uploads(&m.on(Event::StoredChanged))[0];
    let a = m.on(Event::ReducedFailed { id: upload, why: "out of memory".into() });
    assert_eq!((drops(&a), phase(&m)), (0, Some(Phase::Failed("out of memory".into()))));
}

#[test]
fn what_isnt_marked_stays_on_screen() {
    assert_eq!(drops(&previewed(false).on(Event::Away)), 0);
    let mut m = previewed(false);
    let tick = previews(&m.on(Event::Set(at(2.0))))[0].0;
    assert_eq!(drops(&m.on(Event::DrawFailed { id: tick, why: "lost".into() })), 0);
    // Its marks taken off.
    let mut m = idle(1, RenderAdjustments::NONE);
    m.on(Event::ToggleClipping);
    m.on(Event::ToggleClipping);
    assert_eq!(drops(&m.on(Event::Away)), 0);
    // The photo back after a clip-only view.
    let mut m = only_on_screen();
    let tick = previews(&m.on(Event::ClipOnly(None)))[0].0;
    m.on(Event::PreviewDrawn(tick));
    assert_eq!(drops(&m.on(Event::Away)), 0);
}

#[test]
fn a_marked_preview_goes_if_the_draw_that_replaces_it_fails() {
    let failed = |case: &str, mut m: Machine, id| {
        let a = m.on(Event::DrawFailed { id, why: "device lost".into() });
        assert_eq!((a.first(), drops(&a)), (Some(&Action::DropMarked), 1), "{case}: {a:?}");
        assert_eq!(phase(&m), Some(Phase::Failed("device lost".into())), "{case}");
        let upload = uploads(&m.on(Event::Retry))[0];
        let a = m.on(Event::ReducedReady(upload));
        assert_eq!(fulls(&a).len(), 1, "{case}: Try Again draws the picture");
    };
    let mut m = only_on_screen();
    let tick = previews(&m.on(Event::Set(at(2.0))))[0].0;
    failed("the next in the view", m, tick);

    let mut m = only_on_screen();
    let tick = previews(&m.on(Event::ClipOnly(None)))[0].0;
    failed("the photo's preview", m, tick);

    let mut m = only_on_screen();
    let late = previews(&m.on(Event::Set(at(2.0))))[0].0;
    m.on(Event::ClipOnly(None));
    let a = m.on(Event::PreviewDrawn(late));
    assert!(shown(&a).is_empty(), "of the view that ended: {a:?}");
    failed("the photo's preview, after a late tick", m, previews(&a)[0].0);

    let mut m = only_on_screen();
    let full = fulls(&m.on(Event::Commit))[0].0;
    failed("the full picture", m, full);

    let mut m = previewed(true);
    let tick = previews(&m.on(Event::ToggleClipping))[0].0;
    failed("the preview without the overlay", m, tick);
}

#[test]
fn the_view_on_screen_replaces_a_clip_only_preview_or_drops_it() {
    let mut m = only_on_screen();
    let full = fulls(&m.on(Event::Commit))[0].0;
    assert_eq!(shown(&m.on(Event::OnScreenDrawn(full))), [full]);
    assert_eq!(drops(&m.on(Event::Away)), 0, "it has no marks");
    assert!(shown(&m.on(Event::OnScreenDrawn(full))).is_empty(), "stale");

    // Failed, the preview doesn't wait for the full picture.
    let mut m = only_on_screen();
    let full = fulls(&m.on(Event::Commit))[0].0;
    assert_eq!(drops(&m.on(Event::OnScreenFailed(full))), 1);
    assert_eq!(phase(&m), Some(Phase::Ready));
    assert_eq!(shown(&m.on(Event::FullDrawn(full))), [full]);
    assert!(m.on(Event::OnScreenFailed(full)).is_empty(), "stale");

    // With the overlay still on, its preview stays until the full picture.
    for event in [Event::OnScreenDrawn, Event::OnScreenFailed] {
        let mut m = previewed(true);
        let full = fulls(&m.on(Event::Commit))[0].0;
        assert_eq!(drops(&m.on(event(full))), 0);
        assert_eq!(drops(&m.on(Event::Away)), 1);
    }

    // The first marked picture since Adjust was ready again.
    let mut m = idle(1, RenderAdjustments::NONE);
    m.on(Event::ToggleClipping);
    let upload = uploads(&m.on(Event::StoredChanged))[0];
    let full = fulls(&m.on(Event::ReducedReady(upload)))[0].0;
    m.on(Event::OnScreenDrawn(full));
    assert_eq!(drops(&m.on(Event::Away)), 1);
}
