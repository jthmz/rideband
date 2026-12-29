package com.rideband.nav.render

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.PriorityQueue
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Pure-Kotlin fast adaptive Median-Cut palette quantizer + valid indexed PNG writer
 * (IHDR colorType=3, PLTE, zlib Deflater IDAT, IEND with IEEE CRC32).
 *
 * Tuned specifically for 212x520 Xiaomi Band 11 map snapshots:
 * 32-color adaptive palette typically compresses to 6-14 KB in <20 ms.
 */
object PalettePngEncoder {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47,
        0x0D, 0x0A, 0x1A, 0x0A
    )

    private class ColorBin(
        val r: Int, // 0..31 (5-bit)
        val g: Int, // 0..31 (5-bit)
        val b: Int, // 0..31 (5-bit)
        val count: Int
    ) {
        val index15: Int get() = (r shl 10) or (g shl 5) or b
    }

    private class ColorBox(
        val bins: Array<ColorBin>,
        val start: Int,
        val end: Int // exclusive
    ) {
        var minR = 31; var maxR = 0
        var minG = 31; var maxG = 0
        var minB = 31; var maxB = 0
        var totalPixels = 0L

        init {
            for (i in start until end) {
                val c = bins[i]
                if (c.r < minR) minR = c.r
                if (c.r > maxR) maxR = c.r
                if (c.g < minG) minG = c.g
                if (c.g > maxG) maxG = c.g
                if (c.b < minB) minB = c.b
                if (c.b > maxB) maxB = c.b
                totalPixels += c.count
            }
        }

        val canSplit: Boolean get() = (end - start) > 1 && (maxR > minR || maxG > minG || maxB > minB)

        val priorityScore: Long
            get() {
                val rangeR = (maxR - minR) * 2
                val rangeG = (maxG - minG) * 3
                val rangeB = (maxB - minB) * 2
                val maxRange = maxOf(rangeR, rangeG, rangeB).coerceAtLeast(1)
                return maxRange.toLong() * totalPixels
            }

        fun split(): Pair<ColorBox, ColorBox>? {
            if (!canSplit) return null
            val rangeR = (maxR - minR) * 2
            val rangeG = (maxG - minG) * 3
            val rangeB = (maxB - minB) * 2

            val comparator = when {
                rangeG >= rangeR && rangeG >= rangeB -> Comparator<ColorBin> { a, b -> a.g - b.g }
                rangeR >= rangeB -> Comparator<ColorBin> { a, b -> a.r - b.r }
                else -> Comparator<ColorBin> { a, b -> a.b - b.b }
            }
            java.util.Arrays.sort(bins, start, end, comparator)

            val half = totalPixels / 2L
            var accum = 0L
            var splitIndex = start + 1
            for (i in start until end - 1) {
                accum += bins[i].count
                splitIndex = i + 1
                if (accum >= half) break
            }
            return Pair(
                ColorBox(bins, start, splitIndex),
                ColorBox(bins, splitIndex, end)
            )
        }

        fun averageRgb(): IntArray {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var count = 0L
            for (i in start until end) {
                val c = bins[i]
                val w = c.count.toLong()
                // Expand 5-bit [0..31] to 8-bit [0..255] accurately
                sumR += ((c.r shl 3) or (c.r ushr 2)) * w
                sumG += ((c.g shl 3) or (c.g ushr 2)) * w
                sumB += ((c.b shl 3) or (c.b ushr 2)) * w
                count += w
            }
            if (count == 0L) return intArrayOf(0, 0, 0)
            return intArrayOf(
                (sumR / count).toInt().coerceIn(0, 255),
                (sumG / count).toInt().coerceIn(0, 255),
                (sumB / count).toInt().coerceIn(0, 255)
            )
        }
    }

    /**
     * Quantizes [bitmap] to an indexed PNG with at most [maxColors] palette entries (default 32).
     */
    fun encode(bitmap: Bitmap, maxColors: Int = 32): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val targetColors = maxColors.coerceIn(2, 256)

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        // 1. Build 15-bit RGB histogram (5-5-5)
        val hist = IntArray(32768)
        var nonEmptyCount = 0
        for (argb in pixels) {
            val r5 = (argb ushr 19) and 0x1F
            val g5 = (argb ushr 11) and 0x1F
            val b5 = (argb ushr 3) and 0x1F
            val idx = (r5 shl 10) or (g5 shl 5) or b5
            if (hist[idx] == 0) nonEmptyCount++
            hist[idx]++
        }

        // 2. Collect populated bins
        val bins = Array(nonEmptyCount.coerceAtLeast(1)) { ColorBin(0, 0, 0, 0) }
        if (nonEmptyCount == 0) {
            bins[0] = ColorBin(0, 0, 0, pixels.size)
        } else {
            var pos = 0
            for (idx in hist.indices) {
                val cnt = hist[idx]
                if (cnt > 0) {
                    bins[pos++] = ColorBin(
                        r = (idx ushr 10) and 0x1F,
                        g = (idx ushr 5) and 0x1F,
                        b = idx and 0x1F,
                        count = cnt
                    )
                }
            }
        }

        // 3. Median-Cut splitting
        val pq = PriorityQueue<ColorBox>(targetColors) { a, b ->
            b.priorityScore.compareTo(a.priorityScore)
        }
        pq.add(ColorBox(bins, 0, bins.size))

        while (pq.size < targetColors) {
            val top = pq.poll() ?: break
            if (!top.canSplit) {
                pq.add(top)
                break
            }
            val split = top.split()
            if (split == null) {
                pq.add(top)
                break
            }
            pq.add(split.first)
            pq.add(split.second)
        }

        // Sort palette by perceived luminance for cleaner deflate runs & deterministic output
        val paletteList = pq.map { it.averageRgb() }
            .sortedBy { rgb -> 299 * rgb[0] + 587 * rgb[1] + 114 * rgb[2] }
        val paletteCount = paletteList.size.coerceAtLeast(1)
        val palR = IntArray(paletteCount) { paletteList[it][0] }
        val palG = IntArray(paletteCount) { paletteList[it][1] }
        val palB = IntArray(paletteCount) { paletteList[it][2] }

        // 4. Build fast 15-bit color -> palette index lookup table for populated bins
        val lut = ByteArray(32768)
        for (bin in bins) {
            val r8 = (bin.r shl 3) or (bin.r ushr 2)
            val g8 = (bin.g shl 3) or (bin.g ushr 2)
            val b8 = (bin.b shl 3) or (bin.b ushr 2)
            var bestIdx = 0
            var bestDist = Int.MAX_VALUE
            for (p in 0 until paletteCount) {
                val dr = r8 - palR[p]
                val dg = g8 - palG[p]
                val db = b8 - palB[p]
                // Perceptually weighted squared RGB distance
                val dist = (dr * dr) * 2 + (dg * dg) * 4 + (db * db) * 3
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = p
                    if (dist == 0) break
                }
            }
            lut[bin.index15] = bestIdx.toByte()
        }

        // 5. Pack indexed scanlines (use 4-bit depth when <= 16 colors, else 8-bit)
        val bitDepth = if (paletteCount <= 16) 4 else 8
        val rowPayloadBytes = if (bitDepth == 4) (width + 1) / 2 else width
        val rawScanlines = ByteArray((1 + rowPayloadBytes) * height)

        var outPos = 0
        for (y in 0 until height) {
            rawScanlines[outPos++] = 0 // Filter type 0 (None) compresses best for indexed palettes
            val rowStart = y * width
            if (bitDepth == 8) {
                for (x in 0 until width) {
                    val argb = pixels[rowStart + x]
                    val idx15 = (((argb ushr 19) and 0x1F) shl 10) or
                        (((argb ushr 11) and 0x1F) shl 5) or
                        ((argb ushr 3) and 0x1F)
                    rawScanlines[outPos++] = lut[idx15]
                }
            } else {
                var x = 0
                while (x < width) {
                    val argb0 = pixels[rowStart + x]
                    val idx0 = lut[(((argb0 ushr 19) and 0x1F) shl 10) or
                        (((argb0 ushr 11) and 0x1F) shl 5) or
                        ((argb0 ushr 3) and 0x1F)].toInt() and 0x0F
                    val idx1 = if (x + 1 < width) {
                        val argb1 = pixels[rowStart + x + 1]
                        lut[(((argb1 ushr 19) and 0x1F) shl 10) or
                            (((argb1 ushr 11) and 0x1F) shl 5) or
                            ((argb1 ushr 3) and 0x1F)].toInt() and 0x0F
                    } else {
                        0
                    }
                    rawScanlines[outPos++] = ((idx0 shl 4) or idx1).toByte()
                    x += 2
                }
            }
        }

        // 6. Compress IDAT with zlib Deflater (BEST_COMPRESSION)
        val idatBytes = deflateZlib(rawScanlines)

        // 7. Assemble valid PNG stream
        val pngOut = ByteArrayOutputStream(idatBytes.size + paletteCount * 3 + 128)
        val dos = DataOutputStream(pngOut)
        dos.write(PNG_SIGNATURE)

        // IHDR
        val ihdr = ByteArrayOutputStream(13).apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(bitDepth)
                writeByte(3) // Color type 3: Indexed-color
                writeByte(0) // Compression: Deflate
                writeByte(0) // Filter: Adaptive
                writeByte(0) // Interlace: None
            }
        }.toByteArray()
        writeChunk(dos, "IHDR", ihdr)

        // PLTE
        val plte = ByteArray(paletteCount * 3)
        for (i in 0 until paletteCount) {
            plte[i * 3] = palR[i].toByte()
            plte[i * 3 + 1] = palG[i].toByte()
            plte[i * 3 + 2] = palB[i].toByte()
        }
        writeChunk(dos, "PLTE", plte)

        // IDAT
        writeChunk(dos, "IDAT", idatBytes)

        // IEND
        writeChunk(dos, "IEND", ByteArray(0))

        dos.flush()
        return pngOut.toByteArray()
    }

    private fun deflateZlib(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size / 4 + 64)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n) else break
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        if (data.isNotEmpty()) {
            dos.write(data)
        }
        val crc = CRC32()
        crc.update(typeBytes)
        if (data.isNotEmpty()) {
            crc.update(data)
        }
        dos.writeInt(crc.value.toInt())
    }
}
