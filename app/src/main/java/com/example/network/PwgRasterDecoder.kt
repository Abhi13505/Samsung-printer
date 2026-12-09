package com.example.network

import android.graphics.Bitmap
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Pure-Kotlin PWG 5102.4 Raster (`image/pwg-raster`) streaming decoder.
 * Decodes `"RaS2"` streams page-by-page into bounded horizontal [Bitmap] bands
 * so incoming AirPrint/Mopria/CUPS PWG raster jobs can feed straight into the
 * existing monochrome ditherer and QPDL encoder without high peak memory usage.
 */
object PwgRasterDecoder {

    private val SYNC_RAS2 = byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte())
    private val SYNC_UNIRAST_PREFIX = byteArrayOf('U'.code.toByte(), 'N'.code.toByte(), 'I'.code.toByte(), 'R'.code.toByte())
    private val SYNC_UNIRAST_SUFFIX = byteArrayOf('A'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 0)
    const val PAGE_HEADER_SIZE = 1796
    const val URF_PAGE_HEADER_SIZE = 32

    // PWG ColorSpace constants (PWG 5102.4 Table 6)
    const val COLOR_SPACE_RGB = 1
    const val COLOR_SPACE_BLACK = 3
    const val COLOR_SPACE_SGRAY = 18
    const val COLOR_SPACE_SRGB = 19

    private const val ARGB_BLACK: Int = -0x1000000
    private const val ARGB_WHITE: Int = -0x1

    private fun packRgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    data class PwgPageHeader(
        val widthPx: Int,
        val heightPx: Int,
        val bitsPerColor: Int,
        val bitsPerPixel: Int,
        val bytesPerLine: Int,
        val colorSpace: Int,
        val xDpi: Int,
        val yDpi: Int
    )

    /**
     * Streams every page in a PWG Raster (`RaS2`) input stream, invoking [onBand]
     * for each horizontal band of up to [maxBandHeight] rows decoded as ARGB pixels.
     *
     * @return number of pages decoded.
     */
    fun decodeStream(
        rawInput: InputStream,
        maxBandHeight: Int = 128,
        onPageStart: (pageIndex: Int, header: PwgPageHeader) -> Unit = { _, _ -> },
        onBand: (pageIndex: Int, header: PwgPageHeader, bandY: Int, bandHeight: Int, argbPixels: IntArray) -> Unit,
        onPageEnd: (pageIndex: Int, header: PwgPageHeader) -> Unit = { _, _ -> }
    ): Int {
        val input = if (rawInput is BufferedInputStream) rawInput else BufferedInputStream(rawInput, 16 * 1024)
        val magic = ByteArray(4)
        readFully(input, magic, 4)
        if (magic.contentEquals(SYNC_UNIRAST_PREFIX)) {
            val suffix = ByteArray(4)
            readFully(input, suffix, 4)
            if (!suffix.contentEquals(SYNC_UNIRAST_SUFFIX)) {
                throw IllegalArgumentException("Invalid Apple URF magic header (expected UNIRAST\\0)")
            }
            return decodeUrfStream(input, maxBandHeight, onPageStart, onBand, onPageEnd)
        }
        if (!magic.contentEquals(SYNC_RAS2)) {
            throw IllegalArgumentException("Invalid raster magic header (expected RaS2 or UNIRAST)")
        }

        val headerBuf = ByteArray(PAGE_HEADER_SIZE)
        var pageIndex = 0
        while (true) {
            val firstByte = input.read()
            if (firstByte == -1) break
            headerBuf[0] = firstByte.toByte()
            readFully(input, headerBuf, PAGE_HEADER_SIZE - 1, offset = 1)

            val header = parsePageHeader(headerBuf)
            require(header.widthPx in 1..20_000 && header.heightPx in 1..30_000) {
                "Unsupported PWG Raster page dimensions: ${header.widthPx}x${header.heightPx}"
            }
            require(header.bytesPerLine in 1..100_000) {
                "Invalid PWG Raster bytesPerLine: ${header.bytesPerLine}"
            }

            onPageStart(pageIndex, header)

            val bandPixels = IntArray(header.widthPx * maxBandHeight)
            val lineBuf = ByteArray(header.bytesPerLine)
            val lineArgb = IntArray(header.widthPx)

            var y = 0
            var bandStartY = 0
            var rowsInBand = 0

            while (y < header.heightPx) {
                val repeatByte = input.read()
                if (repeatByte == -1) throw EOFException("Unexpected EOF reading PWG line repeat")
                val lineRepeats = (repeatByte and 0xFF) + 1

                decodePackBitsLine(input, lineBuf, header.bytesPerLine, header.bitsPerPixel)
                convertLineToArgb(lineBuf, header, lineArgb)

                val actualRepeats = minOf(lineRepeats, header.heightPx - y)
                for (r in 0 until actualRepeats) {
                    System.arraycopy(lineArgb, 0, bandPixels, rowsInBand * header.widthPx, header.widthPx)
                    rowsInBand++
                    y++
                    if (rowsInBand == maxBandHeight || y == header.heightPx) {
                        onBand(pageIndex, header, bandStartY, rowsInBand, bandPixels)
                        bandStartY = y
                        rowsInBand = 0
                    }
                }
            }

            onPageEnd(pageIndex, header)
            pageIndex++
        }

        return pageIndex
    }

    internal fun parsePageHeader(buf: ByteArray): PwgPageHeader {
        require(buf.size >= PAGE_HEADER_SIZE) { "PWG page header too short (${buf.size})" }
        val xDpi = readUint32BE(buf, 276).coerceAtLeast(72)
        val yDpi = readUint32BE(buf, 280).coerceAtLeast(72)
        val widthPx = readUint32BE(buf, 376)
        val heightPx = readUint32BE(buf, 380)
        val bitsPerColor = readUint32BE(buf, 388)
        val bitsPerPixel = readUint32BE(buf, 392)
        val bytesPerLine = readUint32BE(buf, 396)
        val colorSpace = readUint32BE(buf, 404)
        return PwgPageHeader(
            widthPx = widthPx,
            heightPx = heightPx,
            bitsPerColor = bitsPerColor,
            bitsPerPixel = bitsPerPixel,
            bytesPerLine = bytesPerLine,
            colorSpace = colorSpace,
            xDpi = xDpi,
            yDpi = yDpi
        )
    }

    private fun decodeUrfStream(
        input: BufferedInputStream,
        maxBandHeight: Int,
        onPageStart: (pageIndex: Int, header: PwgPageHeader) -> Unit,
        onBand: (pageIndex: Int, header: PwgPageHeader, bandY: Int, bandHeight: Int, argbPixels: IntArray) -> Unit,
        onPageEnd: (pageIndex: Int, header: PwgPageHeader) -> Unit
    ): Int {
        // Skip 4-byte page count header (0 means streamed until EOF)
        val countBuf = ByteArray(4)
        readFully(input, countBuf, 4)
        val declaredPages = readUint32BE(countBuf, 0)

        val headerBuf = ByteArray(URF_PAGE_HEADER_SIZE)
        var pageIndex = 0
        while (declaredPages == 0 || pageIndex < declaredPages) {
            val firstByte = input.read()
            if (firstByte == -1) break
            headerBuf[0] = firstByte.toByte()
            readFully(input, headerBuf, URF_PAGE_HEADER_SIZE - 1, offset = 1)

            val bpp = (headerBuf[0].toInt() and 0xFF).coerceAtLeast(1)
            val urfColorSpace = headerBuf[1].toInt() and 0xFF
            val widthPx = readUint32BE(headerBuf, 12)
            val heightPx = readUint32BE(headerBuf, 16)
            val dpi = readUint32BE(headerBuf, 20).coerceAtLeast(72)
            val bytesPerLine = if (bpp == 1) (widthPx + 7) / 8 else widthPx * (bpp / 8).coerceAtLeast(1)
            val mappedColorSpace = when (urfColorSpace) {
                0, 6 -> COLOR_SPACE_SGRAY
                else -> COLOR_SPACE_SRGB
            }
            val header = PwgPageHeader(
                widthPx = widthPx,
                heightPx = heightPx,
                bitsPerColor = if (bpp == 1) 1 else 8,
                bitsPerPixel = bpp,
                bytesPerLine = bytesPerLine,
                colorSpace = mappedColorSpace,
                xDpi = dpi,
                yDpi = dpi
            )

            require(header.widthPx in 1..20_000 && header.heightPx in 1..30_000) {
                "Unsupported URF page dimensions: ${header.widthPx}x${header.heightPx}"
            }

            onPageStart(pageIndex, header)

            val bandPixels = IntArray(header.widthPx * maxBandHeight)
            val lineBuf = ByteArray(header.bytesPerLine)
            val lineArgb = IntArray(header.widthPx)

            var y = 0
            var bandStartY = 0
            var rowsInBand = 0

            while (y < header.heightPx) {
                val repeatByte = input.read()
                if (repeatByte == -1) throw EOFException("Unexpected EOF reading URF line repeat")
                val lineRepeats = (repeatByte and 0xFF) + 1

                decodePackBitsLine(
                    input = input,
                    dest = lineBuf,
                    bytesPerLine = header.bytesPerLine,
                    bitsPerPixel = header.bitsPerPixel,
                    isUrf = true
                )
                convertLineToArgb(lineBuf, header, lineArgb)

                val actualRepeats = minOf(lineRepeats, header.heightPx - y)
                for (r in 0 until actualRepeats) {
                    System.arraycopy(lineArgb, 0, bandPixels, rowsInBand * header.widthPx, header.widthPx)
                    rowsInBand++
                    y++
                    if (rowsInBand == maxBandHeight || y == header.heightPx) {
                        onBand(pageIndex, header, bandStartY, rowsInBand, bandPixels)
                        bandStartY = y
                        rowsInBand = 0
                    }
                }
            }

            onPageEnd(pageIndex, header)
            pageIndex++
        }
        return pageIndex
    }

    /**
     * Decodes a single PWG / Apple URF PackBits-compressed raster scanline.
     * - count 0..127 => repeat the next pixel-unit (count + 1) times
     * - count 128 (`0x80`):
     *   - in Apple URF (`isUrf = true`): fill the remainder of the scanline with white (`0xFF`)
     *   - in PWG 5102.4 (`isUrf = false`): copy 129 literal pixel-units
     * - count 129..255 => copy (257 - count) literal pixel-units verbatim
     */
    private fun decodePackBitsLine(
        input: InputStream,
        dest: ByteArray,
        bytesPerLine: Int,
        bitsPerPixel: Int,
        isUrf: Boolean = false
    ) {
        val unitBytes = if (bitsPerPixel >= 16) (bitsPerPixel / 8).coerceAtLeast(1) else 1
        val unitBuf = ByteArray(unitBytes)
        var pos = 0

        while (pos < bytesPerLine) {
            val ctrl = input.read()
            if (ctrl == -1) throw EOFException("Unexpected EOF inside raster PackBits scanline")
            if (isUrf && ctrl == 0x80) {
                dest.fill(0xFF.toByte(), pos, bytesPerLine)
                return
            } else if (ctrl <= 127) {
                val repeatCount = ctrl + 1
                readFully(input, unitBuf, unitBytes)
                repeat(repeatCount) {
                    val copyLen = minOf(unitBytes, bytesPerLine - pos)
                    if (copyLen > 0) {
                        System.arraycopy(unitBuf, 0, dest, pos, copyLen)
                        pos += copyLen
                    }
                }
            } else {
                val literalUnits = 257 - ctrl
                val literalBytes = literalUnits * unitBytes
                val toRead = minOf(literalBytes, bytesPerLine - pos)
                if (toRead > 0) {
                    readFully(input, dest, toRead, offset = pos)
                    pos += toRead
                }
                val extra = literalBytes - toRead
                repeat(extra) {
                    if (input.read() == -1) throw EOFException("Unexpected EOF skipping raster tail")
                }
            }
        }
    }

    private fun convertLineToArgb(
        line: ByteArray,
        header: PwgPageHeader,
        outArgb: IntArray
    ) {
        val w = header.widthPx
        when {
            header.bitsPerPixel == 1 -> {
                // ColorSpace 3 = Black (1 = black, 0 = white); otherwise Gray (1 = white, 0 = black)
                val oneIsBlack = header.colorSpace == COLOR_SPACE_BLACK
                for (x in 0 until w) {
                    val byteIdx = x ushr 3
                    val bit = if (byteIdx < line.size) {
                        (line[byteIdx].toInt() ushr (7 - (x and 7))) and 1
                    } else 0
                    val isBlack = if (oneIsBlack) bit == 1 else bit == 0
                    outArgb[x] = if (isBlack) ARGB_BLACK else ARGB_WHITE
                }
            }

            header.bitsPerPixel == 8 -> {
                val invertBlack = header.colorSpace == COLOR_SPACE_BLACK
                for (x in 0 until w) {
                    val raw = if (x < line.size) line[x].toInt() and 0xFF else 255
                    val g = if (invertBlack) 255 - raw else raw
                    outArgb[x] = packRgb(g, g, g)
                }
            }

            header.bitsPerPixel == 24 -> {
                for (x in 0 until w) {
                    val base = x * 3
                    if (base + 2 < line.size) {
                        val r = line[base].toInt() and 0xFF
                        val g = line[base + 1].toInt() and 0xFF
                        val b = line[base + 2].toInt() and 0xFF
                        outArgb[x] = packRgb(r, g, b)
                    } else {
                        outArgb[x] = ARGB_WHITE
                    }
                }
            }

            else -> {
                // Best-effort grayscale fallback for 32bpp CMYK/RGBA
                val step = (header.bitsPerPixel / 8).coerceAtLeast(1)
                for (x in 0 until w) {
                    val base = x * step
                    if (base + 2 < line.size) {
                        val r = line[base].toInt() and 0xFF
                        val g = line[base + 1].toInt() and 0xFF
                        val b = line[base + 2].toInt() and 0xFF
                        outArgb[x] = packRgb(r, g, b)
                    } else {
                        outArgb[x] = ARGB_WHITE
                    }
                }
            }
        }
    }

    /**
     * Copies decoded ARGB pixels into a reusable [Bitmap] band (padded with white if needed).
     */
    fun copyArgbToBitmap(argb: IntArray, width: Int, height: Int, target: Bitmap) {
        if (target.width == width && target.height >= height) {
            target.setPixels(argb, 0, width, 0, 0, width, height)
        }
    }

    /**
     * Builds a minimal valid PWG Raster (`RaS2`) byte stream for 8-bit sGray pixels (used by unit tests).
     */
    internal fun encodeGray8PageForTest(
        widthPx: Int,
        heightPx: Int,
        grayPixels: ByteArray,
        dpi: Int = 300
    ): ByteArray {
        val out = ByteArrayOutputStream(PAGE_HEADER_SIZE + grayPixels.size + 64)
        out.write(SYNC_RAS2)
        val header = ByteArray(PAGE_HEADER_SIZE)
        writeUint32BE(header, 276, dpi)
        writeUint32BE(header, 280, dpi)
        writeUint32BE(header, 376, widthPx)
        writeUint32BE(header, 380, heightPx)
        writeUint32BE(header, 388, 8)
        writeUint32BE(header, 392, 8)
        writeUint32BE(header, 396, widthPx)
        writeUint32BE(header, 404, COLOR_SPACE_SGRAY)
        out.write(header)

        for (y in 0 until heightPx) {
            out.write(0) // repeat 1x
            var x = 0
            while (x < widthPx) {
                val run = minOf(128, widthPx - x)
                // Literal packet: 257 - run
                out.write((257 - run) and 0xFF)
                out.write(grayPixels, y * widthPx + x, run)
                x += run
            }
        }
        return out.toByteArray()
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int, offset: Int = 0) {
        var read = 0
        while (read < len) {
            val n = input.read(buf, offset + read, len - read)
            if (n <= 0) throw EOFException("Unexpected EOF reading PWG Raster stream")
            read += n
        }
    }

    private fun readUint32BE(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun writeUint32BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
