package com.amandhakar.apkforge.agent

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * The class names and string constants of an app's code, read from the classes*.dex files of its APKs. Only reads
 * the files; nothing is run. Kept free of Android so it can be unit tested.
 */
object DexIndex {
    /** A dex file larger than this is skipped (and named in [Index.skipped]). */
    const val MAX_DEX_BYTES = 64 * 1024 * 1024

    private val DEX_NAME = Regex("classes(\\d*)\\.dex")

    /** A class, as `com.example.Foo`, and where it lives: "base.apk!classes2.dex". */
    data class ClassName(val name: String, val dex: String)

    /** A string constant (from const-string code or a static field's initial value) and where it is used. */
    data class Constant(val value: String, val dex: String, val usedIn: String?)

    /** One distinct string constant: how many places use it, and the first few of them. */
    class Found(val value: String, val dex: String) {
        var uses = 0
            internal set
        val usedIn = ArrayList<String>(2)
    }

    class Index(val dexFiles: List<String>, val classes: List<ClassName>, val skipped: List<String>) {
        private var constants: List<Found>? = null
        internal var loadConstants: (() -> List<Found>)? = null

        /**
         * The distinct string constants, in the order the code holds them. Read on first use: decoding every method
         * takes far longer than reading the class list.
         */
        @Synchronized
        fun constants(): List<Found> = constants ?: (loadConstants?.invoke().orEmpty()).also { constants = it }
    }

    fun dexEntries(apk: File): List<String> = ZipFile(apk).use { z ->
        z.entries().asSequence().map { it.name }.filter { DEX_NAME.matches(it) }
            .sortedBy { DEX_NAME.matchEntire(it)!!.groupValues[1].toIntOrNull() ?: 1 }.toList()
    }

    /**
     * [apks] are an app's files by name (base.apk first, then splits). [constantsOf] reads one dex file's string
     * constants (see [DexConstants]); it runs only when the constants are first asked for.
     */
    fun index(
        apks: List<Pair<String, File>>,
        constantsOf: (bytes: ByteArray, where: String) -> List<Constant>,
        maxDexBytes: Int = MAX_DEX_BYTES,
    ): Index {
        val dexFiles = ArrayList<String>()
        val classes = ArrayList<ClassName>()
        val skipped = ArrayList<String>()
        for ((apkName, apk) in apks) {
            val entries = try { dexEntries(apk) } catch (_: IOException) { skipped += apkName; continue }
            for (entry in entries) {
                val where = "$apkName!$entry"
                val bytes = readDex(apk, entry, maxDexBytes)
                if (bytes == null) { skipped += where; continue }
                try {
                    val names = classNames(bytes)
                    dexFiles += where
                    names.forEach { classes += ClassName(it, where) }
                } catch (_: Exception) {
                    skipped += where
                }
            }
        }
        classes.sortBy { it.name }
        val index = Index(dexFiles, classes, skipped)
        index.loadConstants = {
            val out = LinkedHashMap<String, Found>()
            for ((apkName, apk) in apks) {
                for (entry in try { dexEntries(apk) } catch (_: IOException) { emptyList() }) {
                    val where = "$apkName!$entry"
                    if (where !in dexFiles) continue
                    val bytes = readDex(apk, entry, maxDexBytes) ?: continue
                    try { merge(out, constantsOf(bytes, where)) } catch (_: Exception) { }
                }
            }
            out.values.toList()
        }
        return index
    }

    /** Adds [found] to [into], one entry per distinct value, keeping the first three places that use each. */
    fun merge(into: MutableMap<String, Found>, found: List<Constant>) {
        for (c in found) {
            val f = into.getOrPut(c.value) { Found(c.value, c.dex) }
            f.uses++
            if (c.usedIn != null && f.usedIn.size < 3) f.usedIn += c.usedIn
        }
    }

