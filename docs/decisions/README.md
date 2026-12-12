# Decisions

Why Deptheos is built the way it is. Each record (an ADR) states one decision,
the alternatives considered, and its trade-offs.
`docs/algorithms/` describes how the algorithms work; these records explain why.

## Writing a new one

Write an ADR when a choice would be expensive to reverse or a contributor would
be likely to question it: a dependency, where work runs, a file format, an
algorithm chosen over another, something built in-house where a library exists,
or an approach that was tried and removed. Tuning constants belong in
`docs/algorithms/` and the code.

Copy the sections of an existing record (Status, Context, Decision,
Alternatives considered, Consequences, Code), take the next free number in its
area's block (100–109, 110–119, 120–129, 130–139, 140–159, 160–179), and add it
to the index below. Keep it to about 600 to 1,000 words: the decision and why,
not an inventory of the code. Code lists files, not symbols.

Status is "Accepted"; it holds no test status or plans. When a decision is
reversed, write the new record and delete the old one. A Status, like the rest
of a record, cites only records in this folder.

## Platform and front ends

- [100](100-the-engine-is-rust-on-a-headless-wgpu-device.md) The engine is Rust on one headless wgpu device; front ends get CPU pixels
- [101](101-the-front-ends-are-shells-over-deptheos-app.md) The front ends are shells over `deptheos_app`: the desktop on GPUI, iOS in SwiftUI and Android in Compose over UniFFI
- [102](102-releases-native-packages-on-tested-platforms.md) Releases are native packages for the platforms the owner tests on; the app points to updates and carries the CLI
- [103](103-the-command-line.md) The command line: a command per method, paths on stdout, refusals before any work, never over an input

## GPU pipeline and alignment

- [110](110-gpu-data-and-shaders.md) 32-bit float data in storage buffers, rounded once to 16 bits, from WGSL modules composed by naga_oil
- [111](111-frames-streamed-memory-planned-gpu-failures-are-errors.md) Stackers take frames one at a time, a stack's memory is planned first, and GPU failures are errors
- [112](112-alignment-on-the-cpu-each-frame-to-the-one-before.md) Alignment runs on the CPU, with two aligners that each align a frame to the one before
- [113](113-golden-references-and-where-the-tests-run.md) Golden references hold each stacker's output within a GPU's rounding; the Rust tests run on the developer's GPU and on CI's software GPUs
- [114](114-gpu-memory-for-an-open-render.md) An open render keeps its full-size source, a reduced copy and the local tone's planes for one generation of its pixels, within a stated budget; large passes reuse pooled textures
- [115](115-the-warped-base-is-a-ring-of-rows.md) Pyramid and Depth hold their warped base as a ring of rows and make the result in finalize
- [116](116-a-phone-decodes-one-frame-at-a-time.md) A phone decodes one frame at a time, and an iPhone's stack stops before the system ends it

## Stacking algorithms

- [120](120-the-stackers-are-tuned-by-eye-and-keep-their-own-kernels.md) The stackers are tuned by eye on real stacks, keep their own kernels, and treat every edge alike
- [121](121-a-frame-that-fails-is-left-out-and-frames-are-not-scored.md) A frame that fails is left out, a few at most; a stack shows where each frame went, not a score for it
- [122](122-depth-leans-to-the-surer-side-of-a-depth-edge.md) Depth's coarse blend levels lean to the surer side of a depth edge, behind a switch that is on by default

## RAW, DNG and color

- [130](130-raw-stays-linear-and-renders-on-the-gpu.md) RAW stacks stay linear camera RGB, their color rendered on the GPU from the DNG SDK's parameters
- [131](131-raw-and-dng-decoders.md) Camera RAW through LibRaw, Adobe DNG Converter or Apple's decoder; every DNG through the Adobe DNG SDK
- [132](132-standard-images-one-handover-one-input-stage.md) Every decoder of standard images hands over the same thing; one input stage makes it a frame in the stack's color space
- [133](133-exports-encoders-metadata-and-dither.md) Exports are encoded by Rust crates with metadata we write ourselves, and dithered at 8 bits
- [134](134-native-libraries-and-the-license.md) The native libraries are vendored and built by our build scripts; GPL-3.0 with permissions for Adobe's SDKs and app stores
- [135](135-every-draw-takes-a-look.md) Every draw of a stack takes a look (the stack, its adjustments, an output space), resolved once and drawn by one render function
- [136](136-the-reframe-is-a-window-of-stored-pixels.md) The reframe is a window of stored pixels, flipped and turned, applied last; the adjustment sliders' numbers
- [137](137-the-adjustment-stages.md) The adjustment stages: one order on both kinds of stack, each slider's law in the resolve step
- [138](138-the-adjust-preview.md) The drag preview is one flat picture a tick, from the reduced copy at fit and the full-size source past half zoom; it settles on screen before the whole picture redraws
- [139](139-the-adjust-preview-is-read-in-place.md) On iOS, Adjust's flat pictures are read where the engine holds them, lent to an image until it lets go; on Android, copied once from there into a reused bitmap

## The model, the workflow and saved data

