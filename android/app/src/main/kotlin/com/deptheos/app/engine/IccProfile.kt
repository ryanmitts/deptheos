package com.deptheos.app.engine

import android.graphics.ColorSpace
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * An ICC profile embedded in a file, read for what the frame decoder
 * decides by: its color class, whether it names an HDR transfer, and
 * whether it is a matrix and tone curves the decoded space matches.
 */
class IccProfile private constructor(val bytes: ByteArray) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    private val tags: Map<String, Pair<Int, Int>> = readTags()

    /** The data color space's signature: `RGB `, `GRAY`, `CMYK`, `Lab `. */
    private val colorClass: String = signature(16)

    /** The `cicp` tag's transfer, if it has one. */
    val cicpTransfer: Int?
        get() {
            val (at, size) = tags["cicp"] ?: return null
            if (size < 12 || signature(at) != "cicp") return null
            return bytes[at + 9].toInt() and 0xFF
        }

    /**
     * Whether this profile describes `space` to within the engine's own
     * tolerances (`Colorimetry` in `crates/deptheos_core/src/io/profile.rs`):
     * the same D50 colorants and tone curves. `false` for a profile of
     * lookup tables, which the engine converts by and the platform may not.
     */
    fun describes(space: ColorSpace.Rgb): Boolean {
        if (colorClass != "RGB " || LUTS.any { it in tags }) return false
        val adapted = ColorSpace.adapt(space, ColorSpace.ILLUMINANT_D50, ColorSpace.Adaptation.BRADFORD)
            as ColorSpace.Rgb
        val matrix = adapted.transform
        for ((channel, tag) in listOf("rXYZ", "gXYZ", "bXYZ").withIndex()) {
            val xyz = xyz(tag) ?: return false
            for (i in 0..2) {
                if (abs(xyz[i] - matrix[channel * 3 + i]) > COLORANT_TOLERANCE) return false
            }
        }
        val eotf = space.eotf
        for (tag in listOf("rTRC", "gTRC", "bTRC")) {
            for (i in 0 until SAMPLES) {
                val x = i.toDouble() / (SAMPLES - 1)
                val y = curve(tag, x) ?: return false
                if (abs(y - eotf.applyAsDouble(x)) > CURVE_TOLERANCE) return false
            }
        }
        return true
    }

    /**
     * This profile as a platform color space, for a matrix profile with
     * parametric or gamma curves alike on all three channels; `null`
     * otherwise.
     */
    fun toColorSpace(name: String = "ICC"): ColorSpace.Rgb? {
        if (colorClass != "RGB ") return null
        val matrix = FloatArray(9)
        for ((channel, tag) in listOf("rXYZ", "gXYZ", "bXYZ").withIndex()) {
            val xyz = xyz(tag) ?: return null
            for (i in 0..2) matrix[channel * 3 + i] = xyz[i].toFloat()
        }
        val curves = listOf("rTRC", "gTRC", "bTRC").map { parameters(it) ?: return null }
        if (curves.distinct().size != 1) return null
        return ColorSpace.Rgb(name, matrix, curves[0])
    }

    private fun readTags(): Map<String, Pair<Int, Int>> {
        val count = data.getInt(128)
        if (count < 0 || 132 + count.toLong() * 12 > bytes.size) return emptyMap()
        val tags = HashMap<String, Pair<Int, Int>>()
        for (i in 0 until count) {
            val entry = 132 + i * 12
            val at = data.getInt(entry + 4)
            val size = data.getInt(entry + 8)
            if (at < 0 || size < 8 || at.toLong() + size > bytes.size) continue
            tags.getOrPut(signature(entry)) { at to size }
        }
        return tags
    }

    private fun signature(at: Int) = String(bytes, at, 4, Charsets.ISO_8859_1)

    private fun fixed(at: Int) = data.getInt(at) / 65536.0

    private fun xyz(tag: String): DoubleArray? {
        val (at, size) = tags[tag] ?: return null
        if (size < 20 || signature(at) != "XYZ ") return null
        return DoubleArray(3) { fixed(at + 8 + it * 4) }
    }

    /** A tone curve at `x` (0–1), as the engine evaluates it. */
    private fun curve(tag: String, x: Double): Double? {
        val (at, size) = tags[tag] ?: return null
        return when (signature(at)) {
            "curv" -> {
                val n = data.getInt(at + 8)
                if (n < 0 || 12 + n.toLong() * 2 > size) return null
                when (n) {
                    0 -> x
                    1 -> x.pow(u16(at + 12) / 256.0)
                    else -> {
                        val position = x * (n - 1)
                        val i = position.toInt().coerceAtMost(n - 2)
                        val t = position - i
                        (u16(at + 12 + i * 2) * (1 - t) + u16(at + 14 + i * 2) * t) / 65535.0
                    }
                }
            }
            "para" -> parameters(tag)?.let { evaluate(it, x) }
            else -> null
        }
    }

    /** A gamma or parametric curve as the platform's parameters. */
    private fun parameters(tag: String): ColorSpace.Rgb.TransferParameters? {
        val (at, size) = tags[tag] ?: return null
        // The platform refuses parameters that make no curve.
        return runCatching { transfer(at, size) }.getOrNull()
    }

    private fun transfer(at: Int, size: Int): ColorSpace.Rgb.TransferParameters? =
        when (signature(at)) {
            "curv" -> {
                if (size < 14 || data.getInt(at + 8) != 1) return null
                ColorSpace.Rgb.TransferParameters(1.0, 0.0, 0.0, 0.0, u16(at + 12) / 256.0)
            }
            "para" -> {
                val function = u16(at + 8)
                val counts = intArrayOf(1, 3, 4, 5, 7)
                if (function !in counts.indices || size < 12 + counts[function] * 4) return null
                val p = DoubleArray(counts[function]) { fixed(at + 12 + it * 4) }
                val g = p[0]
                when (function) {
                    0 -> ColorSpace.Rgb.TransferParameters(1.0, 0.0, 0.0, 0.0, g)
                    // Y = (aX + b)^g for X ≥ -b/a, else 0.
                    1 -> ColorSpace.Rgb.TransferParameters(p[1], p[2], 0.0, -p[2] / p[1], g)
                    // Y = (aX + b)^g + c for X ≥ -b/a, else c.
                    2 -> ColorSpace.Rgb.TransferParameters(p[1], p[2], 0.0, -p[2] / p[1], p[3], p[3], g)
                    3 -> ColorSpace.Rgb.TransferParameters(p[1], p[2], p[3], p[4], g)
                    else -> ColorSpace.Rgb.TransferParameters(p[1], p[2], p[3], p[4], p[5], p[6], g)
                }
            }
            else -> null
        }

    private fun u16(at: Int) = data.getShort(at).toInt() and 0xFFFF

    companion object {
        /** The header and tag table at least, else not a profile. */
        fun of(bytes: ByteArray): IccProfile? {
            if (bytes.size < 132 || String(bytes, 36, 4, Charsets.ISO_8859_1) != "acsp") return null
            return IccProfile(bytes)
        }

        /** As the engine compares spaces (`crates/deptheos_core/src/io/profile.rs`). */
        private const val COLORANT_TOLERANCE = 2e-3
        private const val CURVE_TOLERANCE = 2e-3
        private const val SAMPLES = 17

        /** Lookup-table tags, which a color engine uses before the matrix. */
        private val LUTS = listOf("A2B0", "A2B1", "A2B2", "B2A0", "B2A1", "B2A2")

        /** ICC's (and the platform's) parametric curve at `x`. */
        fun evaluate(p: ColorSpace.Rgb.TransferParameters, x: Double): Double =
            if (x >= p.d) (p.a * x + p.b).coerceAtLeast(0.0).pow(p.g) + p.e else p.c * x + p.f

        /**
         * A version 4 ICC profile of `space`: its D50 colorants, its curve
         * as a parametric one and its white's adaptation. `null` when its
         * curve isn't parametric. The engine reads it as exactly `space`.
         */
        fun write(space: ColorSpace.Rgb): ByteArray? {
            val transfer = space.transferParameters ?: return null
            val adapted = ColorSpace.adapt(space, ColorSpace.ILLUMINANT_D50, ColorSpace.Adaptation.BRADFORD)
                as ColorSpace.Rgb
            val matrix = adapted.transform
            val white = space.whitePoint
            val whiteXyz = floatArrayOf(white[0] / white[1], 1f, (1 - white[0] - white[1]) / white[1])
            val chad = ColorSpace.chromaticAdaptation(
                ColorSpace.Adaptation.BRADFORD, whiteXyz, D50_XYZ.copyOf(),
            )
            val tags = listOf(
                "desc" to text(space.name),
                "cprt" to text("No copyright, use freely"),
                "wtpt" to xyzTag(D50_XYZ),
                "rXYZ" to xyzTag(matrix.copyOfRange(0, 3)),
                "gXYZ" to xyzTag(matrix.copyOfRange(3, 6)),
                "bXYZ" to xyzTag(matrix.copyOfRange(6, 9)),
                "rTRC" to para(transfer),
                "gTRC" to para(transfer),
                "bTRC" to para(transfer),
                // Row by row; the platform's matrices are column by column.
                "chad" to fixedArray("sf32", FloatArray(9) { chad[(it % 3) * 3 + it / 3] }),
            )
            val table = 4 + tags.size * 12
            var at = 128 + table
            val body = ByteArrayOutputStream()
            val entries = ByteBuffer.allocate(table).order(ByteOrder.BIG_ENDIAN).putInt(tags.size)
            for ((signature, tag) in tags) {
                entries.put(signature.toByteArray(Charsets.ISO_8859_1)).putInt(at).putInt(tag.size)
                body.write(tag)
                val pad = (4 - tag.size % 4) % 4
                body.write(ByteArray(pad))
                at += tag.size + pad
            }
            val header = ByteBuffer.allocate(128).order(ByteOrder.BIG_ENDIAN)
            header.putInt(at).putInt(0).putInt(0x04300000)
            header.put("mntrRGB XYZ ".toByteArray(Charsets.ISO_8859_1))
            header.position(36)
            header.put("acsp".toByteArray(Charsets.ISO_8859_1))
            header.position(68)
            for (v in D50_XYZ) header.putInt(s15(v))
            return header.array() + entries.array() + body.toByteArray()
        }

        /** The ICC's D50, the profile connection space's white. */
        private val D50_XYZ = floatArrayOf(0.9642f, 1f, 0.8249f)

        private fun s15(v: Float) = (v * 65536.0).roundToInt()

        private fun text(value: String): ByteArray {
            val utf16 = value.toByteArray(Charsets.UTF_16BE)
            return ByteBuffer.allocate(28 + utf16.size).order(ByteOrder.BIG_ENDIAN)
                .put("mluc".toByteArray(Charsets.ISO_8859_1)).putInt(0).putInt(1).putInt(12)
                .put("enUS".toByteArray(Charsets.ISO_8859_1)).putInt(utf16.size).putInt(28)
                .put(utf16).array()
        }

        private fun xyzTag(xyz: FloatArray) = fixedArray("XYZ ", xyz)

        private fun fixedArray(type: String, values: FloatArray): ByteArray {
            val tag = ByteBuffer.allocate(8 + values.size * 4).order(ByteOrder.BIG_ENDIAN)
                .put(type.toByteArray(Charsets.ISO_8859_1)).putInt(0)
            for (v in values) tag.putInt(s15(v))
            return tag.array()
        }

        /** A pure gamma as function 0, else function 3 or 4. */
        private fun para(p: ColorSpace.Rgb.TransferParameters): ByteArray {
            val gamma = p.a == 1.0 && p.b == 0.0 && p.c == 0.0 && p.d == 0.0 && p.e == 0.0 && p.f == 0.0
            val (function, values) = when {
                gamma -> 0 to listOf(p.g)
                p.e == 0.0 && p.f == 0.0 -> 3 to listOf(p.g, p.a, p.b, p.c, p.d)
                else -> 4 to listOf(p.g, p.a, p.b, p.c, p.d, p.e, p.f)
            }
            val tag = ByteBuffer.allocate(12 + values.size * 4).order(ByteOrder.BIG_ENDIAN)
                .put("para".toByteArray(Charsets.ISO_8859_1)).putInt(0)
                .putShort(function.toShort()).putShort(0)
            for (v in values) tag.putInt((v * 65536.0).roundToInt())
            return tag.array()
        }
    }
}
