package com.deptheos.app.ui.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.net.Uri
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.deptheos.app.R
import com.deptheos.app.camera.CaptureMode
import com.deptheos.app.camera.FocusPeaking
import com.deptheos.app.camera.SessionState
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.CameraModel
import com.deptheos.app.model.CameraPhase
import com.deptheos.app.model.LiveStack
import com.deptheos.app.model.Metering
import com.deptheos.app.model.closeCamera
import com.deptheos.app.model.stateLog
import com.deptheos.app.ui.DeptheosDarkTheme

/**
 * Take Burst's camera over the whole window (ADR-162). Sweep: hold the
 * shutter while moving toward the subject, let go to stack. Bracket: tap,
 * and the lens steps out from the first frame's focus, a photo a step. A
 * burst becomes a new stack, stacked as soon as its last photo is saved.
 * Focus peaking marks what is sharp. Dark in either system theme; the
 * system bars hide while it shows and the screen stays on, as on a
 * tripod. The volume keys work the shutter as a touch does.
 */
@Composable
fun CameraScreen(model: AppModel, camera: CameraModel) {
    val busy = camera.phase.isBusy
    BackHandler { if (!busy) model.closeCamera() }
    Immersive()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera.accessAnswered(it) }
    LaunchedEffect(camera) {
        if (!camera.granted && camera.phase == CameraPhase.Starting) ask.launch(Manifest.permission.CAMERA)
    }
    Haptics(camera)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    DeptheosDarkTheme {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .focusRequester(focus)
                .focusable()
                .onPreviewKeyEvent { event -> shutterKey(camera, event.key.nativeKeyCode, event.type, event.nativeKeyEvent.repeatCount) },
        ) {
            val insets = WindowInsets.safeDrawing.asPaddingValues()
            val direction = LocalLayoutDirection.current
            val full = DpSize(maxWidth, maxHeight)
            val window = DpSize(
                maxWidth - insets.calculateLeftPadding(direction) - insets.calculateRightPadding(direction),
                maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding(),
            )
            val rotation = pictureRotation(camera)
            val feed = camera.controller.feed
            val aspect = if (rotation % 180 == 0) feed.width.toFloat() / feed.height else feed.height.toFloat() / feed.width
            val upright = maxWidth < 600.dp && maxHeight > maxWidth
            val layout = CameraLayout.of(window, full, aspect, upright)
            LaunchedEffect(layout.name) { stateLog.debug { "camera layout: ${layout.name}" } }
            when (val phase = camera.phase) {
                CameraPhase.Denied -> Unavailable(model, camera, stringResource(R.string.camera_denied), settings = true)
                is CameraPhase.Failed -> Unavailable(model, camera, phase.message, settings = false)
                else -> Box(Modifier.fillMaxSize().padding(insets)) {
                    Controls(model, camera, layout, aspect, rotation)
                }
            }
        }
        Alerts(camera)
    }
}

/** The way the picture is turned to stand upright on the display. */
@Composable
private fun pictureRotation(camera: CameraModel): Int {
    val context = LocalContext.current
    LocalConfiguration.current
    var display by remember { mutableIntStateOf(displayDegrees(context)) }
    DisposableEffect(context) {
        val manager = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                display = displayDegrees(context)
            }
        }
        manager.registerDisplayListener(listener, null)
        onDispose { manager.unregisterDisplayListener(listener) }
    }
    val sensor = camera.controller.unit?.sensorOrientation ?: 90
    return (sensor - display + 360) % 360
}

private fun displayDegrees(context: Context): Int = context.display.rotation * 90

/** The system bars hidden while the camera shows, and the screen kept on. */
@Composable
private fun Immersive() {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(view, lifecycle) {
        val window = view.context.activity()?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        // Another app (the Settings app) shows them again.
        val resumed = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) bars?.hide(WindowInsetsCompat.Type.systemBars())
        }
        lifecycle.addObserver(resumed)
        view.keepScreenOn = true
        onDispose {
            lifecycle.removeObserver(resumed)
            bars?.show(WindowInsetsCompat.Type.systemBars())
            view.keepScreenOn = false
        }
    }
}

