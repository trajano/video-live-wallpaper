package io.github.codeg0blin.videowallpaper

import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthTracksTest {
    @Test
    fun detectsVersionedTrackIdIndependentlyOfTrackOrderAndAssetOffset() {
        val prefix = ByteArray(17)
        val mp4 = box("moov", track(2, "wallpaper-depth-v1"), track(1, "VideoHandler"))
        assertTrue(matches(prefix + mp4, prefix.size.toLong(), mp4.size.toLong()))
    }

    @Test
    fun rejectsOrdinaryAndUnknownVersionTracks() {
        assertFalse(matches(box("moov", track(1, "VideoHandler"), track(2, "VideoHandler"))))
        assertFalse(matches(box("moov", track(1, "VideoHandler"), track(2, "wallpaper-depth-v2"))))
    }

    @Test
    fun rejectsTruncatedBoxesAndMisidentifiedOrDuplicateTracks() {
        val mp4 = box("moov", track(1, "VideoHandler"), track(2, "wallpaper-depth-v1"))
        assertFalse(matches(mp4.copyOf(mp4.size - 1)))
        assertFalse(matches(box("moov", track(1, "wallpaper-depth-v1"), track(2, "VideoHandler"))))
        assertFalse(matches(box("moov", track(1, "VideoHandler"), track(2, "wallpaper-depth-v1"),
            track(2, "VideoHandler"))))
    }

    private fun matches(bytes: ByteArray, start: Long = 0, length: Long = bytes.size.toLong()): Boolean {
        val file = Files.createTempFile("wallpaper-depth-", ".mp4")
        try {
            Files.write(file, bytes)
            return Files.newByteChannel(file).use { DepthTracks.matches(it, start, length) }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun track(id: Int, marker: String): ByteArray {
        val trackHeader = ByteBuffer.allocate(16).putInt(12, id).array()
        val handler = ByteBuffer.allocate(24 + marker.length + 1)
        handler.position(8)
        handler.put("vide".toByteArray())
        handler.position(24)
        handler.put(marker.toByteArray())
        return box("trak", box("tkhd", trackHeader), box("mdia", box("hdlr", handler.array())))
    }

    private fun box(type: String, vararg data: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + data.sumOf { it.size }).apply {
            putInt(capacity())
            put(type.toByteArray())
            data.forEach { put(it) }
        }.array()
}
