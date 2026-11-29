# ADR-102: Releases are native packages for the platforms the owner tests on; the app points to updates and carries the CLI

## Status

Accepted.

## Context

Deptheos ships the desktop app for macOS, Windows and Linux, and the iOS and Android apps, from one repository. Users need the app, the `deptheos` command-line tool (ADR-103) and a way to learn of a new version. Focus stacking holds many full-resolution frames in system and GPU memory (ADR-111), and every platform build is checked on real hardware before a release (ADR-113).

## Decision

### Platforms and floors

- **macOS:** Apple silicon (`aarch64-apple-darwin`) only, macOS 27.0 or later. `script/bundle-mac.sh` sets `MACOSX_DEPLOYMENT_TARGET`, the icon target and `LSMinimumSystemVersion` from one floor. The floor follows the test Mac rather than the oldest OS the code might compile for.
- **iPhone and iPad:** iOS and iPadOS 26.0 or later.
- **Android phones:** Android 13 (API 33) or later, `arm64-v8a` only, with a Vulkan GPU. Released through `script/android-release.sh` with Play App Signing (ADR-175), outside the GitHub workflow.
- **Windows:** `x86_64`, built with MSVC, Windows 10 or later.
- **Linux, as a preview:** `x86_64` and `arm64`, each built natively on Ubuntu 22.04 so packages run on any distribution with `glibc` 2.35 or newer.

### One tag, every platform

- A `v*` tag pushed to the public repository runs `.github/workflows/release.yml`, which builds each platform on its own runner and drafts a GitHub release; the owner edits the notes and publishes it. Run manually, the workflow produces a test build whose files stay workflow artifacts.
- The workflow refuses a tag that does not match the workspace version, and a tag build refuses a Mac build without the signing secrets. Every action is pinned to a commit.
- The draft holds the packages, the full source tarball including the LibRaw submodule for the GPL and CDDL (since GitHub's own source downloads omit submodules), and `SHA256SUMS.txt`. Debug symbols (dSYMs, PDBs) stay workflow artifacts, out of the release.
- The iOS app builds in the same workflow with the same version; on a tag, with the App Store Connect key, it is signed and uploaded to TestFlight. The desktop release does not wait for it.

### Native packages

- **macOS:** a signed, notarized DMG of `Deptheos.app`, with bundle ID `com.deptheos.Deptheos`.
- **Windows:** a per-user Inno Setup installer and a portable zip, with the C++ runtime DLLs beside the executable. Both are unsigned.
- **Linux:** `.deb`, `.rpm` and a tarball for each architecture.

### The update check only points

At startup (when enabled in preferences) and from Check for Updates, the desktop app asks GitHub for the latest published release (ignoring drafts), compares versions with semver and, for a newer one, opens its release page. The URL is built from the repository constant and the validated tag so a response cannot redirect Download elsewhere. The request sends only the app's version in the User-Agent and times out after 15 s. Nothing is downloaded or installed.

### The CLI ships inside the app

`deptheos` sits in `Deptheos.app/Contents/MacOS`, and Install Command Line Tool links `/usr/local/bin/deptheos` to it. On Windows it sits beside the executable, and the installer can add it to the user's `PATH`. The Linux packages install it in `/usr/bin`.

## Alternatives considered

### Intel Macs, older iOS versions, or Windows on ARM

Without test hardware, GPU driver and memory limits would ship untested. iOS 26 also provides `BGContinuedProcessingTask` for background stacking (ADR-165) and devices with enough memory for multi-frame stacks.

### Ship only the app and leave the CLI to build from source

Shipping `deptheos` in every package gives users the CLI without a Rust and C++ toolchain, and the macOS symlink into `Deptheos.app` keeps it updated with the app.

### A self-updater

Opening the release page avoids signing an update feed and maintaining self-replacement across macOS, Windows and Linux package managers.

### Windows code signing

Not done: there is no certificate. The workflow marks where signing fits if a certificate is added.

## Consequences

- Releases are tagged on the public repository (`ryanmitts/deptheos`), which the update check queries.
- The Windows installer's `AppId` and the macOS bundle ID never change, so upgrades and uninstalls match across releases.
- Every desktop package carries a matching `deptheos-gui` and `deptheos`.
- Building for macOS 27 requires the macOS 27 SDK (Xcode 27), including on the release runner.
- Android releases are built and uploaded separately through `script/android-release.sh` (ADR-175).

## Code

- `.github/workflows/release.yml`
- `script/version.sh`
- `script/source-tarball.sh`
- `script/bundle-mac.sh`
- `script/bundle-windows.ps1`
- `script/bundle-linux.sh`
- `script/android-release.sh`
- `packaging/windows/deptheos.iss`
- `ios/build-xcframework.sh`
- `ios/DeptheosMobile.xcodeproj`
- `ios/ExportOptions.plist`
- `android/build-engine.sh`
- `android/app/build.gradle.kts`
- `crates/deptheos_gpui/src/updates.rs`
- `crates/deptheos_gpui/src/app/command_line_tool.rs`