private fun Context.activity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** The volume keys and a camera key press and let go of the shutter. */
private fun shutterKey(camera: CameraModel, code: Int, type: KeyEventType, repeat: Int): Boolean {
    if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_CAMERA) return false
    when (type) {
        KeyEventType.KeyDown -> if (repeat == 0) camera.press()
        KeyEventType.KeyUp -> camera.release()
        else -> Unit
    }
    return true
}

/** A touch answered where iOS's camera answers it. */
@Composable
private fun Haptics(camera: CameraModel) {
    val view = LocalView.current
    var last by remember { mutableStateOf(camera.phase) }
    LaunchedEffect(camera.phase) {
        val now = camera.phase
        val was = last
        last = now
        val feedback = when {
            was == CameraPhase.Ready && now is CameraPhase.Capturing && camera.choices.mode == CaptureMode.SWEEP ->
                HapticFeedbackConstants.VIRTUAL_KEY
            was is CameraPhase.Capturing && now is CameraPhase.Saving -> HapticFeedbackConstants.CLOCK_TICK
            now is CameraPhase.Partial -> HapticFeedbackConstants.REJECT
            now is CameraPhase.Kept -> HapticFeedbackConstants.REJECT
            now is CameraPhase.Declined -> HapticFeedbackConstants.REJECT
            now == CameraPhase.Canceling -> HapticFeedbackConstants.CLOCK_TICK
            else -> null
        }
        feedback?.let { view.performHapticFeedback(it) }
    }
}

/** The picture and the bars, as `layout` places them; the bars are the same in every layout. */
@Composable
private fun Controls(model: AppModel, camera: CameraModel, layout: CameraLayout, aspect: Float, rotation: Int) {
    val starting = camera.phase == CameraPhase.Starting || camera.phase == CameraPhase.Opening
    val shutter: @Composable () -> Unit = { Shutter(camera) }
    when (layout) {
        is CameraLayout.Overlaid -> Box(Modifier.fillMaxSize()) {
            val picture = if (layout.pinned == null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(layout.pinned)
            // A pinned picture's top is under the top bar: the inset keeps to its bottom.
            Viewfinder(camera, aspect, rotation, starting, picture, insetAtTop = layout.pinned == null)
            Column(Modifier.fillMaxSize().padding(CameraLayout.EDGE)) {
                TopBar(model, camera)
                Spacer(Modifier.weight(1f))
                BottomBar(camera, shutter)
            }
        }
        is CameraLayout.Below -> Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().heightIn(max = layout.picture).weight(1f)) {
                Viewfinder(camera, aspect, rotation, starting, Modifier.fillMaxSize(), insetAtTop = false)
                Box(Modifier.padding(horizontal = CameraLayout.EDGE).padding(top = CameraLayout.EDGE)) { TopBar(model, camera) }
            }
            Spacer(Modifier.height(12.dp))
            Box(Modifier.padding(horizontal = CameraLayout.EDGE).padding(bottom = CameraLayout.EDGE)) { BottomBar(camera, shutter) }
        }
        is CameraLayout.Beside -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(CameraLayout.EDGE)) {
            // The status over the picture's top, so the column fits a short window.
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Viewfinder(camera, aspect, rotation, starting, Modifier.fillMaxSize(), insetAtTop = true)
                StatusLines(camera, Modifier.align(Alignment.TopCenter).padding(top = CameraLayout.EDGE))
            }
            // Scrolls only where even that doesn't fit.
            BoxWithConstraints(Modifier.width(layout.column).fillMaxHeight()) {
                Column(
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(vertical = CameraLayout.EDGE)
                        .padding(end = CameraLayout.EDGE),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    TopBar(model, camera, status = false)
                    if (layout.tight) ColumnControls(camera, shutter) else BottomBar(camera, shutter)
                }
            }
        }
    }
}

