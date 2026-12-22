package com.amandhakar.apkforge.agent

import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.amandhakar.apkforge.core.InstalledApp
import com.amandhakar.apkforge.core.InstalledApps
import com.amandhakar.apkforge.core.ManifestResult
import com.amandhakar.apkforge.core.ResourceResult
import com.amandhakar.apkforge.core.ResourceTable
import com.amandhakar.apkforge.inspect.ArscReader
import com.amandhakar.apkforge.inspect.AxmlDecoder
import com.amandhakar.apkforge.code.SmaliService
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
import java.security.MessageDigest

/**
 * Apkforge's tools for AI agents (Agent Tools SDK). Off until the user turns on Settings > AI agents, and each agent
 * app must be allowed once. Every tool but save_apk only reads: the user's installed apps, their APK files and what
 * is inside them. save_apk only adds files to Download that the user can delete, so no tool asks on the phone.
 */
class ApkforgeAgentTools : AgentToolService() {

    override fun isEnabled(): Boolean = AgentPrefs(this).enabled

    override fun instructions(): String =
        "Apkforge reads the apps installed on this phone and what is inside their APK files. Android lets Apkforge " +
            "see only apps with a launcher icon. Start with list_apps to find the package. app_overview gives the " +
            "version, SDK levels, signing certificate and permissions; manifest the decoded AndroidManifest.xml. " +
            "list_files and read_file look inside an APK; list_classes and search_strings look at its code, and " +
            "decompile_class shows one class's code as smali (outline first for a big class, or one method). " +
            "get_apk hands over a whole APK file in chunks: call it with offset 0, then each next_offset until done " +
            "is true, join the chunks in order and check the joined file against sha256. Split apps have a base.apk " +
            "plus split APKs (list_apps and get_apk list them); ask for one by its name with split. Long answers " +
            "come in pages: ask again with next_offset. save_apk copies an app's APK files to the phone's " +
            "Download/Apkforge folder for the user."

    override fun tools(): List<AgentTool> =
        listOf(listApps, appOverview, manifest, listFiles, readFile, getApk, listClasses, searchStrings, decompileClass, saveApk)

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

    private fun installerOf(pkg: String): String? = try {
        if (Build.VERSION.SDK_INT >= 30) packageManager.getInstallSourceInfo(pkg).installingPackageName
        else @Suppress("DEPRECATION") packageManager.getInstallerPackageName(pkg)
    } catch (_: Exception) {
        null
    }

    private fun filesJson(files: List<ApkFile>) = JSONArray().apply {
        files.forEach { put(JSONObject().put("name", it.name).put("size_bytes", it.size)) }
    }

    /** An installed app and its readable APK files. */
    private class Target(val app: InstalledApp, val files: List<ApkFile>)

    /** The app named by args.package, or the error to send back. */
    private suspend fun target(args: JSONObject): Pair<Target?, ToolResult?> {
        val pkg = args.optString("package").trim()
        if (pkg.isEmpty()) return null to ToolResult.error("Give the app's package name, from list_apps.")
        val app = withContext(Dispatchers.IO) { find(pkg) }
            ?: return null to ToolResult.error(
                "No app with package '$pkg' is visible to Apkforge. Use list_apps to find it; " +
                    "Apkforge sees only apps with a launcher icon.",
            )
        val files = withContext(Dispatchers.IO) { ApkParts.filesOf(app, ::sizeOf) }
        if (files.isEmpty()) return null to ToolResult.error("Android doesn't let Apkforge read ${app.label}'s APK files.")
        return Target(app, files) to null
    }

    /** The APK file named by args.split (or args.file), base.apk when neither is given. */
    private fun pickFile(t: Target, args: JSONObject): Pair<ApkFile?, ToolResult?> {
        val wanted = args.optString("split").trim().ifEmpty { args.optString("file").trim() }
        val f = ApkParts.pick(t.files, wanted)
            ?: return null to ToolResult.error(
                "${t.app.label} has no readable APK file named '$wanted'. Its files: ${t.files.joinToString { it.name }}.",
            )
        return f to null
    }

