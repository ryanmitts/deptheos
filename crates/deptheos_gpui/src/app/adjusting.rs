//! Adjust around the photo: title buttons, the slider panel and its
//! histogram in the inspector, Before held, the eyedropper, and Copy and
//! Paste Adjustments. The session is `crate::adjust`'s.

use deptheos_app::adjust::histogram::{BINS, Histogram};
use deptheos_app::adjust::machine::Phase;
use deptheos_app::adjust::{Group, Slider};
use deptheos_app::library::history::RenderId;
use gpui::prelude::*;
use gpui::{
    App, Bounds, Context, DispatchPhase, Entity, FontWeight, Hsla, MouseButton, MouseDownEvent,
    MouseMoveEvent, MouseUpEvent, Pixels, SharedString, WeakEntity, Window, canvas, div, fill,
    point, px, relative, rgb, size,
};
use gpui_kit::assets::IconName;
use gpui_kit::component::button::{Button, ButtonVariants as _};
use gpui_kit::component::input::{Escape as InputEscape, IndentInline, Input, OutdentInline};
use gpui_kit::component::slider::{Slider as Track, SliderState};
use gpui_kit::component::tooltip::Tooltip;
use gpui_kit::component::{
    ActiveTheme as _, Disableable as _, Icon, Selectable as _, Sizable as _, h_flex, v_flex,
};

use super::AppView;
use super::actions::*;
use super::retouch::{ALT, key_cap, redo_tip, undo_tip};
use crate::adjust::{Adjust, Control};
use crate::color::srgb;
use crate::form::{disclosure, dot};
use crate::look::{Fill, Pickable as _, overlay_surface};
use crate::r#type::TypeStyled as _;
use crate::words::{Wording as _, say};
use deptheos_app::view::Tool as AdjustTool;

/// The histogram's height in the panel.
const HISTOGRAM_HEIGHT: f32 = 72.0;

impl AppView {
    /// `f` on Adjust, while it is open.
    pub(super) fn with_adjust(
        &mut self,
        cx: &mut Context<Self>,
        f: impl FnOnce(&mut Adjust, &mut Context<Adjust>),
    ) {
        if self.adjusting().is_some() {
            self.adjust.update(cx, f);
        }
    }

    /// Esc or Done: the eyedropper dropped or the crop tool canceled, else
    /// Adjust left, a change in progress committed.
    pub(super) fn leave_adjust(&mut self, cx: &mut Context<Self>) {
        if self.adjusting().is_none() || self.cancel_crop(cx) {
            return;
        }
        if self.adjust_tool(cx) == AdjustTool::Eyedropper {
            self.set_adjust_tool(AdjustTool::Sliders, cx);
        } else {
            self.set_mode(super::mode::Mode::Viewing, cx);
        }
    }

    /// Before held up (`true`) or let go: the render without its
    /// adjustments in the picture's place.
    pub(super) fn hold_before(&mut self, held: bool, cx: &mut Context<Self>) {
        if self.adjusting().is_some() || !held {
            self.viewer.update(cx, |v, cx| v.hold_before(held, cx));
        }
    }

    /// W or the eyedropper button: the tool on, or off again.
    pub(super) fn toggle_eyedropper(&mut self, cx: &mut Context<Self>) {
        if self.adjusting().is_none() {
            return;
        }
        let on = self.adjust_tool(cx) == AdjustTool::Eyedropper;
        self.set_adjust_tool(if on { AdjustTool::Sliders } else { AdjustTool::Eyedropper }, cx);
    }

    /// Adjust's tool on the photo, the view's (`view::Tool`).
    pub(crate) fn adjust_tool(&self, cx: &App) -> AdjustTool {
        self.viewer.read(cx).adjust_tool()
    }

    /// Adjust's tool picked: leaving the crop tool, the panel lets go of
    /// its angle first.
    pub(crate) fn set_adjust_tool(&mut self, tool: AdjustTool, cx: &mut Context<Self>) {
        let cropping = matches!(self.adjust_tool(cx), AdjustTool::Crop { .. });
        if cropping && !matches!(tool, AdjustTool::Crop { .. }) {
            self.adjust.update(cx, |a, cx| a.leave_crop_tool(cx));
        }
        self.viewer.update(cx, |v, cx| v.set_adjust_tool(tool, cx));
    }

