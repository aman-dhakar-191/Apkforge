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

    /** Largest piece one call sends when the agent app takes big responses (Agent Bridge 0.14.0 and later). */
    const val LARGE_PART_BYTES = 8 * 1024 * 1024

    /** Room left in a result for its JSON text. */
    private const val MARGIN_BYTES = 10_000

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

    /** Bytes per piece: the agent's [requested] size if given, never more than [limitBytes] allows. */
    fun partSize(limitBytes: Int, requested: Int?): Int {
        val most = if (limitBytes >= LARGE_PART_BYTES + MARGIN_BYTES) LARGE_PART_BYTES else limitBytes - MARGIN_BYTES
        val wanted = requested?.takeIf { it > 0 } ?: most
        return wanted.coerceIn(1, most.coerceAtLeast(1))
    }

    fun partCount(size: Long, partSize: Int): Int =
        if (size <= 0) 1 else ((size + partSize - 1) / partSize).toInt()

    /** Piece [part] (from 0) of [file], [partSize] bytes or fewer for the last one. */
    fun readPart(file: File, part: Int, partSize: Int): ByteArray {
        val offset = part.toLong() * partSize
        RandomAccessFile(file, "r").use { raf ->
            val len = (raf.length() - offset).coerceIn(0, partSize.toLong()).toInt()
            val bytes = ByteArray(len)
            raf.seek(offset)
            raf.readFully(bytes)
            return bytes
        }
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** A name safe for a folder in Download: letters, digits, dot, dash and underscore. */
    fun folderName(label: String, versionName: String?): String {
        val raw = listOfNotNull(label, versionName).joinToString("-")
        return raw.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(80).ifEmpty { "app" }
    }
}