    /** Changes whenever the app is updated, so cached readings of an older version are never used. */
    private fun appKey(t: Target) =
        t.app.packageName + "|" + t.app.versionCode + "|" + t.files.joinToString { "${it.name}:${it.size}:${File(it.path).lastModified()}" }

    private fun appJson(t: Target) = JSONObject()
        .put("name", t.app.label)
        .put("package", t.app.packageName)
        .put("version", t.app.versionName ?: JSONObject.NULL)
        .put("version_code", t.app.versionCode)

    /**
     * [build] makes the reply for a page of [length]. Escaping can make JSON longer than its content, so the page
     * shrinks until the reply fits in one piece of the bridge's 100,000 characters.
     */
    private fun fitted(length: Int, build: (Int) -> JSONObject): JSONObject {
        var len = length.coerceAtLeast(1)
        while (true) {
            val reply = build(len)
            val chars = reply.toString().length
            if (chars <= ApkContents.REPLY_CHARS || len <= 1) return reply
            len = maxOf(1, (len.toLong() * (ApkContents.REPLY_CHARS - 2_000) / chars).toInt())
        }
    }

    // ---------------------------------------------------------------- list_apps

    private val listApps =
        AgentTool(
            name = "list_apps",
            title = "List installed apps",
            description = "Apps installed on the phone that have a launcher icon: name, package, version, which app " +
                "installed them (like com.android.vending for Google Play), the size of their APK files and the " +
                "names of their split APKs. Search by name or package.",
            inputSchema = schema {
                string("query", "Part of the app's name or package, like \"titan\". Leave out to list all.")
                boolean("include_system", "Also list system apps (default false)")
                integer("limit", "Most apps to return (default 50)", min = 1, max = 300)
            },
        ) { args ->
            val all = withContext(Dispatchers.IO) { apps() }
            val matches = InstalledApps.filter(all, args.optString("query"), args.optBoolean("include_system", false))
            val page = matches.take(args.optInt("limit", 50).coerceIn(1, 300))
            val list = JSONArray()
            var shown = 0
            withContext(Dispatchers.IO) {
                var chars = 200
                for (app in page) {
                    val files = ApkParts.filesOf(app, ::sizeOf)
                    val o = JSONObject()
                        .put("name", app.label)
                        .put("package", app.packageName)
                        .put("version", app.versionName ?: JSONObject.NULL)
                        .put("version_code", app.versionCode)
                        .put("installer", installerOf(app.packageName) ?: JSONObject.NULL)
                        .put("size_bytes", files.sumOf { it.size })
                        .put("base_readable", files.any { it.name == ApkParts.BASE })
                        .put("splits", JSONArray(files.filter { it.name != ApkParts.BASE }.map { it.name }))
                        .put("system", app.isSystem)
                    chars += o.toString().length + 1
                    if (chars > ApkContents.REPLY_CHARS) break
                    list.put(o)
                    shown++
                }
            }
            log("agent_list_apps", "count" to shown)
            val reply = JSONObject().put("total", matches.size).put("apps", list)
            if (shown < matches.size) reply.put("note", "Showing $shown of ${matches.size}. Narrow it with query.")
            ToolResult.json(reply)
        }

    // ---------------------------------------------------------------- app_overview

