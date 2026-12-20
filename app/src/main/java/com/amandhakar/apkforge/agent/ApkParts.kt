package com.amandhakar.apkforge.agent

import com.amandhakar.apkforge.core.InstalledApp
import com.amandhakar.apkforge.core.InstalledApps
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** One APK file of an installed app: the base, or one of its split parts. */
data class ApkFile(val name: String, val path: String, val size: Long)

/** Plain logic behind the agent tools, kept free of Android so it can be unit tested. */
object ApkParts {
    const val BASE = "base.apk"

    /**
     * The app's APK files, base first. A file Android reports at a path this app may not copy is left out,
     * and [sizeOf] returns null for a file that can't be read.
     */
    fun filesOf(app: InstalledApp, sizeOf: (String) -> Long?): List<ApkFile> {
        val out = mutableListOf<ApkFile>()
        val base = app.sourceDir
        if (InstalledApps.isCopyablePath(base)) {
            sizeOf(base!!)?.let { out += ApkFile(BASE, base, it) }
        }
        app.splitDirs.forEach { path ->
            if (!InstalledApps.isCopyablePath(path)) return@forEach
            val name = path.substringAfterLast('/')
            if (name == BASE || out.any { it.name == name }) return@forEach
            sizeOf(path)?.let { out += ApkFile(name, path, it) }
        }
        return out
    }

    /**
     * Bytes get_apk sends by default in one call. A file goes as base64 inside the JSON reply, which the SDK sends
     * in pieces of 100,000 characters; 2 MB is about 28 pieces. Kept well under the 10 MB most, since very large
     * single replies have been slow or failed before.
     */
    const val DEFAULT_CHUNK_BYTES = 2 * 1024 * 1024

    /** Most bytes one get_apk call sends, when the agent app takes replies in pieces (Agent Bridge 0.14.0 and later). */
    const val MAX_CHUNK_BYTES = 8 * 1024 * 1024

    /** Most bytes for agent apps that take only small replies (about 170 KB, sent as base64). */
    const val SMALL_CHUNK_BYTES = 120_000

    /** Bytes for one chunk: the agent's [requested] size if given, never more than the agent app's [limitBytes] allows. */
    fun chunkSize(limitBytes: Int, requested: Int?): Int {
        val most = if (limitBytes >= MAX_CHUNK_BYTES + 100_000) MAX_CHUNK_BYTES else minOf(SMALL_CHUNK_BYTES, limitBytes / 2)
        val wanted = requested?.takeIf { it > 0 } ?: minOf(DEFAULT_CHUNK_BYTES, most)
        return wanted.coerceIn(1, most.coerceAtLeast(1))
    }

    fun chunkCount(size: Long, chunk: Int): Int = if (size <= 0) 1 else ((size + chunk - 1) / chunk).toInt()

    /** Up to [length] bytes of [file] from [offset]; empty at or past the end. */
    fun readRange(file: File, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            val len = (raf.length() - offset).coerceIn(0, length.toLong()).toInt()
            val bytes = ByteArray(len)
            if (len > 0) {
                raf.seek(offset)
                raf.readFully(bytes)
            }
            return bytes
        }
    }

    private val shaCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 32
    }

    /** SHA-256 of [file], kept for files already hashed (by path, size and time) so paging stays quick. */
    fun sha256(file: File): String {
        val key = "${file.path}|${file.length()}|${file.lastModified()}"
        synchronized(shaCache) { shaCache[key]?.let { return it } }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        synchronized(shaCache) { shaCache[key] = sha }
        return sha
    }

    /** The APK file an agent asked for: base.apk when [wanted] is empty, else by its name with or without ".apk". */
    fun pick(files: List<ApkFile>, wanted: String?): ApkFile? {
        val w = wanted?.trim().orEmpty()
        if (w.isEmpty() || w == "base") return files.firstOrNull { it.name == BASE }
        return files.firstOrNull { it.name == w } ?: files.firstOrNull { it.name == "$w.apk" }
            ?: files.firstOrNull { it.name == "split_$w.apk" }
    }

    /** A name safe for a folder in Download: letters, digits, dot, dash and underscore. */
    fun folderName(label: String, versionName: String?): String {
        val raw = listOfNotNull(label, versionName).joinToString("-")
        return raw.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(80).ifEmpty { "app" }
    }
}
