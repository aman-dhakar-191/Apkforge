package com.amandhakar.apkforge

import com.amandhakar.apkforge.agent.ApkParts
import com.amandhakar.apkforge.core.InstalledApp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
    fun partSizeFollowsTheAgentLimit() {
        assertEquals(ApkParts.LARGE_PART_BYTES, ApkParts.partSize(10 * 1024 * 1024, null))
        assertEquals(1_000_000, ApkParts.partSize(10 * 1024 * 1024, 1_000_000))
        assertEquals(ApkParts.LARGE_PART_BYTES, ApkParts.partSize(10 * 1024 * 1024, 50_000_000))
        assertEquals(160_000, ApkParts.partSize(170_000, null))
    }

    @Test
    fun partsJoinBackToTheFile() {
        val f = File.createTempFile("apkparts", ".apk")
        try {
            val data = ByteArray(2_500_001) { (it * 31 % 251).toByte() }
            f.writeBytes(data)
            val size = 1_000_000
            val parts = ApkParts.partCount(f.length(), size)
            assertEquals(3, parts)
            val joined = (0 until parts).map { ApkParts.readPart(f, it, size) }.reduce { a, b -> a + b }
            assertArrayEquals(data, joined)
            val expected = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            assertEquals(expected, ApkParts.sha256(f))
        } finally {
            f.delete()
        }
    }

    @Test
    fun emptyFileIsOnePart() {
        assertEquals(1, ApkParts.partCount(0, 100))
    }

    @Test
    fun folderNameIsSafe() {
        assertEquals("Titan_Smart_World-2.3.1", ApkParts.folderName("Titan Smart World", "2.3.1"))
        assertEquals("a_.._b", ApkParts.folderName("a/../b", null))
    }
}
