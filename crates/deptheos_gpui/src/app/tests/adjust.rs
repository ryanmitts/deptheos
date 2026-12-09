//! Adjust: its mode, the slider panel's changes, Before, the eyedropper,
//! the flat preview and Copy and Paste Adjustments.

use deptheos_app::adjust::Slider;
use deptheos_app::adjust::machine::Phase;
use gpui::{MouseButton, Pixels, VisualTestContext, px};

use super::*;
use deptheos_app::view::Tool as AdjustTool;

/// What Adjust says: the render, ready, and its undo and redo steps.
fn seen(cx: &mut TestAppContext, app: &Entity<AppView>) -> Option<(RenderId, bool, [usize; 2])> {
    app.read_with(cx, |app, cx| {
        let adjust = app.adjust.read(cx);
        let status = adjust.status()?;
        Some((status.key.clone(), status.phase == Phase::Ready, adjust.steps()))
    })
}

fn value(cx: &mut TestAppContext, app: &Entity<AppView>, slider: Slider) -> Option<f64> {
    app.read_with(cx, |app, cx| app.adjust.read(cx).value(slider))
}

fn steps(cx: &mut TestAppContext, app: &Entity<AppView>) -> [usize; 2] {
    seen(cx, app).map_or([0, 0], |s| s.2)
}

/// A stack, then Adjust on its render by its key, ready.
fn adjusting(cx: &mut TestAppContext) -> Option<(Fixture, RenderId)> {
    let fixture = Fixture::launch(cx, 3)?;
    let (window, app) = (fixture.window, fixture.app.clone());
    cx.update(|cx| cx.bind_keys(key_bindings()));
    stack(cx, window, &app);
    let render = active(cx, &app).unwrap();
    cx.simulate_keystrokes(window, "a");
    wait_until(cx, "Adjust ready", |cx| seen(cx, &app).is_some_and(|s| s.1));
    // The first settled picture, before any change.
    wait_until(cx, "the first settle", |cx| {
        app.read_with(cx, |app, cx| {
            app.viewer
                .read(cx)
                .adjusting()
                .is_some_and(|a| a.picture == deptheos_app::view::Picture::Settled)
        })
    });
    Some((fixture, render))
}

/// Draw the window, so the panel's bounds are known.
fn drawn(cx: &mut TestAppContext, window: gpui::AnyWindowHandle) -> VisualTestContext {
    cx.update_window(window, |_, window, _| window.refresh()).unwrap();
    cx.run_until_parked();
    VisualTestContext::from_window(window, cx)
}

/// A by A, Esc leaves; the menu, the key context and both sessions follow.
#[gpui::test]
fn a_opens_adjust_and_escape_leaves(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    assert_eq!(seen(cx, &app).map(|s| s.0), Some(render));
    app.read_with(cx, |app, cx| {
        assert!(app.adjusting().is_some());
        let menu = app.menu_state(cx);
        assert!(menu.adjusting && !menu.can_undo);
    });
    assert!(drawn(cx, window).debug_bounds("adjust-histogram").is_some(), "the panel is shown");
    cx.simulate_keystrokes(window, "escape");
    wait_until(cx, "Adjust left", |cx| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().adjusting().is_none())
    });
    app.read_with(cx, |app, cx| {
        assert!(app.adjusting().is_none());
        assert!(app.viewer.read(cx).adjusting().is_none());
    });
}

/// A drag of Exposure's track sets it on every move and commits once.
#[gpui::test]
fn a_slider_drag_commits_once(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let mut vcx = drawn(cx, window);
    let row = vcx.debug_bounds("adjust-exposure").expect("Exposure's row");
    // The track: the row's bottom, from its middle rightward.
    let y = row.bottom() - px(6.0);
    let at = |f: f32| gpui::point(row.left() + row.size.width * f, y);
    vcx.simulate_mouse_down(at(0.5), MouseButton::Left, gpui::Modifiers::none());
    for f in [0.55, 0.6, 0.65, 0.7] {
        vcx.simulate_mouse_move(at(f), Some(MouseButton::Left), gpui::Modifiers::none());
    }
    vcx.simulate_mouse_up(at(0.7), MouseButton::Left, gpui::Modifiers::none());
    vcx.run_until_parked();
    wait_until(cx, "the drag committed", |cx| steps(cx, &app) == [1, 0]);
    let exposure = value(cx, &app, Slider::Exposure).unwrap();
    assert!(exposure > 0.5, "dragged right: {exposure}");
}

/// A track fills from the slider's neutral position to the thumb, either
/// way; untouched, it shows no fill.
#[gpui::test]
fn a_track_fills_from_neutral_to_the_thumb(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let panel = app.read_with(cx, |app, cx| app.adjust.read(cx).panel()).unwrap();
    let spec = Slider::Exposure.spec(&panel);
    let neutral = spec.position(Slider::Exposure.neutral(&panel)) as f32;
    assert!(neutral > 0.1 && neutral < 0.9, "Exposure's neutral is inside: {neutral}");
    // The fill's ends, as fractions of the track.
    let ends = |cx: &mut TestAppContext| {
        let mut vcx = drawn(cx, window);
        let track = vcx.debug_bounds("adjust-exposure-track").expect("the track");
        let fill = vcx.debug_bounds("adjust-exposure-fill").expect("the fill");
        let at = |x: Pixels| (x - track.left()) / track.size.width;
        (at(fill.left()), at(fill.right()))
    };
    let near = |a: f32, b: f32| (a - b).abs() < 0.02;
    let (l, r) = ends(cx);
    assert!(near(l, neutral) && near(r, neutral), "no fill: {l}..{r}");

    for (v, step) in [(1.5, 1), (-1.5, 2)] {
        act(cx, window, &app, |app, _, cx| {
            app.adjust.update(cx, |a, cx| {
                a.set(Slider::Exposure, v, cx);
                a.commit();
            })
        });
        wait_until(cx, "the value set", |cx| steps(cx, &app)[0] == step);
        let thumb = spec.position(v) as f32;
        wait_until(cx, "the fill moved", |cx| {
            let (l, r) = ends(cx);
            near(l, thumb.min(neutral)) && near(r, thumb.max(neutral))
        });
    }
}

