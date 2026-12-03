package com.deptheos.app.engine

import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A coding-independent code point's color (ITU-T H.273): a HEIF's `nclx`. */
data class Cicp(val primaries: Int, val transfer: Int)

/**
 * What the platform's decoder doesn't say of a HEIF or WebP, read from its
 * container: the color it declares, its orientation, whether it may have
 * alpha, and whether it is whole (ADR-132). Bounded reads of the headers
 * only; the pixels are the platform's.
 */
class FileFacts(
    val format: Format,
    /** The embedded ICC profile's bytes. */
    val icc: ByteArray? = null,
    val cicp: Cicp? = null,
    /** EXIF's, or for HEIF the container's, 1 to 8. */
    val orientation: Int = 1,
    /** `false` only where the container shows the image is opaque. */
    val alpha: Boolean = true,
    /** The file ends before its image does. */
    val truncated: Boolean = false,
    /** A HEIF's major brand, `heix` for 10-bit HEVC. */
    val brand: String? = null,
) {
    enum class Format { WEBP, HEIF, OTHER }

    companion object {
        /** Read `file`'s container. Throws on I/O errors. */
        fun read(file: File): FileFacts = FrameFiles.input(file.path).use { input ->
            val magic = ByteArray(12)
            val got = input.read(magic)
            input.seek(0)
            when {
                got >= 12 && ascii(magic, 0) == "RIFF" && ascii(magic, 8) == "WEBP" -> webp(input)
                got >= 12 && ascii(magic, 4) == "ftyp" -> heif(input, ascii(magic, 8))
                else -> FileFacts(Format.OTHER)
            }
        }

        /** Most a header block may hold: a profile, EXIF, a HEIF's `meta`. */
        private const val MAX_BLOCK = 16 shl 20

        private fun ascii(bytes: ByteArray, at: Int, length: Int = 4) =
            String(bytes, at, length, Charsets.ISO_8859_1)

        private fun FrameInput.bytes(length: Long): ByteArray {
            if (length < 0 || length > MAX_BLOCK) throw EOFException("a block of $length bytes")
            return ByteArray(length.toInt()).also { readFully(it) }
        }

        /** A TIFF-structured EXIF block's orientation. */
        private fun exifOrientation(block: ByteArray): Int? {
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
            val ifd0 = entries(data.getInt(4)) ?: return null
            return ifd0[0x0112]?.let(::short)?.takeIf { it in 1..8 } ?: 1
        }

        // ------------------------------------------------------------ WebP

        private fun webp(input: FrameInput): FileFacts {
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
                    exifOrientation(tiff)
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
                // Compared with what remains, so a size near the maximum can't overflow.
                if (size < body - at || size > to - at) break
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
        private fun heif(input: FrameInput, brand: String): FileFacts {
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
                if (size > length - at) {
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