/** The shutter's touch: pressed as it goes down, let go as it ends or the shutter leaves (a layout change under the finger). */
@Composable
private fun Shutter(camera: CameraModel) {
    val face = shutterFace(camera)
    val canUse = camera.canShoot || camera.phase.isBusy
    val label = shutterLabel(camera)
    val hint = stringResource(if (camera.choices.mode == CaptureMode.SWEEP) R.string.camera_shutter_sweep else R.string.camera_shutter_bracket)
    val value = camera.phase.written?.let { pluralStringResource(R.plurals.camera_frames_count, it, it) } ?: ""
    CameraShutter(
        face,
        reduceMotion = reducedMotion(LocalContext.current),
        modifier = Modifier
            .alpha(if (canUse) 1f else 0.4f)
            .pointerInput(camera) {
                detectTapGestures(onPress = {
                    camera.press()
                    try {
                        tryAwaitRelease()
                    } finally {
                        camera.release()
                    }
                })
            }
            .shutterSemantics(label, hint, value) {
                // TalkBack can't hold: one activation starts a sweep, the next ends it.
                if (camera.phase is CameraPhase.Capturing && camera.choices.mode == CaptureMode.SWEEP) {
                    camera.release()
                } else {
                    camera.press()
                }
            },
    )
}

/** The delay's seconds, the sweep's frames, or a bracket's progress. */
private fun shutterFace(camera: CameraModel): ShutterFace = when (val phase = camera.phase) {
    is CameraPhase.Counting -> ShutterFace.Counting(phase.left)
    is CameraPhase.Capturing -> if (camera.choices.mode == CaptureMode.BRACKET) {
        ShutterFace.Bracket(phase.frames, camera.choices.bracketPositions.size)
    } else {
        ShutterFace.Sweep(phase.frames)
    }
    is CameraPhase.Saving, CameraPhase.Canceling, is CameraPhase.Partial, is CameraPhase.Kept -> ShutterFace.Saving
    else -> ShutterFace.Idle
}

@Composable
private fun shutterLabel(camera: CameraModel): String {
    val bracket = camera.choices.mode == CaptureMode.BRACKET
    return when (camera.phase) {
        is CameraPhase.Counting, is CameraPhase.Capturing -> stringResource(if (bracket) R.string.camera_cancel_bracket else R.string.camera_end_sweep)
        else -> stringResource(R.string.camera_shutter)
    }
}

