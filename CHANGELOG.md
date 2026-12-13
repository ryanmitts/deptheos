# Changelog

## 0.2.6

- Faster camera RAW stacks with less memory: a Bayer RAW frame is demosaiced on
  the GPU as it uploads and aligned from its half-size superpixels, and a CR3's
  four planes decode in parallel on Apple devices and Android.
- Faster Pyramid, Depth and Wavelet stacking and ECC alignment.
- A decoder failure on a phone no longer hangs the stack, and a DNG that
  couldn't be read no longer hangs it either.
- Restoring from Recently Deleted stops when a stack's folder can't be read,
  instead of removing the record while renders remain in it.
- Switching stacks while the list is saving no longer overwrites the stack
  switched to, and an Android import cut short is no longer swept at launch.

## 0.2.5

- Retouch shows the render under its saved adjustments and adds **Match tone**
  frequency-separation cloning, so painted patches blend into the surrounding
  tone and lighting.
- Redesigned iOS and Android workspace: a stack opens in one full-bleed
  workspace with native bars and sheets, a Stack / Retouch / Adjust dock beside
  a Sources sheet (sidebar on iPad and wide windows, trailing rail in
  landscape), and tick-ruler sliders for Adjust and Straighten.
- Refined desktop workspace, Adjust inspector, Export dialog and Library, with
  recalibrated dark-mode elevation, a filled star on starred stacks, and faster
  non-blocking Library loading.
- Straightened crops on desktop, iOS and Android show the workspace backdrop
  past the turned picture instead of black wedges.
- Display P3, Adobe RGB and ProPhoto exports embed a version 2 ICC profile so
  ColorSync and Firefox show their colors as drawn, and unadjusted camera RAW
  renders export in the chosen color space. Fixed JPEG EXIF/ICC segment parsing
  and narrow-range PNG `cICP` handling.
- Faster stacking and lower memory use across Pyramid, Wavelet, alignment
  (`f64` chained transforms) and phone 10-bit HEIC decoding, plus clearer
  reasons when a RAW or DNG frame can't be read.

## 0.2.4

- Desktop stacks are no longer refused up front for GPU memory, fixing "The GPU
  ran out of memory" on NVIDIA GPUs under Vulkan.
- Depth's **Confidence-weighted depth edges** (on by default, under Advanced on
  desktop and phones; `--no-confidence-edges` on the command line): coarse
  blend levels lean to the surer side of a depth edge, reducing soft halos
  between a sharp subject and a plain background.
- Wavelet's bottom-row footprint reflection matches how frames are sampled at
  the edges.

## 0.2.3

This version's Library is format 4, which saves a render's angle: opening a
Library moves it to the new format, and an older Deptheos then refuses it.

- The Android app's first build, for Android 13 or later on arm64 phones: it
  stacks, retouches, adjusts, runs batches, exports and shoots a focus bracket
  with its own camera, as the iPhone and iPad app does.
- Live Stack, in the phones' cameras: a burst is stacked as it is shot, with
  the stack so far shown in a corner, full screen or not at all.
- The Crop tool straightens: an angle of up to 45 degrees either way, dragged,
  typed, or set by turning the picture from outside the crop. It also offers
  5:7, 4:3, 16:10 and a typed ratio, and a choice of guides: thirds, a grid,
  the golden section or diagonals. `deptheos redraw --straighten` does the
  same from the command line.
- Adjust shows clipping on the photo: J, or a click or tap on the histogram's
  lights, marks clipped highlights red and shadows blue.
- Adjust's sliders: an untouched slider shows no fill and an edited one fills
  from its neutral position, a slider that changes nothing while its Amount is
  0 is dimmed, a tap on a value types one on the phones, and on the desktop a
  value can be dragged sideways.
- The frame list excludes the frames before or after one, keeps every Nth and
  sorts by name or capture time. A folder that Batch's auto sort would split
  offers Split into N Stacks when it is added.
- Stacking and Adjust use less memory on large frames, and Adjust's local tone
  is made on the GPU, so its sliders keep up on a phone.
- Faster stacking, a switch in the phones' Settings, decodes two frames at
  once where they fit.
- Delete Library also removes renders and stacks it can't read.
- A picture moved to an sRGB screen and back shows every color again.
- On the phones, the eyedropper samples the pixel tapped on a cropped, turned
  or flipped render, a compared frame or render comes turned as the result is,
  and the Export sheet shows the size the export writes.
- A notice stays while the pointer is over it, so its Undo can be reached.
- Keyboard Shortcuts lists Adjust's keys.

## 0.2.2

- The iPhone and iPad app installs on any iPhone or iPad with an A12 Bionic chip
  or newer, to try it on devices with less memory than an iPhone 15 Pro.

## 0.2.1

- A new app icon, on every platform and the website.
- The iPhone and iPad app's first build for TestFlight.

## 0.2.0

A new app. Deptheos is rebuilt on a Rust engine that stacks on the GPU through
wgpu (Metal, DirectX 12 or Vulkan), in place of the earlier macOS-only app on
Metal (v0.1).

**Platforms**

- macOS 27 or later on Apple silicon: a signed and notarized `.dmg`.
- Windows 10 or later, 64-bit: an installer or a portable `.zip`. Neither is
  code-signed yet, so SmartScreen may warn on first run.
- Linux, as a preview, on x86-64 and ARM64: `.deb`, `.rpm` and a tarball, for
  any distribution with glibc 2.35 or newer and a Vulkan driver.
- The iPhone and iPad app is coming to the App Store.

**Stacking**

- Three methods: pyramid (the default, for hairs and fine crossing detail),
  depth map (smooth surfaces and plain backgrounds) and wavelet.
- Two aligners for handheld and rail stacks: ECC (a full affine transform, the
  default) and grid search. A frame that doesn't align or can't be read is left
  out, and the result can be cropped to what every frame covers.
- JPEG, PNG and TIFF frames, and camera RAW and DNG, decoded by LibRaw or by
  Adobe DNG Converter when it is installed; LibRaw stacks use Adobe's camera
  profiles when they are installed.

**Export**

- Linear DNG from RAW and DNG stacks, still editable in a raw editor; TIFF,
  PNG and JPEG from any stack, 8-bit saves dithered.
- The reference frame's camera, lens, exposure and capture time are kept, with
  the stack's method and source files. GPS, serial numbers, the owner's name
  and maker notes are never written.

**The app**

- A Library that keeps every render of every stack; a deleted one goes to
  Recently Deleted.
- A viewer with a split view to compare two renders, or a render and a source
  frame, and a focus rail through the render's frames.
- Retouch: paint from any frame or another render.
- Batch: a card's worth of stacks in one run, split by capture time.
- Two sample stacks built in, Hornet and Circuit Board, under Help ▸ Try a
  Sample Stack.

**Command line**

- `deptheos`, installed with the app: `pyramid`, `depth` and `wavelet` stacks,
  `batch`, `align`, `sequence grow|turntable` for numbered frames to make a
  video from, and `bench` to time stacks on your machine.

**Privacy**

- Frames and renders stay on your computer. The desktop app's only request is
  the update check at startup, which sends the app's version and can be turned
  off in Settings ▸ General. The command line makes none.
