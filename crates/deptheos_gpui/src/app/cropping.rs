//! Adjust's crop tool on the desktop (ADR-136): C opens it over the
//! picture uncropped, its handles drag the crop and a drag outside it
//! turns the picture under it (`viewer/input.rs`), the panel's section
//! picks the aspect, straightens, turns, flips and resets; Done or
//! Return keeps the crop, Esc puts back the reframe it opened on. Each
//! drag is set while it moves and committed on release; each turn, flip,
//! reset or shape is one commit.

use deptheos_app::adjust::crop::{Aspect, CropFrame, Guide};
use deptheos_app::reframe::Reframe;
use gpui::prelude::*;
use gpui::{Context, FontWeight, div, px};
use gpui_kit::component::button::{Button, ButtonVariants as _};
use gpui_kit::component::input::{Escape as InputEscape, Input};
use gpui_kit::component::menu::{DropdownMenu as _, PopupMenuItem};
use gpui_kit::component::{Selectable as _, Sizable as _, h_flex, v_flex};

use super::AppView;
use super::actions::*;
use crate::adjust::{AdjustTool, Control};
use crate::prefs::{prefs, update_prefs};
use crate::words::{Wording as _, say};

impl AppView {
    /// The value's reframe now, while Adjust is open on a render.
    fn reframe_now(&self, cx: &gpui::App) -> Option<Reframe> {
        self.adjusting()?;
        self.adjust.read(cx).reframe()
    }

    /// `reframe` as one change, if it is one, with any drag going on: one
    /// back where it began ends too.
    fn reframe_to(&mut self, reframe: Reframe, cx: &mut Context<Self>) {
        let Some(now) = self.reframe_now(cx) else { return };
        let adjust = self.adjust.read(cx);
        if now != reframe {
            tracing::debug!("crop: {reframe:?}");
            adjust.set_reframe(reframe);
        }
        adjust.commit();
    }

    /// The crop tool's aspect, while it is open.
    fn crop_aspect(&self, cx: &gpui::App) -> Option<Aspect> {
        match self.adjust.read(cx).tool() {
            AdjustTool::Crop { aspect, .. } => Some(aspect),
            _ => None,
        }
    }

    /// C or the Crop button: the crop tool open, or kept and closed.
    pub(super) fn toggle_crop(&mut self, cx: &mut Context<Self>) {
        let Some(opened) = self.reframe_now(cx) else { return };
        if self.crop_aspect(cx).is_some() {
            return self.crop_done(cx);
        }
        // A crop already made keeps its shape free; none starts at the
        // picture's own.
        let aspect = if opened.crop.is_some() { Aspect::Free } else { Aspect::Original };
        self.set_adjust_tool(AdjustTool::Crop { opened, aspect }, cx);
    }

    /// Done or Return: the crop kept, the sliders back.
    pub(super) fn crop_done(&mut self, cx: &mut Context<Self>) {
        if self.crop_aspect(cx).is_some() {
            self.set_adjust_tool(AdjustTool::Sliders, cx);
        }
    }

    /// Esc in the crop tool: the reframe it opened on, back as one change.
    /// `false` when the tool isn't open.
    pub(super) fn cancel_crop(&mut self, cx: &mut Context<Self>) -> bool {
        let AdjustTool::Crop { opened, .. } = self.adjust.read(cx).tool() else { return false };
        self.adjust.update(cx, |a, cx| a.leave_angle(false, cx));
        self.reframe_to(opened, cx);
        self.set_adjust_tool(AdjustTool::Sliders, cx);
        true
    }

    /// ⌘[ or ⌘], or the buttons: a quarter turn as shown, the aspect
    /// turned with the picture.
    pub(super) fn turn(&mut self, right: bool, cx: &mut Context<Self>) {
        let Some(now) = self.reframe_now(cx) else { return };
        self.reframe_to(if right { now.turned_right() } else { now.turned_left() }, cx);
        if let AdjustTool::Crop { opened, aspect } = self.adjust.read(cx).tool() {
            self.set_adjust_tool(AdjustTool::Crop { opened, aspect: aspect.turned() }, cx);
        }
    }

    /// A mirror as shown, left to right or top to bottom.
    pub(super) fn flip(&mut self, vertical: bool, cx: &mut Context<Self>) {
        let Some(now) = self.reframe_now(cx) else { return };
        let flipped = if vertical { now.flipped_vertically() } else { now.flipped_horizontally() };
        self.reframe_to(flipped, cx);
    }