/** System animations off is reduced motion here. */
internal fun reducedMotion(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/**
 * The picture, its whole shape fitted inside: the camera's frames drawn
 * with their peaking (`FocusPeaking`) into a `TextureView`. A tap meters
 * exposure there, marked for a moment; a bracket's picture blinks at
 * each exposure. While a burst is stacked as it is shot (ADR-176), the
 * stack so far is a small picture in a corner (the top one with
 * `insetAtTop`, where no bar lies over it), and a tap swaps the two: the
 * one camera picture is moved to the corner, not made again.
 */
@Composable
private fun Viewfinder(camera: CameraModel, aspect: Float, rotation: Int, starting: Boolean, modifier: Modifier, insetAtTop: Boolean) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val fitted = CameraLayout.fitted(aspect, DpSize(maxWidth, maxHeight))
        val picture = camera.controller.picture
        SideEffect { picture?.rotation = rotation }
        val density = LocalDensity.current
        val blink = remember { Animatable(0f) }
        val context = LocalContext.current
        LaunchedEffect(camera.blinks) {
            if (camera.blinks == 0 || reducedMotion(context)) return@LaunchedEffect
            blink.snapTo(0.5f)
            blink.animateTo(0f, tween(70))
        }
        val mark = remember { Animatable(0f) }
        LaunchedEffect(camera.metering) {
            if (camera.metering !is Metering.At) return@LaunchedEffect mark.snapTo(0f)
            mark.snapTo(1f)
            kotlinx.coroutines.delay(1200)
            mark.animateTo(0f, tween(300))
        }
        Box(
            Modifier
                .size(fitted.width, fitted.height)
                .pointerInput(rotation) {
                    detectTapGestures { at ->
                        if (camera.phase != CameraPhase.Ready || camera.livePicture != null) return@detectTapGestures
                        val tap = (camera.metering as? Metering.At)?.tap?.plus(1) ?: 1
                        val sensor = sensorPoint(at.x / size.width, at.y / size.height, rotation)
                        camera.meter(Metering.At(at.x, at.y, tap), sensor)
                    }
                },
        ) {
            val stack = camera.livePicture
            val stackLarge = stack != null && camera.stackLarge
            // A corner of the picture, three tenths of its shorter side long.
            val long = maxOf(96.dp, minOf(fitted.width, fitted.height) * 0.3f)
            val small = Modifier
                .align(if (insetAtTop) Alignment.TopStart else Alignment.BottomStart)
                .padding(10.dp)
                .size(if (aspect >= 1f) long else long * aspect, if (aspect >= 1f) long / aspect else long)
                .clip(RoundedCornerShape(8.dp))
            if (stack != null && stackLarge) LiveStackPicture(stack, Modifier.fillMaxSize())
            if (!starting && picture != null) {
                val holder = remember { PictureSurface() }
                SideEffect { holder.bind(picture) }
                AndroidView(
                    factory = { TextureView(it).apply { surfaceTextureListener = holder } },
                    modifier = if (stackLarge) small else Modifier.fillMaxSize(),
                )
            }
            if (stack != null && !stackLarge) LiveStackPicture(stack, small)
            Canvas(Modifier.fillMaxSize()) {
                if (blink.value > 0f) drawRect(Color.Black.copy(alpha = blink.value))
                val at = camera.metering as? Metering.At ?: return@Canvas
                if (mark.value <= 0f) return@Canvas
                val side = with(density) { 64.dp.toPx() }
                drawRoundRect(
                    Color(0xFFFFCC00).copy(alpha = mark.value),
                    topLeft = Offset(at.x - side / 2, at.y - side / 2),
                    size = Size(side, side),
                    cornerRadius = CornerRadius(with(density) { 6.dp.toPx() }),
                    style = Stroke(with(density) { 1.5.dp.toPx() }),
                )
            }
            if (stack != null) LiveInset(camera, stackLarge, small)
        }
    }
}

/** The stack so far, the whole picture fitted. A photo, so never mirrored. */
@Composable
private fun LiveStackPicture(stack: android.graphics.Bitmap, modifier: Modifier) {
    Image(
        stack.asImageBitmap(),
        contentDescription = null,
        modifier = modifier.background(Color.Black),
        contentScale = ContentScale.Fit,
    )
}

