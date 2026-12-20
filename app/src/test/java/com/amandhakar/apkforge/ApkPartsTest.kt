package com.amandhakar.apkforge

import com.amandhakar.apkforge.agent.ApkFile
import com.amandhakar.apkforge.agent.ApkParts
import com.amandhakar.apkforge.core.InstalledApp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class ApkPartsTest {
    private fun app(base: String?, splits: List<String> = emptyList()) = InstalledApp(
        packageName = "com.example", label = "Example", versionName = "1.0", versionCode = 1,
        sourceDir = base, splitCount = splits.size, isSystem = false, splitDirs = splits,
    )

    @Test
    fun filesListBaseFirstThenSplitsAndSkipUnreadable() {
        val a = app(
            "/data/app/x/base.apk",
            listOf("/data/app/x/split_config.arm64_v8a.apk", "/data/data/evil/split.apk", "/data/app/x/split_gone.apk"),
        )
        val files = ApkParts.filesOf(a) { p -> if (p.endsWith("gone.apk")) null else 10L }
        assertEquals(listOf("base.apk", "split_config.arm64_v8a.apk"), files.map { it.name })
    }

    @Test
    fun noBaseWhenPathIsNotCopyable() {
        assertEquals(emptyList<Any>(), ApkParts.filesOf(app(null)) { 1L })
    }

    @Test
    fun chunkSizeFollowsTheAgentLimit() {
        val big = 10 * 1024 * 1024
        assertEquals(ApkParts.DEFAULT_CHUNK_BYTES, ApkParts.chunkSize(big, null))
        assertEquals(1_000_000, ApkParts.chunkSize(big, 1_000_000))
        assertEquals(ApkParts.MAX_CHUNK_BYTES, ApkParts.chunkSize(big, 50_000_000))
        assertEquals(85_000, ApkParts.chunkSize(170_000, null)) // older agent apps: small, base64 must still fit
        assertEquals(85_000, ApkParts.chunkSize(170_000, 5_000_000))
    }

    @Test
    fun chunksJoinBackToTheFile() {
        val f = File.createTempFile("apkparts", ".apk")
        try {
            val data = ByteArray(2_500_001) { (it * 31 % 251).toByte() }
            f.writeBytes(data)
            val size = 1_000_000
            assertEquals(3, ApkParts.chunkCount(f.length(), size))
            val out = java.io.ByteArrayOutputStream()
            var offset = 0L
            var calls = 0
            while (offset < f.length()) {
                val chunk = ApkParts.readRange(f, offset, size)
                out.write(chunk)
                offset += chunk.size
                calls++
            }
            assertEquals(3, calls)
            assertArrayEquals(data, out.toByteArray())
            assertEquals(0, ApkParts.readRange(f, f.length(), size).size)
            val expected = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            assertEquals(expected, ApkParts.sha256(f))
            assertEquals(expected, ApkParts.sha256(f)) // from the cache
        } finally {
            f.delete()
        }
    }

    @Test
    fun emptyFileIsOneChunk() {
        assertEquals(1, ApkParts.chunkCount(0, 100))
    }

    @Test
    fun picksTheFileByName() {
        val files = listOf(ApkFile("base.apk", "/x/base.apk", 1), ApkFile("split_config.arm64_v8a.apk", "/x/s.apk", 2))
        assertEquals("base.apk", ApkParts.pick(files, null)?.name)
        assertEquals("base.apk", ApkParts.pick(files, "")?.name)
        assertEquals("base.apk", ApkParts.pick(files, "base")?.name)
        assertEquals("split_config.arm64_v8a.apk", ApkParts.pick(files, "split_config.arm64_v8a.apk")?.name)
        assertEquals("split_config.arm64_v8a.apk", ApkParts.pick(files, "split_config.arm64_v8a")?.name)
        assertEquals("split_config.arm64_v8a.apk", ApkParts.pick(files, "config.arm64_v8a")?.name)
        assertNull(ApkParts.pick(files, "nope"))
    }

    @Test
    fun folderNameIsSafe() {
        assertEquals("Titan_Smart_World-2.3.1", ApkParts.folderName("Titan Smart World", "2.3.1"))
        assertEquals("a_.._b", ApkParts.folderName("a/../b", null))
    }
}
