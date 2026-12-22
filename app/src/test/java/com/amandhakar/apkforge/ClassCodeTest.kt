package com.amandhakar.apkforge

import com.amandhakar.apkforge.agent.ClassCode
import com.amandhakar.apkforge.agent.DexConstants
import com.amandhakar.apkforge.agent.DexIndex
import com.amandhakar.apkforge.code.SmaliService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** decompile_class: one class of an app's code as smali, found across all its APKs and dex files. */
class ClassCodeTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun res(n: String) = javaClass.getResourceAsStream("/$n")!!.readBytes()

    private lateinit var apks: Map<String, File>

    /** dex_obf in base.apk's classes.dex, dex_rich in a split's classes2.dex, so the class is not in the first file. */
    private fun index(): DexIndex.Index {
        val base = TestZips.zip(tmp.newFile("base.apk"), listOf("classes.dex" to res("dex_obf.bin")))
        val split = TestZips.zip(tmp.newFile("split_feature.apk"), listOf("classes.dex" to res("dex_plain.bin"), "classes2.dex" to res("dex_rich.bin")))
        apks = mapOf("base.apk" to base, "split_feature.apk" to split)
        return DexIndex.index(apks.toList(), { b, w -> DexConstants.constantsOf(b, w) })
    }

    private fun read(index: DexIndex.Index, name: String, method: String? = null, inner: Boolean = false, outline: Boolean = false) =
        ClassCode.read(index, apks, name, method, inner, outline, SmaliService())

    @Test fun acceptsTheUsualWaysOfWritingAClassName() {
        for (n in listOf("com.example.Foo", "com/example/Foo", "Lcom/example/Foo;", " com.example.Foo.smali ", "com.example.Foo.class")) {
            assertEquals(n, "com.example.Foo", ClassCode.normalize(n))
        }
        assertEquals("com.example.Foo\$Bar", ClassCode.normalize("Lcom/example/Foo\$Bar;"))
        assertEquals("Lcom/example/Foo\$Bar;", ClassCode.descriptorOf("com.example.Foo\$Bar"))
    }

    @Test fun readsAWholeClassFromASplitsSecondDexFile() {
        val r = read(index(), "com.example.rich.Rich")
        assertEquals("split_feature.apk!classes2.dex", r.dex)
        assertTrue(r.code, r.code.startsWith(".class "))
        assertTrue(r.code.contains("Lcom/example/rich/Rich;"))
        assertTrue(r.code.contains(".method ") && r.code.contains(".end method"))
        assertTrue(r.methods.isNotEmpty())
        assertEquals(r.methods.size, Regex("^\\.method ", RegexOption.MULTILINE).findAll(r.code).count())
        assertTrue(r.inner.toString(), "com.example.rich.Rich\$Node" in r.inner)
        assertEquals(0, r.innerShown)
        assertNull(r.matchedMethods)
        assertTrue(r.problems.isEmpty())
    }

    @Test fun oneMethodByNameOrSignature() {
        val index = index()
        val all = read(index, "com.example.rich.Rich")
        val sig = all.methods.first { !it.startsWith("<") }
        val name = sig.substringBefore('(')
        val byName = read(index, "com.example.rich.Rich", method = name)
        assertTrue(byName.code.startsWith(".class "))
        val heads = byName.code.lines().filter { it.startsWith(".method ") }
        assertTrue(heads.isNotEmpty() && heads.all { it.substringAfterLast(' ').startsWith("$name(") })
        assertEquals(heads.size, byName.matchedMethods)
        assertFalse(byName.code.contains(".field ")) // header only: who the class is, then the method
        val bySig = read(index, "com.example.rich.Rich", method = sig)
        assertEquals(1, bySig.matchedMethods)
        assertTrue(bySig.code.contains(".method ") && bySig.code.lines().first { it.startsWith(".method ") }.endsWith(sig))
    }

    @Test fun anUnknownMethodListsTheRealOnes() {
        try {
            read(index(), "com.example.rich.Rich", method = "noSuchMethodHere")
            fail()
        } catch (e: ClassCode.NoSuchMethod) {
            assertTrue(e.methods.isNotEmpty())
        }
    }

    @Test fun outlineHasSignaturesButNoCode() {
        val index = index()
        val full = read(index, "com.example.rich.Rich")
        val o = read(index, "com.example.rich.Rich", outline = true)
        assertTrue(o.code.startsWith(".class "))
        assertFalse(o.code.contains(".end method"))
        assertFalse(o.code.contains("invoke-"))
        assertEquals(full.methods.size, o.code.lines().count { it.startsWith(".method ") })
        assertTrue(o.code.length < full.code.length)
    }

    @Test fun includesInnerClassesWhenAsked() {
        val r = read(index(), "com.example.rich.Rich", inner = true)
        assertEquals(r.inner.size, r.innerShown)
        assertTrue(r.code.contains("# ---------------- inner class com.example.rich.Rich\$Node (split_feature.apk!classes2.dex)"))
        assertTrue(r.code.contains(".class ") && r.code.contains("Lcom/example/rich/Rich\$Node;"))
        assertEquals(1 + r.innerShown, r.code.lines().count { it.startsWith(".class ") })
    }

    @Test fun anUnknownClassSuggestsSimilarNames() {
        try {
            read(index(), "com.example.Rich")
            fail()
        } catch (e: ClassCode.NotFound) {
            assertTrue(e.similar.toString(), "com.example.rich.Rich" in e.similar)
        }
    }

    @Test fun splitsSmaliIntoMethods() {
        val smali = """
            .class public Lx/Y;
            .super Ljava/lang/Object;
            .source "Y.java"

            .field private a:I

            .method public constructor <init>()V
                .registers 1
                return-void
            .end method

            .method public send([B)V
                .registers 2
                return-void
            .end method

            .method public send(I)Z
                .registers 2
                const/4 v0, 0x1
                return v0
            .end method
        """.trimIndent()
        val ms = ClassCode.methods(smali)
        assertEquals(listOf("<init>()V", "send([B)V", "send(I)Z"), ms.map { it.signature })
        assertEquals(2, ClassCode.pick(ms, "send").size)
        assertEquals(listOf("send(I)Z"), ClassCode.pick(ms, "send(I").map { it.signature })
        assertTrue(ms[2].text.endsWith(".end method"))
        assertEquals(".class public Lx/Y;\n.super Ljava/lang/Object;\n.source \"Y.java\"", ClassCode.header(smali))
        assertEquals(
            ".class public Lx/Y;\n.super Ljava/lang/Object;\n.source \"Y.java\"\n\n.field private a:I\n\n" +
                ".method public constructor <init>()V\n.method public send([B)V\n.method public send(I)Z\n",
            ClassCode.outline(smali),
        )
    }
}
