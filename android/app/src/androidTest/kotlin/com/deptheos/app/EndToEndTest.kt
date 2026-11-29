package com.deptheos.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deptheos.app.model.E2E
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.ExportSpace
import uniffi.deptheos_ffi.exportFormatLabel

/**
 * End to end on Android, as iOS's `EndToEndTests`: the app, driven as a
 * user would, takes real frames to exported files as an `e2e.toml` case
 * says: the case's method and settings, Stack, its adjustments, each
 * export through the Export sheet, then, if the case paints, a drag in
 * Retouch and a TIFF export.
 *
 * Run by `script/e2e-android.sh CASE`, which hands the run over through
 * `E2ERunner` and checks the exports with `e2e-check`.
 */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun stackExportRetouchExport() {
        // Only under the script (`just e2e-android`).
        val run = E2E.run
        assumeTrue("end to end: run `just e2e-android CASE`", run != null)
        val case = run!!.case
        ActivityScenario.launch(MainActivity::class.java).use {
            // The frames open as a new stack; Stack once they are listed.
            click(hasTestTag("stack"), "Stack", LONG_MS)
            // Stacked, and saved as render #1.
            waitFor(hasText("#1"), "render #1", LONG_MS)

            if (E2E.adjusts) adjust()
            val exports = case.getJSONArray("exports").let { a -> List(a.length()) { a.getString(it) } }
            for (export in exports) exportAs(export, case)
            if (!case.optBoolean("paint")) return
            // A retouch is checked against a plain TIFF: one made if none was asked for.
            if (exports.none { it.startsWith("tiff") }) exportAs("tiff-8", case)
            val paintedAs = exports.firstOrNull { it.startsWith("tiff") } ?: "tiff-8"

            // Retouch: one drag across the photo's middle.
            click(hasTestTag("retouch"), "Retouch", 30_000)
            waitFor(hasTestTag("paint-canvas"), "Retouch's canvas", LONG_MS)
            // Its tiles and the frame painted from load meanwhile.
            Thread.sleep(5_000)
            compose.onNode(hasTestTag("paint-canvas")).performTouchInput {
                val y = height / 2f
                down(Offset(width * 0.25f, y))
                for (step in 1..30) moveTo(Offset(width * (0.25f + 0.5f * step / 30), y), delayMillis = 16)
                up()
            }
            // One stroke: Undo comes on.
            waitFor(hasContentDescription(context.getString(R.string.retouch_undo)) and isEnabled(), "Undo after the stroke", 60_000)
            exportAs(paintedAs, case)
        }
    }

    /**
     * Export as `export` says ("jpeg", "png-8", "tiff-16", "dng"…): the
     * format, 16 bits where offered, Save to Test Folder; done when the
     * sheet closes.
     */
    private fun exportAs(export: String, case: JSONObject) {
        val parts = export.split("-")
        val format = when (parts[0]) {
            "jpeg" -> ExportFormat.JPEG
            "png" -> ExportFormat.PNG
            "tiff" -> ExportFormat.TIFF
            "dng" -> ExportFormat.DNG
            else -> error("export $export")
        }
        val sixteen = parts.getOrNull(1) == "16"
        click(hasTestTag("export"), "Export…", 30_000)
        click(hasText(exportFormatLabel(format)), "$format in Format", 30_000)
        // The space, before the bits: ProPhoto holds them at 16.
        if (format != ExportFormat.DNG && !case.isNull("space")) {
            val space = when (val key = case.getString("space")) {
                "srgb" -> ExportSpace.SRGB
                "display-p3" -> ExportSpace.DISPLAY_P3
                "adobe-rgb" -> ExportSpace.ADOBE_RGB
                "prophoto" -> ExportSpace.PRO_PHOTO
                else -> error("space $key")
            }
            val name = words.exportSpaceLabel(space)
            // Shown once the sheet has read that the render is adjusted.
            click(hasTestTag("export-space"), "the Export sheet's Color", 30_000)
            click(hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton), "$name in Color", 10_000)
        }
        // 16 Bits, where the format and the stack leave it to choose.
        val bits = hasTestTag("export-16") and isEnabled()
        if (compose.onAllNodes(bits).fetchSemanticsNodes().isNotEmpty()) {
            val on = compose.onAllNodes(bits and isOn()).fetchSemanticsNodes().isNotEmpty()
            if (on != sixteen) compose.onNode(bits).performClick()
        }
        click(hasTestTag("export-test-folder"), "Save to Test Folder", 30_000)
        compose.waitUntil(LONG_MS) { compose.onAllNodes(hasTestTag("export-test-folder")).fetchSemanticsNodes().isEmpty() }
    }

    /** Adjust: the case's sliders and reframe set by the app's hook as it opens (`E2E.adjust`), then Done once saved. */
    private fun adjust() {
        click(hasTestTag("adjust"), "Adjust", 30_000)
        waitFor(hasContentDescription(context.getString(R.string.adjust_undo)) and isEnabled(), "Undo after the adjustments", LONG_MS)
        // Settled and saved before Done.
        Thread.sleep(5_000)
        click(hasTestTag("adjust-done"), "Done", 30_000)
        compose.waitUntil(LONG_MS) { compose.onAllNodes(hasTestTag("adjust-done")).fetchSemanticsNodes().isEmpty() }
    }

    private val model get() = (context.applicationContext as DeptheosApp).model

    private val words get() = model.words ?: error("no engine")

    private fun isOn() = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)

    /** Wait for `matcher`, failing at once if the app shows an error alert instead. */
    private fun waitFor(matcher: SemanticsMatcher, what: String, timeout: Long) {
        try {
            compose.waitUntil(timeout) {
                model.error?.let { throw AssertionError("waiting for $what: ${it.title}: ${it.text}") }
                compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            throw AssertionError("$what didn't come in ${timeout / 1000} s", e)
        }
    }

    private fun click(matcher: SemanticsMatcher, what: String, timeout: Long) {
        waitFor(matcher and isEnabled(), what, timeout)
        compose.onAllNodes(matcher and isEnabled())[0].performClick()
    }

    private companion object {
        /** The longest a stack of real frames, or an export, may take. */
        const val LONG_MS = 600_000L
    }
}
