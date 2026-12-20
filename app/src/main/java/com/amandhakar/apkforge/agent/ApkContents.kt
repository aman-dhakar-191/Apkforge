package com.amandhakar.apkforge.agent

import com.amandhakar.apkforge.core.FileSniffer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipFile

/**
 * Plain logic for looking inside an APK on behalf of an agent: listing its files and reading one of them in pages.
 * Kept free of Android so it can be unit tested. Nothing here extracts or runs anything.
 */
object ApkContents {
    /**
     * Results go to the agent app over a binder. Anything longer than 100,000 characters is sent in pieces, and
     * agent apps before Agent Bridge 0.14.0 take about 170 KB at most, so every JSON reply here stays well under
     * 100,000 characters: one piece, for any agent app.
     */
    const val REPLY_CHARS = 90_000

    /** Most characters of text, and most bytes sent as base64 (4 characters for 3 bytes), in one read_file page. */
    const val TEXT_PAGE_CHARS = 80_000
    const val BASE64_PAGE_BYTES = 60_000

    /** A file inside an APK is read whole (for its hash and to decode it) only up to this size. */
    const val MAX_ENTRY_BYTES = 64 * 1024 * 1024

    data class Entry(val name: String, val size: Long, val compressedSize: Long)

    data class Folder(val path: String, val files: Int, val size: Long)

    /** One folder of the APK: its files and its subfolders (with how many files and bytes each holds). */
    data class Listing(val path: String, val files: List<Entry>, val folders: List<Folder>, val totalFiles: Int)

    /** Normalises a folder path given by an agent: "" for the top, else "res/layout/" with one trailing slash. */
    fun folderPath(path: String?): String {
        val p = path.orEmpty().trim().trim('/')
        return if (p.isEmpty()) "" else "$p/"
    }

    fun entries(apk: File): List<Entry> = ZipFile(apk).use { zip ->
        zip.entries().asSequence().filter { !it.isDirectory }
            .map { Entry(it.name, it.size.coerceAtLeast(0), it.compressedSize.coerceAtLeast(0)) }
            .sortedBy { it.name }.toList()
    }

    /** The files directly in [path] and its subfolders, or every file under it when [recursive]. */
    fun list(all: List<Entry>, path: String?, recursive: Boolean): Listing {
        val dir = folderPath(path)
        val under = all.filter { it.name.startsWith(dir) }
        if (recursive) return Listing(dir, under, emptyList(), under.size)
        val files = ArrayList<Entry>()
        val folders = LinkedHashMap<String, Folder>()
        for (e in under) {
            val rest = e.name.substring(dir.length)
            val slash = rest.indexOf('/')
            if (slash < 0) files += e
            else {
                val sub = dir + rest.substring(0, slash + 1)
                val f = folders[sub]
                folders[sub] = Folder(sub, (f?.files ?: 0) + 1, (f?.size ?: 0) + e.size)
            }
        }
        return Listing(dir, files, folders.values.sortedBy { it.path }, under.size)
    }

    enum class Encoding { TEXT, BASE64 }

    /** One page of a file inside an APK. [offset] and [total] count characters for text and bytes for base64. */
    data class Page(
        val name: String,
        val sizeBytes: Long,
        val sha256: String,
        val kind: String,
        val encoding: Encoding,
        val offset: Long,
        val total: Long,
        val content: String,
        /** Characters (text) or bytes (base64) this page covers. */
        val length: Int,
    ) {
        val nextOffset: Long? get() = (offset + length).takeIf { it < total }
    }

    class ReadException(message: String) : IOException(message)

    /**
     * Reads one page of [name] inside [apk]. [as] is "auto" (text when the file is text or compiled XML, else base64),
     * "text" or "base64". [decodeXml] turns compiled Android XML into readable XML. Text is paged by characters;
     * base64 by bytes of the file. [sha256] and [sizeBytes] are always of the file's own bytes.
     */
    fun read(
        apk: File,
        name: String,
        offset: Long,
        length: Int?,
        `as`: String?,
        decodeXml: (ByteArray) -> String?,
        maxEntryBytes: Int = MAX_ENTRY_BYTES,
    ): Page {
        if (name.isEmpty()) throw ReadException("Give the file's path inside the APK, from list_files.")
        ZipFile(apk).use { zip ->
            val e = zip.getEntry(name)?.takeIf { !it.isDirectory } ?: throw ReadException("The APK has no file '$name'. Use list_files to see what it holds.")
            if (e.size > maxEntryBytes) throw ReadException("$name is ${e.size} bytes; read_file reads files up to $maxEntryBytes bytes.")
            val bytes = zip.getInputStream(e).use { readAll(it, maxEntryBytes) }
            val sha = sha256(bytes)
            val want = `as`?.trim()?.lowercase().orEmpty().ifEmpty { "auto" }
            if (want !in setOf("auto", "text", "base64")) throw ReadException("as must be auto, text or base64.")
            val compiled = FileSniffer.isCompiledXml(bytes)
            val textual = compiled || FileSniffer.looksLikeText(bytes, sample = bytes.size.coerceAtMost(1 shl 20)) || bytes.isEmpty()
            val kind = when { compiled -> "compiled_xml"; bytes.isEmpty() -> "empty"; textual -> "text"; else -> "binary" }
            val asText = when (want) {
                "text" -> true
                "base64" -> false
                else -> textual
            }
            if (asText) {
                val text = if (compiled) decodeXml(bytes) ?: throw ReadException("$name is compiled XML that couldn't be decoded. Ask for it with as=base64.")
                else String(bytes, Charsets.UTF_8)
                val page = (length ?: TEXT_PAGE_CHARS).coerceIn(1, TEXT_PAGE_CHARS)
                val start = offset.coerceIn(0, text.length.toLong()).toInt()
                var end = minOf(text.length, start + page)
                // don't cut a surrogate pair in half
                if (end < text.length && end > start && Character.isHighSurrogate(text[end - 1])) end--
                return Page(name, bytes.size.toLong(), sha, kind, Encoding.TEXT, start.toLong(), text.length.toLong(), text.substring(start, end), end - start)
            }
            val page = (length ?: BASE64_PAGE_BYTES).coerceIn(1, BASE64_PAGE_BYTES)
            val start = offset.coerceIn(0, bytes.size.toLong()).toInt()
            val end = minOf(bytes.size, start + page)
            val content = Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end))
            return Page(name, bytes.size.toLong(), sha, kind, Encoding.BASE64, start.toLong(), bytes.size.toLong(), content, end - start)
        }
    }

    /** Characters [offset] to [offset] + [length] of [text], with the total and where the next page starts. */
    data class TextPage(val content: String, val offset: Int, val total: Int) {
        val nextOffset: Int? get() = (offset + content.length).takeIf { it < total }
    }

    fun textPage(text: String, offset: Int, length: Int?, max: Int = TEXT_PAGE_CHARS): TextPage {
        val page = (length ?: max).coerceIn(1, max)
        val start = offset.coerceIn(0, text.length)
        var end = minOf(text.length, start + page)
        if (end < text.length && end > start && Character.isHighSurrogate(text[end - 1])) end--
        return TextPage(text.substring(start, end), start, text.length)
    }

    private fun readAll(s: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        var total = 0
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw ReadException("The file is larger than $max bytes.")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
