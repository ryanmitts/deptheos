//! Replays fixed Adjust sessions (`deptheos_app::adjust::replay`) and
//! measures them: each change to its preview, its wait for the copies, and
//! each release. Prints a summary; `--out` writes every sample.
//! `script/adjust-replay.sh` runs it, on this machine or an Android phone.
//!
//! `adjust_replay [--size 7853x4619] [--only TEXT] [--out FILE] [--note KEY=VALUE]... [--memory] [--passes]`
//!
//! `--memory` samples memory as it runs, which costs time: a run of its own.
//! `--passes` prints each case's GPU time by pass, where the device times them.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use deptheos_app::adjust::replay::{Replay, Replayed, Step, cases};
use deptheos_app::engine::memory::footprint;
use deptheos_app::{Engine, Platform, Words};
use serde_json::{Value, json};

struct Options {
    size: [u32; 2],
    only: String,
    out: Option<String>,
    notes: BTreeMap<String, String>,
    memory: bool,
    passes: bool,
}

fn options() -> Options {
    let mut options = Options {
        size: [7853, 4619],
        only: String::new(),
        out: None,
        notes: BTreeMap::new(),
        memory: false,
        passes: false,
    };
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        let mut value = || args.next().unwrap_or_else(|| panic!("{arg} takes a value"));
        match arg.as_str() {
            "--size" => {
                let size = value();
                let (w, h) = size.split_once('x').expect("a size, such as 7853x4619");
                options.size = [w, h].map(|v| v.parse().expect("a number of pixels"));
            }
            "--only" => options.only = value(),
            "--out" => options.out = Some(value()),
            "--note" => {
                let note = value();
                let (key, value) = note.split_once('=').expect("KEY=VALUE");
                options.notes.insert(key.into(), value.into());
            }
            "--memory" => options.memory = true,
            "--passes" => options.passes = true,
            _ => panic!("unknown option {arg}"),
        }
    }
    options
}

/// The value `q` of the way through `ms`, sorted, by nearest rank.
fn rank(ms: &[f64], q: f64) -> f64 {
    ms[((ms.len() as f64 * q).ceil() as usize).clamp(1, ms.len()) - 1]
}

fn row(name: &str, mut ms: Vec<f64>) {
    if ms.is_empty() {
        return;
    }
    ms.sort_by(f64::total_cmp);
    let p99 = match ms.len() >= 100 {
        true => format!("{:>8.1}", rank(&ms, 0.99)),
        false => format!("{:>8}", "—"),
    };
    let [median, p95, most] = [0.5, 0.95, 1.0].map(|q| rank(&ms, q));
    println!("  {name:<42} {:>5} {median:>8.1} {p95:>8.1} {p99} {most:>8.1}", ms.len());
}

fn print(name: &str, replayed: &Replayed) {
    println!("{name}");
    let mut groups: BTreeMap<(&str, bool), Vec<_>> = BTreeMap::new();
    for change in &replayed.changes {
        groups.entry((change.label, change.during_full)).or_default().push(change);
    }
    for ((label, during), changes) in groups {
        let label = format!("{label}{}", if during { " [draw running]" } else { "" });
        row(&format!("{label}: to preview"), changes.iter().map(|c| c.latency).collect());
        row(&format!("{label}: wait for copies"), changes.iter().map(|c| c.view.waited).collect());
    }
    let mut releases: BTreeMap<&str, Vec<_>> = BTreeMap::new();
    for release in &replayed.releases {
        releases.entry(release.label).or_default().push(release);
    }
    for (label, all) in releases {
        row(&format!("{label}: on screen"), all.iter().filter_map(|r| r.on_screen).collect());
        row(&format!("{label}: settled"), all.iter().filter_map(|r| r.settled).collect());
        row(&format!("{label}: counted"), all.iter().filter_map(|r| r.counted).collect());
    }
    row("full picture: first draw", replayed.fulls.iter().map(|f| f.drew).collect());
    row("full picture: presented", replayed.fulls.iter().map(|f| f.presented).collect());
    row("full picture: again, in sRGB", replayed.fulls.iter().map(|f| f.again).collect());
    println!(
        "  {} skipped, {} full pictures dropped, {} stale ticks",
        replayed.skipped.len(),
        replayed.dropped,
        replayed.stale
    );
}