    /// Reset Crop: no angle, crop, turn or flip.
    pub(super) fn reset_crop(&mut self, cx: &mut Context<Self>) {
        self.reframe_to(Reframe::NONE, cx);
        if let AdjustTool::Crop { opened, .. } = self.adjust.read(cx).tool() {
            self.set_adjust_tool(AdjustTool::Crop { opened, aspect: Aspect::Original }, cx);
        }
    }

    /// An aspect picked: the crop the largest of its shape inside the one
    /// now, centered.
    pub(super) fn set_aspect(&mut self, aspect: Aspect, cx: &mut Context<Self>) {
        let AdjustTool::Crop { opened, .. } = self.adjust.read(cx).tool() else { return };
        self.set_adjust_tool(AdjustTool::Crop { opened, aspect }, cx);
        let (Some(now), Some(picture)) = (self.reframe_now(cx), self.viewer.read(cx).picture())
        else {
            return;
        };
        let frame = CropFrame::of(picture, now);
        self.reframe_to(frame.reframed(frame.shaped(frame.area(), aspect)), cx);
    }

    /// X: the aspect's width and height swapped.
    pub(super) fn swap_aspect(&mut self, cx: &mut Context<Self>) {
        if let Some(aspect) = self.crop_aspect(cx) {
            self.set_aspect(aspect.turned(), cx);
        }
    }

    /// O: the next of the crop's guides, remembered.
    pub(super) fn next_guide(&mut self, cx: &mut Context<Self>) {
        if self.crop_aspect(cx).is_some() {
            self.set_guide(prefs(cx).crop.guide.next(), cx);
        }
    }

    /// The lines drawn over the crop, remembered.
    fn set_guide(&mut self, guide: Guide, cx: &mut Context<Self>) {
        update_prefs(cx, |p| p.crop.guide = guide);
        self.viewer.update(cx, |_, cx| cx.notify());
        cx.notify();
    }

    /// A crop handle dragged, or the picture turned under the crop: the
    /// reframe shown, a change going on.
    pub(super) fn crop_moved(&mut self, reframe: Reframe, cx: &mut Context<Self>) {
        if self.crop_aspect(cx).is_some() {
            self.adjust.read(cx).set_reframe(reframe);
        }
    }

    /// The crop handle or the picture released: the change ends.
    pub(super) fn crop_released(&mut self, cx: &mut Context<Self>) {
        self.adjust.read(cx).commit();
    }

