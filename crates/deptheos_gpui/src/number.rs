//! A slider's number, typed or dragged sideways: the stacking settings'
//! and the Retouch brush's. A drag moves by Adjust's steps
//! (`deptheos_app::adjust::scrub`), so every number on the desktop scrubs
//! alike. Adjust's own numbers keep their drag, which commits a change.

use deptheos_app::adjust::scrub::{self, Scrub};
use deptheos_app::slider::SliderSpec;
use gpui::prelude::*;
use gpui::{
    AnyElement, App, Context, DispatchPhase, ElementId, Entity, Focusable as _, MouseButton,
    MouseDownEvent, MouseMoveEvent, MouseUpEvent, SharedString, Subscription, Window, canvas, div,
    px,
};
use gpui_kit::component::input::{
    Escape as InputEscape, IndentInline, Input, InputEvent, InputState, OutdentInline,
};
use gpui_kit::component::tooltip::Tooltip;
use gpui_kit::component::{ActiveTheme as _, Sizable as _};

use crate::r#type::TypeStyled as _;
use crate::words::say;

/// A panel whose sliders' numbers are typed and scrubbed.
pub(crate) trait Numbered: Sized + 'static {
    type Knob: Copy + PartialEq + std::fmt::Debug + 'static;

    fn numbers(&self) -> &Numbers<Self::Knob>;
    fn numbers_mut(&mut self) -> &mut Numbers<Self::Knob>;
    /// Nothing can be changed now.
    fn locked(&self) -> bool {
        false
    }
    /// `knob`'s range and step, in the units its number shows.
    fn spec(&self, knob: Self::Knob) -> SliderSpec;
    /// `knob`'s value in the units its number shows.
    fn value(&self, knob: Self::Knob, cx: &App) -> f64;
    fn set_value(
        &mut self,
        knob: Self::Knob,
        value: f64,
        window: &mut Window,
        cx: &mut Context<Self>,
    );
}

/// The pointer on a number.
///
/// Lifecycle: idle, pressed or scrubbing, held by [`Numbers`] and changed
/// only by [`Numbers::set_drag`].
///
/// Idle ──a press on the number──▶ Pressed
/// Pressed ──moved past the threshold──▶ Scrubbing
/// Pressed ──let go──▶ Idle (the number is typed)
/// Scrubbing ──let go──▶ Idle
/// any ──moved with the button up, or the panel locked──▶ Idle
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum Drag<K> {
    Idle,
    /// Pressed at window x `x`.
    Pressed {
        knob: K,
        x: f32,
    },
    Scrubbing {
        knob: K,
        scrub: Scrub,
    },
}

impl<K> Drag<K> {
    fn name(&self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Pressed { .. } => "pressed",
            Self::Scrubbing { .. } => "scrubbing",
        }
    }
}

/// A value being typed into a number's field.
struct Typing<K> {
    knob: K,
    input: Entity<InputState>,
    /// The text it opened with: left as it is, it sets nothing.
    shown: String,
    _events: Subscription,
}

/// A panel's numbers: the pointer on one and the field typed in.
pub(crate) struct Numbers<K> {
    drag: Drag<K>,
    typing: Option<Typing<K>>,
}

impl<K> Default for Numbers<K> {
    fn default() -> Self {
        Self { drag: Drag::Idle, typing: None }
    }
}

impl<K: Copy + PartialEq> Numbers<K> {
    fn set_drag(&mut self, to: Drag<K>) {
        if self.drag.name() != to.name() {
            tracing::debug!(from = self.drag.name(), to = to.name(), "number: drag");
        }
        self.drag = to;
    }

    /// The field `knob`'s value is typed in.
    pub fn typing(&self, knob: K) -> Option<&Entity<InputState>> {
        self.typing.as_ref().filter(|t| t.knob == knob).map(|t| &t.input)
    }

    /// Drop the drag and the field, setting nothing.
    pub fn stop(&mut self) {
        self.set_drag(Drag::Idle);
        self.typing = None;
    }
}

/// `knob`'s number pressed at window x `x`: a click types it, a drag
/// scrubs it.
pub(crate) fn press<T: Numbered>(this: &mut T, knob: T::Knob, x: f32) {
    if !this.locked() {
        this.numbers_mut().set_drag(Drag::Pressed { knob, x });
    }
}

/// The pointer moved to window x `x`, with ⇧ down or not (`tenfold`) and
/// its button still `held`: a number pressed follows it.
pub(crate) fn moved<T: Numbered>(
    this: &mut T,
    x: f32,
    tenfold: bool,
    held: bool,
    window: &mut Window,
    cx: &mut Context<T>,
) {
    if this.locked() {
        return this.numbers_mut().set_drag(Drag::Idle);
    }
    let (knob, scrub) = match this.numbers().drag {
        Drag::Idle => return,
        // Let go where no release was heard.
        _ if !held => return this.numbers_mut().set_drag(Drag::Idle),
        Drag::Pressed { x: pressed, .. } if !scrub::starts(pressed, x) => return,
        Drag::Pressed { knob, .. } => {
            // A value typed is kept first, as a click keeps it.
            finish_typing(this, true, window, cx);
            (knob, Scrub::new(this.value(knob, cx), x, tenfold))
        }
        Drag::Scrubbing { knob, scrub } => (knob, scrub),
    };
    let spec = this.spec(knob);
    let (scrub, value) = scrub.moved(x, tenfold, &spec);
    this.numbers_mut().set_drag(Drag::Scrubbing { knob, scrub });
    if (value - this.value(knob, cx)).abs() > spec.step / 1000.0 {
        this.set_value(knob, value, window, cx);
        cx.notify();
    }
}

