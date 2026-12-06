//! Help ▸ Benchmark… dialog: times the live Pyramid + ECC stacking path on
//! the currently open stack or a bundled sample, and lets the user copy a
//! Markdown summary or save the JSON record for `web/measured/benchmarks/`.

use std::path::PathBuf;
use std::sync::Arc;

use deptheos_app::runs::bench::{self, BenchConfig, BenchProgress, BenchReport, MachineInfo};
use deptheos_app::{Cancel, Engine};
use futures::StreamExt as _;
use futures::channel::mpsc;
use gpui::prelude::*;
use gpui::{App, ClipboardItem, Context, EventEmitter, SharedString, Task, Window, div};
use gpui_kit::component::button::{Button, ButtonVariants as _};
use gpui_kit::component::radio::RadioGroup;
use gpui_kit::component::{ActiveTheme as _, Disableable as _, Sizable as _, h_flex, v_flex};

use crate::app::ModalDialog;
use crate::form::{heading, note, radio_row};
use crate::words::{Wording as _, say};

/// One selectable stack to benchmark.
#[derive(Clone, Debug)]
pub struct BenchSource {
    pub label: String,
    pub stack_name: String,
    pub paths: Vec<PathBuf>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum BenchMode {
    Quick,
    Thorough,
}

impl BenchMode {
    const ALL: [Self; 2] = [Self::Quick, Self::Thorough];

    fn config(self) -> BenchConfig {
        match self {
            Self::Quick => BenchConfig::quick(),
            Self::Thorough => BenchConfig::thorough(),
        }
    }

    fn label(self, cx: &App) -> String {
        match self {
            Self::Quick => say!(cx, "bench-mode-quick"),
            Self::Thorough => say!(cx, "bench-mode-thorough"),
        }
    }
}

pub enum BenchDialogEvent {
    SaveJson { filename: String, json: String },
    Close,
}

/// What the benchmark's thread sends.
enum Heard {
    Progress(BenchProgress),
    Done(Box<deptheos_app::Result<BenchReport>>),
}

/// Lifecycle: `Idle`, `Running`, `Canceling`, `Done` or `Failed`, changed
/// only by [`BenchDialog::set_state`]. Run Benchmark → `Running`; its
/// thread's result → `Done`, `Failed` or (canceled) `Idle`; Cancel →
/// `Canceling` → `Idle` once the thread ends, Run disabled meanwhile.
enum State {
    Idle,
    /// The task reads the thread's progress and result.
    Running {
        cancel: Cancel,
        progress: BenchProgress,
        _task: Task<()>,
    },
    /// Canceled; the task waits for the thread to end.
    Canceling {
        _task: Task<()>,
    },
    Done {
        report: Box<BenchReport>,
        copied: bool,
    },
    Failed(String),
}

impl State {
    fn name(&self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Running { .. } => "running",
            Self::Canceling { .. } => "canceling",
            Self::Done { .. } => "done",
            Self::Failed(_) => "failed",
        }
    }
}

pub struct BenchDialog {
    engine: Arc<Engine>,
    sources: Vec<BenchSource>,
    selected_source: usize,
    mode: BenchMode,
    state: State,
}

impl EventEmitter<BenchDialogEvent> for BenchDialog {}

impl BenchDialog {
    pub fn new(engine: Arc<Engine>, sources: Vec<BenchSource>) -> Self {
        Self { engine, sources, selected_source: 0, mode: BenchMode::Quick, state: State::Idle }
    }

    /// The only place [`Self::state`] changes: `to` makes the next from
    /// the one it replaces.
    fn change(&mut self, to: impl FnOnce(State) -> State) {
        let old = std::mem::replace(&mut self.state, State::Idle);
        let from = old.name();
        self.state = to(old);
        tracing::debug!("benchmark: {from} -> {}", self.state.name());
    }

    fn set_state(&mut self, state: State) {
        self.change(|_| state);
    }

    /// A run or its cancel is under way.
    fn is_busy(&self) -> bool {
        matches!(self.state, State::Running { .. } | State::Canceling { .. })
    }