/// The most the process and the GPU's device held while `run` did, sampled
/// each millisecond, where the platform says.
fn peaks<T>(engine: &Engine, run: impl FnOnce() -> T) -> (T, Value) {
    let done = AtomicBool::new(false);
    std::thread::scope(|s| {
        let sampler = s.spawn(|| {
            let mut most = (0, 0);
            while !done.load(Ordering::Relaxed) {
                most.0 = most.0.max(footprint().unwrap_or(0));
                most.1 = most.1.max(engine.gpu().allocated_bytes().unwrap_or(0));
                std::thread::sleep(Duration::from_millis(1));
            }
            most
        });
        let out = run();
        done.store(true, Ordering::Relaxed);
        let (process, gpu) = sampler.join().expect("the sampler");
        println!("  peaks: process {} MB, GPU device {} MB", process >> 20, gpu >> 20);
        (out, json!({"process_bytes": process, "gpu_device_bytes": gpu}))
    })
}

/// The GPU's time in each pass since the last call.
fn passes(engine: &Engine) {
    let report = deptheos_gpu::profile::take_report(engine.gpu());
    if !report.gpu_supported {
        println!("  this device doesn't time its passes");
    }
    for stage in report.gpu {
        let ms = stage.total.as_secs_f64() * 1e3;
        let each = ms / f64::from(stage.count.max(1));
        println!("  pass {:<30} {:>6} × {each:>8.2} = {ms:>9.1} ms", stage.label, stage.count);
    }
}

fn main() {
    let options = options();
    let engine = Engine::new(Words::english(Platform::Desktop)).expect("a GPU engine");
    let gpu = &engine.gpu().adapter_info;
    println!("{}x{} on {} ({:?})", options.size[0], options.size[1], gpu.name, gpu.backend);
    let run = json!({
        "size": options.size, "gpu": gpu.name, "backend": format!("{:?}", gpu.backend),
        "driver": gpu.driver_info, "os": std::env::consts::OS,
        "debug_assertions": cfg!(debug_assertions), "logging": "none",
        "cores": deptheos_app::engine::work::cores(), "memory_sampled": options.memory,
        "notes": options.notes,
    });
    let dir = tempfile::tempdir().expect("a temporary folder");
    let replay = Replay::new(engine.clone(), dir.path(), options.size).expect("a replay");
    println!("  {:<42} {:>5} {:>8} {:>8} {:>8} {:>8}", "(ms)", "n", "median", "p95", "p99", "max");
    if options.passes {
        deptheos_gpu::profile::enable(engine.gpu());
    }
    let mut results = Vec::new();
    for case in cases(options.size) {
        if !case.name.contains(&options.only) && case.name != "warmup" {
            continue;
        }
        let ran = || replay.run(&case).unwrap_or_else(|e| panic!("{}: {e}", case.name));
        let (replayed, peak) = match options.memory {
            true => peaks(&engine, ran),
            false => (ran(), Value::Null),
        };
        print(&case.name, &replayed);
        if options.passes {
            passes(&engine);
        }
        let script: Vec<String> = case.steps.iter().take(24).map(describe).collect();
        results.push(json!({
            "name": case.name, "screen": format!("{:?}", case.screen),
            "view": format!("{:?}", case.shown), "base": format!("{:?}", case.base),
            "steps": case.steps.len(), "first_steps": script, "peak": peak,
            "measured": replayed.json(),
        }));
    }
    if let Some(out) = options.out {
        let all = json!({"run": run, "cases": results});
        std::fs::write(&out, serde_json::to_vec_pretty(&all).expect("JSON")).expect("the results");
        println!("every sample: {out}");
    }
}

/// `step` in short: a change by its exposure, as nothing else moves.
fn describe(step: &Step) -> String {
    match step {
        Step::Set(value, label) => format!("set exposure {:.4} ({label})", value.exposure),
        other => format!("{other:?}"),
    }
}