/// The button let go: a number pressed is typed.
pub(crate) fn released<T: Numbered>(this: &mut T, window: &mut Window, cx: &mut Context<T>) {
    let drag = this.numbers().drag;
    this.numbers_mut().set_drag(Drag::Idle);
    if let Drag::Pressed { knob, .. } = drag {
        start_typing(this, knob, window, cx);
    }
}

/// Type `knob`'s value: a field over its number, all selected.
fn start_typing<T: Numbered>(
    this: &mut T,
    knob: T::Knob,
    window: &mut Window,
    cx: &mut Context<T>,
) {
    if this.locked() {
        return;
    }
    finish_typing(this, true, window, cx);
    let step = this.spec(knob).step;
    let shown = format!("{:.*}", if step >= 1.0 { 0 } else { 1 }, this.value(knob, cx));
    let input = cx.new(|cx| InputState::new(window, cx));
    input.update(cx, |i, cx| {
        i.set_value(shown.clone(), window, cx);
        i.select_all(window, cx);
    });
    let _events = cx.subscribe_in(&input, window, |this, _, event, window, cx| match event {
        InputEvent::PressEnter { .. } | InputEvent::Blur => finish_typing(this, true, window, cx),
        _ => {}
    });
    window.focus(&input.read(cx).focus_handle(cx), cx);
    this.numbers_mut().typing = Some(Typing { knob, input, shown, _events });
    cx.notify();
}

/// Close the field, setting what was typed if `keep`.
pub(crate) fn finish_typing<T: Numbered>(
    this: &mut T,
    keep: bool,
    window: &mut Window,
    cx: &mut Context<T>,
) {
    let Some(Typing { knob, input, shown, .. }) = this.numbers_mut().typing.take() else { return };
    cx.notify();
    let text = input.read(cx).value().trim().to_string();
    if keep
        && text != shown
        && let Some(value) = typed(&text)
    {
        this.set_value(knob, value, window, cx);
    }
}

/// The number typed as `text`, with "px" or "%" after it or not.
fn typed(text: &str) -> Option<f64> {
    let number = text.trim_end_matches("px").trim_end_matches('%').trim();
    number.parse::<f64>().ok().filter(|v| v.is_finite())
}

/// `knob`'s number showing `text`, or its field while typed (`typing`).
/// Unless `enabled` is off, a press on it types or scrubs it.
pub(crate) fn readout<T: Numbered>(
    numbers: Entity<T>,
    knob: T::Knob,
    typing: Option<Entity<InputState>>,
    id: SharedString,
    text: String,
    enabled: bool,
    cx: &App,
) -> AnyElement {
    let finish = |keep| {
        let numbers = numbers.clone();
        move |window: &mut Window, cx: &mut App| {
            numbers.update(cx, |this, cx| finish_typing(this, keep, window, cx))
        }
    };
    if let Some(input) = typing {
        let (escape, tab, back) = (finish(false), finish(true), finish(true));
        return div()
            .w(px(56.0))
            .on_action(move |_: &InputEscape, window, cx| escape(window, cx))
            .on_action(move |_: &IndentInline, window, cx| tab(window, cx))
            .on_action(move |_: &OutdentInline, window, cx| back(window, cx))
            .child(Input::new(&input).xsmall())
            .into_any_element();
    }
    let hover_bg = cx.theme().list_hover;
    let tip = say!(cx, "slider-value-tooltip");
    let selector = id.to_string();
    div()
        .id(ElementId::Name(id))
        .debug_selector(move || selector.clone())
        .tabular()
        .px_1p5()
        .py_0p5()
        .mr(px(-6.0))
        .rounded(px(4.0))
        .when(enabled, |el| {
            el.cursor_col_resize()
                .hover(move |s| s.bg(hover_bg))
                .tooltip(move |window, cx| Tooltip::new(tip.clone()).build(window, cx))
                .on_mouse_down(MouseButton::Left, move |event: &MouseDownEvent, _, cx| {
                    cx.stop_propagation();
                    let x = f32::from(event.position.x);
                    numbers.update(cx, |this, _| press(this, knob, x));
                })
        })
        .child(text)
        .into_any_element()
}