    fn can_run(&self) -> bool {
        !self.is_busy() && !self.sources.is_empty()
    }

    fn start(&mut self, cx: &mut Context<Self>) {
        if !self.can_run() {
            return;
        }
        let Some(source) = self.sources.get(self.selected_source).cloned() else { return };
        if source.paths.len() < 2 {
            self.set_state(State::Failed(say!(cx, "bench-too-few-frames")));
            cx.notify();
            return;
        }
        let cancel = Cancel::root();
        let worker_cancel = cancel.clone();
        let engine = self.engine.clone();
        let config = self.mode.config();
        let (tx, mut rx) = mpsc::unbounded();
        let spawned = crate::work::thread("bench").spawn(move || {
            let machine = MachineInfo::detect(engine.gpu());
            let mut on_progress = |p: BenchProgress| {
                let _ = tx.unbounded_send(Heard::Progress(p));
            };
            let result = bench::run_bench(
                &engine,
                source.stack_name,
                &source.paths,
                config,
                machine,
                None,
                &worker_cancel,
                &mut on_progress,
            );
            let _ = tx.unbounded_send(Heard::Done(Box::new(result)));
        });
        if let Err(e) = spawned {
            tracing::error!("the benchmark's thread didn't start: {e}");
            let lead = say!(cx, "bench-failed");
            let text = crate::notices::fault(cx.wording(), &lead, &e.to_string()).text;
            self.set_state(State::Failed(text));
            cx.notify();
            return;
        }

        let task = cx.spawn(async move |this, cx| {
            let mut result = None;
            while let Some(heard) = rx.next().await {
                match heard {
                    Heard::Progress(p) => {
                        let shown = this.update(cx, |this, cx| {
                            if let State::Running { progress, .. } = &mut this.state
                                && *progress != p
                            {
                                *progress = p;
                                cx.notify();
                            }
                        });
                        if shown.is_err() {
                            return;
                        }
                    }
                    Heard::Done(done) => result = Some(*done),
                }
            }
            this.update(cx, |this, cx| this.ended(result, cx)).ok();
        });
        self.set_state(State::Running { cancel, progress: BenchProgress::Warmup, _task: task });
        cx.notify();
    }

    /// The thread ended with `result`, none if it panicked.
    fn ended(&mut self, result: Option<deptheos_app::Result<BenchReport>>, cx: &mut Context<Self>) {
        let lead = say!(cx, "bench-failed");
        let next = match (&self.state, result) {
            (State::Canceling { .. }, _) => State::Idle,
            (_, Some(Ok(report))) => State::Done { report: Box::new(report), copied: false },
            (_, Some(Err(deptheos_app::Error::Core(deptheos_app::CoreError::Canceled)))) => {
                State::Idle
            }
            (_, Some(Err(e))) => {
                tracing::warn!("the benchmark failed: {e}");
                State::Failed(crate::notices::notice(cx.wording(), &lead, &e).text)
            }
            (_, None) => State::Failed(
                crate::notices::fault(cx.wording(), &lead, "the benchmark's thread panicked").text,
            ),
        };
        self.change(|old| {
            // This task, which ends now.
            if let State::Running { _task: task, .. } | State::Canceling { _task: task } = old {
                task.detach();
            }
            next
        });
        cx.notify();
    }

    fn cancel_run(&mut self, cx: &mut Context<Self>) {
        let State::Running { cancel, .. } = &self.state else { return };
        cancel.cancel();
        self.change(|old| match old {
            State::Running { _task, .. } => State::Canceling { _task },
            other => other,
        });
        cx.notify();
    }

    fn progress_line(progress: &BenchProgress, cx: &App) -> String {
        match progress {
            BenchProgress::Warmup => say!(cx, "bench-warmup"),
            BenchProgress::Cooldown { round, total_rounds, seconds_left } => say!(
                cx,
                "bench-cooldown",
                round = round.to_string(),
                total = total_rounds.to_string(),
                seconds = seconds_left.to_string()
            ),
            BenchProgress::Running { round, total_rounds, frame, frames } => say!(
                cx,
                "bench-running",
                round = round.to_string(),
                total = total_rounds.to_string(),
                frame = frame.to_string(),
                frames = frames.to_string()
            ),
        }
    }