/// → nudges the slider picked by a step, ⇧→ by ten, each one change; a
/// typed value is one change too.
#[gpui::test]
fn arrow_keys_and_a_typed_value_commit(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    act(cx, window, &app, |app, _, cx| {
        app.adjust.update(cx, |a, cx| a.select(Slider::Exposure, cx))
    });
    cx.simulate_keystrokes(window, "right");
    wait_until(cx, "a step", |cx| steps(cx, &app)[0] == 1);
    assert!((value(cx, &app, Slider::Exposure).unwrap() - 0.01).abs() < 1e-9);
    cx.simulate_keystrokes(window, "shift-right");
    wait_until(cx, "ten steps", |cx| steps(cx, &app)[0] == 2);
    assert!((value(cx, &app, Slider::Exposure).unwrap() - 0.11).abs() < 1e-9);

    // ↓ picks the next slider: Contrast after Exposure.
    cx.simulate_keystrokes(window, "down");
    let picked = app.read_with(cx, |app, cx| app.adjust.read(cx).selected());
    assert_eq!(picked, Some(Slider::Contrast.into()));

    // Click Exposure's value, type, Enter.
    click(cx, window, "adjust-exposure-value");
    let input = app.read_with(cx, |app, cx| app.adjust.read(cx).typing(Slider::Exposure).cloned());
    let input = input.expect("typing Exposure");
    act(cx, window, &app, |_, window, cx| input.update(cx, |i, cx| i.set_value("1.5", window, cx)));
    cx.simulate_keystrokes(window, "enter");
    wait_until(cx, "the typed value", |cx| steps(cx, &app)[0] == 3);
    assert_eq!(value(cx, &app, Slider::Exposure), Some(1.5));
    let typing =
        app.read_with(cx, |app, cx| app.adjust.read(cx).typing(Slider::Exposure).is_some());
    assert!(!typing, "done typing");

    // Esc drops a value being typed, and Adjust stays open.
    click(cx, window, "adjust-exposure-value");
    type_into(cx, window, &app, Slider::Exposure, "0.4");
    cx.simulate_keystrokes(window, "escape");
    cx.run_until_parked();
    assert_eq!(steps(cx, &app)[0], 3, "nothing set");
    assert_eq!(value(cx, &app, Slider::Exposure), Some(1.5));
    assert!(app.read_with(cx, |app, _| app.adjusting().is_some()));

    // Tab keeps a typed value, as Enter does.
    click(cx, window, "adjust-exposure-value");
    type_into(cx, window, &app, Slider::Exposure, "0.5");
    cx.simulate_keystrokes(window, "tab");
    wait_until(cx, "the value kept by Tab", |cx| steps(cx, &app)[0] == 4);
    assert_eq!(value(cx, &app, Slider::Exposure), Some(0.5));

    // Clicking away keeps it too: here, into Contrast's value.
    click(cx, window, "adjust-exposure-value");
    type_into(cx, window, &app, Slider::Exposure, "0.7");
    click(cx, window, "adjust-contrast-value");
    wait_until(cx, "the value kept on leaving", |cx| steps(cx, &app)[0] == 5);
    assert_eq!(value(cx, &app, Slider::Exposure), Some(0.7));
    let typing =
        app.read_with(cx, |app, cx| app.adjust.read(cx).typing(Slider::Contrast).is_some());
    assert!(typing, "typing Contrast");

    // Left as shown, a value sets nothing.
    cx.simulate_keystrokes(window, "enter");
    cx.run_until_parked();
    assert_eq!(steps(cx, &app)[0], 5, "nothing set");
}

/// Replaces the text being typed into `slider`'s value.
fn type_into(
    cx: &mut TestAppContext,
    window: gpui::AnyWindowHandle,
    app: &Entity<AppView>,
    slider: Slider,
    text: &str,
) {
    let input = app.read_with(cx, |app, cx| app.adjust.read(cx).typing(slider).cloned());
    let input = input.expect("typing");
    act(cx, window, app, |_, window, cx| input.update(cx, |i, cx| i.set_value(text, window, cx)));
}

/// A double-click on a slider's name resets it; Reset All resets every one;
/// ⌘Z and ⇧⌘Z go through Adjust's own steps.
#[gpui::test]
fn reset_reset_all_undo_and_redo(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let set = |cx: &mut TestAppContext, slider: Slider, v: f64| {
        act(cx, window, &app, |app, _, cx| {
            app.adjust.update(cx, |a, cx| {
                a.set(slider, v, cx);
                a.commit();
            })
        });
    };
    set(cx, Slider::Exposure, 1.0);
    set(cx, Slider::Contrast, 20.0);
    wait_until(cx, "two changes", |cx| steps(cx, &app)[0] == 2);

    let mut vcx = drawn(cx, window);
    let label = vcx.debug_bounds("adjust-exposure-label").expect("Exposure's name");
    vcx.simulate_event(gpui::MouseDownEvent {
        button: MouseButton::Left,
        position: label.center(),
        modifiers: gpui::Modifiers::none(),
        click_count: 2,
        first_mouse: false,
    });
    vcx.simulate_event(gpui::MouseUpEvent {
        button: MouseButton::Left,
        position: label.center(),
        modifiers: gpui::Modifiers::none(),
        click_count: 2,
    });
    wait_until(cx, "Exposure reset", |cx| value(cx, &app, Slider::Exposure) == Some(0.0));
    assert_eq!(value(cx, &app, Slider::Contrast), Some(20.0), "only Exposure");

    click(cx, window, "adjust-reset-all");
    wait_until(cx, "all reset", |cx| value(cx, &app, Slider::Contrast) == Some(0.0));
    let [undo, _] = steps(cx, &app);

    cx.simulate_keystrokes(window, "secondary-z");
    wait_until(cx, "undone", |cx| value(cx, &app, Slider::Contrast) == Some(20.0));
    assert_eq!(steps(cx, &app), [undo - 1, 1]);
    cx.simulate_keystrokes(window, "secondary-shift-z");
    wait_until(cx, "redone", |cx| value(cx, &app, Slider::Contrast) == Some(0.0));
    let menu = app.read_with(cx, |app, cx| app.menu_state(cx));
    assert_eq!(menu.undo.as_deref(), Some("Adjustment"));
    assert!(menu.can_undo && !menu.can_redo);
}

/// \ held, or the Before button held, shows the render without its
/// adjustments; let go, the adjusted one again.
#[gpui::test]
fn before_shows_while_held(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    wait_until(cx, "the picture before", |cx| {
        app.read_with(cx, |app, cx| app.viewer.read(cx).has_before())
    });
    let holding =
        |cx: &mut TestAppContext| app.read_with(cx, |app, cx| app.viewer.read(cx).holding_before());
    cx.dispatch_action(window, HoldBefore);
    assert!(holding(cx), "held");
    // The key's release.
    act(cx, window, &app, |app, _, cx| app.hold_before(false, cx));
    assert!(!holding(cx), "let go");

    let mut vcx = drawn(cx, window);
    let button = vcx.debug_bounds("adjust-before").expect("Before");
    vcx.simulate_mouse_down(button.center(), MouseButton::Left, gpui::Modifiers::none());
    assert!(holding(cx), "the button held");
    let mut vcx = VisualTestContext::from_window(window, cx);
    vcx.simulate_mouse_up(button.center(), MouseButton::Left, gpui::Modifiers::none());
    assert!(!holding(cx), "the button let go");
}

/// W picks the eyedropper; a click on the photo reaches the session, which
/// sets the white balance or says why not, and the tool goes.
#[gpui::test]
fn the_eyedropper_click_reaches_the_session(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    cx.simulate_keystrokes(window, "w");
    let tool = |cx: &mut TestAppContext| app.read_with(cx, |app, cx| app.adjust_tool(cx));
    assert_eq!(tool(cx), AdjustTool::Eyedropper);
    // Esc drops the tool first, Adjust stays.
    cx.simulate_keystrokes(window, "escape");
    assert_eq!(tool(cx), AdjustTool::Sliders);
    assert!(app.read_with(cx, |app, _| app.adjusting().is_some()));

    let notices = |cx: &mut TestAppContext| {
        cx.update_window(window, |_, window, cx| window.notifications(cx).len()).unwrap()
    };
    let before = notices(cx);
    cx.simulate_keystrokes(window, "w");
    let mut vcx = drawn(cx, window);
    let pane = app.read_with(&vcx, |app, cx| app.viewer.read(cx).pane_clips()[0]);
    vcx.simulate_click(pane.center(), gpui::Modifiers::none());
    assert_eq!(tool(cx), AdjustTool::Sliders, "one click, then back to the sliders");
    wait_until(cx, "the white balance set, or a notice why not", |cx| {
        steps(cx, &app)[0] == 1 || notices(cx) > before
    });
}