    /// Whether Copy Adjustments has a render: in Adjust, or where Adjust
    /// could open ([`Self::can_paint`]).
    pub(crate) fn can_copy_adjustments(&self, cx: &App) -> bool {
        self.adjusting().is_some() || self.can_paint(cx)
    }

    /// Copy Adjustments (⇧⌘C): the sliders of the render adjusted, or of
    /// the saved render shown.
    pub(super) fn copy_adjustments(&mut self, cx: &mut Context<Self>) {
        if self.adjusting().is_some() {
            self.adjust.update(cx, |a, cx| a.copy(cx));
        } else if self.can_copy_adjustments(cx)
            && let Some((_, render)) = self.result_doc(cx)
        {
            self.renders.update(cx, |r, cx| r.copy_adjustments(render, cx));
        }
        cx.notify();
    }

    /// Paste Adjustments (⇧⌘V): onto the render adjusted as one change, or
    /// onto the saved render shown; either keeps its crop.
    pub(super) fn paste_adjustments(&mut self, _: &mut Window, cx: &mut Context<Self>) {
        let Some(copied) = crate::adjust::copied(cx) else { return };
        if self.adjusting().is_some() {
            self.adjust.update(cx, |a, cx| a.paste(cx));
        } else if self.can_copy_adjustments(cx)
            && let Some((stack, render)) = self.result_doc(cx)
        {
            // The stored pixels don't hold its paint.
            let flattened = self.paint.update(cx, |p, _| p.flatten(render.clone(), stack.clone()));
            self.renders
                .update(cx, |r, cx| r.paste_adjustments(render, stack, copied, flattened, cx));
        }
    }

    /// Adjustments landed on render `id` from outside Adjust: shown again
    /// under them if it is on screen.
    pub(super) fn adjustments_pasted(
        &mut self,
        id: &RenderId,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) {
        let shown = self.result_doc(cx).is_some_and(|(_, key)| key == *id);
        if shown && self.adjusting().is_none() && !self.is_retouching() {
            self.renders.update(cx, |r, cx| r.open(id, window, cx));
        }
    }

    /// "Adjusting #4", and the stack's name.
    fn adjust_title(&self, cx: &App) -> (SharedString, String) {
        let w = cx.wording();
        let render = self.adjusting().and_then(|a| self.renders.read(cx).find(&a.render).cloned());
        match render {
            Some(r) => (
                say!(w, "adjust-title-render", number = r.number).into(),
                self.renders.read(cx).stack_name(&r.stack, w),
            ),
            None => (say!(w, "adjust-title").into(), String::new()),
        }
    }

    pub(super) fn render_adjust_title(&self, cx: &mut Context<Self>) -> impl IntoElement + use<> {
        let muted = cx.theme().muted_foreground;
        let (title, what) = self.adjust_title(cx);
        super::toolbar::title_block()
            .child(div().text_sm().font_weight(FontWeight::SEMIBOLD).child(title))
            .child(div().text_xs().text_color(muted).text_ellipsis().child(what))
    }

    /// The "Before" badge over the top-left of the photo while Before is held.
    pub(super) fn render_adjust_labels(&self, cx: &Context<Self>) -> Option<gpui::Div> {
        if self.adjusting().is_none() || !self.viewer.read(cx).holding_before() {
            return None;
        }
        Some(
            overlay_surface(Fill::Hud, cx)
                .debug_selector(|| "adjust-before-badge".into())
                .absolute()
                .top_2()
                .left_2()
                .px_2p5()
                .py_1()
                .text_xs()
                .font_weight(FontWeight::MEDIUM)
                .child(say!(cx, "adjust-before")),
        )
    }