    /// The panel's Crop section: a button opening the tool, or the tool's
    /// aspects, guide, angle, turns, flips, Reset Crop and Done.
    pub(super) fn render_crop_section(&self, cx: &mut Context<Self>) -> gpui::Div {
        let ctx = Some(ADJUST_KEY_CONTEXT);
        let heading =
            div().text_xs().font_weight(FontWeight::SEMIBOLD).child(say!(cx, "adjust-crop"));
        let Some(chosen) = self.crop_aspect(cx) else {
            return v_flex().gap_2().child(
                h_flex().justify_between().items_center().child(heading).child(
                    Button::new("adjust-crop-open")
                        .label(say!(cx, "adjust-crop-open"))
                        .xsmall()
                        .outline()
                        .tooltip_with_action(say!(cx, "adjust-crop-tooltip"), &ToggleCrop, ctx)
                        .on_click(cx.listener(|this, _, _, cx| this.toggle_crop(cx))),
                ),
            );
        };
        let mut aspects = h_flex().flex_wrap().gap_1();
        for (i, choice) in Aspect::CHOICES.into_iter().enumerate() {
            // A ratio shows the way it is turned now.
            let shown = if choice.same_choice(chosen) { chosen } else { choice };
            aspects = aspects.child(
                Button::new(("adjust-aspect", i))
                    .label(aspect_label(shown, cx))
                    .xsmall()
                    .ghost()
                    .selected(choice.same_choice(chosen))
                    .on_click(cx.listener(move |this, _, _, cx| this.set_aspect(shown, cx))),
            );
        }
        let custom = matches!(chosen, Aspect::Custom(..));
        aspects = aspects.child(match self.adjust.read(cx).typing_ratio().cloned() {
            Some(input) => div()
                .w(px(72.0))
                .on_action(cx.listener(|this, _: &InputEscape, window, cx| {
                    this.adjust.update(cx, |a, cx| a.drop_ratio(window, cx))
                }))
                .child(Input::new(&input).xsmall())
                .into_any_element(),
            None => Button::new("adjust-aspect-custom")
                .label(if custom {
                    aspect_label(chosen, cx)
                } else {
                    say!(cx, "adjust-aspect-custom")
                })
                .xsmall()
                .ghost()
                .selected(custom)
                .tooltip(say!(cx, "adjust-aspect-custom-tooltip"))
                .on_click(cx.listener(|this, _, window, cx| {
                    this.adjust.update(cx, |a, cx| a.start_typing_ratio(window, cx))
                }))
                .into_any_element(),
        });
        aspects = aspects.when(chosen.swaps(), |row| {
            row.child(
                Button::new("adjust-aspect-swap")
                    .label("⇄")
                    .xsmall()
                    .ghost()
                    .tooltip_with_action(say!(cx, "adjust-aspect-swap-tooltip"), &SwapAspect, ctx)
                    .on_click(cx.listener(|this, _, _, cx| this.swap_aspect(cx))),
            )
        });
        let button =
            |id: &'static str, label: String| Button::new(id).label(label).xsmall().outline();
        let turns = h_flex()
            .flex_wrap()
            .gap_1()
            .child(
                button("adjust-turn-left", say!(cx, "adjust-turn-left"))
                    .tooltip_with_action(say!(cx, "adjust-turn-left"), &TurnLeft, ctx)
                    .on_click(cx.listener(|this, _, _, cx| this.turn(false, cx))),
            )
            .child(
                button("adjust-turn-right", say!(cx, "adjust-turn-right"))
                    .tooltip_with_action(say!(cx, "adjust-turn-right"), &TurnRight, ctx)
                    .on_click(cx.listener(|this, _, _, cx| this.turn(true, cx))),
            )
            .child(
                button("adjust-flip-horizontal", say!(cx, "adjust-flip-horizontal"))
                    .on_click(cx.listener(|this, _, _, cx| this.flip(false, cx))),
            )
            .child(
                button("adjust-flip-vertical", say!(cx, "adjust-flip-vertical"))
                    .on_click(cx.listener(|this, _, _, cx| this.flip(true, cx))),
            );
        let now = prefs(cx).crop.guide;
        let weak = cx.weak_entity();
        let guides = h_flex().child(
            Button::new("adjust-guide")
                .label(say!(cx, "adjust-guide", guide = now.label(cx.wording().shared())))
                .xsmall()
                .outline()
                .dropdown_caret(true)
                .tooltip_with_action(say!(cx, "adjust-guide-tooltip"), &NextGuide, ctx)
                .dropdown_menu(move |mut menu, _, cx| {
                    let words = cx.wording().clone();
                    let now = prefs(cx).crop.guide;
                    for guide in Guide::ALL {
                        let weak = weak.clone();
                        menu = menu.item(
                            PopupMenuItem::new(guide.label(words.shared()))
                                .checked(guide == now)
                                .on_click(move |_, _, cx| {
                                    weak.update(cx, |this, cx| this.set_guide(guide, cx)).ok();
                                }),
                        );
                    }
                    menu
                }),
        );
        let ends = h_flex()
            .justify_between()
            .child(
                Button::new("adjust-reset-crop")
                    .label(say!(cx, "adjust-reset-crop"))
                    .xsmall()
                    .ghost()
                    .on_click(cx.listener(|this, _, _, cx| this.reset_crop(cx))),
            )
            .child(
                Button::new("adjust-crop-done")
                    .label(say!(cx, "adjust-crop-done"))
                    .xsmall()
                    .primary()
                    .tooltip_with_action(say!(cx, "adjust-crop-done-tooltip"), &CropDone, ctx)
                    .on_click(cx.listener(|this, _, _, cx| this.crop_done(cx))),
            );
        v_flex()
            .gap_2()
            .child(heading)
            .child(aspects)
            .child(guides)
            .children(self.slider_row(Control::Angle, cx))
            .child(turns)
            .child(ends)
    }
}

/// "Original", "Free", "4:5", "2.39:1".
fn aspect_label(aspect: Aspect, cx: &gpui::App) -> String {
    match aspect.sides() {
        Some((w, h)) => say!(cx, "adjust-aspect-ratio", width = w, height = h),
        None if aspect == Aspect::Free => say!(cx, "adjust-aspect-free"),
        None => say!(cx, "adjust-aspect-original"),
    }
}
