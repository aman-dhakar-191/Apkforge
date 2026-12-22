package com.amandhakar.apkforge.agent

import com.amandhakar.apkforge.code.SmaliClass
import com.amandhakar.apkforge.code.SmaliService
import java.io.File

/**
 * One class of an installed app's code as readable smali, for the decompile_class tool. The class is found in the
 * app's [DexIndex] (every dex file of the base and split APKs) and turned into smali by [SmaliService] (baksmali).
 * Nothing is run. Kept free of Android so it can be unit tested.
 */
object ClassCode {
    /** Inner classes shown with include_inner at most; a Kotlin class can have hundreds of lambdas. */
    const val MAX_INNER = 100

    /** `com.example.Foo`, from `com.example.Foo`, `com/example/Foo`, `Lcom/example/Foo;` or with `.class`/`.smali`. */
    fun normalize(name: String): String {
        var n = name.trim()
        if (n.startsWith("L") && n.endsWith(";")) n = n.substring(1, n.length - 1)
        n = n.removeSuffix(".smali").removeSuffix(".class").removeSuffix(".java")
        return n.replace('/', '.')
    }

    fun descriptorOf(name: String) = "L" + name.replace('.', '/') + ";"

    /** One `.method ... .end method` block. [signature] looks like `send(I[B)V`. */
    class Method(val signature: String, val name: String, val text: String)

    /** The methods of a class's smali, in order. */
    fun methods(smali: String): List<Method> {
        val out = ArrayList<Method>()
        val lines = smali.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith(".method ")) {
                val start = i
                while (i < lines.size && !lines[i].startsWith(".end method")) i++
                val sig = line.substringAfterLast(' ')
                out += Method(sig, sig.substringBefore('('), lines.subList(start, minOf(i + 1, lines.size)).joinToString("\n"))
            }
            i++
        }
        return out
    }

    /**
     * The methods that [method] names: by name (`send`, every overload), or by name and the start of its signature
     * (`send(I` or the whole `send(I[B)V`).
     */
    fun pick(methods: List<Method>, method: String): List<Method> {
        val m = method.trim()
        if (m.isEmpty()) return methods
        return if ('(' in m) methods.filter { it.signature.startsWith(m) } else methods.filter { it.name == m }
    }

    /** The `.class`, `.super`, `.source` and `.implements` lines: who the class is, without its fields or code. */
    fun header(smali: String): String = smali.lines()
        .takeWhile { !it.startsWith(".method ") }
        .filter { it.startsWith(".class ") || it.startsWith(".super ") || it.startsWith(".source ") || it.startsWith(".implements ") }
        .joinToString("\n")

    /** The class's header, its fields and its method signatures, without annotations or code. */
    fun outline(smali: String): String {
        val lines = smali.lines()
        val fields = lines.filter { it.startsWith(".field ") }
        val methods = lines.filter { it.startsWith(".method ") }
        return listOf(header(smali), fields.joinToString("\n"), methods.joinToString("\n"))
            .filter { it.isNotEmpty() }.joinToString("\n\n") + "\n"
    }

    /** The classes nested in [outer] (`Outer$Inner`, `Outer$1`, `Outer$$Lambda`...), from a sorted class list. */
    fun innerOf(classes: List<DexIndex.ClassName>, outer: String): List<DexIndex.ClassName> {
        val prefix = "$outer$"
        val seen = HashSet<String>()
        return classes.filter { it.name.startsWith(prefix) && seen.add(it.name) }
    }

    /** Up to [limit] classes whose name ends with [name]'s simple name or contains [name]: for "did you mean". */
    fun similar(classes: List<DexIndex.ClassName>, name: String, limit: Int = 10): List<String> {
        val simple = name.substringAfterLast('.')
        val bySimple = classes.asSequence().map { it.name }
            .filter { it.substringAfterLast('.').equals(simple, ignoreCase = true) }
        val byPart = classes.asSequence().map { it.name }.filter { it.contains(simple, ignoreCase = true) }
        return (bySimple + byPart).distinct().take(limit).toList()
    }

    /** What decompile_class returns before paging. */
    class Result(
        val name: String,
        val dex: String,
        val code: String,
        val methods: List<String>,
        val inner: List<String>,
        val innerShown: Int,
        val matchedMethods: Int?,
        val problems: List<String>,
    )

    class NotFound(val similar: List<String>) : Exception()
    class NoSuchMethod(val methods: List<String>) : Exception()

    /**
     * The smali of [className] (with its inner classes when [withInner]), only [method] when given, or the outline.
     * [apks] maps an APK's name (base.apk, split_x.apk) to its file; [smali] reads one class from one dex file.
     */
    fun read(
        index: DexIndex.Index,
        apks: Map<String, File>,
        className: String,
        method: String?,
        withInner: Boolean,
        outline: Boolean,
        smali: SmaliService,
    ): Result {
        val name = normalize(className)
        val cls = index.classes.firstOrNull { it.name == name } ?: throw NotFound(similar(index.classes, name))
        val inner = if (withInner) innerOf(index.classes, name) else emptyList()
        val problems = ArrayList<String>()

        fun smaliOf(c: DexIndex.ClassName): String? {
            val apk = apks[c.dex.substringBefore('!')] ?: run { problems += "${c.name}: ${c.dex} is gone"; return null }
            return try {
                smali.disassemble(apk, SmaliClass(descriptorOf(c.name), c.dex.substringAfter('!')))
            } catch (e: Exception) {
                problems += "${c.name}: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }

        val outerSmali = smaliOf(cls) ?: throw IllegalStateException(problems.lastOrNull() ?: "unreadable")
        val outerMethods = methods(outerSmali)
        val wanted = method?.trim().orEmpty()
        if (wanted.isNotEmpty() && pick(outerMethods, wanted).isEmpty() && !withInner) {
            throw NoSuchMethod(outerMethods.map { it.signature })
        }

        fun render(text: String, ms: List<Method>): String? = when {
            outline -> outline(text)
            wanted.isNotEmpty() -> pick(ms, wanted).takeIf { it.isNotEmpty() }
                ?.let { picked -> header(text) + "\n\n" + picked.joinToString("\n\n") { it.text } + "\n" }
            else -> text
        }

        var matched = if (wanted.isNotEmpty()) pick(outerMethods, wanted).size else 0
        val parts = ArrayList<String>()
        render(outerSmali, outerMethods)?.let { parts += it }
        // Read them grouped by dex file (SmaliService keeps one dex file open), then show them in name order.
        val innerShown = inner.take(MAX_INNER)
        val texts = HashMap<String, String>()
        for (c in innerShown.sortedBy { it.dex }) smaliOf(c)?.let { texts[c.name] = it }
        for (c in innerShown) {
            val text = texts[c.name] ?: continue
            val ms = methods(text)
            if (wanted.isNotEmpty()) matched += pick(ms, wanted).size
            render(text, ms)?.let { parts += "# ---------------- inner class ${c.name} (${c.dex})\n\n$it" }
        }
        if (wanted.isNotEmpty() && matched == 0) throw NoSuchMethod(outerMethods.map { it.signature })
        return Result(
            name = name,
            dex = cls.dex,
            code = parts.joinToString("\n\n") { it.trimEnd() } + "\n",
            methods = outerMethods.map { it.signature },
            inner = innerOf(index.classes, name).map { it.name },
            innerShown = innerShown.size,
            matchedMethods = if (wanted.isNotEmpty()) matched else null,
            problems = problems,
        )
    }
}
