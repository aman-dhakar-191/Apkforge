package com.amandhakar.apkforge.agent

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.amandhakar.apkforge.core.InstalledApp
import com.amandhakar.apkforge.core.InstalledApps
import com.amandhakar.apkforge.inspect.InstalledAppsReader
import com.amandhakar.apkforge.log.DebugLog
import io.github.amandhakar.agenttools.AgentTool
import io.github.amandhakar.agenttools.AgentToolService
import io.github.amandhakar.agenttools.AgentTools
import io.github.amandhakar.agenttools.ToolResult
import io.github.amandhakar.agenttools.schema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Apkforge's tools for AI agents (Agent Tools SDK). Off until the user turns on Settings > AI agents, and each agent
 * app must be allowed once. The tools read the user's installed apps and hand over their APK files; saving copies to
 * Download only adds files the user can delete, so no tool asks on the phone.
 */
class ApkforgeAgentTools : AgentToolService() {

    override fun isEnabled(): Boolean = AgentPrefs(this).enabled

    override fun instructions(): String =
        "Apkforge reads the apps installed on this phone and hands over their APK files. Android lets Apkforge " +
            "see only apps with a launcher icon. list_apps finds an app by name or package. get_apk returns one APK " +
            "file of an app as a file, in pieces when it is big: call it with part 0, then part 1, 2 and so on up to " +
            "parts - 1, join the pieces in order, and check the joined file against sha256. Split apps have a " +
            "base.apk plus split APKs (files[] lists them); ask for each by its name. If pieces are too much to " +
            "handle, save_apk copies all of an app's APK files to the phone's Download/Apkforge folder for the user."

    override fun tools(): List<AgentTool> = listOf(listApps, getApk, saveApk)

    private fun log(name: String, vararg details: Pair<String, Any?>) {
        try { debugLog.event(name, *details) } catch (_: Exception) { }
    }

    /** The same opt-in log as the app's own (Settings > Debug log): action names and counts only. */
    private val debugLog by lazy {
        val prefs = applicationContext.getSharedPreferences("settings", MODE_PRIVATE)
        DebugLog(File(applicationContext.filesDir, "debug.log"), isEnabled = { prefs.getBoolean("debug_log_enabled", false) })
    }

    private fun apps(): List<InstalledApp> = InstalledAppsReader(applicationContext).read()

    private fun find(pkg: String): InstalledApp? = apps().firstOrNull { it.packageName == pkg }

    private fun sizeOf(path: String): Long? = try {
        File(path).takeIf { it.isFile && it.canRead() }?.length()
    } catch (_: SecurityException) {
        null
    }

    private val listApps =
        AgentTool(
            name = "list_apps",
            title = "List installed apps",
            description = "Apps installed on the phone that have a launcher icon: name, package, version, size of " +
                "their APK files and how many split APKs they have. Search by name or package.",
            inputSchema = schema {
                string("query", "Part of the app's name or package, like \"titan\". Leave out to list all.")
                boolean("include_system", "Also list system apps (default false)")
                integer("limit", "Most apps to return (default 50)", min = 1, max = 300)
            },
        ) { args ->
            val all = withContext(Dispatchers.IO) { apps() }
            val matches = InstalledApps.filter(all, args.optString("query"), args.optBoolean("include_system", false))
            val page = matches.take(args.optInt("limit", 50).coerceIn(1, 300))
            val list = withContext(Dispatchers.IO) {
                JSONArray().apply {
                    page.forEach { app ->
                        val files = ApkParts.filesOf(app, ::sizeOf)
                        put(
                            JSONObject()
                                .put("name", app.label)
                                .put("package", app.packageName)
                                .put("version", app.versionName ?: JSONObject.NULL)
                                .put("version_code", app.versionCode)
                                .put("size_bytes", files.sumOf { it.size })
                                .put("split_apks", app.splitCount)
                                .put("readable", files.any { it.name == ApkParts.BASE })
                                .put("system", app.isSystem),
                        )
                    }
                }
            }
            log("agent_list_apps", "count" to page.size)
            ToolResult.json(JSONObject().put("total", matches.size).put("apps", list))
        }