- [140](140-the-library-is-a-store-of-renders-one-apps-at-a-time.md) The Library is a store of immutable renders, one app's at a time; a delete goes to Recently Deleted
- [141](141-one-persistence-layer.md) One persistence layer: the Library's format checked as it opens, atomic writes, damaged files set aside
- [142](142-stacks-renders-and-the-working-version.md) Stacks of renders, each with one working version; a past render is shown, never opened; the workflow rules
- [143](143-lifecycles-current-requests-and-the-engines-threads.md) One enum per lifecycle, results applied only while current, and the engine's threads
- [144](144-rules-both-apps-share-are-pure-functions-in-the-engine.md) The rules the apps share are pure functions in the engine: the batch run, the Library's tiles, thumbnails, adding frames
- [145](145-frames-are-a-root-and-a-path.md) A frame is a root and a relative path; phones read folders in place and copy only where a reference would break
- [146](146-a-folder-is-read-as-shots-in-name-order.md) A folder is read as shots in name order; capture time only splits it; list thumbnails from embedded previews
- [147](147-renders-line-up-and-sequences-replay-through-recorded-geometry.md) Renders line up through recorded transforms; grow and turntable sequences replay pyramid snapshots
- [148](148-paint-is-a-cpu-tile-canvas-saved-as-one-sqlite-file.md) Paint is a CPU tile canvas with session undo, saved as one SQLite file per render
- [149](149-the-viewer.md) The viewer: one view reducer, a focus rail through the render's frames, the depth map as the frame map, Contribution as one light
- [150](150-shared-preference-definitions.md) Preferences all apps offer are defined in `deptheos_app`; each front end keeps its own storage
- [151](151-the-apps-carry-a-sample-stack.md) All apps carry two sample stacks, each copied into the user's storage and opened as a new stack that waits for Stack
- [152](152-a-renders-adjustments-are-a-file-of-their-own.md) A render's adjustments are a file of their own beside it, naming their process version; Library formats 3 and 4
- [153](153-the-adjust-session.md) Adjust is one pure state machine shared by all apps: a change is a set then a commit, one preview in flight, undo of whole values for the launch

## Website, iOS, Android, logs, localization and tools

- [160](160-website-and-design-tokens.md) The website is static Astro pages with the engine's numbers and the app's renders; one tokens file for the apps
- [161](161-the-apps-words.md) One page of terms governs every string; English only, in Fluent files, a String Catalog, Android string resources and the CLI's code
- [162](162-ios-camera.md) The iOS camera shoots stacks itself: focus-locked bursts, a layout from the screen's shape, its own focus peaking
- [163](163-ios-stacking-and-retouch-screens.md) iOS Stacking and Retouch: the photo full bleed, one list of renders and frames, one sheet at a time, one Retouch deck
- [164](164-ios-pictures-memory-and-device-floor.md) iOS shows the full image through one tiled view, holds only what is on screen, and requires A12 or newer with live memory sizing
- [165](165-ios-background-gpu-work.md) iOS stacks go on in the background under BGContinuedProcessingTask
- [166](166-diagnostic-log-file.md) Every front end logs through tracing; the apps keep a file users send with bug reports
- [167](167-stackrig-raw-ptp-and-ble.md) stackrig talks raw PTP and BLE, with no dependencies
- [168](168-website-hosting.md) The pages are a Cloudflare Worker's static assets, the media is in an R2 bucket under content hashes; deployed by hand
- [169](169-ios-layout-reads-flow-one-way.md) On iOS, a measured value never sizes or moves the view it was measured from
- [170](170-ios-backup-keeps-the-library-but-recently-deleted.md) iOS backs up the Library, all but Recently Deleted
- [171](171-ios-adjust-screens.md) iOS Adjust is a mode beside Retouch, over Stacking, with the sliders under the photo or in a column, and the crop drawn as a window
- [172](172-photos-show-in-the-screens-colors.md) Photos show in the screen's colors: iOS and Android tag each picture with its space, and the desktop window follows its screen
- [173](173-android-front-end.md) Android is Kotlin and Compose over the UniFFI bridge: one model on the main thread, the engine's calls as suspend functions, frames through the Storage Access Framework
- [174](174-frames-open-through-one-route.md) Every read of a frame opens it through one route, which Android takes over with a descriptor of the frame's document
- [175](175-android-release-build.md) An Android release is shrunk by R8, carries the engine's release build, and is signed with an upload key kept outside the repository for Play App Signing
- [176](176-a-burst-is-stacked-as-it-is-shot.md) A burst can be stacked as it is shot, with Pyramid, in the order shot; its frames stay on disk
- [177](177-clipping-is-shown-on-the-photo.md) Clipping is shown on the photo by the pixels the clipping lights count: painted into a drag's previews, and a layer over the settled picture
- [178](178-the-phones-stack-workspace.md) On both phones a stack opens in one workspace: the photo full bleed, a slim bar over it, and a floating tray whose tabs are Stack, View, Retouch and Adjust, built from one control kit
- [179](179-bayer-raw-is-demosaiced-on-the-gpu.md) A Bayer RAW frame is demosaiced on the GPU, pixel for pixel as LibRaw would

## Earlier records

Records 001–081 were folded into the current ones; git history holds them.