/// A tick's preview lands as one flat picture over the tiles, which stay
/// the same picture; the settled one replaces the tiles and the preview.
#[gpui::test]
fn the_preview_is_flat_and_the_settle_replaces_the_tiles(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    let tiles = |cx: &mut TestAppContext| viewer.read_with(cx, |v, _| v.primary_identity());
    let flat = |cx: &mut TestAppContext| viewer.read_with(cx, |v, _| v.flat().is_some());
    let settled = tiles(cx);
    act(cx, window, &app, |app, _, cx| {
        app.adjust.update(cx, |a, cx| a.set(Slider::Exposure, 0.5, cx))
    });
    wait_until(cx, "a preview", flat);
    assert_eq!(tiles(cx), settled, "the tiles aren't rebuilt for a tick");
    act(cx, window, &app, |app, _, cx| {
        app.adjust.update(cx, |a, cx| a.set(Slider::Exposure, 0.8, cx))
    });
    cx.run_until_parked();
    assert_eq!(tiles(cx), settled, "nor for the next");
    act(cx, window, &app, |app, _, cx| app.adjust.update(cx, |a, _| a.commit()));
    wait_until(cx, "the settle", |cx| !flat(cx) && tiles(cx) != settled);
}

/// J and either light turn the overlay on and off, with nothing to undo.
/// Its marks aren't drawn over Before, and go as Adjust is left.
#[gpui::test]
fn j_and_the_lights_toggle_the_overlay(cx: &mut TestAppContext) {
    use crate::adjust::FlatShows;
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    let on =
        |cx: &mut TestAppContext| app.read_with(cx, |app, cx| app.adjust.read(cx).clipping_shown());
    let marks = |cx: &mut TestAppContext| {
        viewer.read_with(cx, |v, _| v.flat().is_some_and(|f| f.shows == FlatShows::Marks))
    };
    cx.simulate_keystrokes(window, "j");
    wait_until(cx, "the overlay", |cx| on(cx) && marks(cx));
    act(cx, window, &app, |app, _, cx| app.hold_before(true, cx));
    assert!(!marks(cx), "not over Before");
    act(cx, window, &app, |app, _, cx| app.hold_before(false, cx));
    assert!(marks(cx));
    click(cx, window, "adjust-highlights-clipped");
    wait_until(cx, "the overlay off", |cx| !on(cx) && !marks(cx));
    click(cx, window, "adjust-shadows-clipped");
    wait_until(cx, "the overlay on again", |cx| on(cx) && marks(cx));
    assert_eq!(steps(cx, &app), [0, 0]);
    cx.simulate_keystrokes(window, "escape");
    wait_until(cx, "Adjust left", |cx| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().adjusting().is_none())
    });
    assert!(!marks(cx), "gone with Adjust");
}

/// Option during a drag of Whites shows only what clips, from its press to
/// its release or the drag's; on Contrast it does nothing. A drag whose
/// release is lost to another window ends, one change, and no ≡ menu
/// follows Option let go.
#[gpui::test]
fn option_in_a_drag_shows_only_what_clips(cx: &mut TestAppContext) {
    use deptheos_app::adjust::{ClipView, End, Resting};
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    let clips = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().status().unwrap().clips)
    };
    let highlights = ClipView::Only { end: End::Highlights, then: Resting::Off };
    let (none, alt) = (gpui::Modifiers::none(), gpui::Modifiers::alt());
    let track = |cx: &mut TestAppContext, row: &'static str, f: f32| {
        let row = drawn(cx, window).debug_bounds(row).expect("its row");
        gpui::point(row.left() + row.size.width * f, row.bottom() - px(6.0))
    };
    let press = |cx: &mut TestAppContext, at, modifiers| {
        VisualTestContext::from_window(window, cx).simulate_mouse_down(
            at,
            MouseButton::Left,
            modifiers,
        )
    };
    let release = |cx: &mut TestAppContext, at, modifiers| {
        VisualTestContext::from_window(window, cx).simulate_mouse_up(
            at,
            MouseButton::Left,
            modifiers,
        )
    };
    let modifiers = |cx: &mut TestAppContext, modifiers| {
        VisualTestContext::from_window(window, cx).simulate_modifiers_change(modifiers)
    };

    // Down, up and down again in one drag, then the drag let go first.
    let at = track(cx, "adjust-whites", 0.7);
    modifiers(cx, alt);
    assert_eq!(clips(cx), ClipView::Off, "no drag");
    modifiers(cx, none);
    press(cx, at, none);
    assert_eq!(clips(cx), ClipView::Off);
    modifiers(cx, alt);
    assert_eq!(clips(cx), highlights);
    modifiers(cx, none);
    assert_eq!(clips(cx), ClipView::Off);
    modifiers(cx, alt);
    assert_eq!(clips(cx), highlights);
    assert!(app.read_with(cx, |app, _| !app.alt_down), "Option let go opens no menu");
    release(cx, at, alt);
    assert_eq!(clips(cx), ClipView::Off);
    modifiers(cx, none);
    wait_until(cx, "one change", |cx| steps(cx, &app) == [1, 0]);

    // Pressed with Option down.
    let at = track(cx, "adjust-blacks", 0.3);
    modifiers(cx, alt);
    press(cx, at, alt);
    assert_eq!(clips(cx), ClipView::Only { end: End::Shadows, then: Resting::Off });
    release(cx, at, alt);
    let at = track(cx, "adjust-contrast", 0.7);
    press(cx, at, alt);
    assert_eq!(clips(cx), ClipView::Off, "Contrast has no such view");
    release(cx, at, alt);
    modifiers(cx, none);
    wait_until(cx, "three changes", |cx| steps(cx, &app) == [3, 0]);

    // The window loses focus mid-drag.
    let at = track(cx, "adjust-exposure", 0.7);
    press(cx, at, alt);
    assert_eq!(clips(cx), highlights);
    lose_focus(cx, window);
    assert_eq!(clips(cx), ClipView::Off);
    let store = crate::test_support::library(cx, &app);
    wait_until(cx, "the drag's write", |_| {
        store.adjustments_to_export(&render).is_ok_and(|a| a.adjustments.exposure > 0.0)
    });
    assert_eq!(steps(cx, &app), [4, 0]);
}

