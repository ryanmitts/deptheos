package com.deptheos.app.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import com.sun.jna.Pointer
import java.io.File
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameColor
import uniffi.deptheos_ffi.FrameDecoder
import uniffi.deptheos_ffi.FrameHeader
import uniffi.deptheos_ffi.FrameLayout
import uniffi.deptheos_ffi.OpenedFrame
import uniffi.deptheos_ffi.SampleDepth

private val log = AppLog("decode")

/**
 * The engine's decoder for standard images (JPEG, PNG, HEIC, AVIF, WebP),
 * on `BitmapFactory`, handing over what every decoder does (ADR-132): the
 * size and pixels as stored, not turned, with the orientation for the
 * engine to apply; 8 bits, or half floats where the platform decodes high
 * precision (16-bit PNG, 10-bit HEIC); alpha premultiplied; and the
 * space the pixels are in as an ICC profile.
 *
 * `BitmapFactory` rather than `ImageDecoder`: it doesn't turn, so a turned
 * frame isn't drawn twice, and it reads a header without the pixels.
 *
 * Opening reads the header only, from the container (`FileFacts`) and the
 * platform's bounds; the pixels decode when the engine asks, checked
 * against that header. What it throws is for the log: the user is told
 * only that the frame couldn't be read.
 *
 * Called from the engine's prefetch threads, several frames at once; it
 * holds no state.
 */
class AndroidFrameDecoder : FrameDecoder {
    override fun openFrame(path: String): OpenedFrame {
        val file = File(path)
        return try {
            StandardFrame.open(file)
        } catch (e: EngineException) {
            throw e
        } catch (e: Exception) {
            log.debug { "${private(file.name)}: ${e.javaClass.simpleName}" }
            throw EngineException.Failed("${file.name}: could not be read")
        }
    }
}