    private fun packageInfo(pkg: String): PackageInfo? = try {
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        if (Build.VERSION.SDK_INT >= 33) packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        else @Suppress("DEPRECATION") packageManager.getPackageInfo(pkg, flags)
    } catch (_: Exception) {
        null
    }

    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): List<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val si = info.signingInfo
            when {
                si == null -> null
                si.hasMultipleSigners() -> si.apkContentsSigners
                else -> si.signingCertificateHistory
            }
        } else {
            info.signatures
        }
        return sigs?.map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.orEmpty()
    }

    private val appOverview =
        AgentTool(
            name = "app_overview",
            title = "App overview",
            description = "One installed app at a glance: version, min and target SDK, signing certificate SHA-256, " +
                "installer, install and update times, its APK files, how many activities, services, receivers and " +
                "providers it declares, and the permissions it asks for (with whether each is granted).",
            inputSchema = schema { string("package", "The app's package name, from list_apps", required = true) },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val info = withContext(Dispatchers.IO) { packageInfo(t.app.packageName) }
                ?: return@AgentTool ToolResult.error("Android didn't give Apkforge the details of ${t.app.label}.")
            val ai = info.applicationInfo
            val perms = JSONArray()
            val names = info.requestedPermissions.orEmpty()
            val flags = info.requestedPermissionsFlags
            names.forEachIndexed { i, p ->
                val granted = flags != null && i < flags.size && flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
                perms.put(JSONObject().put("name", p).put("granted", granted))
            }
            val reply = appJson(t)
                .put("min_sdk", ai?.minSdkVersion ?: JSONObject.NULL)
                .put("target_sdk", ai?.targetSdkVersion ?: JSONObject.NULL)
                .put("signing_cert_sha256", JSONArray(certificates(info)))
                .put("installer", installerOf(t.app.packageName) ?: JSONObject.NULL)
                .put("first_install_time", info.firstInstallTime)
                .put("last_update_time", info.lastUpdateTime)
                .put("system", t.app.isSystem)
                .put("debuggable", ai != null && ai.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
                .put("files", filesJson(t.files))
                .put("activities", info.activities?.size ?: 0)
                .put("services", info.services?.size ?: 0)
                .put("receivers", info.receivers?.size ?: 0)
                .put("providers", info.providers?.size ?: 0)
                .put("permissions", perms)
            log("agent_app_overview", "permissions" to names.size)
            ToolResult.json(reply)
        }

    // ---------------------------------------------------------------- manifest, list_files, read_file

    /** The last app's resource table, so resource ids in XML can be shown by name without reading it every page. */
    private var tableCache: Pair<String, ResourceTable?>? = null

    private fun tableOf(t: Target): ResourceTable? {
        val key = appKey(t)
        synchronized(this) { tableCache?.takeIf { it.first == key }?.let { return it.second } }
        val base = t.files.firstOrNull { it.name == ApkParts.BASE } ?: return null
        val table = (ArscReader().read(File(base.path)) as? ResourceResult.Ok)?.table
        synchronized(this) { tableCache = key to table }
        return table
    }

    private fun decoder(t: Target): AxmlDecoder {
        val table = tableOf(t)
        return AxmlDecoder(resolver = table?.let { tb -> { id: Int -> tb.nameOf(id) } })
    }

    private var manifestCache: Pair<String, String>? = null

    private fun manifestText(t: Target, file: ApkFile): String? {
        val key = appKey(t) + "|" + file.name
        synchronized(this) { manifestCache?.takeIf { it.first == key }?.let { return it.second } }
        return when (val r = decoder(t).decode(File(file.path))) {
            is ManifestResult.Ok -> r.xml.also { synchronized(this) { manifestCache = key to it } }
            is ManifestResult.Failed -> null
        }
    }

    private val manifest =
        AgentTool(
            name = "manifest",
            title = "App manifest",
            description = "An installed app's AndroidManifest.xml, decoded to readable XML (resource references shown " +
                "by name where Apkforge can). Long manifests come in pages: ask again with offset = next_offset.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("split", "Which APK file: base.apk (default) or a split's name")
                integer("offset", "Character to start from (default 0)", min = 0)
                integer("length", "Most characters to return (default and most ${ApkContents.TEXT_PAGE_CHARS})", min = 1000)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val (file, err2) = pickFile(t, args)
            if (file == null) return@AgentTool err2!!
            val xml = try {
                withContext(Dispatchers.IO) { manifestText(t, file) }
            } catch (e: Exception) {
                null
            } ?: run {
                log("agent_manifest_failed")
                return@AgentTool ToolResult.error("Apkforge couldn't decode the manifest of ${file.name}.")
            }
            val offset = args.optInt("offset", 0)
            val reply = fitted(if (args.has("length")) args.optInt("length") else ApkContents.TEXT_PAGE_CHARS) { len ->
                val page = ApkContents.textPage(xml, offset, len)
                appJson(t).put("file", file.name)
                    .put("offset", page.offset).put("length", page.content.length).put("total_chars", page.total)
                    .put("next_offset", page.nextOffset ?: JSONObject.NULL).put("done", page.nextOffset == null)
                    .put("xml", page.content)
            }
            log("agent_manifest", "chars" to xml.length)
            ToolResult.json(reply)
        }

    private var entriesCache: Pair<String, List<ApkContents.Entry>>? = null

    private fun entriesOf(t: Target, file: ApkFile): List<ApkContents.Entry> {
        val key = appKey(t) + "|" + file.name
        synchronized(this) { entriesCache?.takeIf { it.first == key }?.let { return it.second } }
        return ApkContents.entries(File(file.path)).also { synchronized(this) { entriesCache = key to it } }
    }

    private val listFiles =
        AgentTool(
            name = "list_files",
            title = "List files inside an APK",
            description = "The files inside one of an app's APK files (base.apk by default, or a split), one folder at " +
                "a time: the files directly in path with their sizes, and its subfolders with how many files they " +
                "hold. recursive lists every file under path. Long lists come in pages: ask again with next_offset.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("split", "Which APK file: base.apk (default) or a split's name")
                string("path", "Folder inside the APK, like \"res/layout\" or \"assets\" (default: the top)")
                boolean("recursive", "List every file under path, not just its own (default false)")
                integer("offset", "Skip this many files (default 0)", min = 0)
                integer("limit", "Most files to return (default 500)", min = 1, max = 5000)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val (file, err2) = pickFile(t, args)
            if (file == null) return@AgentTool err2!!
            val all = try {
                withContext(Dispatchers.IO) { entriesOf(t, file) }
            } catch (e: Exception) {
                return@AgentTool ToolResult.error("Couldn't read the files inside ${file.name}: ${e.javaClass.simpleName}.")
            }
            val listing = ApkContents.list(all, args.optString("path"), args.optBoolean("recursive", false))
            val offset = args.optInt("offset", 0).coerceAtLeast(0)
            val limit = args.optInt("limit", 500).coerceIn(1, 5000)
            val folders = JSONArray()
            var chars = 500
            if (offset == 0) {
                for (f in listing.folders) {
                    if (chars > ApkContents.REPLY_CHARS / 3) break
                    val o = JSONObject().put("path", f.path).put("files", f.files).put("size_bytes", f.size)
                    chars += o.toString().length + 1
                    folders.put(o)
                }
            }
            val files = JSONArray()
            var shown = 0
            for (e in listing.files.drop(offset).take(limit)) {
                val o = JSONObject().put("name", e.name).put("size_bytes", e.size).put("compressed_bytes", e.compressedSize)
                chars += o.toString().length + 1
                if (chars > ApkContents.REPLY_CHARS && shown > 0) break
                files.put(o)
                shown++
            }
            val next = (offset + shown).takeIf { it < listing.files.size }
            log("agent_list_files", "files" to shown)
            val reply = appJson(t).put("file", file.name).put("path", listing.path)
                .put("files_here", listing.files.size).put("files_under_path", listing.totalFiles)
                .put("offset", offset).put("next_offset", next ?: JSONObject.NULL).put("done", next == null)
                .put("folders", folders).put("files", files)
            if (folders.length() < listing.folders.size && offset == 0) {
                reply.put("note", "Showing ${folders.length()} of ${listing.folders.size} folders. Ask for a deeper path.")
            }
            ToolResult.json(reply)
        }

    private val readFile =
        AgentTool(
            name = "read_file",
            title = "Read a file inside an APK",
            description = "One file from inside an app's APK file, by its path from list_files. Text files and compiled " +
                "Android XML (layouts, the manifest...) come as readable text; other files as base64. A file comes " +
                "in pages small enough for any agent app: ask again with offset = next_offset until done is true. " +
                "offset and length count characters for text and bytes of the file for base64. sha256 and size_bytes " +
                "are always of the whole file's own bytes, so joined base64 pages can be checked.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("path", "The file's path inside the APK, like \"res/layout/main.xml\" or \"classes.dex\"", required = true)
                string("split", "Which APK file: base.apk (default) or a split's name")
                string("as", "auto (default: text when it is text or compiled XML, else base64), text or base64")
                integer("offset", "Where to start (default 0)", min = 0)
                integer(
                    "length",
                    "Most characters (text, at most ${ApkContents.TEXT_PAGE_CHARS}) or bytes (base64, at most ${ApkContents.BASE64_PAGE_BYTES})",
                    min = 1,
                )
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val (file, err2) = pickFile(t, args)
            if (file == null) return@AgentTool err2!!
            val path = args.optString("path").trim().removePrefix("/")
            val offset = args.optLong("offset", 0)
            val requested = if (args.has("length")) args.optInt("length") else null
            val encoding = args.optString("as")
            val reply = try {
                readLock.withLock {
                    withContext(Dispatchers.IO) {
                        val dec = lazy { decoder(t) }
                        val decodeXml = { b: ByteArray -> try { dec.value.decode(b) } catch (_: Exception) { null } }
                        val first = ApkContents.read(File(file.path), path, offset, requested, encoding, decodeXml)
                        fitted(first.length) { len ->
                            val p = if (len == first.length) first
                            else ApkContents.read(File(file.path), path, offset, len, encoding, decodeXml)
                            appJson(t).put("file", file.name).put("path", p.name)
                                .put("kind", p.kind).put("size_bytes", p.sizeBytes).put("sha256", p.sha256)
                                .put("encoding", p.encoding.name.lowercase())
                                .put("offset", p.offset).put("length", p.length).put("total", p.total)
                                .put("next_offset", p.nextOffset ?: JSONObject.NULL).put("done", p.nextOffset == null)
                                .put("content", p.content)
                        }
                    }
                }
            } catch (e: ApkContents.ReadException) {
                return@AgentTool ToolResult.error(e.message ?: "Couldn't read $path.")
            } catch (e: Exception) {
                log("agent_read_file_failed", "error" to e.javaClass.simpleName)
                return@AgentTool ToolResult.error("Couldn't read $path in ${file.name}: ${e.javaClass.simpleName}.")
            }
            log("agent_read_file")
            ToolResult.json(reply)
        }

    // ---------------------------------------------------------------- get_apk

    private val getApk =
        AgentTool(
            name = "get_apk",
            title = "Get an app's APK",
            description = "One APK file of an installed app (base.apk by default, or a split by its name), as a file " +
                "in chunks. Call with offset 0, then with each next_offset until done is true; join the chunks in " +
                "order and check the joined file against sha256 and file_size. Chunks are 2 MB by default and at " +
                "most 8 MB (much smaller for older agent apps). Also lists all of the app's APK files.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("split", "Which APK file: base.apk (default) or a split's name from files[]")
                integer("offset", "Byte to start from (default 0)", min = 0)
                integer("length", "Bytes in this chunk (default 2 MB, most 8 MB)", min = 65_536)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val (apk, err2) = pickFile(t, args)
            if (apk == null) return@AgentTool err2!!
            val limit = AgentTools.resultLimitBytes()
            val chunk = ApkParts.chunkSize(limit, if (args.has("length")) args.optInt("length") else null)
            val offset = args.optLong("offset", 0)
            if (offset < 0 || (offset > 0 && offset >= apk.size)) {
                return@AgentTool ToolResult.error("offset $offset is past the end: ${apk.name} is ${apk.size} bytes.")
            }
            val result = try {
                readLock.withLock {
                    withContext(Dispatchers.IO) {
                        val file = File(apk.path)
                        val bytes = ApkParts.readRange(file, offset, chunk)
                        val sha = ApkParts.sha256(file)
                        val next = (offset + bytes.size).takeIf { it < apk.size }
                        val data = appJson(t)
                            .put("file", apk.name)
                            .put("file_size", apk.size)
                            .put("sha256", sha)
                            .put("offset", offset)
                            .put("length", bytes.size)
                            .put("next_offset", next ?: JSONObject.NULL)
                            .put("done", next == null)
                            .put("chunks", ApkParts.chunkCount(apk.size, chunk))
                            .put("files", filesJson(t.files))
                        if (limit < ApkParts.MAX_CHUNK_BYTES) {
                            data.put("note", "This agent app takes only small replies, so chunks are small. Agent Bridge 0.14.0 or later takes up to 8 MB.")
                        }
                        val whole = offset == 0L && next == null
                        val mime = if (whole) "application/vnd.android.package-archive" else "application/octet-stream"
                        val uri = "apkforge://apk/${t.app.packageName}/${apk.name}" + if (whole) "" else "?offset=$offset&length=${bytes.size}"
                        ToolResult.withFiles(data, listOf(ToolResult.File(bytes, mime, uri)), maxBytes = limit)
                    }
                }
            } catch (e: Exception) {
                log("agent_get_apk_failed", "error" to e.javaClass.simpleName)
                return@AgentTool ToolResult.error("Couldn't read ${apk.name} of ${t.app.label}: ${e.javaClass.simpleName}.")
            }
            log("agent_get_apk", "chunk" to chunk)
            result
        }

    // ---------------------------------------------------------------- list_classes, search_strings

    /** The last app's code index: reading every dex file again for each page would be slow. */
    private var indexCache: Pair<String, DexIndex.Index>? = null
    private val indexLock = Mutex()

    private suspend fun indexOf(t: Target): DexIndex.Index = indexLock.withLock {
        val key = appKey(t)
        indexCache?.takeIf { it.first == key }?.second ?: withContext(Dispatchers.IO) {
            DexIndex.index(t.files.map { it.name to File(it.path) }, { bytes, where -> DexConstants.constantsOf(bytes, where) })
        }.also { indexCache = key to it }
    }

    private val listClasses =
        AgentTool(
            name = "list_classes",
            title = "List an app's classes",
            description = "Class names (like com.example.MainActivity) defined in an app's code, across every " +
                "classes*.dex of its base and split APKs, sorted, with the dex file each is in. prefix narrows it to " +
                "a package; packages[] then counts the classes in each package one level down, for browsing. Long " +
                "lists come in pages: ask again with next_offset.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("prefix", "Only classes whose name starts with this, like \"com.titan.\"")
                integer("offset", "Skip this many classes (default 0)", min = 0)
                integer("limit", "Most classes to return (default 500)", min = 1, max = 3000)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val index = try {
                indexOf(t)
            } catch (e: Exception) {
                return@AgentTool ToolResult.error("Couldn't read ${t.app.label}'s code: ${e.javaClass.simpleName}.")
            }
            val prefix = args.optString("prefix").trim()
            val matches = if (prefix.isEmpty()) index.classes else index.classes.filter { it.name.startsWith(prefix) }
            val offset = args.optInt("offset", 0).coerceAtLeast(0)
            val limit = args.optInt("limit", 500).coerceIn(1, 3000)
            val packages = JSONArray()
            var chars = 1000
            if (offset == 0) {
                for ((p, n) in ClassPackages.oneLevelDown(matches.map { it.name }, prefix)) {
                    if (chars > ApkContents.REPLY_CHARS / 3) break
                    val o = JSONObject().put("package", p).put("classes", n)
                    chars += o.toString().length + 1
                    packages.put(o)
                }
            }
            val classes = JSONArray()
            var shown = 0
            for (c in matches.drop(offset).take(limit)) {
                val o = JSONObject().put("name", c.name).put("dex", c.dex)
                chars += o.toString().length + 1
                if (chars > ApkContents.REPLY_CHARS && shown > 0) break
                classes.put(o)
                shown++
            }
            val next = (offset + shown).takeIf { it < matches.size }
            log("agent_list_classes", "classes" to shown)
            val reply = appJson(t).put("total", matches.size).put("offset", offset)
                .put("next_offset", next ?: JSONObject.NULL).put("done", next == null)
                .put("dex_files", JSONArray(index.dexFiles))
                .put("packages", packages).put("classes", classes)
            if (index.skipped.isNotEmpty()) reply.put("skipped", JSONArray(index.skipped))
            ToolResult.json(reply)
        }

    private val searchStrings =
        AgentTool(
            name = "search_strings",
            title = "Search an app's string constants",
            description = "String constants in an app's code (every const-string in its methods and every static " +
                "String field's value, across all its dex files) that contain query: for example URLs, API paths, " +
                "Bluetooth UUIDs or command names. Each distinct value comes once, with how many places use it and " +
                "the first few of them. The first search of an app reads all its code and can take a while. Long " +
                "lists come in pages: ask again with next_offset.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("query", "Text to look for, like \"http\" or \"0000fff0\"", required = true)
                boolean("case_sensitive", "Match case exactly (default false)")
                integer("offset", "Skip this many matches (default 0)", min = 0)
                integer("limit", "Most matches to return (default 200)", min = 1, max = 2000)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val query = args.optString("query")
            if (query.isEmpty()) return@AgentTool ToolResult.error("Give some text to look for in query.")
            val ignoreCase = !args.optBoolean("case_sensitive", false)
            val found = try {
                val index = indexOf(t)
                withContext(Dispatchers.IO) { index.constants() }
            } catch (e: Exception) {
                return@AgentTool ToolResult.error("Couldn't read ${t.app.label}'s code: ${e.javaClass.simpleName}.")
            }
            val matches = found.filter { it.value.contains(query, ignoreCase) }
            val offset = args.optInt("offset", 0).coerceAtLeast(0)
            val limit = args.optInt("limit", 200).coerceIn(1, 2000)
            val list = JSONArray()
            var chars = 600
            var shown = 0
            for (m in matches.drop(offset).take(limit)) {
                val o = JSONObject()
                    .put("value", if (m.value.length > 500) m.value.take(500) else m.value)
                    .put("length", m.value.length)
                    .put("uses", m.uses)
                    .put("used_in", JSONArray(m.usedIn))
                    .put("dex", m.dex)
                chars += o.toString().length + 1
                if (chars > ApkContents.REPLY_CHARS && shown > 0) break
                list.put(o)
                shown++
            }
            val next = (offset + shown).takeIf { it < matches.size }
            log("agent_search_strings", "matches" to matches.size)
            ToolResult.json(
                appJson(t).put("query", query).put("total", matches.size).put("constants_in_app", found.size)
                    .put("offset", offset).put("next_offset", next ?: JSONObject.NULL).put("done", next == null)
                    .put("matches", list),
            )
        }

    // ---------------------------------------------------------------- decompile_class

    /**
     * Reads smali (it keeps the last dex file it opened, up to 64 MB) and the last class's text, so asking for the
     * next page or another class in the same dex file is quick. Both are let go two minutes after the last call.
     */
    private var smali: SmaliService? = null
    private var codeCache: Pair<String, ClassCode.Result>? = null
    private val codeLock = Mutex()
    private val idle = Handler(Looper.getMainLooper())
    private val forgetCode = Runnable { synchronized(this@ApkforgeAgentTools) { smali = null; codeCache = null } }

    private fun keepCodeFor2Minutes() {
        idle.removeCallbacks(forgetCode)
        idle.postDelayed(forgetCode, 120_000)
    }

    private val decompileClass =
        AgentTool(
            name = "decompile_class",
            title = "Read a class's code",
            description = "One class of an app's code as smali (Dalvik assembly, with .line numbers where the app " +
                "kept them), found across every dex file of its base and split APKs. class is the full name, like " +
                "com.example.ble.BleManager or com.example.Foo\$Inner (list_classes gives them). For a big class " +
                "start with outline (fields and method signatures only), then ask for one method by name (every " +
                "overload) or by signature like send([B)V. include_inner adds its inner classes and lambdas " +
                "(Foo\$1, Foo\$Bar...). Long code comes in pages: ask again with offset = next_offset until done is true.",
            inputSchema = schema {
                string("package", "The app's package name, from list_apps", required = true)
                string("class", "The class's full name, like \"com.example.ble.BleManager\"", required = true)
                string("method", "Only this method: its name (all overloads) or the start of its signature, like \"send(\"")
                boolean("outline", "Only the class line, fields and method signatures, no code (default false)")
                boolean("include_inner", "Also show its inner classes and lambdas, up to ${ClassCode.MAX_INNER} (default false)")
                integer("offset", "Character to start from (default 0)", min = 0)
                integer("length", "Most characters to return (default and most ${ApkContents.TEXT_PAGE_CHARS})", min = 1000)
            },
        ) { args ->
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val className = args.optString("class").trim()
            if (className.isEmpty()) return@AgentTool ToolResult.error("Give the class's full name in class, from list_classes.")
            val method = args.optString("method").trim()
            val outline = args.optBoolean("outline", false)
            val withInner = args.optBoolean("include_inner", false)
            val index = try {
                indexOf(t)
            } catch (e: Exception) {
                return@AgentTool ToolResult.error("Couldn't read ${t.app.label}'s code: ${e.javaClass.simpleName}.")
            }
            val key = listOf(appKey(t), ClassCode.normalize(className), method, outline, withInner).joinToString("|")
            val result = try {
                codeLock.withLock {
                    withContext(Dispatchers.IO) {
                        synchronized(this@ApkforgeAgentTools) { codeCache?.takeIf { it.first == key }?.second }
                            ?: run {
                                val reader = synchronized(this@ApkforgeAgentTools) { smali ?: SmaliService().also { smali = it } }
                                val apks = t.files.associate { it.name to File(it.path) }
                                ClassCode.read(index, apks, className, method.ifEmpty { null }, withInner, outline, reader)
                                    .also { r -> synchronized(this@ApkforgeAgentTools) { codeCache = key to r } }
                            }
                    }
                }
            } catch (e: ClassCode.NotFound) {
                val hint = if (e.similar.isEmpty()) "Use list_classes or search_strings to find it."
                else "Similar names: ${e.similar.joinToString()}."
                return@AgentTool ToolResult.error("${t.app.label} has no class named '${ClassCode.normalize(className)}'. $hint")
            } catch (e: ClassCode.NoSuchMethod) {
                val shown = e.methods.take(60)
                return@AgentTool ToolResult.error(
                    "No method '$method' in ${ClassCode.normalize(className)}. Its methods: ${shown.joinToString()}" +
                        if (e.methods.size > shown.size) " and ${e.methods.size - shown.size} more." else ".",
                )
            } catch (e: OutOfMemoryError) {
                synchronized(this@ApkforgeAgentTools) { smali = null; codeCache = null }
                log("agent_decompile_failed", "error" to "OutOfMemoryError")
                return@AgentTool ToolResult.error("The phone ran out of memory reading that dex file. Try without include_inner.")
            } catch (e: Exception) {
                log("agent_decompile_failed", "error" to e.javaClass.simpleName)
                return@AgentTool ToolResult.error("Couldn't read ${ClassCode.normalize(className)}: ${e.message ?: e.javaClass.simpleName}.")
            } finally {
                keepCodeFor2Minutes()
            }
            val offset = args.optInt("offset", 0)
            val reply = fitted(if (args.has("length")) args.optInt("length") else ApkContents.TEXT_PAGE_CHARS) { len ->
                val page = ApkContents.textPage(result.code, offset, len)
                val o = appJson(t).put("class", result.name).put("dex", result.dex).put("language", "smali")
                    .put("view", if (outline) "outline" else if (method.isNotEmpty()) "method" else "class")
                    .put("offset", page.offset).put("length", page.content.length).put("total_chars", page.total)
                    .put("next_offset", page.nextOffset ?: JSONObject.NULL).put("done", page.nextOffset == null)
                if (page.offset == 0) {
                    o.put("method_count", result.methods.size)
                    if (result.matchedMethods != null) o.put("matched_methods", result.matchedMethods)
                    o.put("inner_classes", JSONArray(result.inner.take(50)))
                    if (result.inner.size > 50) o.put("inner_class_count", result.inner.size)
                    if (withInner && result.innerShown < result.inner.size) {
                        o.put("note", "Showing ${result.innerShown} of ${result.inner.size} inner classes. Ask for the others by name.")
                    }
                    if (result.problems.isNotEmpty()) o.put("unreadable", JSONArray(result.problems.take(20)))
                }
                o.put("code", page.content)
            }
            log("agent_decompile_class", "chars" to result.code.length)
            ToolResult.json(reply)
        }

    // ---------------------------------------------------------------- save_apk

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
            val (t, err) = target(args)
            if (t == null) return@AgentTool err!!
            val app = t.app
            val files = t.files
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
            ToolResult.json(appJson(t).put("saved", true).put("folder", folder).put("files", saved))
        }

    private companion object {
        /** One big read at a time: each chunk is held in memory until the agent app has it. */
        val readLock = Mutex()
    }
}
