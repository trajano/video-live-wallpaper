package io.github.codeg0blin.videowallpaper

import android.content.ContentResolver
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

internal object DepthTracks {
    const val COLOUR_ID = 1
    const val DEPTH_ID = 2
    private const val MARKER = "wallpaper-depth-v1"

    fun matches(resolver: ContentResolver, uri: Uri): Boolean = try {
        resolver.openAssetFileDescriptor(uri, "r")?.let { asset ->
            asset.createInputStream().use { stream ->
                val channel = stream.channel
                val start = asset.startOffset
                val length = asset.length.takeIf { it >= 0 } ?: (channel.size() - start)
                matches(channel, start, length)
            }
        } == true
    } catch (_: Exception) {
        false
    }

    fun matches(channel: SeekableByteChannel, start: Long, length: Long): Boolean {
        if (start < 0 || length < 8 || start > channel.size() || length > channel.size() - start) return false
        var remaining = 4096
        fun read(offset: Long, size: Int): ByteBuffer {
            val bytes = ByteBuffer.allocate(size)
            channel.position(offset)
            while (bytes.hasRemaining()) {
                if (channel.read(bytes) <= 0) throw java.io.EOFException()
            }
            return bytes.flip() as ByteBuffer
        }
        fun boxes(from: Long, end: Long): Sequence<Box> = sequence {
            var position = from
            while (end - position >= 8 && remaining-- > 0) {
                val header = read(position, 8)
                val shortSize = header.int.toLong() and 0xffffffffL
                val type = header.int
                val headerSize = if (shortSize == 1L) 16 else 8
                if (end - position < headerSize) break
                val size = when (shortSize) {
                    0L -> end - position
                    1L -> read(position + 8, 8).long
                    else -> shortSize
                }
                if (size < headerSize || size > end - position) break
                yield(Box(type, position + headerSize, position + size))
                position += size
            }
        }
        val movie = boxes(start, start + length).firstOrNull { it.type == 0x6d6f6f76 } ?: return false // moov
        var colourCount = 0
        var depthCount = 0
        var markerCount = 0
        for (track in boxes(movie.payload, movie.end).filter { it.type == 0x7472616b }) { // trak
            val parts = boxes(track.payload, track.end).toList()
            val header = parts.singleOrNull { it.type == 0x746b6864 } ?: continue // tkhd
            val media = parts.singleOrNull { it.type == 0x6d646961 } ?: continue // mdia
            if (header.end - header.payload < 4) continue
            val version = read(header.payload, 4).get().toInt()
            val idOffset = when (version) {
                0 -> 12
                1 -> 20
                else -> continue
            }
            if (header.end - header.payload < idOffset + 4) continue
            val id = read(header.payload + idOffset, 4).int
            val handler = boxes(media.payload, media.end).singleOrNull { it.type == 0x68646c72 }
                ?: continue // hdlr
            if (handler.end - handler.payload < 24 || read(handler.payload + 8, 4).int != 0x76696465) continue
            val nameSize = handler.end - handler.payload - 24
            val marked = nameSize == MARKER.length + 1L &&
                read(handler.payload + 24, nameSize.toInt()).array().contentEquals((MARKER + "\u0000").toByteArray())
            if (id == COLOUR_ID) colourCount++
            if (id == DEPTH_ID) depthCount++
            if (marked) {
                if (id != DEPTH_ID) return false
                markerCount++
            }
        }
        return remaining > 0 && colourCount == 1 && depthCount == 1 && markerCount == 1
    }

    private data class Box(val type: Int, val payload: Long, val end: Long)
}
