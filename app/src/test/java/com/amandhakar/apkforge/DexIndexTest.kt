package com.amandhakar.apkforge

import com.amandhakar.apkforge.agent.ClassPackages
import com.amandhakar.apkforge.agent.DexConstants
import com.amandhakar.apkforge.agent.DexIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The dex fixtures were produced by Android's own d8 from small Java classes. */
class DexIndexTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun res(n: String) = javaClass.getResourceAsStream("/$n")!!.readBytes()

    @Test
    fun readsTheClassNamesOfADexFile() {
        val names = DexIndex.classNames(res("dex_rich.bin"))
        assertTrue(names.toString(), names.containsAll(listOf("com.example.rich.Rich", "com.example.rich.Rich\$Node", "com.example.rich.Shape")))
        assertTrue(names.none { it.startsWith("java.") }) // only classes the file defines
    }

    @Test
    fun indexesEveryDexOfEveryApkAndSkipsDamagedOnes() {
        val base = TestZips.zip(tmp.newFile("base.apk"), listOf("classes.dex" to res("dex_rich.bin"), "classes2.dex" to ByteArray(500) { 7 }))
        val split = TestZips.zip(tmp.newFile("split.apk"), listOf("classes.dex" to res("dex_obf.bin")))
        val index = DexIndex.index(listOf("base.apk" to base, "split_feature.apk" to split), { b, w -> DexConstants.constantsOf(b, w) })
        assertEquals(listOf("base.apk!classes.dex", "split_feature.apk!classes.dex"), index.dexFiles)
        assertEquals(listOf("base.apk!classes2.dex"), index.skipped)
        assertEquals("base.apk!classes.dex", index.classes.first { it.name == "com.example.rich.Rich" }.dex)
        assertEquals(index.classes.map { it.name }.sorted(), index.classes.map { it.name })
        val constants = index.constants()
        assertTrue(constants.isNotEmpty())
        assertEquals(constants.size, constants.map { it.value }.toSet().size) // each value once
        assertTrue(constants.all { it.uses >= 1 && it.usedIn.size <= 3 })
    }

    @Test
    fun findsStringConstantsInCode() {
        val found = DexConstants.constantsOf(res("dex_rich.bin"), "base.apk!classes.dex")
        assertTrue(found.map { it.value }.toString(), found.any { it.value.startsWith("Rich") })
        assertTrue(found.all { it.usedIn != null && it.usedIn!!.startsWith("com.example.rich.") })
    }

    @Test
    fun countsPackagesOneLevelDown() {
        val names = listOf("com.titan.App", "com.titan.ble.Gatt", "com.titan.ble.Scan", "com.titan.ui.Main", "org.x.Y")
        assertEquals(listOf("com.titan.ble" to 2, "com.titan.ui" to 1), ClassPackages.oneLevelDown(names, "com.titan."))
        assertEquals(listOf("com.titan.ble" to 2, "com.titan.ui" to 1), ClassPackages.oneLevelDown(names, "com.titan"))
        assertEquals(listOf("com" to 4, "org" to 1), ClassPackages.oneLevelDown(names, ""))
    }
}
