package io.github.inkpad.paint

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import io.github.inkpad.Files
import io.github.inkpad.core.paint.Psd
import io.github.inkpad.core.paint.flatten
import io.github.inkpad.core.paint.paperColor
import io.github.inkpad.core.tr
import io.github.inkpad.io.Exporter
import io.github.inkpad.io.background
import java.io.File

/** A painting written out as a picture, a layered PSD, or its recording as a video. */
object PaintExport {
    private fun run(ui: PaintUi, ext: String, mime: String, work: (File) -> Unit) {
        val doc = ui.doc
        ui.view?.finishStroke()
        val out = File(Files.outbox(), ui.session.title + ext)
        ui.busyText = tr("正在导出…")
        background(ui.app, tr("导出失败"), { work(out) }) {
            ui.busyText = null
            Exporter.save(ui.app, out, out.name, mime)
        }
        @Suppress("UNUSED_VARIABLE") val d = doc
    }

    fun png(ui: PaintUi) {
        val doc = ui.doc
        val layers = doc.layers; val w = doc.w; val h = doc.h
        val paper = doc.paperPixel; val tex = doc.texture
        run(ui, ".png", "image/png") { f ->
            val bmp = bitmapOf(flatten(layers, w, h, paper, tex), w, h)
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
    }

    fun jpg(ui: PaintUi) {
        val doc = ui.doc
        val layers = doc.layers; val w = doc.w; val h = doc.h
        // A JPEG has no transparency: a transparent painting goes on its paper colour.
        val paper = paperColor(doc.bg, false); val tex = if (doc.transparent) null else doc.texture
        run(ui, ".jpg", "image/jpeg") { f ->
            val bmp = bitmapOf(flatten(layers, w, h, paper, tex), w, h)
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            bmp.recycle()
        }
    }

    fun psd(ui: PaintUi) {
        val doc = ui.doc
        val layers = doc.layers; val w = doc.w; val h = doc.h
        val paper = if (doc.transparent) 0 else doc.paperPixel; val tex = doc.texture
        run(ui, ".psd", "image/vnd.adobe.photoshop") { f ->
            f.outputStream().buffered(1 shl 20).use { Psd.write(layers, w, h, paper, tex, it) }
        }
    }

    /** The recording as an H.264 video, 30 frames a second, at most 30 seconds long. */
    fun mp4(ui: PaintUi) {
        val frames = ui.doc.frames.toList()
        if (frames.size < 2) return
        run(ui, ".mp4", "video/mp4") { f -> encode(frames.map { fr -> { fr.source.read(0, fr.size.toInt()) } }, f) }
    }

    private fun encode(frames: List<() -> ByteArray>, out: File) {
        // Every frame is drawn at the size of the last (the canvas may have changed size since the first).
        val last = frames.last()().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        val w = last.width and 1.inv()
        val h = last.height and 1.inv()
        val fps = 30
        val step = maxOf(1.0, frames.size / (fps * 30.0))
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, w * h * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var started = false
        val info = MediaCodec.BufferInfo()
        val picks = ArrayList<Int>()
        var t = 0.0
        while (t < frames.size) { picks.add(t.toInt()); t += step }
        if (picks.last() != frames.size - 1) picks.add(frames.size - 1)
        // The last picture held for a second and a half, as recordings end.
        repeat(fps * 3 / 2) { picks.add(frames.size - 1) }
        val argb = IntArray(w * h)
        var cached = -1
        var n = 0
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val ix = codec.dequeueInputBuffer(10_000)
                    if (ix >= 0) {
                        if (n >= picks.size) {
                            codec.queueInputBuffer(ix, 0, 0, n * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val k = picks[n]
                            if (k != cached) {
                                val b = frames[k]()
                                val src = BitmapFactory.decodeByteArray(b, 0, b.size)
                                val bmp = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true)
                                bmp.getPixels(argb, 0, w, 0, 0, w, h)
                                cached = k
                            }
                            val img = codec.getInputImage(ix)!!
                            fillYuv(img, argb, w, h)
                            codec.queueInputBuffer(ix, 0, w * h * 3 / 2, n * 1_000_000L / fps, 0)
                            n++
                        }
                    }
                }
                val ox = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        started = true
                    }
                    ox >= 0 -> {
                        val buf = codec.getOutputBuffer(ox)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(ox, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (started) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    /** RGB into the encoder's YUV 4:2:0 planes, whatever their layout (BT.601, limited range). */
    private fun fillYuv(img: android.media.Image, argb: IntArray, w: Int, h: Int) {
        val planes = img.planes
        val yp = planes[0]; val up = planes[1]; val vp = planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = argb[y * w + x]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                yb.put(y * yp.rowStride + x * yp.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if (y % 2 == 0 && x % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    ub.put((y / 2) * up.rowStride + (x / 2) * up.pixelStride, u.coerceIn(0, 255).toByte())
                    vb.put((y / 2) * vp.rowStride + (x / 2) * vp.pixelStride, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }
}