    fn json_filename(report: &BenchReport) -> String {
        let slug = |s: &str| {
            s.chars()
                .map(|c| if c.is_ascii_alphanumeric() { c.to_ascii_lowercase() } else { '-' })
                .collect::<String>()
                .trim_matches('-')
                .to_string()
        };
        format!(
            "{}-{}-{}.json",
            slug(&report.label),
            slug(&report.stack.name),
            report.stack.format.to_ascii_lowercase()
        )
    }
}

impl Drop for BenchDialog {
    fn drop(&mut self) {
        if let State::Running { cancel, .. } = &self.state {
            cancel.cancel();
        }
    }
}

impl Render for BenchDialog {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let muted = cx.theme().muted_foreground;
        let busy = self.is_busy();
        let running = matches!(self.state, State::Running { .. });
        const SOURCE_SLOTS: [usize; 4] = [0, 1, 2, 3];
        let indices = &SOURCE_SLOTS[..self.sources.len().min(SOURCE_SLOTS.len())];
        let source_labels: Vec<String> = self.sources.iter().map(|s| s.label.clone()).collect();

        let body = match &self.state {
            State::Idle | State::Canceling { .. } => div().into_any_element(),
            State::Running { progress, .. } => v_flex()
                .gap_1()
                .p_3()
                .rounded_md()
                .bg(cx.theme().secondary)
                .child(div().text_sm().child(Self::progress_line(progress, cx)))
                .into_any_element(),
            State::Failed(msg) => div()
                .text_sm()
                .text_color(cx.theme().danger_foreground)
                .child(msg.clone())
                .into_any_element(),
            State::Done { report, copied } => {
                let r = &report.run;
                let s = &report.stack;
                let copied = *copied;
                let md = report.to_markdown();
                let json = report.to_json();
                let filename = Self::json_filename(report);
                v_flex()
                    .gap_2()
                    .p_3()
                    .rounded_md()
                    .bg(cx.theme().secondary)
                    .child(div().text_sm().font_weight(gpui::FontWeight::SEMIBOLD).child(say!(
                        cx,
                        "bench-result",
                        seconds = format!("{:.2}", r.seconds),
                        speed = format!("{:.0}", r.mpx_per_s),
                        per_frame = format!("{:.1}", r.ms_per_frame)
                    )))
                    .child(note(
                        say!(
                            cx,
                            "bench-result-details",
                            fastest = format!("{:.2}", r.fastest),
                            slowest = format!("{:.2}", r.slowest),
                            frames = s.frames.to_string(),
                            width = s.width.to_string(),
                            height = s.height.to_string(),
                            format = s.format.clone(),
                            megapixels = format!("{:.1}", s.megapixels),
                            label = report.label.clone()
                        ),
                        muted,
                    ))
                    .child(
                        h_flex()
                            .gap_2()
                            .pt_1()
                            .child(
                                Button::new("bench-copy")
                                    .small()
                                    .label(if copied {
                                        say!(cx, "bench-copied")
                                    } else {
                                        say!(cx, "bench-copy")
                                    })
                                    .on_click(cx.listener(move |this, _, _, cx| {
                                        cx.write_to_clipboard(ClipboardItem::new_string(
                                            md.clone(),
                                        ));
                                        if let State::Done { copied, .. } = &mut this.state {
                                            *copied = true;
                                        }
                                        cx.notify();
                                    })),
                            )
                            .child(
                                Button::new("bench-save-json")
                                    .small()
                                    .label(say!(cx, "bench-save-json"))
                                    .on_click(cx.listener(move |_, _, _, cx| {
                                        cx.emit(BenchDialogEvent::SaveJson {
                                            filename: filename.clone(),
                                            json: json.clone(),
                                        });
                                    })),
                            ),
                    )
                    .into_any_element()
            }
        };

