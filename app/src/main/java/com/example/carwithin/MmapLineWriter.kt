package com.example.carwithin

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

/**
 * Append-only UTF-8 line writer backed by a memory-mapped file.
 *
 * Every line lands in the OS page cache as it is written, so a Java/native crash or a
 * force-stop does not lose the last lines (a buffered FileWriter would). Chunks are mapped
 * on demand to keep virtual memory use flat; the file is never larger than logical size
 * plus one chunk, because [trim] cuts the unused tail.
 *
 * Not a fsync: power loss can still drop data. [flush] forces the current chunk for exports
 * and incidents; ordinary appends stay cheap.
 */
internal class MmapLineWriter(
    private val file: File,
    private val chunkBytes: Int = 1 shl 20,
) : Closeable {
    private val raf = RandomAccessFile(file, "rw")
    private val channel: FileChannel = raf.channel
    private var map: MappedByteBuffer? = null
    private var mapStart = 0L
    private var end = 0L
    private var closed = false

    /** Bytes actually written, excluding the pre-allocated tail. */
    val size: Long
        @Synchronized get() = end

    @Synchronized
    fun append(line: String) {
        check(!closed) { "writer closed" }
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        ensureMap(bytes.size)
        val buffer = map!!
        buffer.position((end - mapStart).toInt())
        buffer.put(bytes)
        end += bytes.size
    }

    @Synchronized
    fun flush() {
        forceQuietly()
    }

    /** Cut the unused mapped tail so readers/export see an exact file. Safe to append again. */
    @Synchronized
    fun trim() {
        forceQuietly()
        map = null
        if (raf.length() != end) raf.setLength(end)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        trim()
        closed = true
        runCatching { channel.close() }
        runCatching { raf.close() }
    }

    private fun ensureMap(nextBytes: Int) {
        val current = map
        if (current != null && end - mapStart + nextBytes <= current.capacity()) return
        forceQuietly()
        val start = end
        val length = maxOf(chunkBytes, nextBytes)
        if (raf.length() < start + length) raf.setLength(start + length)
        mapStart = start
        map = channel.map(FileChannel.MapMode.READ_WRITE, start, length.toLong())
    }

    private fun forceQuietly() {
        runCatching { map?.force() }
    }
}
