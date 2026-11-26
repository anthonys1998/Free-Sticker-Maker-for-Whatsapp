package com.example.stickermaker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import com.bumptech.glide.gifdecoder.GifDecoder
import com.bumptech.glide.gifdecoder.GifHeader
import com.bumptech.glide.gifdecoder.GifHeaderParser
import com.bumptech.glide.gifdecoder.StandardGifDecoder
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Converts an animated GIF into a WhatsApp-ready animated WebP sticker.
 *
 * WhatsApp's rules (https://github.com/WhatsApp/stickers):
 *  - exactly 512x512 px, WebP format
 *  - animated stickers: <= 500 KB each, total duration <= 10 s, frames >= 8 ms
 *  - a pack is either all static or all animated, never mixed
 *
 * Android can decode GIFs but has no animated-WebP encoder. However every still WebP it writes
 * already contains a complete VP8/VP8L frame bitstream, so we wrap those bitstreams in the WebP
 * animation container (VP8X + ANIM + ANMF chunks) ourselves.
 */
object AnimatedWebP {

    private const val SIZE = 512
    private const val MAX_BYTES = 500 * 1024
    private const val MAX_FRAMES = 30          // memory/encode time vs. smoothness trade-off
    private const val MAX_DURATION_MS = 10_000 // WhatsApp limit
    private const val MIN_DELAY_MS = 20
    private const val MAX_INPUT_BYTES = 32 * 1024 * 1024 // avoid OOM on absurdly large files

    class Encoded(val webp: ByteArray, val coverPng: ByteArray, val thumbWebp: ByteArray)

    private class Frame(var bitmap: Bitmap, var durationMs: Int)

    /** Returns null when the file is not an animated GIF or cannot fit WhatsApp's limits. */
    fun fromGif(ctx: Context, uri: Uri): Encoded? {
        val bytes = readAll(ctx, uri) ?: return null

        val header = try {
            GifHeaderParser().setData(bytes).parseHeader()
        } catch (e: Exception) {
            return null
        }
        if (header.status != GifDecoder.STATUS_OK || header.numFrames < 2) return null

        val decoder = StandardGifDecoder(Bitmaps(), header, ByteBuffer.wrap(bytes), sampleSize(header))
        val count = decoder.frameCount
        if (count < 2) return null

        // Glide already clamps GIF delays below 20 ms to 100 ms, like browsers do.
        val delays = IntArray(count) { decoder.getDelay(it).coerceIn(MIN_DELAY_MS, 1000) }

        // WhatsApp caps the animation at 10 s, so don't even decode frames past that point.
        var elapsed = 0
        var usable = 0
        while (usable < count && elapsed < MAX_DURATION_MS) {
            elapsed += delays[usable]
            usable++
        }
        if (usable < 2) return null

        // Pick at most MAX_FRAMES frames, spread evenly, keeping the first frame.
        val keep = BooleanArray(usable)
        val keepCount = minOf(usable, MAX_FRAMES)
        for (i in 0 until keepCount) keep[(i.toLong() * usable / keepCount).toInt()] = true

        // Frames must be composited in order, so decode them all and copy only the ones we keep.
        // Time of skipped frames is added to the previous kept frame so playback speed is kept.
        val all = ArrayList<Frame>()
        var pending = 0
        var last: Frame? = null
        decoder.resetFrameIndex()
        for (i in 0 until usable) {
            decoder.advance()
            val bmp = decoder.getNextFrame() ?: break
            if (keep[i]) {
                last?.let { it.durationMs += pending }
                pending = 0
                val f = Frame(scale(bmp), delays[i])
                all.add(f)
                last = f
            } else {
                pending += delays[i]
            }
        }
        last?.let { it.durationMs += pending }
        if (all.size < 2) {
            recycle(all)
            return null
        }

        // Clamp to WhatsApp's 10 second maximum without leaving zero-length frames behind.
        val frames = ArrayList<Frame>(all.size)
        var total = 0
        for (f in all) {
            val remaining = MAX_DURATION_MS - total
            if (remaining < 8) break
            f.durationMs = minOf(f.durationMs, remaining).coerceAtLeast(8)
            total += f.durationMs
            frames.add(f)
        }
        if (frames.size < 2) {
            recycle(all)
            return null
        }

        try {
            var current: List<Frame> = frames
            while (true) {
                val webp = tryEncode(current)
                if (webp != null && webp.size <= MAX_BYTES) {
                    // The still WebP lets Android < 9 (API 28) show a thumbnail, since those
                    // versions can't decode animated WebP at all.
                    return Encoded(webp, cover(current[0].bitmap), encodeStill(current[0].bitmap, 200 * 1024))
                }
                // Too heavy for 500 KB: drop every other frame (merging its time) and retry.
                if (current.size <= 2) return null
                current = halve(current)
            }
        } finally {
            recycle(all)
        }
    }

    private fun sampleSize(header: GifHeader): Int {
        var sample = 1
        while (maxOf(header.width, header.height) / sample > 1024) sample *= 2
        return sample
    }