/// Follows the pointer anywhere in the window while a number is pressed.
pub(crate) fn capture<T: Numbered>(numbers: Entity<T>) -> impl IntoElement {
    canvas(
        |_, _, _| {},
        move |_, _, window, _| {
            let moving = numbers.clone();
            window.on_mouse_event(move |event: &MouseMoveEvent, phase, window, cx| {
                if phase == DispatchPhase::Capture {
                    let (x, shift) = (f32::from(event.position.x), event.modifiers.shift);
                    let held = event.pressed_button == Some(MouseButton::Left);
                    moving.update(cx, |this, cx| moved(this, x, shift, held, window, cx));
                }
            });
            window.on_mouse_event(move |event: &MouseUpEvent, phase, window, cx| {
                if phase == DispatchPhase::Capture && event.button == MouseButton::Left {
                    numbers.update(cx, |this, cx| released(this, window, cx));
                }
            });
        },
    )
    .absolute()
    .size_0()
}

#[cfg(test)]
mod tests {
    use gpui::{AnyWindowHandle, TestAppContext};

    use super::*;
    use crate::test_support::open;

    /// One number from 0 to 100 by 0.5, locked or not.
    struct One {
        value: f64,
        locked: bool,
        numbers: Numbers<()>,
    }

    impl Render for One {
        fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
            div()
        }
    }

    impl Numbered for One {
        type Knob = ();

        fn numbers(&self) -> &Numbers<()> {
            &self.numbers
        }

        fn numbers_mut(&mut self) -> &mut Numbers<()> {
            &mut self.numbers
        }

        fn locked(&self) -> bool {
            self.locked
        }

        fn spec(&self, _: ()) -> SliderSpec {
            let track = deptheos_app::slider::Track::Linear;
            SliderSpec { min: 0.0, max: 100.0, default: 10.0, step: 0.5, track }
        }

        fn value(&self, _: (), _: &App) -> f64 {
            self.value
        }

        fn set_value(&mut self, _: (), value: f64, _: &mut Window, _: &mut Context<Self>) {
            self.value = self.spec(()).snap(value);
        }
    }

    type View = (AnyWindowHandle, Entity<One>);

    fn one(cx: &mut TestAppContext) -> View {
        open(cx, |_, cx| {
            cx.new(|_| One { value: 10.0, locked: false, numbers: Numbers::default() })
        })
    }

    fn with(
        cx: &mut TestAppContext,
        (window, one): &View,
        f: impl FnOnce(&mut One, &mut Window, &mut Context<One>),
    ) {
        cx.update_window(*window, |_, window, cx| one.update(cx, |o, cx| f(o, window, cx)))
            .unwrap();
    }

    /// The pointer moved to `x`, the button held: the value then.
    fn drag(cx: &mut TestAppContext, view: &View, x: f32, shift: bool) -> f64 {
        with(cx, view, |o, window, cx| moved(o, x, shift, true, window, cx));
        view.1.read_with(cx, |o, _| o.value)
    }

    /// A step every two points past the threshold, ten with ⇧, as Adjust's
    /// sliders scrub.
    #[gpui::test]
    fn a_drag_scrubs_by_adjusts_steps(cx: &mut TestAppContext) {
        let view = one(cx);
        with(cx, &view, |o, _, _| press(o, (), 100.0));
        assert_eq!(drag(cx, &view, 102.0, false), 10.0, "under the threshold");
        assert_eq!(drag(cx, &view, 103.0, false), 10.0, "no jump as it starts");
        assert_eq!(drag(cx, &view, 107.0, false), 11.0);
        assert_eq!(drag(cx, &view, 107.0, true), 11.0, "nor as ⇧ goes down");
        assert_eq!(drag(cx, &view, 109.0, true), 16.0);
        assert_eq!(drag(cx, &view, 0.0, true), 0.0, "within the range");
        with(cx, &view, released);
        view.1.read_with(cx, |o, _| {
            assert_eq!(o.numbers.drag, Drag::Idle);
            assert!(o.numbers.typing(()).is_none(), "a drag isn't typed");
        });
    }

    /// A click types the number: kept on a step and in range; left alone or
    /// dropped, it sets nothing.
    #[gpui::test]
    fn a_click_types_the_number(cx: &mut TestAppContext) {
        let view = one(cx);
        let typed = |cx: &mut TestAppContext, text: &'static str, keep: bool| {
            with(cx, &view, |o, window, cx| {
                press(o, (), 50.0);
                released(o, window, cx);
                let input = o.numbers.typing(()).expect("a field").clone();
                if !text.is_empty() {
                    input.update(cx, |i, cx| i.set_value(text, window, cx));
                }
                finish_typing(o, keep, window, cx);
            });
            view.1.read_with(cx, |o, _| o.value)
        };
        assert_eq!(typed(cx, "", true), 10.0);
        assert_eq!(typed(cx, "42.3", true), 42.5);
        assert_eq!(typed(cx, "500", true), 100.0);
        assert_eq!(typed(cx, "7", false), 100.0, "dropped");
        assert_eq!(typed(cx, "two", true), 100.0);
    }

    /// While locked, a press neither scrubs nor types.
    #[gpui::test]
    fn a_locked_number_holds_still(cx: &mut TestAppContext) {
        let view = one(cx);
        with(cx, &view, |o, window, cx| {
            o.locked = true;
            press(o, (), 100.0);
            moved(o, 140.0, false, true, window, cx);
            released(o, window, cx);
            assert!(o.numbers.typing(()).is_none());
        });
        view.1.read_with(cx, |o, _| assert_eq!(o.value, 10.0));
    }
}
