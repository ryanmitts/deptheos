# ADR-161: One page of terms governs every string; English only, the shared and desktop sentences in Fluent, iOS's in a String Catalog, Android's in string resources, the command line's in code

## Status

Accepted.

## Context

User-facing text comes from the desktop app (`crates/deptheos_gpui`), the iOS app (`ios/DeptheosMobile`), the Android app (`android/`), the shared layer (`crates/deptheos_app`), the command line (`crates/deptheos_cli`), `stackrig` and the website (`web/`). Without one written specification they drift: *frame*, *image* and *photo* for one thing, *the Library* and *the history*, capitalization, unit spacing, "1 frames", and errors chained as "alignment failed: ECC alignment failed: …" with internal type names showing.

Strings scattered as literals cannot be audited in one place, cannot pick plurals properly, and would have to be rewritten at every call site for a second language.

## Decision

### The rulebook

- **`docs/terms-and-usage.md` is the rulebook for every user-facing string** across the desktop app, the iOS app, the Android app, `deptheos`, `stackrig` and the website. It specifies the term for each concept and words to avoid; capitalization, punctuation, numbers and units; the error and notice pattern (a Lead with the user's object as its subject, the Reason, What to do, and technical Details kept in Copy Details and the log, never chained "X failed:" prefixes); singular, plural and zero forms as whole phrases; and what must match between desktop and phones versus follow each platform.
- **The website's vocabulary is the reference, and spelling is American throughout**, in the apps and on the website alike (*color*, *canceled*, *gray*).
- **A change to a term updates `docs/terms-and-usage.md` first**, then the catalogs and the website.

### Engine errors

- **The engine crates return typed errors** whose `Display` output is technical, for the log.
- **`deptheos_app` words every engine error once** for the desktop, both phones and the command line. Where advice differs by platform it follows the front end's platform value, and the two phones say the same. An internal fault with no sentence of its own gets one fixed message: "Deptheos ran into an unexpected problem and stopped."

### Where the strings live

- **English (`en-US`) is the only language shipped.**
- **Android: string resources** (`strings*.xml` in `android/app/src/main/res/values/`), with comments stating where each string appears and what its arguments are; counts use `<plurals>`.
- **iOS: Xcode String Catalogs** (`ios/DeptheosMobile/Localizable.xcstrings`, and `InfoPlist.xcstrings` for system permission prompts). Model code uses `LocalizedStringResource`, counts use the catalog's plural variants, and numbers, byte sizes and durations use `FormatStyle`.
- **The shared layer: a Fluent file** (`crates/deptheos_app/i18n/en-US/deptheos_app.ftl`), loaded through `i18n-embed` into a `Words` value that each front end constructs once and passes down rather than keeping global, so functions taking it stay pure and English stands behind any missing message. Message ids and argument names are checked against the English file at build time. Rust words the shared sentences (engine errors, batch lines, setting descriptions, and bridge messages shown by both phones) once for every front end.
- **Phones get the engine's sentences in their own language**: iOS passes its preferred localization to the engine and displays the returned strings directly; Android passes `"en"`, the only language its resources ship.
- **The desktop: a second Fluent file** (`crates/deptheos_gpui/i18n/en-US/deptheos_gpui.ftl`), loaded for the same language alongside the shared `Words` in a GPUI global.
- **Numbers are formatted in Rust**, because `fluent-bundle` does not implement `NUMBER()`'s options: formatted numbers, sizes, dimensions and durations are passed as text, while counts that choose a plural are passed as numbers. Fluent's bidi isolation marks around arguments are disabled.
- **The command line and `stackrig` keep their own strings and `--help` in code, in English**; engine errors printed by the command line still come from the shared wording layer.

### Checks

Compile-time lookup does not catch omitted arguments or unused messages, so tests in both `deptheos_app` and `deptheos_gpui` (`just test-words`):

1. parse the `.ftl` file and every `.rs` source, asserting that every message id is used and every referenced id exists;
2. render every message and attribute with sample arguments across singular and plural forms, with no Fluent errors and no unresolved placeholders;
3. pin every rendered message in a snapshot (`src/words/english.snap` in each crate).

## Alternatives considered

### User-facing sentences in the engine errors' `Display`

It mixes the apps' wording into the engine crates, loses the technical detail the log needs, and cannot be localized by message id and arguments.

### Engine errors worded separately in Swift, Kotlin and Rust

Passing fine-grained error enums over the bridge for Swift to word in `Localizable.xcstrings` and Kotlin to word in `strings.xml`, while also wording them in `.ftl` for the desktop and the command line, would keep every error and batch sentence three times in three formats that drift apart.

### The desktop's strings inline in the Rust source

They would lack the unused-message, missing-argument and snapshot checks, and need hand-written plural helpers. With both Rust crates in `.ftl` files, every GUI string in Rust is checked the same way.

## Consequences

- Every new message, label, menu item or error follows `docs/terms-and-usage.md`; a new engine error is mapped in `crates/deptheos_app/src/words/explain.rs`.
- Changing a shared or desktop string updates its `.ftl` file and is verified with `just test-words` (updating the snapshot intentionally and reviewing its diff).
- Adding a translation uses three standard formats: `.ftl` for the Rust crates, `.xcstrings` for iOS and Android string resources.

## Code

- `docs/terms-and-usage.md`.
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`, `crates/deptheos_app/src/words.rs`, `crates/deptheos_app/src/words/explain.rs`, `crates/deptheos_app/src/words/units.rs`, `crates/deptheos_app/src/words/ios.rs`, `crates/deptheos_app/src/words/check.rs`, `crates/deptheos_app/src/words/catalog.rs`, `crates/deptheos_app/src/words/english.snap`.
- `crates/deptheos_gpui/i18n/en-US/deptheos_gpui.ftl`, `crates/deptheos_gpui/src/words.rs`, `crates/deptheos_gpui/src/words/catalog.rs`, `crates/deptheos_gpui/src/words/english.snap`, `crates/deptheos_gpui/src/notices.rs`.
- `ios/DeptheosMobile/Localizable.xcstrings`, `ios/DeptheosMobile/InfoPlist.xcstrings`, `ios/DeptheosMobile/Model/AppWords.swift`.
- `android/app/src/main/res/values/strings.xml`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModel.kt`.
