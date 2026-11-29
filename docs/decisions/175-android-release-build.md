# ADR-175: An Android release is shrunk by R8, carries the engine's release build, and is signed with an upload key kept outside the repository for Play App Signing

## Status

Accepted.

## Context

A Google Play release is an Android App Bundle signed by its developer (ADR-173). With Play App Signing, Google holds the app signing key that signs what phones install, and the developer signs uploads with an upload key that Google can replace if lost. Without Play App Signing, losing the signing key permanently ends updates for existing installs.

The Rust engine is most of the app's code and all of its stacking speed. Debug builds compile it in Cargo's `dev` profile, which builds quickly but stacks several times slower. Kotlin calls the engine through JNA, which locates generated binding classes by reflection and breaks if a shrinker strips them.

## Decision

- **Play App Signing with an external upload key.** Uploads are signed with an RSA 4096 upload key (alias `upload`) stored outside the repository at `~/DeptheosKeys/android-upload.jks`, with credentials in `android-upload.properties` beside it (or a path passed via `-Pdeptheos.signing=FILE`). Without a signing properties file, `bundleRelease` fails rather than producing an unsigned bundle, while a release APK builds unsigned with a warning.
- **Release engine verified before packaging.** `android/app/build.gradle.kts` runs `android/build-engine.sh` with `PROFILE=release` before `preReleaseBuild` and `preCheckBuild` (and `dev` before `preDebugBuild`), and checks the `engine-profile` marker so a release or check build never packages a `dev` engine even with `-Pdeptheos.engine=skip`.
- **R8 code and resource shrinking.** Release builds enable R8 minification and resource shrinking, with keep rules in `android/app/proguard-rules.pro` preserving JNA and the generated UniFFI bindings.
- **Verified notices and single ABI.** `preReleaseBuild` checks that `licenses/android-libraries.txt` lists every shipped runtime library (ADR-134), and the release targets `arm64-v8a` only (ADR-173). `just android-release` (`script/android-release.sh`) builds both the Play `.aab` bundle and a sideloadable `.apk`.
- **Side-by-side `check` build type.** The `check` build type mirrors `release` (R8 shrinking and the release engine) with application ID suffix `.check` and debug signing, so testing a release build on a device never overwrites the installed app or deletes its Library.

## Alternatives considered

### Keeping the app signing key ourselves

One key works across every distribution channel, but a lost or compromised key cannot be replaced, and Google Play requires Play App Signing for new app bundles.

### Shipping without R8 shrinking

Avoids maintaining ProGuard rules for JNA, at the cost of a larger download and unverified reflection rules. Keeping R8 on from the start and exercising it through the `check` build catches missing keep rules before release.

## Consequences

- Release builds require the external upload keystore to produce a Play bundle; CI or local builds without the key can still verify compilation and `check` builds.
- Any new reflection-loaded native or JNA binding must be covered by `android/app/proguard-rules.pro` and verified in the `check` build.
- Adding or updating an Android runtime dependency requires refreshing `licenses/android-libraries.txt` and third-party notices before a release build succeeds.

## Code

- `android/app/build.gradle.kts`, `android/app/proguard-rules.pro`, `android/build-engine.sh`.
- `script/android-release.sh`, `licenses/android-libraries.txt`.