/// A slider's number dragged sideways sets it by its steps, ten times as
/// far with ⇧, as one change; a press that hardly moves types it. Option
/// shows only what clips. A release lost with the focus, or Adjust left,
/// ends the change too.
#[gpui::test]
fn a_number_dragged_sideways_is_one_change(cx: &mut TestAppContext) {
    use deptheos_app::adjust::{ClipView, End, Resting};
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    let number = |cx: &mut TestAppContext, id: &'static str| {
        drawn(cx, window).debug_bounds(id).expect("its value").center()
    };
    let press = |cx: &mut TestAppContext, at| {
        VisualTestContext::from_window(window, cx).simulate_mouse_down(
            at,
            MouseButton::Left,
            Modifiers::none(),
        )
    };
    let drag = |cx: &mut TestAppContext, to, modifiers| {
        VisualTestContext::from_window(window, cx).simulate_mouse_move(
            to,
            Some(MouseButton::Left),
            modifiers,
        )
    };
    let release = |cx: &mut TestAppContext, at| {
        VisualTestContext::from_window(window, cx).simulate_mouse_up(
            at,
            MouseButton::Left,
            Modifiers::none(),
        )
    };
    let typing = |cx: &mut TestAppContext, slider| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).typing(slider).is_some())
    };
    let set_to = |cx: &mut TestAppContext, slider, want: f64| {
        wait_until(cx, "the value", |cx| {
            value(cx, &app, slider).is_some_and(|v| (v - want).abs() < 1e-9)
        })
    };

    // From where the drag began: past the threshold, two points a step.
    let at = number(cx, "adjust-contrast-value");
    let by = |x: f32| point(at.x + px(x), at.y);
    press(cx, at);
    drag(cx, by(4.0), Modifiers::none());
    drag(cx, by(24.0), Modifiers::none());
    set_to(cx, Slider::Contrast, 10.0);
    drag(cx, by(24.0), Modifiers::shift());
    drag(cx, by(28.0), Modifiers::shift());
    set_to(cx, Slider::Contrast, 30.0);
    let store = crate::test_support::library(cx, &app);
    let saved = |slider: fn(&deptheos_app::Adjustments) -> f64| {
        store.adjustments_to_export(&render).map(|a| slider(&a.adjustments)).unwrap()
    };
    assert_eq!(saved(|a| a.contrast), 0.0, "nothing written until let go");
    release(cx, by(28.0));
    wait_until(cx, "its write", |_| saved(|a| a.contrast) == 30.0);
    cx.simulate_keystrokes(window, "secondary-z");
    set_to(cx, Slider::Contrast, 0.0);
    assert_eq!(steps(cx, &app), [0, 1], "one step back to where it was");
    cx.simulate_keystrokes(window, "secondary-shift-z");
    set_to(cx, Slider::Contrast, 30.0);
    assert_eq!(steps(cx, &app), [1, 0]);
    assert!(!typing(cx, Slider::Contrast), "not typed");
    drag(cx, by(90.0), Modifiers::none());
    cx.run_until_parked();
    assert_eq!(value(cx, &app, Slider::Contrast), Some(30.0), "let go");

    // A press that moves less than the threshold is a click.
    let at = number(cx, "adjust-contrast-value");
    press(cx, at);
    drag(cx, point(at.x + px(2.0), at.y), Modifiers::none());
    release(cx, point(at.x + px(2.0), at.y));
    assert!(typing(cx, Slider::Contrast));
    cx.simulate_keystrokes(window, "escape");
    assert_eq!(steps(cx, &app), [1, 0]);

    // Option's view in a scrub, which the focus ends.
    let at = number(cx, "adjust-whites-value");
    press(cx, at);
    drag(cx, point(at.x + px(4.0), at.y), Modifiers::none());
    drag(cx, point(at.x + px(24.0), at.y), Modifiers::none());
    VisualTestContext::from_window(window, cx).simulate_modifiers_change(Modifiers::alt());
    let clips = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().status().unwrap().clips)
    };
    assert_eq!(clips(cx), ClipView::Only { end: End::Highlights, then: Resting::Off });
    lose_focus(cx, window);
    assert_eq!(clips(cx), ClipView::Off);
    wait_until(cx, "its write", |_| saved(|a| a.whites) == 10.0);
    assert_eq!(steps(cx, &app), [2, 0]);
    release(cx, at);
    assert!(!typing(cx, Slider::Whites), "nothing pressed");

    // Adjust left mid-scrub keeps its value.
    let at = number(cx, "adjust-blacks-value");
    press(cx, at);
    drag(cx, point(at.x - px(4.0), at.y), Modifiers::none());
    drag(cx, point(at.x - px(24.0), at.y), Modifiers::none());
    set_to(cx, Slider::Blacks, -10.0);
    act(cx, window, &app, |app, _, cx| app.leave_adjust(cx));
    wait_until(cx, "its write", |_| saved(|a| a.blacks) == -10.0);
}

/// The window active, then another app's.
fn lose_focus(cx: &mut TestAppContext, window: gpui::AnyWindowHandle) {
    cx.update_window(window, |_, window, _| window.activate_window()).unwrap();
    cx.run_until_parked();
    VisualTestContext::from_window(window, cx).deactivate_window();
}

/// A track's drag, or a press on its thumb that hasn't moved yet, whose
/// release is lost with the focus moves nothing after it, its button up or
/// down; the next press and drag do.
#[gpui::test]
fn a_track_moves_nothing_once_the_focus_is_lost(cx: &mut TestAppContext) {
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    let none = Modifiers::none();
    let track = |cx: &mut TestAppContext, f: f32| {
        let row = drawn(cx, window).debug_bounds("adjust-contrast").expect("its row");
        point(row.left() + row.size.width * f, row.bottom() - px(6.0))
    };
    let press = |cx: &mut TestAppContext, at| {
        VisualTestContext::from_window(window, cx).simulate_mouse_down(at, MouseButton::Left, none)
    };
    let move_to = |cx: &mut TestAppContext, f: f32, button: Option<MouseButton>| {
        let at = track(cx, f);
        VisualTestContext::from_window(window, cx).simulate_mouse_move(at, button, none);
        at
    };
    let release = |cx: &mut TestAppContext, at| {
        VisualTestContext::from_window(window, cx).simulate_mouse_up(at, MouseButton::Left, none)
    };
    let held = Some(MouseButton::Left);
    let now = |cx: &mut TestAppContext| {
        cx.run_until_parked();
        app.read_with(cx, |app, cx| {
            let adjust = app.adjust.read(cx);
            assert_eq!(adjust.dragging(), None);
            let status = adjust.session().status().unwrap();
            (status.value.adjustments.contrast, status.undo)
        })
    };
    let store = crate::test_support::library(cx, &app);
    let saved = || store.adjustments_to_export(&render).unwrap().adjustments.contrast;

    // A drag.
    let at = track(cx, 0.6);
    press(cx, at);
    move_to(cx, 0.7, held);
    move_to(cx, 0.8, held);
    let dragging = app.read_with(cx, |app, cx| app.adjust.read(cx).dragging());
    assert_eq!(dragging, Some(Slider::Contrast));
    lose_focus(cx, window);
    let (value, undo) = now(cx);
    assert!(value > 0.0 && undo == 1, "{value}, {undo}");
    wait_until(cx, "its write", |_| saved() == value);
    for button in [held, None] {
        move_to(cx, 0.2, button);
        move_to(cx, 0.3, button);
        assert_eq!(now(cx), (value, 1), "{button:?}");
    }

    // The next press and drag, as one change.
    let at = track(cx, 0.6);
    press(cx, at);
    move_to(cx, 0.3, held);
    let at = move_to(cx, 0.2, held);
    release(cx, at);
    let (value, undo) = now(cx);
    assert!(value < 0.0 && undo == 2, "{value}, {undo}");
    wait_until(cx, "its write", |_| saved() == value);

    // A press on the thumb, which sends nothing until it moves. The drag
    // before put it under the pointer.
    wait_until(cx, "its value", |cx| self::value(cx, &app, Slider::Contrast) == Some(value));
    let at = track(cx, 0.2);
    press(cx, at);
    assert_eq!(now(cx), (value, 2), "on the thumb");
    lose_focus(cx, window);
    for button in [held, None] {
        move_to(cx, 0.7, button);
        move_to(cx, 0.8, button);
        assert_eq!(now(cx), (value, 2), "{button:?}");
    }
    let at = track(cx, 0.2);
    press(cx, at);
    move_to(cx, 0.5, held);
    let at = move_to(cx, 0.8, held);
    release(cx, at);
    let (value, undo) = now(cx);
    assert!(value > 0.0 && undo == 3, "{value}, {undo}");
}

