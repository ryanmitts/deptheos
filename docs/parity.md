# Parity

Which user-facing features each front end has, and where each one starts. Each cell is the feature's entry point, or the ADR saying why it is absent; "none" is an absence no ADR covers yet, and "—" a feature that isn't the website's. Paths are short: `gpui/src/` and `cli/src/` are the crates `deptheos_gpui` and `deptheos_cli`, iOS's are under `ios/DeptheosMobile/` and Android's under `android/app/src/main/kotlin/com/deptheos/app/`.

| Feature | Desktop | iOS | Android | CLI | Website |
|---|---|---|---|---|---|
| Stack with Pyramid | `gpui/src/params.rs` | `Views/Workspace/StackPanel.swift`, `Views/InspectorView.swift` (the other settings) | `ui/workspace/StackPanel.kt`, `ui/StackSettings.kt` (the other settings) | `cli/src/stacking.rs` | `web/src/pages/docs/pyramid/` |
| Stack with Depth Map | `gpui/src/params.rs` | `Views/Workspace/StackPanel.swift`, `Views/InspectorView.swift` (the other settings) | `ui/workspace/StackPanel.kt`, `ui/StackSettings.kt` (the other settings) | `cli/src/stacking.rs` | `web/src/pages/docs/depth-map/` |
| Stack with Wavelet | `gpui/src/params.rs` | `Views/Workspace/StackPanel.swift`, `Views/InspectorView.swift` (the other settings) | `ui/workspace/StackPanel.kt`, `ui/StackSettings.kt` (the other settings) | `cli/src/stacking.rs` | `web/src/pages/docs/wavelet/` |
| Batch | `gpui/src/batch_dialog.rs` | `Views/BatchSheet.swift` | `ui/BatchSheet.kt` | `cli/src/batch.rs` | `web/src/pages/docs/batch/` |
| Align frames without stacking | none | none | none | `cli/src/align.rs` | `web/src/pages/docs/alignment/` |
| Grow and turntable sequences | `gpui/src/app/sequence.rs` | none | none | `cli/src/sequence/` | — |
| Library and a stack's renders | `gpui/src/renders/library.rs` | `Views/LibraryView.swift` | `ui/LibraryScreen.kt` | ADR-103 | `web/src/pages/docs/library/` |
| A stack's frames and renders beside the photo (Sources) | `gpui/src/app/sidebar.rs` | `Views/SourcesSidebar.swift`: one list, Renders over Frames — native resizable bottom sheet on portrait phones, trailing column on landscape phones, 300-point leading side bar on wide iPad/Duo windows (`Views/Workspace/WorkspaceView.swift`, ADR-178) | `ui/Sources.kt`: one list, Renders over Frames — non-modal resizable bottom sheet (`ui/workspace/NonModalSheet.kt`) on portrait phones, trailing column on landscape phones, 300 dp leading side bar on wide tablets (`ui/workspace/Workspace.kt`, ADR-178) | ADR-103 | — |
| Render Info | `gpui/src/renders/info.rs` | `Views/RenderInfoView.swift` | `ui/Inspector.kt` | ADR-103 | — |
| Recently Deleted | `gpui/src/renders/library_deleted.rs` | `Views/RecentlyDeletedView.swift` | `ui/RecentlyDeletedScreen.kt` | ADR-103 | — |
| Retouch | `gpui/src/app/retouch.rs` | `Views/Workspace/RetouchPanel.swift` | `ui/retouch/RetouchPanel.kt` | ADR-103 | `web/src/pages/docs/retouching/` |
| Leaving Retouch: the paint shown, the thumbnail drawn again | `gpui/src/app/mode.rs` | `Model/AppModel+Retouch.swift` | `model/PaintModel.kt` | ADR-103 | — |
| Adjust | `gpui/src/adjust.rs` | `Views/Workspace/AdjustToolPanel.swift` | `ui/adjust/AdjustPanel.kt` | `cli/src/redraw.rs` | `web/src/pages/docs/adjust/` |
| A slider's typed value | `gpui/src/adjust.rs`, `gpui/src/params.rs`, `gpui/src/paint.rs` | `Views/Kit/ParamSlider.swift` | `ui/kit/ParamSlider.kt` | `cli/src/redraw.rs` | `web/src/pages/docs/adjust/` |
| A slider's number dragged | `gpui/src/adjust.rs`, `gpui/src/params.rs`, `gpui/src/paint.rs` | none | none | none | `web/src/pages/docs/adjust/` |
| Clipping overlay | `gpui/src/app/adjusting.rs` | `Views/Workspace/AdjustToolPanel.swift` | `ui/workspace/WorkspaceBar.kt` (Show Histogram), `ui/adjust/AdjustPanel.kt` | ADR-103 | `web/src/pages/docs/adjust/` |
| Crop, turn and flip | `gpui/src/app/cropping.rs` | `Views/AdjustCropDeck.swift` | `ui/adjust/AdjustCropDeck.kt` | `cli/src/redraw.rs` | `web/src/pages/docs/adjust/` |
| Straighten | `gpui/src/adjust.rs`, `gpui/src/app/cropping.rs` (a drag outside the Crop) | `Views/AdjustCropDeck.swift`, `Views/CropOverlay.swift` (the drag) | `ui/adjust/AdjustCropDeck.kt`, `ui/adjust/AdjustPhoto.kt` (the drag) | `cli/src/redraw.rs` | `web/src/pages/docs/adjust/` |
| Export: format, quality, bit depth, color space | `gpui/src/export_dialog.rs` | `Views/ExportSheet.swift` | `ui/ExportSheet.kt` | `cli/src/args.rs` | `web/src/pages/docs/export/` |
| Compare: split, side by side, flicker | `gpui/src/app/view_bar.rs` | `Views/Workspace/ViewPanel.swift` | `ui/viewer/ViewPanel.kt` | ADR-103 | `web/src/pages/docs/compare/` |
| Contribution and the depth map | `gpui/src/app/view_bar.rs` | `Views/Workspace/ViewPanel.swift` | `ui/viewer/ViewPanel.kt` | ADR-103 | `web/src/pages/docs/depth-map/` |
| Camera: Live Stack (ADR-176) | none | `Camera/CameraView.swift` | `ui/camera/CameraScreen.kt` | none | — |
| Camera: Take Burst | none (`tools/stackrig/` drives a camera from a Mac, ADR-167) | `Camera/CameraView.swift` | `ui/camera/CameraScreen.kt` | none | — |
| Add frames and folders | `gpui/src/app/list.rs` | `Views/Workspace/StackPanel.swift` (the + menu), `Views/AddSheet.swift` | `ui/AddFrames.kt` | `cli/src/args.rs` | `web/src/pages/docs/getting-started/` |
| Split a folder added into stacks | `gpui/src/app/list.rs` | `Model/AppModel+Adding.swift` | `model/AppModelAdding.kt` | `cli/src/batch.rs` | `web/src/pages/docs/batch/` |
| Include only some frames, exclude those before or after, keep every Nth | `gpui/src/files.rs` | `Views/FramesList.swift`, `Views/SourcesSidebar.swift` (Keep Every Nth on the whole list) | `ui/FramesList.kt` (one frame at a time; Keep Every Nth on the whole list) | none | `web/src/pages/docs/getting-started/` |
| Sort by name or capture time, and the order warning | `gpui/src/files.rs`, `gpui/src/app/sidebar.rs` (the warning) | `Views/SourcesSidebar.swift`, `Views/FramesList.swift` (the warning) | `ui/FramesList.kt` | `cli/src/args.rs` | `web/src/pages/docs/getting-started/` |
| Folders read in place | `gpui/src/app/list.rs` | `Views/FoldersView.swift` | `settings/FoldersPage.kt` | `cli/src/args.rs` | — |
| Images shared to or opened with Deptheos | `gpui/src/main.rs` | none | `model/AppModelAdding.kt` | — | — |
| Long work outlasting the screen | — | `Model/ContinuedWork.swift` (ADR-165) | `model/ContinuedWork.kt` (ADR-173) | — | — |
| Try a sample stack | `gpui/src/app/sample.rs` | `Model/AppModel+Sample.swift` | `model/Samples.kt` | — | — |
| Settings | `gpui/src/prefs_window.rs` | `Views/SettingsSheet.swift` | `settings/SettingsScreen.kt` | `cli/src/args.rs` | — |
| Faster stacking: two frames decoding at once | ADR-116 | `Views/SettingsSheet.swift` | `settings/SettingsScreen.kt` | ADR-116 | — |
| Storage and Delete Library | `gpui/src/app/library_delete.rs` | `Views/StorageSection.swift` | `settings/StoragePage.kt` | ADR-103 | — |
| Benchmark | `gpui/src/bench_dialog.rs` | `Views/BenchmarkView.swift` | `settings/BenchmarkPage.kt` | `cli/src/bench.rs` | — |
| Verbose logging and diagnostics | `gpui/src/app/diagnostics.rs` | `Views/AboutView.swift` | `settings/DiagnosticsPage.kt` | `cli/src/main.rs` | `web/src/pages/docs/troubleshooting/` |

This page is kept by hand: a change that adds, removes or moves a feature's entry point on any front end updates its row in the same commit.