    private val getApk =
        AgentTool(
            name = "get_apk",
            title = "Get an app's APK",
            description = "Returns one APK file of an installed app (base.apk by default, or a split APK by its name) " +
                "as a file. A big file comes in pieces: the result says parts and sha256; ask for each part in turn " +
                "and join them in order. Also lists all of the app's APK files.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("file", "Which APK file: base.apk (default) or a split's name from files[]")
                integer("part", "Which piece, from 0 (default 0)", min = 0)
                integer("part_size", "Bytes per piece (default and most: 8 MB, less for older agent apps)", min = 65_536)
            },
        ) { args ->
            val pkg = args.optString("package").trim()
            val app = withContext(Dispatchers.IO) { find(pkg) }
                ?: return@AgentTool ToolResult.error(
                    "No app with package '$pkg' is visible to Apkforge. Use list_apps to find it; " +
                        "Apkforge sees only apps with a launcher icon.",
                )
            val files = withContext(Dispatchers.IO) { ApkParts.filesOf(app, ::sizeOf) }
            if (files.isEmpty()) return@AgentTool ToolResult.error("Android doesn't let Apkforge read ${app.label}'s APK files.")
            val wanted = args.optString("file").trim().ifEmpty { ApkParts.BASE }
            val target = files.firstOrNull { it.name == wanted }
                ?: return@AgentTool ToolResult.error(
                    "${app.label} has no readable APK file named '$wanted'. Its files: ${files.joinToString { it.name }}.",
                )
            val limit = AgentTools.resultLimitBytes()
            val requested = if (args.has("part_size")) args.optInt("part_size") else null
            val partSize = ApkParts.partSize(limit, requested)
            val parts = ApkParts.partCount(target.size, partSize)
            val part = args.optInt("part", 0)
            if (part !in 0 until parts) {
                return@AgentTool ToolResult.error("Part $part doesn't exist: ${target.name} has $parts parts (0 to ${parts - 1}) at $partSize bytes each.")
            }
            val result = try {
                readLock.withLock {
                    withContext(Dispatchers.IO) {
                        val file = File(target.path)
                        val bytes = ApkParts.readPart(file, part, partSize)
                        val sha = ApkParts.sha256(file)
                        val data = JSONObject()
                            .put("name", app.label)
                            .put("package", app.packageName)
                            .put("version", app.versionName ?: JSONObject.NULL)
                            .put("version_code", app.versionCode)
                            .put("file", target.name)
                            .put("file_size", target.size)
                            .put("sha256", sha)
                            .put("part", part)
                            .put("parts", parts)
                            .put("part_size", partSize)
                            .put("offset", part.toLong() * partSize)
                            .put("length", bytes.size)
                            .put("files", JSONArray().apply {
                                files.forEach { put(JSONObject().put("name", it.name).put("size_bytes", it.size)) }
                            })
                        if (limit < ApkParts.LARGE_PART_BYTES) {
                            data.put("note", "This agent app takes only small replies, so pieces are small. Agent Bridge 0.14.0 or later takes 8 MB pieces.")
                        }
                        val mime = if (parts == 1) "application/vnd.android.package-archive" else "application/octet-stream"
                        val suffix = if (parts == 1) "" else ".part$part"
                        val uri = "apkforge://apk/${app.packageName}/${target.name}$suffix"
                        ToolResult.withFiles(data, listOf(ToolResult.File(bytes, mime, uri)), maxBytes = limit)
                    }
                }
            } catch (e: Exception) {
                log("agent_get_apk_failed", "error" to e.javaClass.simpleName)
                return@AgentTool ToolResult.error("Couldn't read ${target.name} of ${app.label}: ${e.javaClass.simpleName}.")
            }
            log("agent_get_apk", "part" to part, "parts" to parts)
            result
        }

    private val saveApk =
        AgentTool(
            name = "save_apk",
            title = "Save an app's APKs to Download",
            description = "Copies all of an installed app's APK files (base and splits) to the phone's " +
                "Download/Apkforge/<app>-<version> folder, so the user can share them. Returns where they went.",
            readOnly = false,
            inputSchema = schema { string("package", "The app's package name, from list_apps", required = true) },
        ) { args ->
            if (Build.VERSION.SDK_INT < 29) return@AgentTool ToolResult.error("Saving to Download needs Android 10 or later.")
            val pkg = args.optString("package").trim()
            val app = withContext(Dispatchers.IO) { find(pkg) }
                ?: return@AgentTool ToolResult.error("No app with package '$pkg' is visible to Apkforge. Use list_apps to find it.")
            val files = withContext(Dispatchers.IO) { ApkParts.filesOf(app, ::sizeOf) }
            if (files.isEmpty()) return@AgentTool ToolResult.error("Android doesn't let Apkforge read ${app.label}'s APK files.")
            val folder = "${Environment.DIRECTORY_DOWNLOADS}/Apkforge/${ApkParts.folderName(app.label, app.versionName)}/"
            val saved = JSONArray()
            try {
                readLock.withLock {
                    withContext(Dispatchers.IO) {
                        val resolver = contentResolver
                        files.forEach { f ->
                            val values = ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                                put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                                put(MediaStore.MediaColumns.IS_PENDING, 1)
                            }
                            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                ?: throw IllegalStateException("insert")
                            try {
                                resolver.openOutputStream(uri)!!.use { out -> File(f.path).inputStream().use { it.copyTo(out, 1 shl 16) } }
                                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                            } catch (e: Exception) {
                                resolver.delete(uri, null, null)
                                throw e
                            }
                            saved.put(JSONObject().put("file", folder + f.name).put("size_bytes", f.size))
                        }
                    }
                }
            } catch (e: Exception) {
                log("agent_save_apk_failed", "error" to e.javaClass.simpleName)
                return@AgentTool ToolResult.error("Couldn't save ${app.label}'s APKs (${e.javaClass.simpleName}). ${saved.length()} of ${files.size} were saved.")
            }
            log("agent_save_apk", "files" to files.size)
            ToolResult.json(
                JSONObject()
                    .put("saved", true)
                    .put("name", app.label)
                    .put("package", app.packageName)
                    .put("version", app.versionName ?: JSONObject.NULL)
                    .put("folder", folder)
                    .put("files", saved),
            )
        }

    private companion object {
        /** One big read at a time: each piece is held in memory as text until the agent app has it. */
        val readLock = Mutex()
    }
}