/// A clip-only preview goes as Adjust is no longer ready, and the settled
/// tiles show, not drawn again; so do the overlay's marks.
#[gpui::test]
fn nothing_marked_stays_once_adjust_isnt_ready(cx: &mut TestAppContext) {
    use deptheos_app::adjust::End;
    use deptheos_app::adjust::machine::Phase;
    use deptheos_app::view::Picture;
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    let flat = |cx: &mut TestAppContext| viewer.read_with(cx, |v, _| v.flat().is_some());
    let tiles = |cx: &mut TestAppContext| viewer.read_with(cx, |v, _| v.primary_identity());
    let phase = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).status().map(|s| s.phase.clone()))
    };
    let settled = tiles(cx);
    let away = |cx: &mut TestAppContext| {
        act(cx, window, &app, |app, _, cx| app.adjust.read(cx).session().away());
        wait_until(cx, "away", |cx| phase(cx) == Some(Phase::Away));
        assert!(!flat(cx), "dropped before the app hears it is away");
        let shows = viewer.read_with(cx, |v, _| v.adjusting().unwrap().picture);
        assert_eq!((shows, tiles(cx)), (Picture::Settled, settled));
    };

    // From rest, so the only preview is the view's.
    act(cx, window, &app, |app, _, cx| {
        app.adjust.read(cx).session().clip_only(Some(End::Highlights))
    });
    wait_until(cx, "a clip-only preview", flat);
    away(cx);

    // Back, its full picture drawn; then the overlay's marks.
    act(cx, window, &app, |app, _, cx| app.adjust.read(cx).session().back());
    wait_until(cx, "the settle", |cx| tiles(cx) != settled && !flat(cx));
    let settled = tiles(cx);
    cx.simulate_keystrokes(window, "j");
    wait_until(cx, "the marks", flat);
    act(cx, window, &app, |app, _, cx| app.adjust.read(cx).session().away());
    wait_until(cx, "away", |cx| phase(cx) == Some(Phase::Away));
    assert!(!flat(cx));
    assert_eq!(tiles(cx), settled);
}

/// Copy Adjustments on one render and Paste Adjustments on another, in
/// Adjust and outside it.
#[gpui::test]
fn copy_and_paste_between_renders(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, first)) = adjusting(cx) else { return };
    act(cx, window, &app, |app, _, cx| {
        app.adjust.update(cx, |a, cx| {
            a.set(Slider::Exposure, 1.25, cx);
            a.commit();
        })
    });
    wait_until(cx, "set", |cx| steps(cx, &app)[0] == 1);
    cx.simulate_keystrokes(window, "secondary-shift-c");
    assert!(cx.update(|cx| crate::adjust::copied(cx)).is_some_and(|a| a.exposure == 1.25));
    cx.simulate_keystrokes(window, "escape");
    wait_until(cx, "Adjust left", |cx| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().adjusting().is_none())
    });

    // A second render, pasted onto outside Adjust.
    exclude_first(cx, &app);
    stack(cx, window, &app);
    let second = active(cx, &app).unwrap();
    assert_ne!(second, first);
    cx.simulate_keystrokes(window, "secondary-shift-v");
    let store = crate::test_support::library(cx, &app);
    wait_until(cx, "pasted", |_| {
        store.adjustments_to_export(&second).is_ok_and(|a| a.adjustments.exposure == 1.25)
    });

    // In Adjust: onto the render open, as one change.
    cx.simulate_keystrokes(window, "a");
    wait_until(cx, "Adjust ready", |cx| seen(cx, &app).is_some_and(|s| s.0 == second && s.1));
    assert_eq!(value(cx, &app, Slider::Exposure), Some(1.25), "opened on what was pasted");
    act(cx, window, &app, |app, _, cx| {
        app.adjust.update(cx, |a, cx| {
            a.set(Slider::Exposure, 0.0, cx);
            a.commit();
        })
    });
    wait_until(cx, "set", |cx| value(cx, &app, Slider::Exposure) == Some(0.0));
    cx.simulate_keystrokes(window, "secondary-shift-v");
    wait_until(cx, "pasted in Adjust", |cx| value(cx, &app, Slider::Exposure) == Some(1.25));
}

/// C opens the crop tool over the picture uncropped; a corner drag sets
/// the crop as it moves and commits once on release, of the aspect's
/// shape; ⌘] turns and X swaps the shape, one change each; Esc puts the
/// reframe back as the tool opened on it, and Return keeps a crop.
#[gpui::test]
fn the_crop_tool_drags_turns_and_cancels(cx: &mut TestAppContext) {
    use deptheos_app::adjust::crop::Aspect;
    use deptheos_app::reframe::{Reframe, Turn};
    use deptheos_app::view::Pane;
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let reframe = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).status().unwrap().value.reframe)
    };
    let tool = |cx: &mut TestAppContext| app.read_with(cx, |app, cx| app.adjust_tool(cx));
    cx.simulate_keystrokes(window, "c");
    assert_eq!(tool(cx), AdjustTool::Crop { opened: Reframe::NONE, aspect: Aspect::Original });
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    assert_eq!(viewer.read_with(cx, |v, _| v.pane()), Pane::Crop);

    // The bottom right corner, dragged up and left.
    let mut vcx = drawn(cx, window);
    let (_, rect) = *viewer.read_with(&vcx, |v, _| v.pane_rects()).last().unwrap();
    let corner = point(rect.right() - px(1.0), rect.bottom() - px(1.0));
    let to = point(corner.x - rect.size.width / 3.0, corner.y - px(5.0));
    vcx.simulate_mouse_down(corner, MouseButton::Left, Modifiers::none());
    vcx.simulate_mouse_move(to, Some(MouseButton::Left), Modifiers::none());
    vcx.simulate_mouse_up(to, MouseButton::Left, Modifiers::none());
    wait_until(cx, "the crop committed", |cx| steps(cx, &app)[0] == 1);
    let cropped = reframe(cx);
    let crop = cropped.crop.expect("a crop");
    let (w, h) = app.read_with(cx, |app, cx| {
        let p = app.viewer.read(cx).picture().unwrap();
        (p.width, p.height)
    });
    let (cw, ch) = (f64::from(crop.width), f64::from(crop.height));
    assert!((cw / ch - f64::from(w) / f64::from(h)).abs() < 0.05, "the picture's shape: {crop:?}");
    assert_eq!((crop.x, crop.y), (0, 0), "anchored at the opposite corner");

    // ⌘] turns a quarter, one change.
    cx.simulate_keystrokes(window, "secondary-]");
    wait_until(cx, "the turn", |cx| steps(cx, &app)[0] == 2);
    assert_eq!(reframe(cx), Reframe { turn: Turn::Quarter, ..cropped });

    // Esc: back to no reframe, as the tool opened, one more change.
    cx.simulate_keystrokes(window, "escape");
    wait_until(cx, "the reframe put back", |cx| steps(cx, &app)[0] == 3);
    assert_eq!(reframe(cx), Reframe::NONE);
    assert_eq!(tool(cx), AdjustTool::Sliders);
    assert!(app.read_with(cx, |app, _| app.adjusting().is_some()), "Adjust stays");
    assert_eq!(viewer.read_with(cx, |v, _| v.pane()), Pane::Result);

    // An aspect picked shapes the crop; Return keeps it.
    cx.simulate_keystrokes(window, "c");
    app.update(cx, |app, cx| app.set_aspect(Aspect::Ratio(1, 1), cx));
    wait_until(cx, "the square", |cx| steps(cx, &app)[0] == 4);
    let square = reframe(cx).crop.expect("a square crop");
    assert!(square.width.abs_diff(square.height) <= 1, "{square:?}");
    cx.simulate_keystrokes(window, "x");
    assert_eq!(steps(cx, &app)[0], 4, "a square turned is the same square");
    cx.simulate_keystrokes(window, "enter");
    assert_eq!(tool(cx), AdjustTool::Sliders);
    assert_eq!(reframe(cx).crop, Some(square));
}