    /// The inspector in Adjust: header with undo/redo, histogram, crop, and
    /// collapsible slider groups.
    pub(super) fn render_adjust_panel(
        &mut self,
        cx: &mut Context<Self>,
    ) -> impl IntoElement + use<> {
        let crop = self.render_crop_section(cx);
        let this = cx.entity().downgrade();
        let adjust = self.adjust.read(cx);
        let ready = adjust.is_ready();
        let [undo, redo] = adjust.steps();
        let phase = adjust.status().map(|s| s.phase.clone());
        let shown = histogram(adjust.histogram(), adjust.clipping_shown(), this, cx);
        let panel_of = adjust.panel();
        let theme = cx.theme();
        let (muted, border) = (theme.muted_foreground, theme.sidebar_border);
        let section = move || v_flex().gap_1p5().pb_2().border_b_1().border_color(border);

        let ctx = Some(ADJUST_KEY_CONTEXT);
        let step = say!(cx, "adjust-step");
        let undo_tip = undo_tip((undo > 0).then_some(step.as_str()), undo, cx);
        let redo_tip = redo_tip((redo > 0).then_some(step.as_str()), redo, cx);
        let header = h_flex()
            .justify_between()
            .items_center()
            .pb_1()
            .border_b_1()
            .border_color(border)
            .child(
                div().text_xs().font_weight(FontWeight::SEMIBOLD).child(say!(cx, "toolbar-adjust")),
            )
            .child(
                h_flex()
                    .gap_1()
                    .child(
                        Button::new("adjust-undo")
                            .icon(IconName::Undo2)
                            .xsmall()
                            .ghost()
                            .disabled(undo == 0)
                            .tooltip_with_action(undo_tip, &Undo, ctx)
                            .on_click(
                                cx.listener(|this, _, _, cx| this.with_adjust(cx, |a, _| a.undo())),
                            ),
                    )
                    .child(
                        Button::new("adjust-redo")
                            .icon(IconName::Redo2)
                            .xsmall()
                            .ghost()
                            .disabled(redo == 0)
                            .tooltip_with_action(redo_tip, &Redo, ctx)
                            .on_click(
                                cx.listener(|this, _, _, cx| this.with_adjust(cx, |a, _| a.redo())),
                            ),
                    ),
            );

        let mut panel = v_flex().gap_2().child(header).child(section().child(shown));
        if let Some(note) = match &phase {
            None | Some(Phase::Opening) => Some(say!(cx, "adjust-opening")),
            Some(Phase::Away) => Some(say!(cx, "adjust-away")),
            Some(Phase::Failed(why)) => Some(why.clone()),
            Some(Phase::Ready) => None,
        } {
            let failed = matches!(phase, Some(Phase::Failed(_)));
            panel = panel.child(
                section().child(div().text_xs().text_color(muted).child(note)).when(failed, |el| {
                    el.child(
                        Button::new("adjust-retry")
                            .label(say!(cx, "adjust-retry"))
                            .small()
                            .outline()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.adjust.update(cx, |a, _| a.retry())
                            })),
                    )
                }),
            );
        }
        let Some(panel_of) = panel_of else { return panel };
        panel = panel.child(section().child(crop));
        let eyedropping = self.adjust_tool(cx) == AdjustTool::Eyedropper;
        let edited_dot = crate::params::edited_color(cx);
        for (group, sliders) in panel_of.groups() {
            let adjust = self.adjust.read(cx);
            let open = adjust.group_open(group);
            let edited = adjust.group_edited(group);
            let group_id = format!("adjust-group-{group:?}").to_lowercase();
            let toggle_id = SharedString::from(format!("{group_id}-toggle"));
            let reset_id = SharedString::from(format!("{group_id}-reset"));
            let reset_debug = format!("{group_id}-reset");
            let mut heading = h_flex().justify_between().items_center().gap_1().child(
                h_flex()
                    .id(toggle_id)
                    .debug_selector(move || group_id.clone())
                    .flex_1()
                    .min_w_0()
                    .gap_1p5()
                    .px_1()
                    .py_0p5()
                    .mx(px(-4.0))
                    .rounded(cx.theme().radius)
                    .items_center()
                    .pickable(false, true, cx)
                    .child(
                        Icon::new(if open {
                            IconName::ChevronDown
                        } else {
                            IconName::ChevronRight
                        })
                        .xsmall()
                        .text_color(muted),
                    )
                    .child(
                        div()
                            .text_xs()
                            .font_weight(FontWeight::SEMIBOLD)
                            .child(group.label(cx.wording().shared())),
                    )
                    .when(edited, |el| el.child(dot(edited_dot)))
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.adjust.update(cx, |a, cx| a.toggle_group(group, cx));
                    })),
            );
            let mut actions = h_flex().gap_0p5().items_center().flex_shrink_0();
            if edited {
                actions = actions.child(
                    div().debug_selector(move || reset_debug.clone()).child(
                        Button::new(reset_id)
                            .label(say!(cx, "adjust-group-reset"))
                            .xsmall()
                            .ghost()
                            .disabled(!ready)
                            .tooltip(say!(cx, "adjust-group-reset-tooltip"))
                            .on_click(cx.listener(move |this, _, _, cx| {
                                cx.stop_propagation();
                                this.adjust.update(cx, |a, cx| a.reset_group(group, cx));
                            })),
                    ),
                );
            }
            if group == Group::WhiteBalance {
                actions = actions.child(
                    Button::new("adjust-eyedropper")
                        .icon(IconName::Pipette)
                        .xsmall()
                        .ghost()
                        .disabled(!ready)
                        .selected(eyedropping)
                        .tooltip_with_action(
                            say!(cx, "adjust-eyedropper-tooltip"),
                            &Eyedropper,
                            Some(ADJUST_KEY_CONTEXT),
                        )
                        .on_click(cx.listener(|this, _, _, cx| this.toggle_eyedropper(cx))),
                );
            }
            heading = heading.child(actions);
            let mut rows = section().child(heading);
            if open {
                for slider in sliders {
                    rows = rows.children(self.slider_row(slider.into(), cx));
                }
            }
            panel = panel.child(rows);
        }
        panel.child(self.render_adjust_keys(cx)).child(self.render_number_drag())
    }

    /// Hears the moves and release of a press on a slider's number wherever
    /// the pointer goes.
    fn render_number_drag(&self) -> impl IntoElement + use<> {
        let adjust = self.adjust.clone();
        canvas(
            |_, _, _| {},
            move |_, _, window, _| {
                let moved = adjust.clone();
                window.on_mouse_event(move |event: &MouseMoveEvent, phase, window, cx| {
                    if phase == DispatchPhase::Capture {
                        let (x, shift) = (f32::from(event.position.x), event.modifiers.shift);
                        let held = event.pressed_button == Some(MouseButton::Left);
                        moved.update(cx, |a, cx| a.move_number(x, shift, held, window, cx));
                    }
                });
                window.on_mouse_event(move |event: &MouseUpEvent, phase, window, cx| {
                    if phase == DispatchPhase::Capture && event.button == MouseButton::Left {
                        adjust.update(cx, |a, cx| a.release_number(window, cx));
                    }
                });
            },
        )
        .absolute()
        .size_0()
    }

    /// One slider: its name (double-click resets it), its value (click to
    /// type one, drag to scrub it) and its track.
    pub(super) fn slider_row(
        &self,
        control: Control,
        cx: &mut Context<Self>,
    ) -> Option<impl IntoElement + use<>> {
        let adjust = self.adjust.read(cx);
        let ready = adjust.is_ready();
        let words = cx.wording().shared().clone();
        let panel = adjust.panel()?;
        let neutral = control.neutral(&panel);
        let value = adjust.value(control).unwrap_or(neutral);
        let text = control.value_text(value, &panel, &words);
        let help = control.help(&words);
        let inert = adjust.is_inert(control);
        let label = control.label(&words);
        let selected = adjust.selected() == Some(control);
        let changed = value != neutral;
        let track = adjust.track(control).cloned();
        let typing = adjust.typing(control).cloned();
        let theme = cx.theme();
        let (accent, muted, fg, hover_bg) =
            (theme.primary, theme.muted_foreground, theme.foreground, theme.list_hover);
        let value_tip = say!(cx, "slider-value-tooltip");
        let id = control.id();
        let track_id = id.clone();
        let value_el = match typing {
            Some(input) => div()
                .w(px(64.0))
                .on_action(cx.listener(|this, _: &InputEscape, window, cx| {
                    this.adjust.update(cx, |a, cx| a.finish_typing(false, window, cx))
                }))
                // Tab and ⇧Tab keep the value, as Enter does.
                .on_action(cx.listener(|this, _: &IndentInline, window, cx| {
                    this.adjust.update(cx, |a, cx| a.finish_typing(true, window, cx))
                }))
                .on_action(cx.listener(|this, _: &OutdentInline, window, cx| {
                    this.adjust.update(cx, |a, cx| a.finish_typing(true, window, cx))
                }))
                .child(Input::new(&input).xsmall())
                .into_any_element(),
            None => div()
                .id(SharedString::from(format!("{id}-value")))
                .debug_selector({
                    let id = id.clone();
                    move || format!("{id}-value")
                })
                .tabular()
                .px_1()
                .mr(px(-4.0))
                .rounded(px(4.0))
                .text_color(if changed { fg } else { muted })
                .when(ready, |el| {
                    el.cursor_col_resize()
                        .hover(move |s| s.bg(hover_bg))
                        .tooltip(move |window, cx| {
                            Tooltip::new(value_tip.clone()).build(window, cx)
                        })
                        // Its moves and release are `render_number_drag`'s.
                        .on_mouse_down(
                            MouseButton::Left,
                            cx.listener(move |this, event: &MouseDownEvent, _, cx| {
                                let x = f32::from(event.position.x);
                                this.adjust.update(cx, |a, _| a.press_number(control, x))
                            }),
                        )
                })
                .child(text)
                .into_any_element(),
        };
        let name = div()
            .id(SharedString::from(format!("{id}-label")))
            .debug_selector({
                let id = id.clone();
                move || format!("{id}-label")
            })
            .child(label)
            .when(ready, |el| {
                el.on_click(cx.listener(move |this, event: &gpui::ClickEvent, _, cx| {
                    this.adjust.update(cx, |a, cx| match event.click_count() {
                        2 => a.reset(control, cx),
                        _ => a.select(control, cx),
                    })
                }))
            });
        let row = v_flex()
            .id(SharedString::from(id.clone()))
            .debug_selector(move || id.clone())
            .tooltip(move |window, cx| Tooltip::new(help.clone()).build(window, cx))
            .gap_0p5()
            .pl_1p5()
            // Dimmed while waiting for the session or moving it changes nothing.
            .when(!ready || inert, |el| el.opacity(0.5))
            .border_l_2()
            .border_color(if selected { accent } else { gpui::transparent_black() })
            // Before the thumb takes the press: a drag may start with
            // Option down.
            .capture_any_mouse_down(cx.listener(|this, event: &MouseDownEvent, _, cx| {
                this.adjust.update(cx, |a, _| a.set_alt(event.modifiers.alt))
            }))
            .when(ready, |el| {
                el.on_mouse_down(
                    MouseButton::Left,
                    cx.listener(move |this, _, _, cx| {
                        this.adjust.update(cx, |a, cx| a.select(control, cx))
                    }),
                )
            })
            .child(h_flex().justify_between().items_center().text_xs().child(name).child(value_el))
            .children(track.map(|t| {
                let neutral = control.spec(&panel).position(neutral) as f32;
                centered_track(&track_id, control, &t, neutral, !ready, cx)
            }));
        Some(row)
    }

    /// The keys Adjust takes, under a disclosure so the inspector stays compact.
    fn render_adjust_keys(&self, cx: &mut Context<Self>) -> impl IntoElement + use<> {
        let open = self.adjust.read(cx).shortcuts_open();
        let muted = cx.theme().muted_foreground;
        let header = disclosure(
            "adjust-shortcuts",
            say!(cx, "inspector-shortcuts"),
            String::new(),
            open,
            None,
            cx.listener(|this, _, _, cx| {
                this.adjust.update(cx, |a, cx| a.toggle_shortcuts(cx));
            }),
            cx,
        )
        .debug_selector(|| "adjust-shortcuts".into());
        let mut wrap = v_flex().gap_2().child(header);
        if !open {
            return wrap;
        }
        let cropping = matches!(self.adjust_tool(cx), AdjustTool::Crop { .. });
        let keys: Vec<(&[&'static str], String)> = if cropping {
            vec![
                (&["X"], say!(cx, "adjust-key-aspect-swap")),
                (&["O"], say!(cx, "adjust-key-guide")),
                (&["⌘[", "⌘]"], say!(cx, "adjust-key-turn")),
                (&["↩"], say!(cx, "adjust-key-crop-done")),
                (&["Esc"], say!(cx, "adjust-key-crop-cancel")),
            ]
        } else {
            vec![
                (&["↑", "↓"], say!(cx, "adjust-key-slider")),
                (&["←", "→"], say!(cx, "adjust-key-nudge")),
                (&["\\"], say!(cx, "adjust-key-before")),
                (&["J"], say!(cx, "adjust-key-clipping")),
                (&[ALT], say!(cx, "adjust-key-clip-only")),
                (&["W"], say!(cx, "adjust-key-eyedropper")),
                (&["C"], say!(cx, "adjust-key-crop")),
                (&["⌘[", "⌘]"], say!(cx, "adjust-key-turn")),
                (&["Esc"], say!(cx, "adjust-key-done")),
            ]
        };
        let mut grid = v_flex()
            .gap_1p5()
            .child(div().text_xs().text_color(muted).child(say!(cx, "adjust-reset-hint")));
        for (caps, what) in keys {
            grid = grid.child(
                h_flex()
                    .gap_2()
                    .items_start()
                    .child(
                        h_flex()
                            .w(px(44.0))
                            .flex_shrink_0()
                            .gap_1()
                            .children(caps.iter().map(|c| key_cap(c, cx))),
                    )
                    .child(div().flex_1().min_w_0().text_xs().text_color(muted).child(what)),
            );
        }
        wrap = wrap.child(grid);
        wrap
    }

    /// Under the panel: Before (held) and Reset All.
    pub(super) fn render_adjust_footer(
        &mut self,
        cx: &mut Context<Self>,
    ) -> impl IntoElement + use<> {
        let adjust = self.adjust.read(cx);
        let ready = adjust.is_ready();
        let changed = adjust.status().is_some_and(|s| !s.value.adjustments.is_neutral());
        let held = self.viewer.read(cx).holding_before();
        let theme = cx.theme();
        let before = div()
            .id("adjust-before")
            .debug_selector(|| "adjust-before".into())
            .on_mouse_down(
                MouseButton::Left,
                cx.listener(|this, _, _, cx| this.hold_before(true, cx)),
            )
            .on_mouse_up(
                MouseButton::Left,
                cx.listener(|this, _, _, cx| this.hold_before(false, cx)),
            )
            .on_mouse_up_out(
                MouseButton::Left,
                cx.listener(|this, _, _, cx| this.hold_before(false, cx)),
            )
            .tooltip(|window, cx| {
                Tooltip::new(say!(cx, "adjust-before-tooltip"))
                    .action(&HoldBefore, Some(ADJUST_KEY_CONTEXT))
                    .build(window, cx)
            })
            .child(
                Button::new("adjust-before-button")
                    .icon(IconName::Eye)
                    .label(say!(cx, "adjust-before"))
                    .small()
                    .outline()
                    .selected(held),
            );
        h_flex()
            .pt_2()
            .gap_2()
            .items_center()
            .justify_between()
            .border_t_1()
            .border_color(theme.sidebar_border)
            .child(before)
            .child(
                div().debug_selector(|| "adjust-reset-all".into()).child(
                    Button::new("adjust-reset-all")
                        .icon(IconName::RotateCcw)
                        .label(say!(cx, "adjust-reset-all"))
                        .small()
                        .ghost()
                        .disabled(!changed || !ready)
                        .tooltip(say!(cx, "adjust-reset-all-tooltip"))
                        .on_click(
                            cx.listener(|this, _, _, cx| {
                                this.with_adjust(cx, |a, _| a.reset_all())
                            }),
                        ),
                ),
            )
    }
}

