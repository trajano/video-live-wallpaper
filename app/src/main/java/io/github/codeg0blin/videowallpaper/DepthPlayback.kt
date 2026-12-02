package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Surface

/** Owns two decoder-to-surface pipelines on the wallpaper render thread. */
internal class DepthPlayback private constructor(
    private val colour: TrackDecoder,
    private val depth: TrackDecoder,
    private val depthTexture: SurfaceTexture,
    private val depthSurface: Surface,
    val textureId: Int,
    private val handler: Handler,
    private val onFailure: (DepthPlayback) -> Unit,
) {
    private val rotation = colour.format.integer(MediaFormat.KEY_ROTATION)
    private val codedWidth = colour.format.getInteger(MediaFormat.KEY_WIDTH)
    private val codedHeight = colour.format.getInteger(MediaFormat.KEY_HEIGHT)
    val width = if (rotation % 180 == 0) codedWidth else codedHeight
    val height = if (rotation % 180 == 0) codedHeight else codedWidth
    val transform = FloatArray(16)
    private var latchedDepthUs: Long? = null
    private var submittedDepthUs: Long? = null
    private var depthDeadlineMs = 0L
    private var lastColourUs = 0L
    private var anchorUs = 0L
    private var anchorClockMs: Long? = null
    private var speed = 1f
    private var closed = false
    private var waitingForColourSinceMs: Long? = null
    private var waitingForDepthSinceMs: Long? = null

    private val tick = Runnable {
        try {
            advance()
        } catch (error: Exception) {
            Log.w(TAG, "Depth playback failed", error)
            onFailure(this)
        }
    }

    init {
        depthTexture.setOnFrameAvailableListener({
            if (!closed) {
                try {
                    depthTexture.updateTexImage()
                    depthTexture.getTransformMatrix(transform)
                    latchedDepthUs = submittedDepthUs
                    submittedDepthUs = null
                    schedule(0)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Could not latch the depth texture", error)
                    onFailure(this)
                }
            }
        }, handler)
    }

    fun useDepth(colourTimestampNs: Long): Boolean =
        latchedDepthUs?.let { it <= colourTimestampNs / 1_000 } == true

    fun start(speed: Float) {
        this.speed = speed
        schedule(0)
    }

    fun changeSpeed(speed: Float) {
        anchorUs = lastColourUs
        anchorClockMs = SystemClock.uptimeMillis()
        this.speed = speed
        schedule(0)
    }

    private fun schedule(delayMs: Long) {
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    private fun advance() {
        val now = SystemClock.uptimeMillis()
        check(submittedDepthUs == null || now < depthDeadlineMs) { "Depth surface stopped delivering frames" }
        val frame = colour.peek()
        if (anchorClockMs == null && frame != null) {
            anchorClockMs = now
            anchorUs = frame.ptsUs
        }
        val anchor = anchorClockMs ?: now
        if (frame == null) {
            if (colour.finished) {
                val endUs = maxOf(colour.durationUs, lastColourUs + 1)
                val remainingMs = anchor + wallDurationMs(endUs - anchorUs) - now
                if (remainingMs > 0) {
                    schedule(remainingMs)
                    return
                }
                colour.rewind()
                depth.rewind()
                latchedDepthUs = null
                anchorClockMs = null
            } else {
                waitingForColourSinceMs = waitSince(waitingForColourSinceMs, now, "Colour decoder stalled")
            }
            schedule(POLL_MS)
            return
        }
        waitingForColourSinceMs = null

        if (submittedDepthUs != null) {
            schedule(POLL_MS)
            return
        }
        val remainingMs = anchor + wallDurationMs(frame.ptsUs - anchorUs) - now
        if (remainingMs > 0) {
            depth.peek()
            schedule(remainingMs)
            return
        }
        var candidate: Frame? = null
        for (attempt in 0 until 12) {
            val sample = depth.peek()
            if (sample == null || sample.ptsUs > frame.ptsUs) break
            candidate?.let { depth.release(it, false) }
            candidate = depth.take()
        }
        candidate?.let {
            submittedDepthUs = it.ptsUs
            depthDeadlineMs = now + 1_000
            depth.release(it, true)
            schedule(POLL_MS)
            return
        }
        if (latchedDepthUs == null && !depth.finished && depth.peek() == null) {
            waitingForDepthSinceMs = waitSince(waitingForDepthSinceMs, now, "Depth decoder stalled")
            schedule(POLL_MS)
            return
        }
        waitingForDepthSinceMs = null
        colour.take()
        colour.release(frame, true)
        lastColourUs = frame.ptsUs
        schedule(0)
    }

    private fun wallDurationMs(mediaUs: Long): Long = (mediaUs / (1_000.0 * speed)).toLong()

    private fun waitSince(start: Long?, now: Long, message: String): Long {
        val since = start ?: now
        check(now - since < 2_000) { message }
        return since
    }

    fun close() {
        closed = true
        handler.removeCallbacks(tick)
        depthTexture.setOnFrameAvailableListener(null)
        depth.close()
        colour.close()
        depthSurface.release()
        depthTexture.release()
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
    }

    private data class Frame(val index: Int, val ptsUs: Long)

    private class TrackDecoder(
        private val extractor: MediaExtractor,
        val format: MediaFormat,
        private val codec: MediaCodec,
    ) {
        private val bufferInfo = MediaCodec.BufferInfo()
        private var queuedEnd = false
        private var reachedEnd = false
        private var next: Frame? = null
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
        val finished get() = reachedEnd && next == null

        fun peek(): Frame? {
            if (next != null || reachedEnd) return next
            for (attempt in 0 until 8) {
                when (val index = codec.dequeueOutputBuffer(bufferInfo, 0)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!feed()) return null
                    }
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Log.d(TAG, "${codec.name}: ${codec.outputFormat}")
                    else -> if (index >= 0) {
                        reachedEnd = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            return Frame(index, bufferInfo.presentationTimeUs).also { next = it }
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (reachedEnd) return null
                    }
                }
            }
            return null
        }

        private fun feed(): Boolean {
            if (queuedEnd) return false
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) return false
            val buffer = checkNotNull(codec.getInputBuffer(index))
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                queuedEnd = true
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } else {
                codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
            return true
        }

        fun take(): Frame = checkNotNull(next).also { next = null }

        fun release(frame: Frame, render: Boolean) = codec.releaseOutputBuffer(frame.index, render)

        fun rewind() {
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec.flush()
            queuedEnd = false
            reachedEnd = false
            next = null
        }

        fun close() {
            runCatching { codec.release() }
            extractor.release()
        }
    }

    companion object {
        private const val TAG = "WallpaperDepth"
        private const val POLL_MS = 6L

        fun open(
            context: Context,
            uri: Uri,
            colourSurface: Surface,
            handler: Handler,
            onFailure: (DepthPlayback) -> Unit,
        ): DepthPlayback? {
            if (!DepthTracks.matches(context.contentResolver, uri)) return null
            val textureIds = IntArray(1)
            GLES20.glGenTextures(1, textureIds, 0)
            val texture = textureIds[0]
            if (texture == 0) return null
            var surfaceTexture: SurfaceTexture? = null
            var surface: Surface? = null
            var colour: TrackDecoder? = null
            var depth: TrackDecoder? = null
            try {
                val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
                GLES20.glBindTexture(target, texture)
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                surfaceTexture = SurfaceTexture(texture)
                surface = Surface(surfaceTexture)
                colour = openTrack(context, uri, DepthTracks.COLOUR_ID, colourSurface)
                val rotation = colour.format.integer(MediaFormat.KEY_ROTATION)
                depth = openTrack(context, uri, DepthTracks.DEPTH_ID, surface, rotation)
                return DepthPlayback(colour, depth, surfaceTexture, surface, texture, handler, onFailure)
            } catch (error: Exception) {
                Log.w(TAG, "Depth decoder pair unavailable", error)
                depth?.close()
                colour?.close()
                surface?.release()
                surfaceTexture?.release()
                GLES20.glDeleteTextures(1, textureIds, 0)
                return null
            }
        }

        private fun openTrack(
            context: Context, uri: Uri, id: Int, surface: Surface, rotation: Int? = null,
        ): TrackDecoder {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).first { index ->
                    extractor.getTrackFormat(index).integer(MediaFormat.KEY_TRACK_ID) == id
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
                check(mime.startsWith("video/"))
                rotation?.let { format.setInteger(MediaFormat.KEY_ROTATION, it) }
                val hardware = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                    !info.isEncoder &&
                        (if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                        else !info.name.startsWith("OMX.google.") && info.name.startsWith("OMX.")) &&
                        runCatching { info.getCapabilitiesForType(mime).isFormatSupported(format) }.getOrDefault(false)
                } ?: error("No hardware decoder for track $id ($mime)")
                codec = MediaCodec.createByCodecName(hardware.name)
                codec.configure(format, surface, null, 0)
                codec.start()
                Log.i(TAG, "Track $id uses ${hardware.name} ($mime)")
                return TrackDecoder(extractor, format, codec)
            } catch (error: Exception) {
                runCatching { codec?.release() }
                extractor.release()
                throw error
            }
        }

        private fun MediaFormat.integer(key: String): Int = if (containsKey(key)) getInteger(key) else 0
    }
}
