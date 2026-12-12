package me.rerere.rikkahub.data.ai.transformers

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Pure-Kotlin 1-bit monochrome encoders (PNG & zero-text-layer Flate PDF) for high-density book pages.
 *
 * Keeps 1M-character novels around ~15–19 MB with razor-sharp CJK strokes, zero JPEG ringing,
 * zero embedded font/text layer extraction overhead on proxies, and <8 MB peak heap memory.
 */
internal object MonochromeBookEncoder {
    // Luminance threshold (0..255): anti-aliased black text strokes (<165) become black (0),
    // white background (>=165) becomes white (1).
    const val DEFAULT_THRESHOLD = 165

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /**
     * Packs an ARGB pixel row into 1-bit MSB-first grayscale bytes (`0` = black, `1` = white).
     */
    fun packArgbRowTo1Bit(
        argbRow: IntArray,
        width: Int,
        dest: ByteArray,
        destOffset: Int,
        threshold: Int = DEFAULT_THRESHOLD,
    ) {
        val stride = (width + 7) ushr 3
        for (i in 0 until stride) {
            dest[destOffset + i] = 0
        }
        var byteIdx = destOffset
        var bitMask = 0x80
        var current = 0
        for (x in 0 until width) {
            val pixel = argbRow[x]
            val r = (pixel ushr 16) and 0xFF
            val g = (pixel ushr 8) and 0xFF
            val b = pixel and 0xFF
            val lum = (r * 77 + g * 150 + b * 29) ushr 8
            if (lum >= threshold) {
                current = current or bitMask
            }
            bitMask = bitMask ushr 1
            if (bitMask == 0) {
                dest[byteIdx++] = current.toByte()
                current = 0
                bitMask = 0x80
            }
        }
        if (bitMask != 0x80) {
            // Pad trailing bits beyond width with white (1)
            current = current or (bitMask - 1) or bitMask
            dest[byteIdx] = current.toByte()
        }
    }

    /**
     * Encodes pre-packed 1-bit rows (without filter bytes, `stride = (width + 7) / 8` per row)
     * into a standard 1-bit Grayscale (`colorType = 0, bitDepth = 1`) PNG byte array.
     */
    fun encode1BitPngFromPackedRows(
        width: Int,
        height: Int,
        packedRows: ByteArray,
    ): ByteArray {
        require(width > 0 && height > 0) { "Invalid PNG dimensions: ${width}x$height" }
        val stride = (width + 7) ushr 3
        require(packedRows.size >= stride * height) { "packedRows too small" }

        // Prepend PNG Filter Type 0 (None) byte to each scanline before zlib compression
        val filtered = ByteArray((1 + stride) * height)
        var srcPos = 0
        var dstPos = 0
        for (y in 0 until height) {
            filtered[dstPos++] = 0
            System.arraycopy(packedRows, srcPos, filtered, dstPos, stride)
            srcPos += stride
            dstPos += stride
        }
        val idatPayload = deflateMax(filtered)

        val out = ByteArrayOutputStream(idatPayload.size + 64)
        out.write(PNG_SIGNATURE)

        // IHDR: width(4), height(4), bitDepth=1, colorType=0(Grayscale), comp=0, filter=0, interlace=0
        val ihdr = ByteArrayOutputStream(13)
        DataOutputStream(ihdr).use { d ->
            d.writeInt(width)
            d.writeInt(height)
            d.writeByte(1)
            d.writeByte(0)
            d.writeByte(0)
            d.writeByte(0)
            d.writeByte(0)
        }
        writePngChunk(out, "IHDR", ihdr.toByteArray())
        writePngChunk(out, "IDAT", idatPayload)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun write1BitPngFile(
        outputFile: File,
        width: Int,
        height: Int,
        packedRows: ByteArray,
    ) {
        val bytes = encode1BitPngFromPackedRows(width, height, packedRows)
        FileOutputStream(outputFile).use { it.write(bytes) }
    }

    internal fun deflateMax(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(minOf(input.size, 64 * 1024).coerceAtLeast(256))
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) {
                    out.write(buf, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writePngChunk(out: OutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
        val lenBytes = byteArrayOf(
            ((data.size ushr 24) and 0xFF).toByte(),
            ((data.size ushr 16) and 0xFF).toByte(),
            ((data.size ushr 8) and 0xFF).toByte(),
            (data.size and 0xFF).toByte(),
        )
        out.write(lenBytes)
        out.write(typeBytes)
        if (data.isNotEmpty()) {
            out.write(data)
        }
        val crc = CRC32()
        crc.update(typeBytes)
        if (data.isNotEmpty()) {
            crc.update(data)
        }
        val c = crc.value.toInt()
        out.write(
            byteArrayOf(
                ((c ushr 24) and 0xFF).toByte(),
                ((c ushr 16) and 0xFF).toByte(),
                ((c ushr 8) and 0xFF).toByte(),
                (c and 0xFF).toByte(),
            )
        )
    }
}

/**
 * Streaming PDF 1.4 writer that embeds each rendered page as a 1-bit `/DeviceGray` `/FlateDecode`
 * Image XObject with ZERO embedded text/font layer.
 *
 * [dpiScale] scales the PDF `/MediaBox` physical points (`ptWidth = width / dpiScale`) while preserving
 * 100% of the bitmap pixel dimensions (`width x height`), preventing server-side PDF rasterizers
 * (such as OpenAI's file pipeline) from oversampling large pixel canvases by 4x.
 */
internal class StreamingBitmapPdfWriter(
    file: File,
    private val dpiScale: Float = 1.0f,
) : Closeable {
    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len.toLong()
        }
    }

    private val countingOut = CountingOutputStream(BufferedOutputStream(FileOutputStream(file)))

    // Object 1 = /Catalog, Object 2 = /Pages (written right before xref), Objects 3.. = per-page triples
    private val objectOffsets = HashMap<Int, Long>()
    private val pageObjIds = ArrayList<Int>()
    private var nextObjId = 3
    private var finished = false

    init {
        writeAscii("%PDF-1.4\n")
        // Binary comment marker per PDF spec
        countingOut.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))
        writeObject(1, "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(StandardCharsets.US_ASCII))
    }

