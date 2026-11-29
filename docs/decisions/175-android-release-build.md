# ADR-175: An Android release is shrunk by R8, carries the engine's release build, and is signed with an upload key kept outside the repository for Play App Signing

## Status

Accepted. Extends ADR-173. The application id, `com.deptheos.app`, is not yet settled: it is fixed for good by the first upload to Play.

## Context

A Play release is an app bundle signed by its developer. With Play App Signing, Google holds the key that signs what phones install, and the developer signs uploads with an upload key, which Google can replace if it is lost. Without it, a lost key ends the app's updates.

The engine is most of the app's code and all of its speed. The debug build compiles it in Cargo's dev profile, quick to build and several times slower to stack. The Kotlin side calls it through JNA, which finds the bindings' classes by reflection.

## Decision

- **Play App Signing, with an upload key** made for the purpose: RSA 4096, alias `upload`, in `~/DeptheosKeys/android-upload.jks`, its passwords in `android-upload.properties` beside it, neither in the repository. `-Pdeptheos.signing=FILE` names another properties file. Without one, `bundleRelease` refuses to run, and a release APK builds unsigned with a warning.
- **The release build carries the engine's release profile**: `android/app/build.gradle.kts` runs `android/build-engine.sh` with `PROFILE=release` before a release and `dev` before a debug build.
- **R8 shrinks the release**, code and resources, with JNA and the generated bindings kept whole (`android/app/proguard-rules.pro`).
- **The release ships only libraries the notices list** (`licenses/android-libraries.txt`, ADR-134).
- **One ABI, arm64-v8a**, as ADR-173 builds.
- `just android-release` builds the bundle Play takes and an APK to install by hand.
- **A `check` build type is the release as built, beside the app**: its own id (`com.deptheos.app.check`) and the debug key, so trying a release on a phone never replaces the installed app, which would delete its Library.

## Alternatives considered

### Keep the app signing key ourselves

One key for every store, but a lost or leaked key can't be replaced, and Play requires its own signing for new apps' bundles.

### No shrinking

A larger download, and the rules for JNA have to be right sooner or later. The end-to-end test runs on the debug build, so a release is checked by hand in the `check` build before it goes out.