/// A slider's track, filled from its neutral position `neutral` (0 to 1)
/// to the thumb, with a semantic color ramp where meaningful and a tick at
/// neutral. The kit's slider, its own fill cleared, draws the thumb over it
/// and takes the input.
fn centered_track(
    id: &str,
    control: Control,
    state: &Entity<SliderState>,
    neutral: f32,
    disabled: bool,
    cx: &App,
) -> impl IntoElement + use<> {
    let (track_id, fill_id) = (format!("{id}-track"), format!("{id}-fill"));
    let theme = cx.theme();
    let (bar, tick, neutral_track, radius) =
        (theme.tokens.slider_bar, theme.muted_foreground, theme.border, theme.radius_full());
    let at = state.read(cx).value().start().clamp(0.0, 1.0);
    let (lo, hi) = (at.min(neutral), at.max(neutral));
    let inside = neutral > 0.0 && neutral < 1.0;
    let ramp = semantic_ramp(control, theme.is_dark());
    let fill_color: Hsla = if ramp.is_some() { gpui::transparent_black() } else { *bar };
    let under = div().absolute().inset_0().flex().items_center().child(
        div()
            .relative()
            .w_full()
            .h_1p5()
            .rounded(radius)
            .bg(neutral_track)
            .debug_selector(move || track_id)
            .when_some(ramp, |el, (stops, alpha)| {
                el.child(
                    div().absolute().inset_0().rounded(radius).overflow_hidden().child(
                        canvas(
                            |_, _, _| (),
                            move |b, _, window, _| paint_ramp(b, &stops, alpha, window),
                        )
                        .size_full(),
                    ),
                )
            })
            .child(
                div()
                    .debug_selector(move || fill_id)
                    .absolute()
                    .h_full()
                    .left(relative(lo))
                    .right(relative(1.0 - hi))
                    .rounded(radius)
                    .bg(fill_color),
            )
            .when(inside, |el| {
                el.child(
                    div()
                        .absolute()
                        .left(relative(neutral))
                        .ml(px(-0.5))
                        .top(px(-3.0))
                        .w(px(1.0))
                        .h(px(12.0))
                        .bg(tick),
                )
            })
            // The thumb's edge, inset to match the kit's 16 px thumb across 0..=1.
            .child(
                div()
                    .absolute()
                    .left(relative(at))
                    .ml(px(-16.0 * at))
                    .top(px(-5.0))
                    .size_4()
                    .rounded_full()
                    .bg(bar.opacity(0.5)),
            ),
    );
    div()
        .relative()
        .w_full()
        .child(under)
        .child(Track::new(state).bg(gpui::transparent_black()).disabled(disabled))
}