    val pageCount: Int
        get() = pageObjIds.size

    fun addPage(width: Int, height: Int, packedRows: ByteArray) {
        check(!finished) { "PDF writer already closed" }
        val stride = (width + 7) ushr 3
        require(packedRows.size >= stride * height) { "packedRows size mismatch" }
        val exactPacked = if (packedRows.size == stride * height) {
            packedRows
        } else {
            packedRows.copyOf(stride * height)
        }
        val compressed = MonochromeBookEncoder.deflateMax(exactPacked)

        val imgObjId = nextObjId++
        val contentObjId = nextObjId++
        val pageObjId = nextObjId++

        // 1) 1-bit monochrome Image XObject
        objectOffsets[imgObjId] = countingOut.bytesWritten
        writeAscii("$imgObjId 0 obj\n")
        writeAscii(
            "<< /Type /XObject /Subtype /Image /Width $width /Height $height " +
                "/ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /FlateDecode /Length ${compressed.size} >>\nstream\n"
        )
        countingOut.write(compressed)
        writeAscii("\nendstream\nendobj\n")

        // 2) Content stream placing /Im0 across full scaled MediaBox
        val safeScale = dpiScale.takeIf { it > 0f } ?: 1.0f
        val ptW = formatPdfFloat(width / safeScale)
        val ptH = formatPdfFloat(height / safeScale)
        val contentBytes = "q $ptW 0 0 $ptH 0 0 cm /Im0 Do Q".toByteArray(StandardCharsets.US_ASCII)
        val contentObjBody = ByteArrayOutputStream(contentBytes.size + 48).apply {
            write("<< /Length ${contentBytes.size} >>\nstream\n".toByteArray(StandardCharsets.US_ASCII))
            write(contentBytes)
            write("\nendstream".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()
        writeObject(contentObjId, contentObjBody)

        // 3) Page dictionary
        val pageDict = (
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $ptW $ptH] " +
                "/Resources << /XObject << /Im0 $imgObjId 0 R >> >> " +
                "/Contents $contentObjId 0 R >>"
            ).toByteArray(StandardCharsets.US_ASCII)
        writeObject(pageObjId, pageDict)
        pageObjIds += pageObjId
    }

    override fun close() {
        if (finished) return
        finished = true
        try {
            val kids = pageObjIds.joinToString(" ") { "$it 0 R" }
            writeObject(
                2,
                "<< /Type /Pages /Count ${pageObjIds.size} /Kids [$kids] >>".toByteArray(StandardCharsets.US_ASCII),
            )

            val maxId = nextObjId - 1
            val totalEntries = maxId + 1
            val xrefOffset = countingOut.bytesWritten
            writeAscii("xref\n0 $totalEntries\n")
            writeAscii("0000000000 65535 f \n")
            for (id in 1..maxId) {
                val off = objectOffsets[id] ?: error("Missing PDF object offset for $id")
                writeAscii("%010d 00000 n \n".format(java.util.Locale.US, off))
            }
            writeAscii("trailer\n<< /Size $totalEntries /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
            countingOut.flush()
        } finally {
            countingOut.close()
        }
    }

    private fun writeObject(id: Int, body: ByteArray) {
        objectOffsets[id] = countingOut.bytesWritten
        writeAscii("$id 0 obj\n")
        countingOut.write(body)
        writeAscii("\nendobj\n")
    }

    private fun writeAscii(text: String) {
        countingOut.write(text.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun formatPdfFloat(value: Float): String {
        val rounded = kotlin.math.round(value * 100f) / 100f
        return if (rounded == rounded.toInt().toFloat()) {
            rounded.toInt().toString()
        } else {
            "%.2f".format(java.util.Locale.US, rounded).trimEnd('0').trimEnd('.')
        }
    }
}
