# ADR-160: The website is static Astro pages whose numbers come from the engine and whose figures show the app's own renders; one tokens file colors the apps, and the website keeps its own

## Status

Accepted.

## Context

The website (`web/`) is static marketing, gallery and documentation pages. Its prose cites engine defaults, slider ranges, constants and benchmark times; typed by hand, they drift whenever Rust changes. Its docs also illustrate each stacking method and aligner with figures showing what a setting does.

A browser cannot stack a small crop and match the app: smaller crops build fewer Laplacian pyramid levels, Depth's blur exceeds a small crop's map grid, and confidence stretch uses whole-frame percentiles. In-browser stackers also require WebGPU, run slowly on phones, and recompute fixed stops on every visit.

Deptheos has four visual interfaces: desktop (`gpui-kit` JSON themes plus painted colors), iOS (asset catalog color sets), Android (Compose colors) and the website (CSS). The apps share dense system-font chrome around a dark-neutral photo backdrop; the website is for long-form reading.

## Decision

### The pages

- **Astro built to static HTML with no client framework.** Pages under `web/src/pages/` build to `dist/<route>/index.html` and must match `web/src/pages.ts`. Shared layouts hold metadata, navigation and docs outlines. Interactive figures are plain TypeScript over DOM and Canvas; production ships no framework runtime and hydrates nothing (React in `package.json` is dev-only).
- **No engine number is hardcoded.** Build-time components read `web/generated/manifest.json` (exported by `crates/deptheos_webexport` from engine functions and constants) and per-machine benchmark records in `web/measured/benchmarks/` written by `deptheos bench`. Unknown paths fail the build. The manifest is committed so the site builds with Node alone, while `deptheos_webexport --check` fails CI and release workflows if it lags Rust.
- **Build checks run as an Astro integration** (`web/src/integrations/deptheos.ts`), verifying `/media/…` assets exist, rewriting URLs to the media bucket on deploy (ADR-168), and generating `sitemap.xml` and `robots.txt`.
- **Async figure loads follow the latest-only rule** (ADR-143), aborting superseded requests.

### The docs figures

- **Fixed-stop controls switch between 100% crops from full-resolution engine stacks** rendered by `web/scripts/make-lab-assets.ts` and `crates/deptheos_core/examples/web_lab.rs`.
- **The browser computes only continuous or illustrative math, never a stack.** The Pyramid level mixer runs in TypeScript behind a disclosure using the app's 5-tap weights; the alignment figure draws precomputed transforms.
- **Direct explanations, no quizzes.** Figures show controls and results immediately, with pure unit-tested reducers.

### Colors and type

- **`design/tokens.json` is the single source of app colors**, named by role (`accent`, `surface`, `viewer`, `hud*`). Running `node script/tokens.mjs` writes:
  - the iOS color sets under `ios/DeptheosMobile/Assets.xcassets`;
  - `crates/deptheos_gpui/themes/deptheos.json` and `crates/deptheos_gpui/themes/deptheos-p3.json` (sRGB and Display P3 `gpui-kit` themes, ADR-172);
  - `crates/deptheos_gpui/src/brand.rs`;
  - `android/app/src/main/kotlin/com/deptheos/app/ui/Brand.kt`.
- **Validation and CI check.** `script/tokens.mjs` rejects invalid colors, missing HUD tokens, or theme-varying `viewer`/`hud*` values (chrome over photos must stay constant across light and dark). `node script/tokens.mjs --check` runs in the release workflow.
- **System chrome everywhere else.** iOS customizes only accent, viewer backdrop, edited dot and photo chrome; Android customizes only viewer backdrop and photo chrome, using Material dynamic colors for the rest.
- **The website keeps its own CSS tokens** (`web/src/site/site-tokens.css`) with softer reading contrast, a 17 px scale, and self-hosted IBM Plex fonts.

## Alternatives considered

### Live WebGPU stackers in the browser, on cropped frames

They produced crop-boundary artifacts and pyramid-depth differences that did not match full-frame renders, and required WebGPU just to read the docs.

### Plain HTML pages with a Vite transform plugin

Every page repeats its structure by hand and relies on string substitution over HTML. Astro's layouts and components give the chrome, navigation and engine numbers one typed source each while still shipping no framework runtime.

### A client framework (React, Preact) for the pages or figures

The pages are static reading and the figures are self-contained DOM and Canvas modules; a runtime and hydration would add weight to every page for nothing they need.

### Hardcoding parameters and timings in the HTML

Numbers drift from the engine whenever a default, constant or benchmark changes.

### Generating the website's CSS from `design/tokens.json`

Long-form reading needs softer text contrast, different surface steps and reading typography rather than the dense panel tokens of the apps.

## Consequences

- Every docs figure shows the app's real full-frame output and works in every browser without WebGPU. After an algorithm change that alters output, `npm run lab-assets` regenerates the crops.
- Building the site needs only Node. Changing an exported engine parameter requires running `npm run export-params` and committing `web/generated/manifest.json`.
- App colors change in `design/tokens.json` through `node script/tokens.mjs`; releases fail if generated files lag. The brand accent is updated in both `design/tokens.json` and `web/src/site/site-tokens.css`.

## Code

- `web/astro.config.mjs`, `web/src/integrations/deptheos.ts`, `web/src/layouts/BaseLayout.astro`, `web/src/layouts/DocsLayout.astro`, `web/src/components/Param.astro`, `web/src/components/Measured.astro`, `web/src/lib/site-data.ts`, `web/src/pages.ts`, `web/src/data/docs.ts`, `web/src/latest.ts`.
- `crates/deptheos_webexport/src/main.rs`, `crates/deptheos_webexport/src/params.rs`, `web/generated/manifest.json`, `.github/workflows/tests.yml`, `web/scripts/bench.sh`.
- `web/scripts/make-lab-assets.ts`, `web/scripts/lab-manifest.ts`, `crates/deptheos_core/examples/web_lab.rs`, `web/src/labs/mixer-math.ts`, `web/src/labs/laplacian.ts`, `web/src/labs/moves.ts`.
- `design/tokens.json`, `script/tokens.mjs`, `crates/deptheos_gpui/themes/deptheos.json`, `crates/deptheos_gpui/themes/deptheos-p3.json`, `crates/deptheos_gpui/src/brand.rs`, `android/app/src/main/kotlin/com/deptheos/app/ui/Brand.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/Theme.kt`, `web/src/site/site-tokens.css`.