/// O picks the next guide, remembered, only in the crop tool; a ratio typed
/// shapes the crop on Return, and one Crop can't take stays to be typed
/// again and sets nothing.
#[gpui::test]
fn the_crop_tool_cycles_guides_and_takes_a_typed_ratio(cx: &mut TestAppContext) {
    use deptheos_app::adjust::crop::{Aspect, Guide};
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let guide = |cx: &mut TestAppContext| cx.update(|cx| crate::prefs::prefs(cx).crop.guide);
    cx.simulate_keystrokes(window, "o");
    assert_eq!(guide(cx), Guide::Thirds, "not outside the crop tool");
    cx.simulate_keystrokes(window, "c");
    for want in [Guide::Grid, Guide::Golden, Guide::Diagonal, Guide::Thirds] {
        cx.simulate_keystrokes(window, "o");
        assert_eq!(guide(cx), want);
        drawn(cx, window);
    }

    let aspect = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| match app.adjust_tool(cx) {
            AdjustTool::Crop { aspect, .. } => Some(aspect),
            _ => None,
        })
    };
    let typing = |cx: &mut TestAppContext| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).typing_ratio().is_some())
    };
    let start = |cx: &mut TestAppContext| {
        let adjust = app.read_with(cx, |app, _| app.adjust.clone());
        cx.update_window(window, |_, window, cx| {
            adjust.update(cx, |a, cx| a.start_typing_ratio(window, cx))
        })
        .unwrap();
        drawn(cx, window);
    };
    start(cx);
    cx.simulate_input(window, "0:1");
    cx.simulate_keystrokes(window, "enter");
    assert!(typing(cx), "typed again");
    assert_eq!((aspect(cx), steps(cx, &app)[0]), (Some(Aspect::Original), 0));
    cx.simulate_keystrokes(window, "escape");
    assert!(!typing(cx), "dropped");
    assert_eq!(aspect(cx), Some(Aspect::Original), "the crop tool stays");

    start(cx);
    cx.simulate_input(window, "2.5:1");
    cx.simulate_keystrokes(window, "enter");
    wait_until(cx, "the typed ratio", |cx| steps(cx, &app)[0] == 1);
    assert!(!typing(cx));
    assert_eq!(aspect(cx), Some(Aspect::Custom(2500, 1000)));
    cx.simulate_keystrokes(window, "x");
    assert_eq!(aspect(cx), Some(Aspect::Custom(1000, 2500)));
}

/// The reframe now and its undo steps, from the session itself.
fn reframed(cx: &mut TestAppContext, app: &Entity<AppView>) -> (deptheos_app::Reframe, usize) {
    cx.run_until_parked();
    app.read_with(cx, |app, cx| {
        let status = app.adjust.read(cx).session().status().unwrap();
        (status.value.reframe, status.undo)
    })
}

/// A crop around the middle, so there is picture outside it, and the crop
/// tool open on it.
fn cropping(cx: &mut TestAppContext, window: gpui::AnyWindowHandle, app: &Entity<AppView>) {
    use deptheos_app::reframe::{Rect, Reframe};
    act(cx, window, app, |app, _, cx| {
        let picture = app.viewer.read(cx).picture().unwrap();
        let (width, height) = (picture.width / 2, picture.height / 2);
        let crop = Rect { x: width / 2, y: height / 2, width, height };
        let adjust = app.adjust.read(cx);
        adjust.set_reframe(Reframe { crop: Some(crop), ..Reframe::NONE });
        adjust.commit();
    });
    wait_until(cx, "the crop", |cx| steps(cx, app)[0] == 1);
    cx.simulate_keystrokes(window, "c");
    cx.run_until_parked();
}

/// The angle's row, only in the crop tool: typed with a comma and a minus
/// sign to a hundredth, nudged, scrubbed and reset, each one change, and
/// no adjustment; Esc puts the angle back and Reset Crop clears it.
#[gpui::test]
fn the_angle_row_straightens(cx: &mut TestAppContext) {
    use crate::adjust::Control;
    use deptheos_app::Reframe;
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    assert!(drawn(cx, window).debug_bounds("adjust-angle").is_none(), "not among the sliders");
    cropping(cx, window, &app);
    let opened = reframed(cx, &app).0;
    let angle = |cx: &mut TestAppContext| {
        let (reframe, undo) = reframed(cx, &app);
        (reframe.shown_angle(), undo)
    };

    let value = drawn(cx, window).debug_bounds("adjust-angle-value").expect("its value").center();
    click(cx, window, "adjust-angle-value");
    let typed = app.read_with(cx, |app, cx| app.adjust.read(cx).typing(Control::Angle).cloned());
    let input = typed.expect("typing the angle");
    act(cx, window, &app, |_, window, cx| {
        input.update(cx, |i, cx| i.set_value("\u{2212}1,25", window, cx))
    });
    cx.simulate_keystrokes(window, "enter");
    assert_eq!(angle(cx), (-1.25, 2));
    wait_until(cx, "its status", |cx| steps(cx, &app)[0] == 2);
    cx.simulate_keystrokes(window, "right");
    let (nudged, undo) = angle(cx);
    assert!((nudged + 1.15).abs() < 1e-9 && undo == 3, "a tenth: {nudged}, {undo}");

    let mut vcx = drawn(cx, window);
    vcx.simulate_mouse_down(value, MouseButton::Left, Modifiers::none());
    for by in [4.0, 24.0, 44.0] {
        let to = point(value.x + px(by), value.y);
        vcx.simulate_mouse_move(to, Some(MouseButton::Left), Modifiers::none());
    }
    vcx.simulate_mouse_up(value, MouseButton::Left, Modifiers::none());
    let (scrubbed, undo) = angle(cx);
    assert!(scrubbed > nudged && undo == 4, "{scrubbed}, {undo}");

    act(cx, window, &app, |app, _, cx| app.with_adjust(cx, |a, _| a.reset_all()));
    assert_eq!(angle(cx).0, scrubbed, "no adjustment");
    act(cx, window, &app, |app, _, cx| app.with_adjust(cx, |a, cx| a.reset(Control::Angle, cx)));
    assert_eq!(angle(cx), (0.0, 5));

    // Esc while the value is still on its way to the window.
    act(cx, window, &app, |app, _, cx| {
        app.with_adjust(cx, |a, cx| a.set(Control::Angle, 8.0, cx));
        assert!(app.cancel_crop(cx));
    });
    assert_eq!(reframed(cx, &app).0, opened);
    act(cx, window, &app, |app, _, cx| app.with_adjust(cx, |a, cx| a.set(Control::Angle, 8.0, cx)));
    assert_eq!(angle(cx).0, 0.0, "only in the crop tool");
    assert!(drawn(cx, window).debug_bounds("adjust-angle").is_none());

    // Done keeps an angle being typed; Reset Crop clears it.
    cx.simulate_keystrokes(window, "c");
    act(cx, window, &app, |app, window, cx| {
        app.adjust.update(cx, |a, cx| a.start_typing(Control::Angle, window, cx));
        let input = app.adjust.read(cx).typing(Control::Angle).cloned().unwrap();
        input.update(cx, |i, cx| i.set_value("3", window, cx));
        app.crop_done(cx);
    });
    assert_eq!(angle(cx).0, 3.0);
    act(cx, window, &app, |app, _, cx| {
        app.toggle_crop(cx);
        app.reset_crop(cx);
    });
    assert_eq!(reframed(cx, &app).0, Reframe::NONE);
}