/// Muted opponent-color horizontal stops `(position, 0xrrggbb)` and opacity
/// for White Balance (`Temperature` and `Tint`), centered at 0.50 so the
/// surround stays balanced while the detent tick marks the as-shot neutral.
/// All other sliders keep a plain neutral track with a directional active fill.
fn semantic_ramp(control: Control, dark: bool) -> Option<(Vec<(f32, u32)>, f32)> {
    let slider = control.slider()?;
    let (mid, alpha) = if dark { (0x868686, 0.68) } else { (0xb8b8b8, 0.62) };
    match slider {
        Slider::Temperature => Some((vec![(0.0, 0x588dc7), (0.5, mid), (1.0, 0xc9984c)], alpha)),
        Slider::Tint => Some((vec![(0.0, 0x5d9e67), (0.5, mid), (1.0, 0xad6ba7)], alpha)),
        _ => None,
    }
}

/// Paint a smooth horizontal gradient across `bounds` from sRGB `stops`.
fn paint_ramp(bounds: Bounds<Pixels>, stops: &[(f32, u32)], alpha: f32, window: &mut Window) {
    const STEPS: usize = 48;
    let w = f32::from(bounds.size.width);
    if w <= 0.0 || stops.len() < 2 {
        return;
    }
    let step_w = w / STEPS as f32;
    for i in 0..STEPS {
        let t = (i as f32 + 0.5) / STEPS as f32;
        let hex = sample_ramp(stops, t);
        let color: Hsla = rgb(srgb(hex)).into();
        let rect = Bounds {
            origin: point(bounds.origin.x + px(i as f32 * step_w), bounds.origin.y),
            size: size(px(step_w + 0.5), bounds.size.height),
        };
        window.paint_quad(fill(rect, color.opacity(alpha)));
    }
}

