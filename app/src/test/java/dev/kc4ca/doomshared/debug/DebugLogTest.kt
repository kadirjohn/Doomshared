package dev.kc4ca.doomshared.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DebugLog file-hygiene regressions:
 *  - the 12-file cap actually holds at 12 (the new file is counted — the
 *    old pre-count left the directory stuck at 13),
 *  - stale log zips in the cache root are swept on the next zip run.
 */
class DebugLogTest {

    private fun newDir(): File = createTempDir("doomshared-debug")

    @Test
    fun `prune holds the directory at exactly 12 counting the new file`() {
        val dir = newDir()
        repeat(12) { i ->
            File(dir, "share-old$i.log").apply {
                writeText("old $i\n")
                setLastModified(1_000_000L + i) // strictly increasing ages
            }
        }
        val fresh = File(dir, "share-new.log").apply {
            writeText("fresh\n")
            setLastModified(99_000_000L) // newest
        }

        DebugLog.pruneOld(dir, keep = fresh)

        val survivors = dir.listFiles()!!.sortedBy { it.name }
        assertEquals(12, survivors.size)
        assertTrue(survivors.contains(fresh))
        // The OLDEST log is the one dropped; the newest pre-existing one stays.
        assertTrue(survivors.contains(File(dir, "share-old11.log")))
        assertTrue(!survivors.contains(File(dir, "share-old0.log")))
    }

    @Test
    fun `prune is a no-op while under the cap`() {
        val dir = newDir()
        repeat(5) { i -> File(dir, "share-$i.log").writeText("x\n") }
        DebugLog.pruneOld(dir, keep = File(dir, "share-0.log"))
        assertEquals(5, dir.listFiles()!!.size)
    }

    @Test
    fun `zip sweep leaves exactly one bundle in the cache root`() {
        val cache = newDir()
        repeat(3) {
            File(cache, "doomshared-logs-20261126-00000$it.zip").apply {
                writeText("zip $it\n")
                setLastModified(1_000_000L + it)
            }
        }
        File(cache, "unrelated.txt").writeText("keep me\n")

        DebugLog.sweepZips(cache)

        val zips = cache.listFiles { f -> f.name.endsWith(".zip") }!!
        assertEquals(1, zips.size)
        // The NEWEST bundle survives; older junk is swept.
        assertEquals("doomshared-logs-20261126-000002.zip", zips.single().name)
        // Non-zip cache files are untouched.
        assertEquals(1, cache.listFiles { f -> f.name == "unrelated.txt" }!!.size)
    }

    @Test
    fun `zip sweep tolerates an empty cache dir`() {
        val cache = newDir()
        DebugLog.sweepZips(cache)
        assertEquals(0, cache.listFiles()!!.size)
    }

    @Test
    fun `prune respects custom maxFiles cap including lowering without keep`() {
        val dir = newDir()
        repeat(20) { i ->
            File(dir, "share-$i.log").apply {
                writeText("log $i\n")
                setLastModified(1_000_000L + i)
            }
        }
        DebugLog.pruneOld(dir, keep = null, maxFiles = 12)
        val survivors = dir.listFiles()!!.sortedBy { it.lastModified() }
        assertEquals(12, survivors.size)
        assertEquals("share-8.log", survivors.first().name)
        assertEquals("share-19.log", survivors.last().name)
    }
}