/** A standard image opened by its header; its pixels decode on demand. */
private class StandardFrame(
    private val file: File,
    private val header: FrameHeader,
    /** What the decode is asked for, and what it must come out as. */
    private val config: Bitmap.Config,
    private val preferred: ColorSpace?,
    private val space: ColorSpace,
) : OpenedFrame {
    override fun header() = header

    override fun decodeInto(destination: ULong, length: ULong) {
        val name = file.name
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = config
            inPreferredColorSpace = preferred
        }
        val bitmap = try {
            BitmapFactory.decodeFile(file.path, options)
        } catch (_: OutOfMemoryError) {
            throw EngineException.Failed("$name: not enough memory to decode it")
        } ?: throw EngineException.Failed("$name: could not be read")
        try {
            val bytes = if (config == Bitmap.Config.RGBA_F16) 8 else 4
            val same = bitmap.width.toUInt() == header.width && bitmap.height.toUInt() == header.height &&
                bitmap.config == config && bitmap.colorSpace == space &&
                bitmap.rowBytes == bitmap.width * bytes
            if (!same) {
                log.warning {
                    "${private(name)}: decoded ${bitmap.width}×${bitmap.height} ${bitmap.config} " +
                        "${bitmap.colorSpace?.name}, opened ${header.width}×${header.height} $config ${space.name}"
                }
                throw EngineException.Failed("$name: decoded otherwise than its header said")
            }
            if (header.layout == FrameLayout.RGBX && bitmap.hasAlpha()) {
                throw EngineException.Failed("$name: has transparency its file didn't show")
            }
            if (length.toLong() != bitmap.byteCount.toLong()) {
                throw EngineException.Failed("$name: a buffer of $length bytes for ${bitmap.byteCount}")
            }
            // The one copy: the platform's bitmap into the engine's buffer.
            bitmap.copyPixelsToBuffer(Pointer(destination.toLong()).getByteBuffer(0, length.toLong()))
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        fun open(file: File): StandardFrame {
            val name = file.name
            val facts = FileFacts.read(file)
            when {
                facts.format == FileFacts.Format.TIFF ->
                    throw EngineException.Failed("$name: a TIFF named as another kind of image")
                facts.truncated -> throw EngineException.Failed("$name: ends before its picture does")
            }
            // High precision decodes to half floats; everything else to 8 bits.
            var platform = bounds(file, null, null) ?: throw EngineException.Failed("$name: could not be read")
            val config = when (platform.outConfig) {
                Bitmap.Config.RGBA_F16, Bitmap.Config.RGBA_1010102 -> Bitmap.Config.RGBA_F16
                else -> Bitmap.Config.ARGB_8888
            }
            if (platform.outConfig != config) platform = bounds(file, config, null) ?: platform
            var preferred: ColorSpace? = null
            var space = platform.outColorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            val icc = facts.icc?.let(IccProfile::of)
            val depth = if (config == Bitmap.Config.RGBA_F16) SampleDepth.HALF else SampleDepth.EIGHT
            val refused = refusal(facts, icc, space)
            if (refused == null && (space as? ColorSpace.Rgb)?.transferParameters == null) {
                // A space no profile can be written for: decoded into Display P3.
                preferred = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
                space = bounds(file, config, preferred)?.outColorSpace ?: preferred
            }
            val color = refused ?: color(facts, icc, space as ColorSpace.Rgb, depth)
                ?: throw EngineException.Failed("$name: is in a color space with no profile")
            val header = FrameHeader(
                width = platform.outWidth.toUInt(),
                height = platform.outHeight.toUInt(),
                depth = depth,
                layout = if (facts.alpha) FrameLayout.RGBA else FrameLayout.RGBX,
                color = color,
                orientation = facts.orientation.toUByte(),
            )
            log.debug {
                "${private(name)}: ${header.width}×${header.height} ${header.depth} ${header.layout} " +
                    "${said(color, icc)} in ${space.name}, orientation ${header.orientation}"
            }
            return StandardFrame(file, header, config, preferred, space)
        }

        /** The platform's header, as a decode with these preferences would make. */
        private fun bounds(file: File, config: Bitmap.Config?, space: ColorSpace?): BitmapFactory.Options? {
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                config?.let { inPreferredConfig = it }
                inPreferredColorSpace = space
            }
            BitmapFactory.decodeFile(file.path, options)
            return options.takeIf { it.outWidth > 0 && it.outHeight > 0 }
        }

        /** What the engine refuses by name, from the header. */
        private fun refusal(facts: FileFacts, icc: IccProfile?, space: ColorSpace): FrameColor? = when {
            facts.cmyk || icc?.colorClass == "CMYK" -> FrameColor.Cmyk
            icc?.colorClass == "Lab " -> FrameColor.Lab
            hdrTransfer(facts.cicp?.transfer) || hdrTransfer(icc?.cicpTransfer) || isHdr(space) -> FrameColor.Hdr
            else -> null
        }

        /** PQ or HLG (ITU-T H.273). */
        private fun hdrTransfer(transfer: Int?) = transfer == 16 || transfer == 18

        private fun isHdr(space: ColorSpace): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (space == ColorSpace.get(ColorSpace.Named.BT2020_HLG) ||
                    space == ColorSpace.get(ColorSpace.Named.BT2020_PQ))
            ) {
                return true
            }
            // The platform writes PQ and HLG as parameters with a negative exponent.
            return ((space as? ColorSpace.Rgb)?.transferParameters?.g ?: 0.0) < 0
        }

        /**
         * The pixels' space. The platform decodes without converting
         * wherever it can represent the file's own space, and tags what it
         * decoded with that space, so:
         *
         * - the file's profile when it describes the decoded space: the
         *   values as stored, in the file's own profile;
         * - a space the file declares otherwise (a PNG's `cICP`, which
         *   outranks its profile; a HEIF's `nclx` or EXIF's `R03` with no
         *   profile) when the platform didn't read it: the values are as
         *   stored, tagged sRGB or with the profile;
         * - else the decoded space itself, written as a profile, which is
         *   exactly what the values are in (the platform converted a
         *   profile of tables, or took its space from a PNG's other chunks).
         *
         * 8-bit sRGB is untagged, as the engine takes it; half floats are
         * always tagged, since untagged floats are taken as linear.
         * `null` when the space has no parametric curve.
         */
        private fun color(facts: FileFacts, icc: IccProfile?, space: ColorSpace.Rgb, depth: SampleDepth): FrameColor? {
            val cicp = facts.cicp?.let(::cicpSpace)
            val declared = when {
                facts.format == FileFacts.Format.PNG && cicp != null -> cicp
                icc == null && cicp != null -> cicp
                icc == null && facts.adobeRgb -> ColorSpace.get(ColorSpace.Named.ADOBE_RGB) as ColorSpace.Rgb
                else -> null
            }
            val fileProfile = icc?.takeIf { it.describes(space) }
            val asStored = space.isSrgb || fileProfile != null
            if (declared != null && asStored) return described(declared, depth)
            if (fileProfile != null) return FrameColor.Icc(fileProfile.bytes)
            return described(space, depth)
        }

        private fun described(space: ColorSpace.Rgb, depth: SampleDepth): FrameColor? = when {
            space.isSrgb && depth == SampleDepth.EIGHT -> FrameColor.Untagged
            else -> IccProfile.write(space)?.let { FrameColor.Icc(it) }
        }

        /** For the log: which profile went. */
        private fun said(color: FrameColor, icc: IccProfile?) = when (color) {
            is FrameColor.Icc -> if (icc != null && color.profile.contentEquals(icc.bytes)) "the file's profile" else "a profile"
            else -> color.toString()
        }

        /** A `cICP` or `nclx` space the platform names or can be made. */
        private fun cicpSpace(cicp: Cicp): ColorSpace.Rgb? {
            fun named(name: ColorSpace.Named) = ColorSpace.get(name) as ColorSpace.Rgb
            val bt709 = cicp.transfer in listOf(1, 6, 14, 15)
            when {
                cicp.primaries == 1 && cicp.transfer == 13 -> return named(ColorSpace.Named.SRGB)
                cicp.primaries == 12 && cicp.transfer == 13 -> return named(ColorSpace.Named.DISPLAY_P3)
                cicp.primaries == 1 && cicp.transfer == 8 -> return named(ColorSpace.Named.LINEAR_SRGB)
                cicp.primaries == 1 && bt709 -> return named(ColorSpace.Named.BT709)
                cicp.primaries == 9 && bt709 -> return named(ColorSpace.Named.BT2020)
            }
            val primaries = when (cicp.primaries) {
                1 -> floatArrayOf(0.640f, 0.330f, 0.300f, 0.600f, 0.150f, 0.060f)
                9 -> floatArrayOf(0.708f, 0.292f, 0.170f, 0.797f, 0.131f, 0.046f)
                12 -> floatArrayOf(0.680f, 0.320f, 0.265f, 0.690f, 0.150f, 0.060f)
                else -> return null
            }
            val transfer = when (cicp.transfer) {
                13 -> named(ColorSpace.Named.SRGB).transferParameters
                8 -> ColorSpace.Rgb.TransferParameters(1.0, 0.0, 0.0, 0.0, 1.0)
                4 -> ColorSpace.Rgb.TransferParameters(1.0, 0.0, 0.0, 0.0, 2.2)
                5 -> ColorSpace.Rgb.TransferParameters(1.0, 0.0, 0.0, 0.0, 2.8)
                1, 6, 14, 15 -> named(ColorSpace.Named.BT709).transferParameters
                else -> null
            } ?: return null
            return ColorSpace.Rgb("CICP ${cicp.primaries}/${cicp.transfer}", primaries, D65, transfer)
        }

        private val D65 = floatArrayOf(0.3127f, 0.3290f)
    }
}