    private fun readDex(apk: File, entry: String, max: Int): ByteArray? = try {
        ZipFile(apk).use { z ->
            val e = z.getEntry(entry) ?: return null
            if (e.size > max || e.size < 0x70) return null
            val buf = ByteArray(e.size.toInt())
            z.getInputStream(e).use { s ->
                var off = 0
                while (off < buf.size) { val n = s.read(buf, off, buf.size - off); if (n < 0) break; off += n }
                if (off != buf.size) return null
            }
            buf
        }
    } catch (_: IOException) {
        null
    }

    /**
     * The classes defined in one dex file, as `com.example.Foo`. Reads only the header, the class definitions and the
     * strings they name. Throws [IllegalArgumentException] on a damaged file.
     */
    fun classNames(bytes: ByteArray): List<String> {
        val r = Reader(bytes)
        require(bytes.size >= 0x70 && bytes[0] == 'd'.code.toByte() && bytes[1] == 'e'.code.toByte() && bytes[2] == 'x'.code.toByte()) { "not a dex file" }
        val stringCount = r.u32(0x38); val stringOff = r.u32(0x3C)
        val typeCount = r.u32(0x40); val typeOff = r.u32(0x44)
        val classCount = r.u32(0x60); val classOff = r.u32(0x64)
        require(stringOff + stringCount * 4 <= bytes.size && typeOff + typeCount * 4 <= bytes.size && classOff + classCount * 32 <= bytes.size) { "dex tables run past the file" }
        val out = ArrayList<String>(classCount.toInt())
        for (i in 0 until classCount.toInt()) {
            val typeIdx = r.u32(classOff + i * 32L)
            if (typeIdx >= typeCount) continue
            val strIdx = r.u32(typeOff + typeIdx * 4)
            if (strIdx >= stringCount) continue
            val d = r.mutf8At(r.u32(stringOff + strIdx * 4)) ?: continue
            if (d.startsWith("L") && d.endsWith(";")) out += d.substring(1, d.length - 1).replace('/', '.')
        }
        return out
    }

    private class Reader(private val b: ByteArray) {
        fun u32(off: Long): Long {
            require(off >= 0 && off + 4 <= b.size) { "offset outside the file" }
            val o = off.toInt()
            return (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)
        }

        /** The string at [off] (a ULEB128 length, then modified UTF-8 up to a zero byte); null when out of range. */
        fun mutf8At(off: Long): String? {
            if (off < 0 || off >= b.size) return null
            var p = off.toInt()
            var guard = 0
            while (p < b.size && b[p].toInt() and 0x80 != 0 && guard++ < 5) p++
            p++
            val sb = StringBuilder()
            while (p < b.size) {
                val c = b[p].toInt() and 0xFF
                if (c == 0) return sb.toString()
                when {
                    c < 0x80 -> { sb.append(c.toChar()); p += 1 }
                    c and 0xE0 == 0xC0 && p + 1 < b.size -> {
                        sb.append((((c and 0x1F) shl 6) or (b[p + 1].toInt() and 0x3F)).toChar()); p += 2
                    }
                    c and 0xF0 == 0xE0 && p + 2 < b.size -> {
                        sb.append((((c and 0x0F) shl 12) or ((b[p + 1].toInt() and 0x3F) shl 6) or (b[p + 2].toInt() and 0x3F)).toChar()); p += 3
                    }
                    else -> return null
                }
                if (sb.length > 4096) return null
            }
            return null
        }
    }
}

/** For browsing classes one package at a time. */
object ClassPackages {
    /**
     * The packages one level below [prefix] that hold [names], with how many classes each holds, sorted by name.
     * With prefix "com.titan." the class com.titan.ble.Gatt counts for "com.titan.ble"; com.titan.App counts for none.
     */
    fun oneLevelDown(names: List<String>, prefix: String): List<Pair<String, Int>> {
        val counts = java.util.TreeMap<String, Int>()
        for (n in names) {
            if (!n.startsWith(prefix)) continue
            var base = prefix
            var rest = n.substring(prefix.length)
            if (rest.startsWith(".")) { base += "."; rest = rest.substring(1) } // prefix "com.titan" is a whole package
            val dot = rest.indexOf('.')
            if (dot > 0) {
                val key = base + rest.substring(0, dot)
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts.entries.map { it.key to it.value }
    }
}
