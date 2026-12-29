package com.safetylog.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CachePrunerTest {

    private fun tempDir(): File = Files.createTempDirectory("cache-prune-test").toFile()

    @Test
    fun pruneKeepsNewestMaxFilesAndDropsOlder() {
        val dir = tempDir()
        try {
            val now = 1_000_000_000L
            for (i in 1..5) {
                val f = File(dir, "file-$i.pdf")
                f.writeText("x")
                f.setLastModified(now - (10 - i) * 1000L)
            }
            val deleted = CachePruner.prune(dir, maxFiles = 2, maxAgeMillis = 60_000L, nowMillis = now)
            assertEquals(3, deleted)
            val remaining = dir.listFiles()!!.map { it.name }.sorted()
            assertEquals(listOf("file-4.pdf", "file-5.pdf"), remaining)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneDeletesFilesOlderThanMaxAge() {
        val dir = tempDir()
        try {
            val now = 2_000_000_000L
            val old = File(dir, "old.pdf").apply { writeText("x"); setLastModified(now - 10L * 24 * 3600 * 1000) }
            val fresh = File(dir, "fresh.pdf").apply { writeText("x"); setLastModified(now - 1000L) }
            val deleted = CachePruner.prune(dir, maxFiles = 100, maxAgeMillis = 7L * 24 * 3600 * 1000, nowMillis = now)
            assertEquals(1, deleted)
            assertFalse(old.exists())
            assertTrue(fresh.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneIgnoresMissingDirectoryAndKeepsTmpFiles() {
        val missing = File(tempDir(), "does-not-exist")
        assertEquals(0, CachePruner.prune(missing, 1, 1L))

        val dir = tempDir()
        try {
            val tmp = File(dir, "in-progress.pdf.tmp").apply { writeText("x"); setLastModified(0L) }
            CachePruner.prune(dir, maxFiles = 0, maxAgeMillis = 1L)
            assertTrue("temp file mid-write must not be deleted", tmp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