/// A drag outside the crop turns the picture as one change; with the focus
/// lost in it, or in a drag of the angle's track, it ends once and later
/// moves do nothing.
#[gpui::test]
fn turning_is_one_change_and_ends_with_the_focus(cx: &mut TestAppContext) {
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    cropping(cx, window, &app);
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    let none = Modifiers::none();
    let held = Some(MouseButton::Left);
    let (clip, _) = *viewer.read_with(&drawn(cx, window), |v, _| v.pane_rects()).last().unwrap();
    // Beside the crop, at the pane's right: down there is clockwise.
    let at = |down: f32| point(clip.right() - px(30.0), clip.center().y + px(down));
    let turn = |cx: &mut TestAppContext| {
        let mut vcx = drawn(cx, window);
        vcx.simulate_mouse_down(at(0.0), MouseButton::Left, none);
        for down in [5.0, 15.0, 25.0] {
            vcx.simulate_mouse_move(at(down), held, none);
        }
    };
    turn(cx);
    VisualTestContext::from_window(window, cx).simulate_mouse_up(at(25.0), MouseButton::Left, none);
    let (turned, undo) = reframed(cx, &app);
    assert!(turned.shown_angle() > 1.0 && undo == 2, "{turned:?}, {undo}");
    cx.simulate_keystrokes(window, "secondary-z");
    assert_eq!(reframed(cx, &app).0.angle, 0.0, "one step back");
    cx.simulate_keystrokes(window, "secondary-shift-z");
    assert_eq!(reframed(cx, &app), (turned, 2));

    let still = |cx: &mut TestAppContext, undo, at: &dyn Fn(f32) -> gpui::Point<Pixels>| {
        lose_focus(cx, window);
        let ended = reframed(cx, &app);
        assert_eq!(ended.1, undo);
        for (button, down) in [(held, 40.0), (held, 60.0), (None, 80.0)] {
            VisualTestContext::from_window(window, cx).simulate_mouse_move(at(down), button, none);
            assert_eq!(reframed(cx, &app), ended, "{button:?}");
        }
        VisualTestContext::from_window(window, cx).simulate_mouse_up(
            at(80.0),
            MouseButton::Left,
            none,
        );
        assert_eq!(reframed(cx, &app), ended);
    };
    turn(cx);
    still(cx, 3, &at);

    let row = drawn(cx, window).debug_bounds("adjust-angle").expect("its row");
    let on_track =
        |across: f32| point(row.left() + row.size.width * 0.5 + px(across), row.bottom() - px(6.0));
    let mut vcx = VisualTestContext::from_window(window, cx);
    vcx.simulate_mouse_down(on_track(0.0), MouseButton::Left, none);
    vcx.simulate_mouse_move(on_track(10.0), held, none);
    vcx.simulate_mouse_move(on_track(20.0), held, none);
    still(cx, 4, &on_track);
}

/// Esc in the drag, or after one that came back to where it began, puts
/// the reframe back with no change left going on or to undo.
#[gpui::test]
fn escape_mid_turn_puts_the_angle_back(cx: &mut TestAppContext) {
    use crate::adjust::Control;
    use gpui::{Modifiers, point};
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    cropping(cx, window, &app);
    let opened = reframed(cx, &app);
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    let mut vcx = drawn(cx, window);
    let (clip, _) = *viewer.read_with(&vcx, |v, _| v.pane_rects()).last().unwrap();
    let at = |down: f32| point(clip.right() - px(30.0), clip.center().y + px(down));
    let held = Some(MouseButton::Left);
    vcx.simulate_mouse_down(at(0.0), MouseButton::Left, Modifiers::none());
    for down in [5.0, 25.0] {
        vcx.simulate_mouse_move(at(down), held, Modifiers::none());
    }
    assert!(reframed(cx, &app).0.angle != 0.0);
    cx.simulate_keystrokes(window, "escape");
    assert_eq!(reframed(cx, &app), opened);
    let mut vcx = VisualTestContext::from_window(window, cx);
    vcx.simulate_mouse_move(at(60.0), held, Modifiers::none());
    vcx.simulate_mouse_up(at(60.0), MouseButton::Left, Modifiers::none());
    assert_eq!(reframed(cx, &app), opened);

    cx.simulate_keystrokes(window, "c");
    act(cx, window, &app, |app, _, cx| {
        app.with_adjust(cx, |a, cx| {
            a.set(Control::Angle, 4.0, cx);
            a.set(Control::Angle, 0.0, cx);
        });
        assert!(app.cancel_crop(cx));
    });
    assert_eq!(reframed(cx, &app), opened);
    wait_until(cx, "the full picture again", |cx| {
        viewer.read_with(cx, |v, _| {
            v.flat().is_none()
                && v.adjusting().is_some_and(|a| a.picture == deptheos_app::view::Picture::Settled)
        })
    });
}

/// Away in a change of angle, marked: the older full picture shows again,
/// placed by the angle it was drawn at, with its crop's center where the
/// value's is, and pointers on the pixels it shows.
#[gpui::test]
fn away_mid_turn_the_older_picture_is_placed_by_its_angle(cx: &mut TestAppContext) {
    use crate::adjust::Control;
    use deptheos_app::view::Pane;
    use deptheos_app::view::framing::Framing;
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    cropping(cx, window, &app);
    cx.simulate_keystrokes(window, "j");
    let tiles = viewer.read_with(cx, |v, _| v.primary_identity());
    act(cx, window, &app, |app, _, cx| {
        app.with_adjust(cx, |a, cx| {
            a.set(Control::Angle, 5.0, cx);
            a.commit();
        })
    });
    let drawn_at = |cx: &mut TestAppContext| viewer.read_with(cx, |v, _| v.drawn_at());
    wait_until(cx, "the picture straightened", |cx| {
        drawn(cx, window);
        drawn_at(cx).0 == 5.0 && viewer.read_with(cx, |v, _| v.primary_identity() != tiles)
    });
    let old = reframed(cx, &app).0;
    act(cx, window, &app, |app, _, cx| {
        app.with_adjust(cx, |a, cx| a.set(Control::Angle, 12.0, cx))
    });
    wait_until(cx, "its preview", |cx| drawn_at(cx).1 == Some(12.0));
    act(cx, window, &app, |app, _, cx| app.adjust.read(cx).session().away());
    wait_until(cx, "away", |cx| {
        app.read_with(cx, |app, cx| {
            app.adjust.read(cx).status().is_some_and(|s| s.phase == Phase::Away)
        })
    });
    assert_eq!(drawn_at(cx), (5.0, None), "the older picture, no preview");

    for pane in [Pane::Crop, Pane::Result] {
        if pane == Pane::Result {
            act(cx, window, &app, |app, _, cx| app.crop_done(cx));
        }
        let vcx = drawn(cx, window);
        let now = reframed(cx, &app).0;
        assert_eq!((now.shown_angle(), old.shown_angle()), (12.0, 5.0));
        viewer.read_with(&vcx, |v, _| {
            assert_eq!(v.pane(), pane);
            let picture = v.picture().unwrap();
            let held = Framing::of(picture, old, Pane::Crop).held();
            assert_eq!(v.image_shown(), (held.size().width, held.size().height));
            let (_, rect) = *v.pane_rects().last().unwrap();
            let per = f32::from(rect.size.width) / held.size().width as f32;
            // The value's crop's center, where it is drawn.
            let (w, framing) = {
                let f = Framing::of(picture, now, Pane::Crop);
                (f.window().unwrap(), f)
            };
            let on = framing.offset_on(5.0);
            let center = (
                f64::from(w.x) + f64::from(w.width) / 2.0 + on.0,
                f64::from(w.y) + f64::from(w.height) / 2.0 + on.1,
            );
            for (dx, dy) in [(0.3, 0.2), (30.3, -20.2)] {
                let p = (center.0 + dx, center.1 + dy);
                let at = gpui::point(
                    rect.origin.x + px(p.0 as f32 * per),
                    rect.origin.y + px(p.1 as f32 * per),
                );
                let seen = held.to_stored(p);
                let got = v.pixel_under(at).expect("on the picture");
                let off = (f64::from(got.0) + 0.5 - seen.0).abs();
                let off = off.max((f64::from(got.1) + 0.5 - seen.1).abs());
                assert!(off < 0.51, "{pane:?}: {got:?}, not at {seen:?}");
            }
        });
    }
}

