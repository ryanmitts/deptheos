//! The diagnostic log ([`deptheos_logs`]) for the phones:
//! installed at launch into the app's cache (`Library/Caches/Logs` on iOS),
//! the app's lines forwarded in
//! ([`log_line`]), verbose on request, zipped for a bug report.
//! [`crash_on_purpose`] tests what a crash leaves (`docs/crash-testing.md`).

use std::path::{Path, PathBuf};
use std::sync::Arc;

use deptheos_app::words::ios::Line;
use deptheos_logs::on_purpose::{self, Kind};
use deptheos_logs::{self as logs, App};

use deptheos_app::Words as AppWords;
use deptheos_app::engine::work::Lane;

use crate::request::{Ask, on_pool};
use crate::{EngineError, Request, Result, Words};

/// What each launch's header names the app.
const APP_NAME: &str =
    if cfg!(target_os = "android") { "Deptheos (Android)" } else { "Deptheos (iOS)" };

/// Set up the log on the pool: stderr (Xcode's console; nowhere in an
/// Android app) and a file per launch in `directory`, headed with `version`,
/// `build` and the engine's commit. Call at launch, before the engine; only
/// the first install counts (this or the engine's file-less fallback).
#[uniffi::export]
pub async fn install_logging(directory: PathBuf, version: String, build: String) {
    let install = move || {
        let build = with_engine(&build);
        let app = App { name: APP_NAME, version: &version, build: &build, memory: memory() };
        logs::install(&app, Some(&directory));
        deptheos_app::route_logs_to_tracing();
        Ok(())
    };
    let words = AppWords::english(crate::PLATFORM);
    // Failing leaves stderr only, as the fallback does.
    let _ =
        on_pool(&words, &Request::lasting(), Lane::Interactive, Ask::Own("log-install"), install)
            .await;
}

/// A kind of crash on purpose ([`on_purpose::Kind`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CrashKind {
    /// A Rust panic in this call: the bridge makes it a Swift error this
    /// non-throwing call can't return, which ends the app.
    Panic,
    /// A Rust panic on a thread of its own: logged; the app goes on.
    ThreadPanic,
    /// `abort()`: a native crash, no panic.
    Abort,
    /// A bad access: a native crash, `EXC_BAD_ACCESS`.
    Fault,
}

/// Crash as `kind` says, to test the log and the system's crash report.
/// Offered only in Debug and TestFlight builds.
#[uniffi::export]
pub fn crash_on_purpose(kind: CrashKind) {
    on_purpose::crash(match kind {
        CrashKind::Panic => Kind::Panic,
        CrashKind::ThreadPanic => Kind::ThreadPanic,
        CrashKind::Abort => Kind::Abort,
        CrashKind::Fault => Kind::Fault,
    });
}

/// The fallback when the app never installed the log: stderr only, so the
/// engine's lines reach Xcode's console.
pub(crate) fn install_fallback() {
    let build = with_engine("");
    let app =
        App { name: APP_NAME, version: env!("CARGO_PKG_VERSION"), build: &build, memory: memory() };
    logs::install(&app, None);
    deptheos_app::route_logs_to_tracing();
}

/// Physical memory, for the log's header.
fn memory() -> u64 {
    deptheos_app::engine::memory::physical()
}

/// The app's `build` and the commit the engine was built from, which can
/// lag the app's: "0, engine 0cddeee".
fn with_engine(build: &str) -> String {
    let engine = option_env!("DEPTHEOS_GIT_COMMIT").unwrap_or("unknown");
    match build {
        "" => format!("engine {engine}"),
        build => format!("{build}, engine {engine}"),
    }
}

/// Debug detail for Deptheos's own code on or off, until the app quits.
/// Nothing without an installed log.
#[uniffi::export]
pub fn set_verbose_logging(on: bool) {
    if let Some(logs) = logs::installed() {
        logs.set_verbose(on);
    }
}

/// Whether the log has debug detail now.
#[uniffi::export]
pub fn verbose_logging() -> bool {
    logs::installed().is_some_and(logs::Logs::is_verbose)
}

/// Zip the kept log files into `path` on the pool, for the user to send.
/// Fails when this launch has no log file, saying so in `words`' language.
#[uniffi::export]
pub async fn write_diagnostics(
    request: Arc<Request>,
    path: PathBuf,
    words: Arc<Words>,
) -> Result<()> {
    let said = words.clone();
    let write = move || zip_logs(&path, &said.words);
    on_pool(&words.words, &request, Lane::Background, Ask::Own("diagnostics"), write).await
}

fn zip_logs(path: &Path, words: &AppWords) -> Result<()> {
    // Installed without a file when the engine started first: nothing to
    // send either way.
    let Some(logs) = logs::installed().filter(|l| l.dir().is_some()) else {
        tracing::error!("no diagnostics: this launch has no log file");
        return Err(EngineError::user(Line::NoLogFile, words));
    };
    logs.write_bundle(path, &[]).map_err(|e| {
        tracing::error!("diagnostics not written: {e}");
        let line = match e.kind() {
            std::io::ErrorKind::StorageFull => Line::DeviceFull,
            _ => Line::TryAgain,
        };
        EngineError::user(line, words)
    })
}

/// How much a line from the app matters, as `os.Logger`'s and `android.util.Log`'s levels.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum LogLevel {
    Debug,
    Info,
    Warning,
    Error,
}

/// The target the app's own lines are logged under.
const APP_TARGET: &str =
    if cfg!(target_os = "android") { "deptheos::android" } else { "deptheos::ios" };

/// One line from the app (`category` is its logger's category) into the
/// log under [`APP_TARGET`], so its debug lines show only while verbose.
#[uniffi::export]
pub fn log_line(level: LogLevel, category: String, message: String) {
    match level {
        LogLevel::Debug => tracing::debug!(target: APP_TARGET, "{category}: {message}"),
        LogLevel::Info => tracing::info!(target: APP_TARGET, "{category}: {message}"),
        LogLevel::Warning => tracing::warn!(target: APP_TARGET, "{category}: {message}"),
        LogLevel::Error => tracing::error!(target: APP_TARGET, "{category}: {message}"),
    }
}
