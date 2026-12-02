package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class MmapLineWriterTest {

    @Test
    fun appendsAcrossChunksAndReadsBackExactBytes() {
        val file = File.createTempFile("mmap-lines", ".jsonl")
        try {
            val lines = (1..20).map { i -> "{\"n\":$i,\"pad\":\"" + "x".repeat(i) + "\"}" }
            MmapLineWriter(file, chunkBytes = 32).use { writer ->
                lines.forEach { writer.append(it) }
                assertEquals(lines.joinToString("\n", postfix = "\n").toByteArray().size.toLong(), writer.size)
            }
            assertEquals(lines.joinToString("\n", postfix = "\n"), file.readText())
            assertEquals(lines.joinToString("\n", postfix = "\n").toByteArray().size.toLong(), file.length())
        } finally {
            file.delete()
        }
    }

    @Test
    fun lineLongerThanChunkIsNotSplit() {
        val file = File.createTempFile("mmap-long", ".jsonl")
        try {
            val line = "{\"hex\":\"" + "ab".repeat(200) + "\"}"
            MmapLineWriter(file, chunkBytes = 16).use { it.append(line) }
            assertEquals("$line\n", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test
    fun trimCutsTailAndAppendStillWorks() {
        val file = File.createTempFile("mmap-trim", ".jsonl")
        try {
            MmapLineWriter(file, chunkBytes = 64).use { writer ->
                writer.append("{\"a\":1}")
                writer.trim()
                assertEquals("{\"a\":1}\n".toByteArray().size.toLong(), file.length())
                writer.append("{\"b\":2}")
            }
            assertEquals("{\"a\":1}\n{\"b\":2}\n", file.readText())
        } finally {
            file.delete()
        }
    }
}
