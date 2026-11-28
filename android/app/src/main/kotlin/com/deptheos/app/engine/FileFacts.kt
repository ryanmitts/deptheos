package com.deptheos.app.engine

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/** A coding-independent code point's color (ITU-T H.273): a PNG's `cICP`, a HEIF's `nclx`. */
data class Cicp(val primaries: Int, val transfer: Int)

/**
 * What the platform's decoder doesn't say of a standard image, read from
 * its container: the color it declares, its orientation, whether it may
 * have alpha, and whether it is whole (ADR-132). Bounded reads of the
 * headers only; the pixels are the platform's.
 */
class FileFacts(
    val format: Format,
    /** The embedded ICC profile's bytes, chunks joined. */
    val icc: ByteArray? = null,
    val cicp: Cicp? = null,
    /** EXIF's, or for HEIF the container's, 1 to 8. */
    val orientation: Int = 1,
    /** EXIF's interoperability index `R03`: in-camera Adobe RGB. */
    val adobeRgb: Boolean = false,
    /** `false` only where the container shows the image is opaque. */
    val alpha: Boolean = true,
    /** CMYK or YCCK JPEG. */
    val cmyk: Boolean = false,
    /** The file ends before its image does. */
    val truncated: Boolean = false,
    /** A HEIF's major brand, `heix` for 10-bit HEVC. */
    val brand: String? = null,
) {
    enum class Format { JPEG, PNG, WEBP, HEIF, TIFF, OTHER }

    companion object {
        /** Read `file`'s container. Throws on I/O errors. */
        fun read(file: File): FileFacts = RandomAccessFile(file, "r").use { input ->
            val magic = ByteArray(12)
            val got = input.read(magic)
            input.seek(0)
            when {
                got >= 3 && magic[0] == 0xFF.toByte() && magic[1] == 0xD8.toByte() -> jpeg(file, input)
                got >= 8 && magic.copyOf(8).contentEquals(PNG) -> png(input)
                got >= 12 && ascii(magic, 0) == "RIFF" && ascii(magic, 8) == "WEBP" -> webp(input)
                got >= 12 && ascii(magic, 4) == "ftyp" -> heif(input, ascii(magic, 8))
                got >= 4 && (ascii(magic, 0) == "II*\u0000" || ascii(magic, 0) == "MM\u0000*") ->
                    FileFacts(Format.TIFF)
                else -> FileFacts(Format.OTHER)
            }
        }

        private val PNG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

        /** Most a header block may hold: a profile, EXIF, a HEIF's `meta`. */
        private const val MAX_BLOCK = 16 shl 20

        private fun ascii(bytes: ByteArray, at: Int, length: Int = 4) =
            String(bytes, at, length, Charsets.ISO_8859_1)

        private fun RandomAccessFile.bytes(length: Long): ByteArray {
            if (length < 0 || length > MAX_BLOCK) throw EOFException("a block of $length bytes")
            return ByteArray(length.toInt()).also { readFully(it) }
        }

        // ------------------------------------------------------------ JPEG

        private fun jpeg(file: File, input: RandomAccessFile): FileFacts {
            input.seek(2)
            var exif: ByteArray? = null
            val icc = sortedMapOf<Int, ByteArray>()
            // Four is CMYK, or YCCK.
            var components = 0
            while (true) {
                var marker = input.readUnsignedByte()
                if (marker != 0xFF) break
                while (marker == 0xFF) marker = input.readUnsignedByte()
                if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) continue
                if (marker == 0xD9 || marker == 0xDA) break
                val length = input.readUnsignedShort() - 2
                if (length < 0) break
                val start = input.filePointer
                when {
                    marker == 0xE1 && exif == null && length > 6 -> {
                        val block = input.bytes(length.toLong())
                        if (ascii(block, 0, 6) == "Exif\u0000\u0000") exif = block.copyOfRange(6, block.size)
                    }
                    marker == 0xE2 && length > 14 -> {
                        val block = input.bytes(length.toLong())
                        if (ascii(block, 0, 12) == "ICC_PROFILE\u0000") {
                            icc[block[12].toInt() and 0xFF] = block.copyOfRange(14, block.size)
                        }
                    }
                    marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC && length >= 6 -> {
                        val block = input.bytes(length.toLong())
                        components = block[5].toInt() and 0xFF
                    }
                }
                input.seek(start + length)
            }
            val tags = exif?.let(::exifTags)
            return FileFacts(
                Format.JPEG,
                icc = icc.takeIf { it.isNotEmpty() }?.values?.reduce { a, b -> a + b },
                orientation = tags?.orientation ?: 1,
                adobeRgb = tags?.adobeRgb ?: false,
                alpha = false,
                cmyk = components == 4,
                truncated = !jpegWhole(file, input),
            )
        }

        /**
         * Whether the JPEG reaches its EOI: at its end, or, for one with a
         * trailer (a phone's own data after the image), at the end of its
         * scans, found by walking them.
         */
        private fun jpegWhole(file: File, input: RandomAccessFile): Boolean {
            if (input.length() < 4) return false
            input.seek(input.length() - 2)
            if (input.readUnsignedShort() == 0xFFD9) return true
            BufferedInputStream(FileInputStream(file), 1 shl 16).use { stream ->
                return walkToEoi(stream)
            }
        }

        private fun walkToEoi(stream: InputStream): Boolean {
            fun next(): Int = stream.read().also { if (it < 0) throw EOFException() }

            /** The next marker: a 0xFF not stuffed and not a restart. */
            fun marker(): Int {
                while (true) {
                    if (next() != 0xFF) continue
                    var marker = next()
                    while (marker == 0xFF) marker = next()
                    if (marker != 0x00 && marker !in 0xD0..0xD7) return marker
                }
            }

            fun skip(count: Int) {
                var left = count.toLong()
                while (left > 0) {
                    val skipped = stream.skip(left)
                    if (skipped > 0) {
                        left -= skipped
                    } else {
                        next()
                        left--
                    }
                }
            }
            try {
                if (next() != 0xFF || next() != 0xD8) return false
                var marker = marker()
                while (marker != 0xD9) {
                    if (marker != 0x01) {
                        // A segment: skipped; after an SOS its scan follows.
                        val length = (next() shl 8 or next()) - 2
                        if (length < 0) return false
                        skip(length)
                    }
                    marker = marker()
                }
                return true
            } catch (_: EOFException) {
                return false
            }
        }

        private class ExifTags(val orientation: Int, val adobeRgb: Boolean)

        /** A TIFF-structured EXIF block's orientation and `R03`. */
        private fun exifTags(block: ByteArray): ExifTags? {
            if (block.size < 8) return null
            val order = when (ascii(block, 0, 2)) {
                "II" -> ByteOrder.LITTLE_ENDIAN
                "MM" -> ByteOrder.BIG_ENDIAN
                else -> return null
            }
            val data = ByteBuffer.wrap(block).order(order)
            fun entries(at: Int): Map<Int, Int>? {
                if (at < 0 || at + 2 > block.size) return null
                val count = data.getShort(at).toInt() and 0xFFFF
                val tags = HashMap<Int, Int>()
                for (i in 0 until count) {
                    val entry = at + 2 + i * 12
                    if (entry + 12 > block.size) break
                    // The entry's own offset; its value or where the value is.
                    tags[data.getShort(entry).toInt() and 0xFFFF] = entry
                }
                return tags
            }
            fun short(entry: Int) = data.getShort(entry + 8).toInt() and 0xFFFF
            fun long(entry: Int) = data.getInt(entry + 8)
            val ifd0 = entries(data.getInt(4)) ?: return null
            val orientation = ifd0[0x0112]?.let(::short)?.takeIf { it in 1..8 } ?: 1
            val exifIfd = ifd0[0x8769]?.let { entries(long(it)) }
            val interop = exifIfd?.get(0xA005)?.let { entries(long(it)) }
            val index = interop?.get(0x0001)
            val adobe = index != null && index + 11 <= block.size && ascii(block, index + 8, 3) == "R03"
            return ExifTags(orientation, adobe)
        }

        // ------------------------------------------------------------- PNG

        private fun png(input: RandomAccessFile): FileFacts {
            input.seek(8)
            var alpha = false
            var icc: ByteArray? = null
            var cicp: Cicp? = null
            var exif: ByteArray? = null
            var ended = false
            // Every chunk that names color or alpha comes before IDAT.
            while (input.filePointer + 8 <= input.length()) {
                val length = input.readInt().toLong() and 0xFFFFFFFFL
                val type = ByteArray(4).also { input.readFully(it) }.let { ascii(it, 0) }
                val start = input.filePointer
                when (type) {
                    "IHDR" -> {
                        val ihdr = input.bytes(length)
                        val colorType = if (ihdr.size >= 10) ihdr[9].toInt() else 0
                        alpha = colorType == 4 || colorType == 6
                    }
                    "tRNS" -> alpha = true
                    "iCCP" -> {
                        val chunk = input.bytes(length)
                        val name = chunk.indexOf(0)
                        if (name >= 0 && name + 2 <= chunk.size) icc = inflate(chunk.copyOfRange(name + 2, chunk.size))
                    }
                    "cICP" -> {
                        val chunk = input.bytes(length)
                        if (chunk.size >= 2) cicp = Cicp(chunk[0].toInt() and 0xFF, chunk[1].toInt() and 0xFF)
                    }
                    "eXIf" -> exif = input.bytes(length)
                    "IDAT" -> break
                    "IEND" -> ended = true
                }
                if (ended) break
                input.seek(start + length + 4)
            }
            input.seek(maxOf(0, input.length() - 12))
            val tail = ByteArray(12).also { input.readFully(it) }
            return FileFacts(
                Format.PNG, icc = icc, cicp = cicp,
                orientation = exif?.let(::exifTags)?.orientation ?: 1,
                alpha = alpha,
                truncated = ascii(tail, 4) != "IEND",
            )
        }

        private fun inflate(compressed: ByteArray): ByteArray? {
            val inflater = Inflater()
            return try {
                inflater.setInput(compressed)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(1 shl 14)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_BLOCK) return null
                }
                out.toByteArray()
            } catch (_: java.util.zip.DataFormatException) {
                null
            } finally {
                inflater.end()
            }
        }

        // ------------------------------------------------------------ WebP

        private fun webp(input: RandomAccessFile): FileFacts {
            val header = ByteArray(12).also { input.readFully(it) }
            val size = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            var alpha = false
            var icc: ByteArray? = null
            var exif: ByteArray? = null
            while (input.filePointer + 8 <= input.length()) {
                val chunkHeader = ByteArray(8).also { input.readFully(it) }
                val type = ascii(chunkHeader, 0)
                val length = ByteBuffer.wrap(chunkHeader, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and
                    0xFFFFFFFFL
                val start = input.filePointer
                when (type) {
                    "VP8X" -> alpha = alpha || (input.readUnsignedByte() and 0x10) != 0
                    "ALPH" -> alpha = true
                    "VP8L" -> if (length >= 5) {
                        val bits = input.bytes(5)
                        // After the signature byte, 14 + 14 bits of size, then alpha_is_used.
                        alpha = alpha || (bits[4].toInt() and 0x10) != 0
                    }
                    "ICCP" -> icc = input.bytes(length)
                    "EXIF" -> exif = input.bytes(length)
                }
                input.seek(start + length + (length and 1))
            }
            return FileFacts(
                Format.WEBP, icc = icc,
                orientation = exif?.let { block ->
                    // Some writers keep JPEG's "Exif\0\0" before the TIFF header.
                    val tiff = if (block.size > 6 && ascii(block, 0, 4) == "Exif") block.copyOfRange(6, block.size) else block
                    exifTags(tiff)?.orientation
                } ?: 1,
                alpha = alpha,
                truncated = size + 8 > input.length(),
            )
        }

        // ------------------------------------------------------------ HEIF

        /** A box: its type and where its body is in its parent's bytes. */
        private class Box(val type: String, val start: Int, val end: Int)

        private fun boxes(data: ByteBuffer, from: Int, to: Int): List<Box> {
            val boxes = ArrayList<Box>()
            var at = from
            while (at + 8 <= to) {
                var size = data.getInt(at).toLong() and 0xFFFFFFFFL
                val type = String(ByteArray(4) { data.get(at + 4 + it) }, Charsets.ISO_8859_1)
                var body = at + 8
                if (size == 1L) {
                    if (at + 16 > to) break
                    size = data.getLong(at + 8)
                    body = at + 16
                } else if (size == 0L) {
                    size = (to - at).toLong()
                }
                if (size < body - at || at + size > to) break
                boxes += Box(type, body, (at + size).toInt())
                at += size.toInt()
            }
            return boxes
        }

        /**
         * A HEIF (or AVIF): the primary item's `colr`, its `irot` and
         * `imir` as an EXIF orientation, and whether any item is an alpha
         * plane.
         */
        private fun heif(input: RandomAccessFile, brand: String): FileFacts {
            var meta: ByteArray? = null
            var truncated = false
            val length = input.length()
            var at = 0L
            while (at + 8 <= length) {
                input.seek(at)
                var size = input.readInt().toLong() and 0xFFFFFFFFL
                val type = ByteArray(4).also { input.readFully(it) }.let { ascii(it, 0) }
                var header = 8L
                if (size == 1L) {
                    size = input.readLong()
                    header = 16
                } else if (size == 0L) {
                    size = length - at
                }
                if (size < header) break
                if (at + size > length) {
                    truncated = true
                    break
                }
                if (type == "meta" && meta == null) meta = input.bytes(size - header)
                at += size
            }
            val body = meta ?: return FileFacts(Format.HEIF, truncated = truncated, brand = brand)
            val data = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
            // `meta` is a full box: version and flags first.
            val children = boxes(data, 4, body.size)
            var primary = -1L
            children.firstOrNull { it.type == "pitm" }?.let { pitm ->
                val version = data.get(pitm.start).toInt()
                primary = if (version == 0) {
                    data.getShort(pitm.start + 4).toLong() and 0xFFFF
                } else {
                    data.getInt(pitm.start + 4).toLong() and 0xFFFFFFFFL
                }
            }
            val iprp = children.firstOrNull { it.type == "iprp" }
                ?: return FileFacts(Format.HEIF, truncated = truncated, brand = brand)
            val inner = boxes(data, iprp.start, iprp.end)
            val properties = inner.firstOrNull { it.type == "ipco" }?.let { boxes(data, it.start, it.end) }.orEmpty()
            val alpha = properties.any { it.type == "auxC" && auxIsAlpha(body, it) }
            // The primary item's properties, in order.
            val associated = ArrayList<Box>()
            for (ipma in inner.filter { it.type == "ipma" }) {
                val version = data.get(ipma.start).toInt()
                val flags = data.getInt(ipma.start) and 0xFFFFFF
                var p = ipma.start + 4
                val count = data.getInt(p)
                p += 4
                for (i in 0 until count) {
                    if (p + 3 > ipma.end) break
                    val item: Long
                    if (version < 1) {
                        item = data.getShort(p).toLong() and 0xFFFF
                        p += 2
                    } else {
                        item = data.getInt(p).toLong() and 0xFFFFFFFFL
                        p += 4
                    }
                    val associations = data.get(p).toInt() and 0xFF
                    p++
                    for (j in 0 until associations) {
                        if (p >= ipma.end) break
                        val index = if (flags and 1 != 0) {
                            (data.getShort(p).toInt() and 0x7FFF).also { p += 2 }
                        } else {
                            (data.get(p).toInt() and 0x7F).also { p++ }
                        }
                        if (item == primary && index in 1..properties.size) associated += properties[index - 1]
                    }
                }
            }
            var icc: ByteArray? = null
            var cicp: Cicp? = null
            var turn = Turn()
            for (property in associated) {
                when (property.type) {
                    "colr" -> if (property.end - property.start >= 4) {
                        when (ascii(body, property.start)) {
                            "prof", "rICC" -> if (icc == null) {
                                icc = body.copyOfRange(property.start + 4, property.end)
                            }
                            "nclx" -> if (cicp == null && property.end - property.start >= 8) {
                                cicp = Cicp(
                                    data.getShort(property.start + 4).toInt() and 0xFFFF,
                                    data.getShort(property.start + 6).toInt() and 0xFFFF,
                                )
                            }
                        }
                    }
                    "irot" -> if (property.end > property.start) {
                        turn = turn.rotatedCounterclockwise(data.get(property.start).toInt() and 3)
                    }
                    "imir" -> if (property.end > property.start) {
                        turn = turn.mirrored(vertically = data.get(property.start).toInt() and 1 == 1)
                    }
                }
            }
            return FileFacts(
                Format.HEIF, icc = icc, cicp = cicp, orientation = turn.exif,
                alpha = alpha, truncated = truncated, brand = brand,
            )
        }

        private fun auxIsAlpha(body: ByteArray, auxC: Box): Boolean {
            // A full box, then a null-terminated URN.
            val from = auxC.start + 4
            if (from >= auxC.end) return false
            var to = from
            while (to < auxC.end && body[to] != 0.toByte()) to++
            val urn = String(body, from, to - from, Charsets.ISO_8859_1)
            return urn == "urn:mpeg:hevc:2015:auxid:1" || urn == "urn:mpeg:mpegB:cicp:systems:auxiliary:alpha"
        }

        /**
         * How a stored image is turned to show: `quarters` turns clockwise
         * after a left-right flip when `flipped`.
         */
        private data class Turn(val quarters: Int = 0, val flipped: Boolean = false) {
            fun rotatedCounterclockwise(by: Int) = copy(quarters = (quarters - by + 4) % 4)

            /** Mirrored left to right, or top to bottom when `vertically`. */
            fun mirrored(vertically: Boolean) =
                Turn(((if (vertically) 2 else 0) - quarters + 4) % 4, !flipped)

            val exif: Int
                get() = when (quarters to flipped) {
                    0 to false -> 1
                    0 to true -> 2
                    2 to false -> 3
                    2 to true -> 4
                    3 to true -> 5
                    1 to false -> 6
                    1 to true -> 7
                    else -> 8
                }
        }
    }
}