    private fun readAll(ctx: Context, uri: Uri): ByteArray? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_INPUT_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun tryEncode(frames: List<Frame>): ByteArray? {
        val budget = (MAX_BYTES - 4096) / frames.size
        val chunks = ArrayList<ByteArray>(frames.size)
        var alpha = false

        for (f in frames) {
            val still = encodeStill(f.bitmap, budget)
            val (data, hasAlpha) = frameChunks(still)
            if (data.isEmpty()) return null
            alpha = alpha || hasAlpha

            val p = ByteArrayOutputStream()
            writeUInt24(p, 0)          // Frame X / 2
            writeUInt24(p, 0)          // Frame Y / 2
            writeUInt24(p, SIZE - 1)   // width - 1
            writeUInt24(p, SIZE - 1)   // height - 1
            writeUInt24(p, f.durationMs.coerceAtLeast(8))
            p.write(0x02)              // B=1 (overwrite, no blending), D=0 (do not dispose)
            p.write(data)
            chunks.add(chunk("ANMF", p.toByteArray()))
        }

        val flags = 0x02 or (if (alpha) 0x10 else 0) // animation (+ alpha)
        val vp8x = ByteArrayOutputStream().apply {
            writeUInt32(this, flags)
            writeUInt24(this, SIZE - 1)
            writeUInt24(this, SIZE - 1)
        }.toByteArray()
        val anim = ByteArrayOutputStream().apply {
            writeUInt32(this, 0) // background colour BGRA = transparent
            writeUInt16(this, 0) // loop forever
        }.toByteArray()

        val body = ByteArrayOutputStream().apply {
            write("WEBP".toByteArray(Charsets.US_ASCII))
            write(chunk("VP8X", vp8x))
            write(chunk("ANIM", anim))
            chunks.forEach { write(it) }
        }.toByteArray()

        val out = ByteArrayOutputStream(body.size + 8)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeUInt32(out, body.size)
        out.write(body)
        return out.toByteArray()
    }

    /** Encodes one still frame, lowering quality until it fits [budget] bytes. */
    private fun encodeStill(bmp: Bitmap, budget: Int): ByteArray {
        val fmt = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
                  else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        var smallest: ByteArray? = null
        for (q in intArrayOf(80, 70, 60, 50, 40, 30, 20, 10)) {
            val b = ByteArrayOutputStream()
            bmp.compress(fmt, q, b)
            val arr = b.toByteArray()
            if (smallest == null || arr.size < smallest.size) smallest = arr
            if (arr.size <= budget) return arr
        }
        return smallest!!
    }

    /**
     * Copies the image chunks (ALPH + VP8/VP8L) out of a still WebP file. Those chunks, headers
     * included, are exactly what an ANMF frame must contain.
     */
    private fun frameChunks(webp: ByteArray): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        var alpha = false
        var pos = 12 // skip RIFF header
        while (pos + 8 <= webp.size) {
            val tag = String(webp, pos, 4, Charsets.US_ASCII)
            val size = readUInt32(webp, pos + 4)
            if (size < 0) break
            val end = pos + 8 + size + (size and 1)
            if (end > webp.size) break
            if (tag == "ALPH" || tag == "VP8 " || tag == "VP8L") {
                out.write(webp, pos, end - pos)
                if (tag != "VP8 ") alpha = true
            }
            pos = end
        }
        return out.toByteArray() to alpha
    }

    private fun scale(bmp: Bitmap): Bitmap {
        val s = SIZE.toFloat() / max(bmp.width, bmp.height)
        val w = max(1, (bmp.width * s).roundToInt())
        val h = max(1, (bmp.height * s).roundToInt())
        val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(scaled, (SIZE - w) / 2f, (SIZE - h) / 2f, null)
        if (scaled !== bmp) scaled.recycle()
        return out
    }

    private fun cover(bmp: Bitmap): ByteArray {
        val t = Bitmap.createScaledBitmap(bmp, 96, 96, true)
        val b = ByteArrayOutputStream()
        t.compress(Bitmap.CompressFormat.PNG, 100, b)
        if (t !== bmp) t.recycle()
        return b.toByteArray()
    }

    private fun halve(frames: List<Frame>): List<Frame> {
        val out = ArrayList<Frame>((frames.size + 1) / 2)
        var i = 0
        while (i < frames.size) {
            val a = frames[i]
            val b = if (i + 1 < frames.size) frames[i + 1] else null
            out.add(Frame(a.bitmap, a.durationMs + (b?.durationMs ?: 0)))
            i += 2
        }
        return out
    }

    private fun recycle(frames: List<Frame>) {
        frames.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
    }

    // ---- RIFF helpers ----

    private fun chunk(tag: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 9)
        out.write(tag.toByteArray(Charsets.US_ASCII))
        writeUInt32(out, payload.size)
        out.write(payload)
        if (payload.size and 1 == 1) out.write(0) // RIFF padding
        return out.toByteArray()
    }

    private fun writeUInt16(o: OutputStream, v: Int) {
        o.write(v and 0xFF)
        o.write((v ushr 8) and 0xFF)
    }

    private fun writeUInt24(o: OutputStream, v: Int) {
        o.write(v and 0xFF)
        o.write((v ushr 8) and 0xFF)
        o.write((v ushr 16) and 0xFF)
    }

    private fun writeUInt32(o: OutputStream, v: Int) {
        o.write(v and 0xFF)
        o.write((v ushr 8) and 0xFF)
        o.write((v ushr 16) and 0xFF)
        o.write((v ushr 24) and 0xFF)
    }

    private fun readUInt32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)

    private class Bitmaps : GifDecoder.BitmapProvider {
        override fun obtain(width: Int, height: Int, config: Bitmap.Config) =
            Bitmap.createBitmap(width, height, config)

        override fun release(bitmap: Bitmap) {}
        override fun obtainByteArray(size: Int) = ByteArray(size)
        override fun release(bytes: ByteArray) {}
        override fun obtainIntArray(size: Int) = IntArray(size)
        override fun release(array: IntArray) {}
    }
}