        v_flex()
            .w_full()
            .gap_3()
            .child(note(say!(cx, "bench-intro"), muted))
            .when(!self.sources.is_empty(), |el| {
                el.child(heading(say!(cx, "bench-stack-heading"))).child(radio_row(
                    RadioGroup::vertical("bench-source"),
                    indices,
                    move |i| source_labels[i].clone(),
                    self.selected_source,
                    move |_| !busy,
                    cx.listener(|this, &idx: &usize, _, cx| {
                        this.selected_source = idx;
                        cx.notify();
                    }),
                ))
            })
            .when(self.sources.is_empty(), |el| el.child(note(say!(cx, "bench-no-stack"), muted)))
            .child(heading(say!(cx, "bench-mode-heading")))
            .child(radio_row(
                RadioGroup::vertical("bench-mode"),
                &BenchMode::ALL,
                {
                    let labels = BenchMode::ALL.map(|m| m.label(cx));
                    move |m| labels[m as usize].clone()
                },
                self.mode,
                move |_| !busy,
                cx.listener(|this, mode: &BenchMode, _, cx| {
                    this.mode = *mode;
                    cx.notify();
                }),
            ))
            .child(body)
            .child(
                h_flex()
                    .justify_end()
                    .gap_2()
                    .pt_2()
                    .child(
                        Button::new("bench-close")
                            .label(if busy {
                                say!(cx, "button-cancel")
                            } else {
                                say!(cx, "bench-close")
                            })
                            .disabled(!running && busy)
                            .on_click(cx.listener(move |this, _, _, cx| match this.state {
                                State::Running { .. } => this.cancel_run(cx),
                                State::Canceling { .. } => {}
                                _ => cx.emit(BenchDialogEvent::Close),
                            })),
                    )
                    .child(
                        Button::new("bench-run")
                            .label(match self.state {
                                State::Running { .. } => say!(cx, "bench-running-button"),
                                State::Canceling { .. } => say!(cx, "bench-canceling"),
                                _ => say!(cx, "bench-run"),
                            })
                            .primary()
                            .disabled(!self.can_run())
                            .on_click(cx.listener(|this, _, _, cx| this.start(cx))),
                    ),
            )
    }
}

impl ModalDialog for BenchDialog {
    const WIDTH: f32 = 480.0;

    fn title(cx: &App) -> SharedString {
        say!(cx, "bench-title").into()
    }

    fn confirm(&mut self, cx: &mut Context<Self>) {
        self.start(cx);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::{engine, wait_until, write_frames};
    use gpui::TestAppContext;

    /// A canceled benchmark waits for its thread before Run is offered
    /// again, so two never run at once.
    #[gpui::test]
    fn a_canceled_benchmark_waits_for_its_thread(cx: &mut TestAppContext) {
        let Some(engine) = engine() else { return };
        cx.executor().allow_parking();
        cx.update(|cx| crate::words::install(crate::words::DesktopWords::english(), cx));
        let dir = tempfile::tempdir().unwrap();
        let paths = write_frames(dir.path(), 3);
        let source = BenchSource { label: "test".into(), stack_name: "test".into(), paths };
        let dialog = cx.new(|_| BenchDialog::new(engine, vec![source]));
        dialog.update(cx, |d, cx| d.start(cx));
        dialog.update(cx, |d, cx| {
            assert!(matches!(d.state, State::Running { .. }));
            d.cancel_run(cx);
            assert!(matches!(d.state, State::Canceling { .. }));
            assert!(!d.can_run(), "Run waits for the thread");
            d.start(cx);
            assert!(matches!(d.state, State::Canceling { .. }), "no second run");
        });
        wait_until(cx, "the thread to end", |cx| {
            dialog.read_with(cx, |d, _| matches!(d.state, State::Idle))
        });
        assert!(dialog.read_with(cx, |d, _| d.can_run()));
    }
}
