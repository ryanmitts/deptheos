package com.deptheos.app.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import com.sun.jna.Pointer
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameColor
import uniffi.deptheos_ffi.FrameDecoder
import uniffi.deptheos_ffi.FrameHeader
import uniffi.deptheos_ffi.FrameLayout
import uniffi.deptheos_ffi.OpenedFrame
import uniffi.deptheos_ffi.SampleDepth

private val log = AppLog("decode")

/**
 * The engine's decoder for the standard images it has none for (HEIC and
 * WebP; JPEG, PNG and TIFF are its own), on `BitmapFactory`, handing over
 * what every decoder does (ADR-132): the size and pixels as stored, not
 * turned, with the orientation for the engine to apply; 8 bits, or half
 * floats where the platform decodes high precision (10-bit HEIC); alpha
 * premultiplied; and the space the pixels are in as an ICC profile.
 * Another kind of image under one of those names is not read.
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

/**
 * How `BitmapFactory` reads a frame: the file, or for a 10-bit HEIF its
 * bytes with the major brand `heix` read as `heic`, which the platform's
 * HEIF reader refuses while its HEVC decoder reads the image.
 */
private sealed interface Source {
    /** From the start of `input`, which stays open. */
    fun decode(input: FrameInput, options: BitmapFactory.Options): Bitmap?

    /** Through a descriptor of its own, opened through `FrameFiles` for this decode. */
    fun decode(file: File, options: BitmapFactory.Options): Bitmap? =
        FrameFiles.input(file.path).use { decode(it, options) }

    object Path : Source {
        override fun decode(input: FrameInput, options: BitmapFactory.Options): Bitmap? =
            BitmapFactory.decodeFileDescriptor(input.descriptorAtStart(), null, options)
    }

    object Rebranded : Source {
        // Not closed: closing the stream would close `input`.
        override fun decode(input: FrameInput, options: BitmapFactory.Options): Bitmap? =
            BitmapFactory.decodeStream(BrandStream(input.stream(0).buffered()), null, options)
    }

    /** `from` with the bytes of the major brand read as `heic`. */
    private class BrandStream(from: InputStream) : FilterInputStream(from) {
        private var at = 0L

        override fun read(): Int {
            val byte = super.read()
            if (byte >= 0) at++
            return if (byte >= 0 && at - 1 in BRAND_AT until BRAND_AT + 4) HEIC[(at - 1 - BRAND_AT).toInt()].toInt() else byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            for (i in 0 until maxOf(n, 0)) {
                val position = at + i
                if (position in BRAND_AT until BRAND_AT + 4) b[off + i] = HEIC[(position - BRAND_AT).toInt()]
            }
            if (n > 0) at += n
            return n
        }

        override fun skip(n: Long): Long = super.skip(n).also { at += it }

        override fun markSupported() = false
    }

    companion object {
        /** The major brand's place in `ftyp`, the first box. */
        const val BRAND_AT = 8L
        val HEIC = "heic".toByteArray(Charsets.ISO_8859_1)

        fun of(facts: FileFacts): Source =
            if (facts.format == FileFacts.Format.HEIF && facts.brand == "heix") Rebranded else Path
    }
}

/** A HEIF or WebP opened by its header; its pixels decode on demand. */
private class StandardFrame(
    private val file: File,
    private val source: Source,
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
            source.decode(file, options)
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
        /** Its header, through one descriptor: an open of a picked document can be a call to its provider. */
        fun open(file: File): StandardFrame = FrameFiles.input(file.path).use { open(file, it) }

        private fun open(file: File, input: FrameInput): StandardFrame {
            val name = file.name
            val facts = FileFacts.read(input)
            when {
                facts.format == FileFacts.Format.OTHER ->
                    throw EngineException.Failed("$name: neither HEIF nor WebP by its content")
                facts.truncated -> throw EngineException.Failed("$name: ends before its picture does")
            }
            // High precision decodes to half floats; everything else to 8 bits.
            val source = Source.of(facts)
            val bounds = { config: Bitmap.Config?, space: ColorSpace? -> bounds(source, input, config, space) }
            var platform = bounds(null, null) ?: throw EngineException.Failed("$name: could not be read")
            val config = when (platform.outConfig) {
                Bitmap.Config.RGBA_F16, Bitmap.Config.RGBA_1010102 -> Bitmap.Config.RGBA_F16
                else -> Bitmap.Config.ARGB_8888
            }
            if (platform.outConfig != config) platform = bounds(config, null) ?: platform
            var preferred: ColorSpace? = null
            var space = platform.outColorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            val icc = facts.icc?.let(IccProfile::of)
            val depth = if (config == Bitmap.Config.RGBA_F16) SampleDepth.HALF else SampleDepth.EIGHT
            val refused = refusal(facts, icc, space)
            if (refused == null && (space as? ColorSpace.Rgb)?.transferParameters == null) {
                // A space no profile can be written for: decoded into Display P3.
                preferred = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
                space = bounds(config, preferred)?.outColorSpace ?: preferred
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
            return StandardFrame(file, source, header, config, preferred, space)
        }

        /** The platform's header, as a decode with these preferences would make. */
        private fun bounds(source: Source, input: FrameInput, config: Bitmap.Config?, space: ColorSpace?): BitmapFactory.Options? {
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                config?.let { inPreferredConfig = it }
                inPreferredColorSpace = space
            }
            source.decode(input, options)
            return options.takeIf { it.outWidth > 0 && it.outHeight > 0 }
        }

        /** What the engine refuses by name, from the header. */
        private fun refusal(facts: FileFacts, icc: IccProfile?, space: ColorSpace): FrameColor? = when {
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
         * - a space the file declares otherwise (a HEIF's `nclx` with no
         *   profile) when the platform didn't read it: the values are as
         *   stored, tagged sRGB or with the profile;
         * - else the decoded space itself, written as a profile, which is
         *   exactly what the values are in (the platform converted a
         *   profile of tables).
         *
         * 8-bit sRGB is untagged, as the engine takes it; half floats are
         * always tagged, since untagged floats are taken as linear.
         * `null` when the space has no parametric curve.
         */
        private fun color(facts: FileFacts, icc: IccProfile?, space: ColorSpace.Rgb, depth: SampleDepth): FrameColor? {
            val declared = if (icc == null) facts.cicp?.let(::cicpSpace) else null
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

        /** An `nclx` space the platform names or can be made. */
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