/// A compare with a frame shows a straightened result level, turned and
/// flipped, its crop marked; leaving it shows the result straightened.
#[gpui::test]
fn a_compare_shows_a_straightened_result_level(cx: &mut TestAppContext) {
    use crate::adjust::Control;
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    let viewer = app.read_with(cx, |app, _| app.viewer.clone());
    cropping(cx, window, &app);
    act(cx, window, &app, |app, _, cx| {
        app.with_adjust(cx, |a, cx| {
            a.set(Control::Angle, 9.0, cx);
            a.commit();
        });
        app.crop_done(cx);
        app.leave_adjust(cx);
    });
    let shown = |cx: &mut TestAppContext| {
        drawn(cx, window);
        viewer.read_with(cx, |v, _| (v.shows_level(), v.drawn_at().0, v.image_shown()))
    };
    wait_until(cx, "the result straightened", |cx| shown(cx).1 == 9.0);
    assert!(viewer.read_with(cx, |v, _| v.crop_window()).is_some());

    act(cx, window, &app, |app, window, cx| app.set_view(Look::SideBySide, window, cx));
    wait_until(cx, "the compare, level", |cx| {
        shown(cx).0 && viewer.read_with(cx, |v, _| v.pane_rects().len()) == 2
    });
    let picture = viewer.read_with(cx, |v, _| v.picture()).unwrap();
    assert_eq!(shown(cx), (true, 0.0, (picture.width, picture.height)));
    viewer.read_with(cx, |v, _| {
        assert!(v.crop_marked() && v.crop_window().is_none());
        assert!(v.shown_labels().is_some(), "both panes labeled");
    });

    act(cx, window, &app, |app, window, cx| app.set_view(Look::Result, window, cx));
    wait_until(cx, "the result again", |cx| {
        let (level, angle, _) = shown(cx);
        !level && angle == 9.0
    });
    assert!(viewer.read_with(cx, |v, _| v.crop_window()).is_some());
}

/// Adjust left for good: the window's mode, the viewer and the session.
fn left(cx: &mut TestAppContext, app: &Entity<AppView>) {
    app.read_with(cx, |app, cx| {
        assert!(app.adjusting().is_none() && !app.is_retouching(), "the window is viewing");
        assert!(app.viewer.read(cx).adjusting().is_none());
    });
    wait_until(cx, "Adjust left", |cx| {
        app.read_with(cx, |app, cx| app.adjust.read(cx).session().adjusting().is_none())
    });
}

/// The Library shown with Adjust open: Adjust is left, and a render opened
/// after is only viewed.
#[gpui::test]
fn the_library_leaves_adjust(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    act(cx, window, &app, |app, window, cx| app.set_screen(Screen::Library, window, cx));
    left(cx, &app);
    act(cx, window, &app, |app, window, cx| app.set_screen(Screen::Stacking, window, cx));
    open_render(cx, window, &app, &render);
    app.read_with(cx, |app, _| assert!(app.adjusting().is_none()));
}

/// A stack started with Adjust open: Adjust is left, a change in progress
/// committed.
#[gpui::test]
fn a_stack_started_leaves_adjust(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    app.update(cx, |app, cx| app.adjust.update(cx, |a, cx| a.set(Slider::Exposure, 0.5, cx)));
    exclude_first(cx, &app);
    stack(cx, window, &app);
    left(cx, &app);
    // The change was written with the leave: the render opens under it.
    open_render(cx, window, &app, &render);
    cx.simulate_keystrokes(window, "a");
    wait_until(cx, "Adjust ready", |cx| seen(cx, &app).is_some_and(|s| s.1));
    assert_eq!(value(cx, &app, Slider::Exposure), Some(0.5));
}

/// The render adjusted is deleted: Adjust is left.
#[gpui::test]
fn deleting_the_adjusted_render_leaves_adjust(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, render)) = adjusting(cx) else { return };
    act(cx, window, &app, |app, window, cx| {
        app.renders.update(cx, |r, cx| r.delete(vec![render.clone()], window, cx))
    });
    wait_until(cx, "the delete", |cx| {
        app.read_with(cx, |app, cx| app.renders.read(cx).renders().is_empty())
    });
    left(cx, &app);
}

/// Adjust's view bar shows Before, Clipping and Crop instead of Stacking's
/// compare/rail controls, disables non-applicable View menu entries, and shows
/// the on-photo Before HUD badge while Before is held.
#[gpui::test]
fn adjust_view_bar_menus_and_before_badge(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    wait_until(cx, "the picture before", |cx| {
        app.read_with(cx, |app, cx| app.viewer.read(cx).has_before())
    });
    let mut vcx = drawn(cx, window);
    for present in ["view-bar-before", "view-bar-clipping", "view-bar-crop"] {
        assert!(vcx.debug_bounds(present).is_some(), "{present} is in Adjust's view bar");
    }
    for absent in ["focus-rail", "view-compare", "contribution", "depth-map"] {
        assert!(vcx.debug_bounds(absent).is_none(), "{absent} is hidden in Adjust's view bar");
    }
    assert!(vcx.debug_bounds("adjust-before-badge").is_none(), "no badge until held");
    app.read_with(cx, |app, cx| {
        let menu = app.menu_state(cx);
        assert!(menu.adjusting);
        assert!(!menu.comparing && menu.layout.is_none() && menu.map.is_none());
        assert!(menu.contribution.is_none());
    });

    act(cx, window, &app, |app, _, cx| app.hold_before(true, cx));
    assert!(drawn(cx, window).debug_bounds("adjust-before-badge").is_some(), "Before HUD badge");
    act(cx, window, &app, |app, _, cx| app.hold_before(false, cx));
    assert!(drawn(cx, window).debug_bounds("adjust-before-badge").is_none(), "badge cleared");
}

/// Collapsible Adjust groups expand on click, show a per-group Reset button
/// when edited, and reset all sliders in the group in one undoable step.
#[gpui::test]
fn adjust_group_disclosure_and_group_reset(cx: &mut TestAppContext) {
    let Some((Fixture { dir: _dir, window, app, .. }, _)) = adjusting(cx) else { return };
    cx.simulate_window_resize(window, gpui::size(px(1440.0), px(1400.0)));
    cx.run_until_parked();
    // Sharpening starts collapsed; clicking its header reveals its sliders.
    assert!(drawn(cx, window).debug_bounds("adjust-sharpening").is_none());
    click(cx, window, "adjust-group-sharpening");
    assert!(drawn(cx, window).debug_bounds("adjust-sharpening").is_some());

    // Edit two sliders in Tone, then reset Tone in one step.
    for (slider, v) in [(Slider::Exposure, 1.0), (Slider::Contrast, 25.0)] {
        act(cx, window, &app, |app, _, cx| {
            app.adjust.update(cx, |a, cx| {
                a.set(slider, v, cx);
                a.commit();
            })
        });
    }
    wait_until(cx, "two tone edits", |cx| steps(cx, &app)[0] == 2);
    click(cx, window, "adjust-group-tone-reset");
    wait_until(cx, "tone group reset", |cx| {
        value(cx, &app, Slider::Exposure) == Some(0.0)
            && value(cx, &app, Slider::Contrast) == Some(0.0)
    });
    assert_eq!(steps(cx, &app)[0], 3, "group reset is a single undoable step");
}