/** The small picture's border, count and tap, which swaps it with the large one. */
@Composable
private fun LiveInset(camera: CameraModel, stackLarge: Boolean, modifier: Modifier) {
    val state = camera.live?.state as? LiveStack.State.Stacking
    val count = state?.let {
        stringResource(R.string.camera_live_count, it.taken, maxOf(camera.phase.written ?: 0, it.taken + it.waiting))
    }
    val label = stringResource(if (stackLarge) R.string.camera_live_viewfinder else R.string.camera_live_stack_so_far)
    val hint = stringResource(R.string.camera_live_swap)
    Box(
        modifier
            .border(1.dp, Color.White.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
            .clickable(onClickLabel = hint) { camera.swapLive() }
            .semantics {
                contentDescription = label
                if (count != null) stateDescription = count
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        if (count != null) {
            Text(
                count,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                modifier = Modifier
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

/**
 * A point on the picture as shown (0 to 1 across and down) on the
 * sensor's picture, unturned: the inverse of the turn `FocusPeaking`
 * draws it upright with.
 */
private fun sensorPoint(x: Float, y: Float, rotation: Int): PointF {
    val up = 1 - y
    val (u, v) = when (rotation) {
        90 -> (1 - up) to x
        180 -> (1 - x) to (1 - up)
        270 -> up to (1 - x)
        else -> x to up
    }
    return PointF(u.coerceIn(0f, 1f), (1 - v).coerceIn(0f, 1f))
}

/** The `TextureView`'s surface handed to the picture it is bound to. */
private class PictureSurface : TextureView.SurfaceTextureListener {
    private var picture: FocusPeaking? = null
    private var texture: SurfaceTexture? = null
    private var width = 0
    private var height = 0

    fun bind(to: FocusPeaking) {
        if (to === picture) return
        picture = to
        texture?.let { to.attach(it, width, height) }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        texture = surface
        this.width = width
        this.height = height
        picture?.attach(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        this.width = width
        this.height = height
        picture?.resized(width, height)
    }

    /** The picture's thread releases it once it has stopped drawing into it. */
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        texture = null
        val now = picture ?: return true
        now.detach(surface)
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}

/** Why, with the way to the Settings app when access is off. */
@Composable
private fun Unavailable(model: AppModel, camera: CameraModel, message: String, settings: Boolean) {
    val context = LocalContext.current
    Box(Modifier.fillMaxSize().padding(WindowInsets.safeDrawing.asPaddingValues()).padding(CameraLayout.EDGE)) {
        CloseButton(model, camera)
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(painterResource(R.drawable.ic_camera), contentDescription = null, Modifier.size(48.dp), tint = Color.White.copy(alpha = 0.6f))
            Text(stringResource(R.string.camera_unavailable), style = MaterialTheme.typography.titleLarge, color = Color.White)
            Text(message, color = Color.White.copy(alpha = 0.75f), textAlign = TextAlign.Center)
            if (settings) {
                Button(onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }) { Text(stringResource(R.string.camera_open_settings)) }
            }
        }
    }
}

/** Declined is an alert over the camera, which stays open; Partial and Kept ask to stack or discard. */
@Composable
private fun Alerts(camera: CameraModel) {
    when (val phase = camera.phase) {
        is CameraPhase.Declined -> AlertDialog(
            onDismissRequest = { camera.acknowledge() },
            confirmButton = { TextButton(onClick = { camera.acknowledge() }) { Text(stringResource(R.string.ok)) } },
            title = phase.message.title?.let { { Text(it) } },
            text = { Text(phase.message.text) },
        )
        is CameraPhase.Partial -> {
            val taken = if (phase.planned != null) {
                pluralStringResource(R.plurals.camera_partial_of, phase.planned, phase.taken, phase.planned)
            } else {
                pluralStringResource(R.plurals.camera_partial_taken, phase.taken, phase.taken)
            }
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(if (phase.planned == null) R.string.camera_partial_sweep else R.string.camera_partial_bracket)) },
                text = { Text(listOfNotNull(phase.why, taken).joinToString(" ")) },
                confirmButton = { TextButton(onClick = { camera.stackPartial() }) { Text(stringResource(R.string.camera_stack_them)) } },
                dismissButton = {
                    TextButton(onClick = { camera.discardPartial() }) {
                        Text(stringResource(R.string.camera_discard), color = MaterialTheme.colorScheme.error)
                    }
                },
            )
        }
        is CameraPhase.Kept -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.camera_kept_title)) },
            text = { Text(phase.text) },
            confirmButton = {
                TextButton(onClick = { camera.stackKept() }, enabled = camera.canStackKept) { Text(stringResource(R.string.camera_stack_it)) }
            },
            dismissButton = {
                TextButton(onClick = { camera.discardKept() }) {
                    Text(stringResource(R.string.camera_discard), color = MaterialTheme.colorScheme.error)
                }
            },
        )
        else -> Unit
    }
}


