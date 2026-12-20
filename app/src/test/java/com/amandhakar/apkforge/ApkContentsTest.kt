package com.amandhakar.apkforge

import com.amandhakar.apkforge.agent.ApkContents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import java.util.Base64

class ApkContentsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun res(n: String) = javaClass.getResourceAsStream("/$n")!!.readBytes()
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val binary = ByteArray(150_000) { (it * 7 % 256).toByte() }
    private val text = (1..20_000).joinToString("\n") { "line $it é" }

    private fun apk() = TestZips.zip(
        tmp.newFile("a.apk"),
        listOf(
            "AndroidManifest.xml" to res("fx_layout.bin"),
            "classes.dex" to binary,
            "assets/notes.txt" to text.toByteArray(),
            "assets/fonts/a.ttf" to ByteArray(10),
            "assets/fonts/b.ttf" to ByteArray(20),
            "res/layout/main.xml" to res("fx_layout.bin"),
        ),
    )

    @Test
    fun listsOneFolderAtATime() {
        val all = ApkContents.entries(apk())
        val top = ApkContents.list(all, null, recursive = false)
        assertEquals(listOf("AndroidManifest.xml", "classes.dex"), top.files.map { it.name })
        assertEquals(listOf("assets/", "res/"), top.folders.map { it.path })
        assertEquals(4, top.folders.first().files + 1) // assets holds notes.txt and two fonts
        val assets = ApkContents.list(all, "/assets", recursive = false)
        assertEquals("assets/", assets.path)
        assertEquals(listOf("assets/notes.txt"), assets.files.map { it.name })
        assertEquals(30L, assets.folders.single().size)
        assertEquals(3, ApkContents.list(all, "assets", recursive = true).files.size)
    }

    @Test
    fun textComesInPagesThatJoinBack() {
        val a = apk()
        val sb = StringBuilder()
        var offset = 0L
        var pages = 0
        while (true) {
            val p = ApkContents.read(a, "assets/notes.txt", offset, 50_000, null, { null })
            assertEquals(ApkContents.Encoding.TEXT, p.encoding)
            assertEquals(sha(text.toByteArray()), p.sha256)
            sb.append(p.content)
            pages++
            offset = p.nextOffset ?: break
        }
        assertEquals(text, sb.toString())
        assertTrue(pages > 1)
    }

    @Test
    fun binaryComesAsBase64PagesThatJoinBack() {
        val a = apk()
        val out = java.io.ByteArrayOutputStream()
        var offset = 0L
        while (true) {
            val p = ApkContents.read(a, "classes.dex", offset, null, "auto", { null })
            assertEquals(ApkContents.Encoding.BASE64, p.encoding)
            assertTrue(p.length <= ApkContents.BASE64_PAGE_BYTES)
            assertTrue(p.content.length < 100_000)
            out.write(Base64.getDecoder().decode(p.content))
            offset = p.nextOffset ?: break
        }
        assertEquals(sha(binary), sha(out.toByteArray()))
    }

    @Test
    fun compiledXmlIsDecodedUnlessBase64IsAskedFor() {
        val a = apk()
        val p = ApkContents.read(a, "res/layout/main.xml", 0, null, null, { "<LinearLayout/>" })
        assertEquals("compiled_xml", p.kind)
        assertEquals("<LinearLayout/>", p.content)
        assertNull(p.nextOffset)
        val raw = ApkContents.read(a, "res/layout/main.xml", 0, null, "base64", { "<x/>" })
        assertEquals(sha(res("fx_layout.bin")), sha(Base64.getDecoder().decode(raw.content)))
    }

    @Test
    fun missingFileAndBadModeAreErrors() {
        val a = apk()
        try { ApkContents.read(a, "nope.txt", 0, null, null, { null }); fail() } catch (_: ApkContents.ReadException) { }
        try { ApkContents.read(a, "classes.dex", 0, null, "hex", { null }); fail() } catch (_: ApkContents.ReadException) { }
        try { ApkContents.read(a, "classes.dex", 0, null, null, { null }, maxEntryBytes = 1000); fail() } catch (_: ApkContents.ReadException) { }
    }

    @Test
    fun textPagesNeverSplitASurrogatePair() {
        val s = "ab\uD83D\uDE00cd"
        val p = ApkContents.textPage(s, 0, 3)
        assertEquals("ab", p.content)
        assertEquals(2, p.nextOffset)
        assertEquals("\uD83D\uDE00c", ApkContents.textPage(s, 2, 3).content)
    }
}