fn sample_ramp(stops: &[(f32, u32)], t: f32) -> u32 {
    for pair in stops.windows(2) {
        let ((p0, c0), (p1, c1)) = (pair[0], pair[1]);
        if t <= p1 {
            let f = if p1 > p0 { ((t - p0) / (p1 - p0)).clamp(0.0, 1.0) } else { 0.0 };
            let lerp = |shift: u32| -> u32 {
                let a = ((c0 >> shift) & 0xff) as f32;
                let b = ((c1 >> shift) & 0xff) as f32;
                (a + (b - a) * f).round().clamp(0.0, 255.0) as u32
            };
            return (lerp(16) << 16) | (lerp(8) << 8) | lerp(0);
        }
    }
    stops.last().map_or(0x808080, |s| s.1)
}

/// The histogram of the picture shown: red, green and blue over the luma,
/// a corner lit for each end clipped: filled in the text color, so it shows
/// in either theme, and an empty outline when not. A click on either turns
/// the clipping overlay on or off; both are ringed while it is on
/// (`overlay`).
fn histogram(
    histogram: Option<&Histogram>,
    overlay: bool,
    app: WeakEntity<AppView>,
    cx: &App,
) -> impl IntoElement + use<> {
    let theme = cx.theme();
    let (bg, border, muted, lit, ring) =
        (theme.secondary, theme.border, theme.muted_foreground, theme.foreground, theme.primary);
    let clipping =
        histogram.map(|h| (h.clipping.shadows_clipped(), h.clipping.highlights_clipped()));
    let (shadows, highlights) = clipping.unwrap_or((false, false));
    let drawn = histogram.map(Histogram::heights);
    let hint = match overlay {
        true => say!(cx, "adjust-clipping-hide"),
        false => say!(cx, "adjust-clipping-show"),
    };
    let corner = |id: &'static str, on: bool, label: String, tip: String| {
        let clipped = match on {
            true => say!(cx, "adjust-clipping-clipped"),
            false => say!(cx, "adjust-clipping-not-clipped"),
        };
        let (app, tip) = (app.clone(), format!("{tip}\n{hint}"));
        div()
            .id(id)
            .debug_selector(move || id.into())
            .role(gpui::Role::Button)
            .aria_label(label)
            .aria_value(clipped)
            .aria_description(hint.clone())
            .aria_toggled(overlay.into())
            .p(px(4.0))
            .rounded(px(4.0))
            .border_1()
            .border_color(if overlay { ring } else { gpui::transparent_black() })
            .cursor_pointer()
            .child(
                div()
                    .size(px(8.0))
                    .rounded(px(2.0))
                    .border_1()
                    .border_color(if on { lit } else { muted })
                    .when(on, |el| el.bg(lit)),
            )
            .on_click(move |_, _, cx| {
                app.update(cx, |this, cx| this.with_adjust(cx, |a, _| a.toggle_clipping())).ok();
            })
            .tooltip(move |window, cx| {
                Tooltip::new(tip.clone())
                    .action(&ToggleClipping, Some(ADJUST_KEY_CONTEXT))
                    .build(window, cx)
            })
    };
    v_flex()
        .gap_1()
        .child(
            h_flex()
                .justify_between()
                .child(corner(
                    "adjust-shadows-clipped",
                    shadows,
                    say!(cx, "adjust-shadow-clipping"),
                    say!(cx, "adjust-shadows-clipped"),
                ))
                .child(corner(
                    "adjust-highlights-clipped",
                    highlights,
                    say!(cx, "adjust-highlight-clipping"),
                    say!(cx, "adjust-highlights-clipped"),
                )),
        )
        .child(
            div()
                .id("adjust-histogram")
                .debug_selector(|| "adjust-histogram".into())
                .h(px(HISTOGRAM_HEIGHT))
                .w_full()
                .rounded(px(4.0))
                .border_1()
                .border_color(border)
                .bg(bg)
                .child(
                    canvas(
                        |_, _, _| (),
                        move |b, _, window, _| {
                            if let Some(heights) = &drawn {
                                paint_histogram(b, heights, window);
                            }
                        },
                    )
                    .size_full(),
                ),
        )
}

/// The curves as columns over `b`, at the heights every front end draws
/// (`Histogram::heights`): luma, then red, green and blue.
fn paint_histogram(b: Bounds<Pixels>, heights: &[[f32; BINS]; 4], window: &mut Window) {
    let (w, h) = (f32::from(b.size.width), f32::from(b.size.height));
    let column = w / BINS as f32;
    let colors: [Hsla; 4] = [
        gpui::opaque_grey(0.6, 0.55),
        gpui::rgba(crate::color::srgba(0xff505099)).into(),
        gpui::rgba(crate::color::srgba(0x50e05099)).into(),
        gpui::rgba(crate::color::srgba(0x5080ff99)).into(),
    ];
    for (curve, color) in heights.iter().zip(colors) {
        for (i, &tall) in curve.iter().enumerate() {
            if tall == 0.0 {
                continue;
            }
            let tall = tall * h;
            let bar = Bounds {
                origin: point(b.origin.x + px(i as f32 * column), b.origin.y + px(h - tall)),
                size: size(px(column.max(1.0)), px(tall)),
            };
            window.paint_quad(fill(bar, color));
        }
    }
}
