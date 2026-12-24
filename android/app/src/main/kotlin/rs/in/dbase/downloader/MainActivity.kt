package rs.`in`.dbase.downloader

import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Size
import java.io.ByteArrayOutputStream
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : FlutterActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newCachedThreadPool()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val initLock = Any()
    private val downloadLock = Any()
    private val activeDownloadIds = mutableSetOf<String>()
    private val canceledDownloadIds = mutableSetOf<String>()

    private var downloaderEvents: EventChannel.EventSink? = null
    private var shareEvents: EventChannel.EventSink? = null
    private var initialSharedText: String? = null
    private var pendingFolderPick: MethodChannel.Result? = null

    @Volatile
    private var youtubeDlInitialized = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        initialSharedText = sharedTextFromIntent(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            DOWNLOADER_CHANNEL,
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "getInfo" -> {
                    val url = call.argument<String>("url")
                    val useCookies = call.argument<Boolean>("useCookies") ?: false
                    if (url.isNullOrBlank()) {
                        result.error("invalid_url", "URL is required.", null)
                    } else {
                        mediaExecutor.execute {
                            try {
                                ensureYoutubeDlInitialized()
                                val info = fetchMediaInfo(url, useCookies)
                                mainHandler.post { result.success(videoInfoToMap(info, url)) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "metadata_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "getPlaylistInfo" -> {
                    val url = call.argument<String>("url")
                    val useCookies = call.argument<Boolean>("useCookies") ?: false
                    if (url.isNullOrBlank()) {
                        result.error("invalid_url", "URL is required.", null)
                    } else {
                        mediaExecutor.execute {
                            try {
                                ensureYoutubeDlInitialized()
                                val playlist = fetchPlaylistInfo(url, useCookies)
                                mainHandler.post { result.success(playlist) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "metadata_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "startDownload" -> {
                    val id = call.argument<String>("id")
                    val url = call.argument<String>("url")
                    val formatId = call.argument<String>("formatId")
                    val outputKind = call.argument<String>("outputKind") ?: "original"
                    if (id.isNullOrBlank() || url.isNullOrBlank() || formatId.isNullOrBlank()) {
                        result.error(
                            "invalid_download_request",
                            "Download id, URL, and format id are required.",
                            null,
                        )
                    } else {
                        val tuning = DownloadTuning(
                            retries = call.argument<Int>("retries") ?: 10,
                            fragmentRetries = call.argument<Int>("fragmentRetries") ?: 10,
                            sleepRequestsSeconds =
                                call.argument<Number>("sleepRequestsSeconds")?.toDouble() ?: 0.0,
                            sleepIntervalSeconds =
                                call.argument<Int>("sleepIntervalSeconds") ?: 0,
                            maxSleepIntervalSeconds =
                                call.argument<Int>("maxSleepIntervalSeconds") ?: 0,
                        )
                        startDownload(id, url, formatId, outputKind, tuning)
                        result.success(null)
                    }
                }

                "renameOutput" -> {
                    val location = call.argument<String>("location")
                    val newName = call.argument<String>("newName")
                    if (location.isNullOrBlank() || newName.isNullOrBlank()) {
                        result.error(
                            "invalid_rename_request",
                            "Location and new name are required.",
                            null,
                        )
                    } else {
                        controlExecutor.execute {
                            try {
                                val renamed = renameOutputFile(location, newName)
                                mainHandler.post {
                                    result.success(
                                        mapOf(
                                            "location" to renamed.first,
                                            "displayName" to renamed.second,
                                        ),
                                    )
                                }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "rename_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "deleteOutput" -> {
                    val location = call.argument<String>("location")
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Location is required.", null)
                    } else {
                        controlExecutor.execute {
                            try {
                                val deleted = deleteOutputFile(location)
                                mainHandler.post { result.success(deleted) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "delete_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "getOutputThumbnail" -> {
                    val location = call.argument<String>("location")
                    val size = call.argument<Int>("size") ?: 256
                    if (location.isNullOrBlank()) {
                        result.success(null)
                    } else {
                        controlExecutor.execute {
                            val bytes = outputThumbnail(location, size)
                            mainHandler.post { result.success(bytes) }
                        }
                    }
                }

                "readOutputBytes" -> {
                    val location = call.argument<String>("location")
                    val maxBytes = call.argument<Number>("maxBytes")?.toLong()
                        ?: (80L * 1024 * 1024)
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Output location is required.", null)
                    } else {
                        controlExecutor.execute {
                            try {
                                val bytes = readOutputBytes(location, maxBytes)
                                mainHandler.post { result.success(bytes) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "read_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "writeOutputBytes" -> {
                    val location = call.argument<String>("location")
                    val bytes = call.argument<ByteArray>("bytes")
                    if (location.isNullOrBlank() || bytes == null) {
                        result.error("invalid_write_request", "Location and bytes are required.", null)
                    } else {
                        controlExecutor.execute {
                            try {
                                writeOutputBytes(location, bytes)
                                mainHandler.post { result.success(null) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "write_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "prepareOutputForEditing" -> {
                    val location = call.argument<String>("location")
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Output location is required.", null)
                    } else {
                        controlExecutor.execute {
                            try {
                                ensureYoutubeDlInitialized()
                                val editable = prepareOutputForEditing(location)
                                mainHandler.post { result.success(editable) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "prepare_edit_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "releaseEditableOutput" -> {
                    val previewLocation = call.argument<String>("previewLocation")
                    val temporaryPreview = call.argument<Boolean>("temporaryPreview") ?: false
                    controlExecutor.execute {
                        if (temporaryPreview && !previewLocation.isNullOrBlank()) {
                            runCatching { releaseEditableOutput(previewLocation) }
                        }
                        mainHandler.post { result.success(null) }
                    }
                }

                "getOutputWaveform" -> {
                    val location = call.argument<String>("location")
                    val width = call.argument<Int>("width") ?: 1200
                    val height = call.argument<Int>("height") ?: 220
                    if (location.isNullOrBlank()) {
                        result.success(null)
                    } else {
                        controlExecutor.execute {
                            try {
                                ensureYoutubeDlInitialized()
                                val bytes = outputWaveform(location, width, height)
                                mainHandler.post { result.success(bytes) }
                            } catch (_: Throwable) {
                                mainHandler.post { result.success(null) }
                            }
                        }
                    }
                }

                "trimOutput" -> {
                    val trimId = call.argument<String>("id") ?: ""
                    val location = call.argument<String>("location")
                    val startSeconds = call.argument<Number>("startSeconds")?.toDouble()
                    val endSeconds = call.argument<Number>("endSeconds")?.toDouble()
                    val outputBaseName = call.argument<String>("outputBaseName")
                    val outputKind = call.argument<String>("outputKind") ?: "original"
                    if (
                        location.isNullOrBlank() ||
                        startSeconds == null ||
                        endSeconds == null ||
                        outputBaseName.isNullOrBlank()
                    ) {
                        result.error(
                            "invalid_trim_request",
                            "Location, start, end, and output name are required.",
                            null,
                        )
                    } else {
                        mediaExecutor.execute {
                            try {
                                ensureYoutubeDlInitialized()
                                val trimmed = trimOutput(
                                    trimId,
                                    location,
                                    startSeconds,
                                    endSeconds,
                                    outputBaseName,
                                    outputKind,
                                )
                                mainHandler.post { result.success(trimmed) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "trim_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "setAsRingtone" -> {
                    val location = call.argument<String>("location")
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Output location is required.", null)
                    } else if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                        !Settings.System.canWrite(this)
                    ) {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:$packageName"),
                            ),
                        )
                        result.error(
                            "write_settings_required",
                            "Allow system settings access, then tap Set as ringtone again.",
                            null,
                        )
                    } else {
                        controlExecutor.execute {
                            try {
                                setAsRingtone(location)
                                mainHandler.post { result.success(null) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "ringtone_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "cancelDownload" -> {
                    val id = call.argument<String>("id")
                    if (id.isNullOrBlank()) {
                        result.error("invalid_download_id", "Download id is required.", null)
                    } else {
                        cancelDownload(id)
                        result.success(null)
                    }
                }

                "updateEngine" -> {
                    // Runs on the media executor so an engine update never
                    // overlaps a running yt-dlp process.
                    mediaExecutor.execute {
                        try {
                            ensureYoutubeDlInitialized()
                            val status = YoutubeDL.getInstance().updateYoutubeDL(
                                applicationContext,
                                YoutubeDL.UpdateChannel.STABLE,
                            )
                            val version = runCatching {
                                YoutubeDL.getInstance().version(applicationContext)
                            }.getOrNull()
                            mainHandler.post {
                                result.success(
                                    mapOf(
                                        "updated" to (status == YoutubeDL.UpdateStatus.DONE),
                                        "version" to version,
                                    ),
                                )
                            }
                        } catch (error: Throwable) {
                            mainHandler.post {
                                result.error(
                                    "engine_update_failed",
                                    sanitizeNativeError(error),
                                    null,
                                )
                            }
                        }
                    }
                }

                "getEngineVersion" -> {
                    controlExecutor.execute {
                        try {
                            ensureYoutubeDlInitialized()
                            val version = YoutubeDL.getInstance().version(applicationContext)
                            mainHandler.post { result.success(version) }
                        } catch (error: Throwable) {
                            mainHandler.post {
                                result.error(
                                    "engine_version_failed",
                                    sanitizeNativeError(error),
                                    null,
                                )
                            }
                        }
                    }
                }

                "getCookieStatus" -> result.success(
                    mapOf(
                        "configured" to CookieVault.isConfigured(applicationContext),
                        "expired" to CookieVault.isExpired(applicationContext),
                        "message" to if (CookieVault.isExpired(applicationContext)) {
                            "Cookies look expired or invalid; re-import cookies.txt."
                        } else {
                            null
                        },
                    ),
                )

                "importCookies" -> {
                    val content = call.argument<String>("content")
                    if (content.isNullOrBlank()) {
                        result.error(
                            "invalid_cookie_file",
                            "Cookie file content is required.",
                            null,
                        )
                    } else {
                        controlExecutor.execute {
                            try {
                                CookieVault.store(applicationContext, content)
                                mainHandler.post { result.success(null) }
                            } catch (error: Throwable) {
                                mainHandler.post {
                                    result.error(
                                        "cookie_import_failed",
                                        sanitizeNativeError(error),
                                        null,
                                    )
                                }
                            }
                        }
                    }
                }

                "openOutput" -> {
                    val location = call.argument<String>("location")
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Output location is required.", null)
                    } else {
                        try {
                            startActivity(outputIntent(Intent.ACTION_VIEW, location))
                            result.success(null)
                        } catch (error: Throwable) {
                            result.error("open_failed", outputActionError(error), null)
                        }
                    }
                }

                "shareOutput" -> {
                    val location = call.argument<String>("location")
                    if (location.isNullOrBlank()) {
                        result.error("invalid_location", "Output location is required.", null)
                    } else {
                        try {
                            startActivity(
                                Intent.createChooser(
                                    outputIntent(Intent.ACTION_SEND, location),
                                    "Share media",
                                ),
                            )
                            result.success(null)
                        } catch (error: Throwable) {
                            result.error("share_failed", outputActionError(error), null)
                        }
                    }
                }

                "pickOutputFolder" -> {
                    if (pendingFolderPick != null) {
                        result.error("busy", "Folder picker already open.", null)
                    } else {
                        pendingFolderPick = result
                        startActivityForResult(
                            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                            ),
                            FOLDER_PICK_REQUEST_CODE,
                        )
                    }
                }

                "getOutputFolder" -> result.success(
                    outputTreeUri()?.let(::folderDisplayName),
                )

                "clearOutputFolder" -> {
                    outputTreeUri()?.let { uri ->
                        runCatching {
                            contentResolver.releasePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                            )
                        }
                    }
                    settingsPrefs().edit().remove(OUTPUT_TREE_KEY).apply()
                    result.success(null)
                }

                "clearCookies" -> {
                    controlExecutor.execute {
                        runCatching { CookieVault.clear(applicationContext) }
                        mainHandler.post { result.success(null) }
                    }
                }

                else -> result.notImplemented()
            }
        }

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            DOWNLOADER_EVENTS_CHANNEL,
        ).setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    downloaderEvents = events
                }

                override fun onCancel(arguments: Any?) {
                    downloaderEvents = null
                }
            },
        )

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            SHARE_CHANNEL,
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "getInitialSharedText" -> {
                    val sharedText = initialSharedText
                    initialSharedText = null
                    result.success(sharedText)
                }

                else -> result.notImplemented()
            }
        }

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            SHARE_EVENTS_CHANNEL,
        ).setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    shareEvents = events
                }

                override fun onCancel(arguments: Any?) {
                    shareEvents = null
                }
            },
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FOLDER_PICK_REQUEST_CODE) {
            return
        }

        val pending = pendingFolderPick
        pendingFolderPick = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            pending?.success(null)
            return
        }

        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            settingsPrefs().edit().putString(OUTPUT_TREE_KEY, uri.toString()).apply()
            pending?.success(folderDisplayName(uri))
        } catch (error: Throwable) {
            pending?.error("folder_pick_failed", sanitizeNativeError(error), null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val sharedText = sharedTextFromIntent(intent) ?: return
        val sink = shareEvents
        if (sink == null) {
            initialSharedText = sharedText
        } else {
            sink.success(sharedText)
        }
    }

    override fun onDestroy() {
        val ids = synchronized(downloadLock) {
            activeDownloadIds.toList()
        }
        for (id in ids) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
        DownloadForegroundService.stop(applicationContext)
        mediaExecutor.shutdownNow()
        controlExecutor.shutdownNow()
        scheduler.shutdownNow()
        super.onDestroy()
    }

    private fun sharedTextFromIntent(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") {
            return null
        }

        return intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
    }

    private fun ensureYoutubeDlInitialized() {
        if (youtubeDlInitialized) {
            return
        }

        synchronized(initLock) {
            if (youtubeDlInitialized) {
                return
            }

            cleanStaleTempFiles()
            YoutubeDL.getInstance().init(applicationContext)
            FFmpeg.getInstance().init(applicationContext)
            fixFfmpegPageSizeLibs()
            youtubeDlInitialized = true
        }
    }

    /**
     * Removes temp files left behind by a crash or process kill. Runs before
     * the first yt-dlp task of the process, so no download can be active yet.
     */
    private fun cleanStaleTempFiles() {
        runCatching { File(cacheDir, "downloads").deleteRecursively() }
        runCatching { File(cacheDir, "cookies").deleteRecursively() }
        runCatching { File(cacheDir, "editing").deleteRecursively() }
    }

    private fun outputIntent(action: String, location: String): Intent {
        val uri = Uri.parse(location)
        require(uri.scheme == "content") {
            "Only media saved through the system storage can be opened here."
        }

        // A deleted or moved file leaves a dangling entry; probing first
        // gives a clear message instead of a broken player screen.
        val exists = runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        require(exists) {
            "This file no longer exists on the device - it was deleted or " +
                "moved. Remove this entry from history."
        }

        val mimeType = contentResolver.getType(uri) ?: "*/*"
        return Intent(action).apply {
            if (action == Intent.ACTION_SEND) {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
            } else {
                setDataAndType(uri, mimeType)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun outputActionError(error: Throwable): String {
        return when (error) {
            is android.content.ActivityNotFoundException ->
                "No app on this device can open this file type."
            is IllegalArgumentException -> error.message
                ?: "This item cannot be opened."
            else -> sanitizeNativeError(error)
        }
    }

    private fun settingsPrefs() =
        getSharedPreferences("downloader_settings", Context.MODE_PRIVATE)

    private fun outputTreeUri(): Uri? {
        val stored = settingsPrefs().getString(OUTPUT_TREE_KEY, null) ?: return null
        val uri = Uri.parse(stored)
        val stillGranted = contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
        if (!stillGranted) {
            settingsPrefs().edit().remove(OUTPUT_TREE_KEY).apply()
            return null
        }

        return uri
    }

    private fun folderDisplayName(uri: Uri): String {
        return uri.lastPathSegment ?: uri.toString()
    }

    private fun saveToDocumentTree(file: File, outputKind: String, tree: Uri): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree),
        )
        // createDocument de-duplicates names itself (appends " (1)").
        val target = DocumentsContract.createDocument(
            contentResolver,
            parent,
            mimeTypeFor(file, outputKind),
            displayNameFor(file, outputKind),
        ) ?: throw IllegalStateException("Could not create a file in the selected folder.")

        try {
            file.inputStream().use { input ->
                contentResolver.openOutputStream(target)?.use { output ->
                    input.copyTo(output)
                } ?: throw IllegalStateException("Could not write to the selected folder.")
            }
            return target
        } catch (error: Throwable) {
            runCatching { DocumentsContract.deleteDocument(contentResolver, target) }
            throw error
        }
    }

    /**
     * youtubedl-android 0.18.1 ships libwebp shared libraries built with 4 KB
     * page alignment, which the dynamic linker rejects on 16 KB page-size
     * devices ("program alignment (4096) cannot be smaller than system page
     * size (16384)"), so every FFmpeg invocation fails there. The app bundles
     * 16 KB-aligned libwebp builds in jniLibs and overwrites the extracted
     * copies after FFmpeg.init. Size comparison re-applies the fix whenever a
     * library update re-extracts the original files.
     */
    private fun fixFfmpegPageSizeLibs() {
        val nativeDir = File(applicationInfo.nativeLibraryDir)
        val ffmpegLibDir = File(
            applicationContext.noBackupFilesDir,
            "youtubedl-android/packages/ffmpeg/usr/lib",
        )
        if (!ffmpegLibDir.isDirectory) {
            return
        }

        for (name in PAGE_ALIGNED_FFMPEG_LIBS) {
            val source = File(nativeDir, name)
            val target = File(ffmpegLibDir, name)
            if (source.isFile && target.isFile && source.length() != target.length()) {
                runCatching { source.copyTo(target, overwrite = true) }
            }
        }
    }

    private fun fetchMediaInfo(url: String, useCookies: Boolean): VideoInfo {
        val processId = "info-${System.currentTimeMillis()}"
        // Warnings stay enabled: expired-cookie detection depends on the
        // "cookies are no longer valid" warning text in failure output.
        val request = YoutubeDLRequest(url)
            .addOption("--no-playlist")
            .addOption("--dump-json")

        val cookieFile = if (useCookies) {
            CookieVault.materialize(applicationContext, File(cacheDir, "cookies"))
        } else {
            null
        }
        cookieFile?.let { request.addOption("--cookies", it.absolutePath) }

        val timeout = scheduler.schedule(
            { YoutubeDL.getInstance().destroyProcessById(processId) },
            METADATA_TIMEOUT_SECONDS,
            TimeUnit.SECONDS,
        )

        return try {
            val response = YoutubeDL.getInstance().execute(request, processId, false, null)
            YoutubeDL.objectMapper.readValue(response.out, VideoInfo::class.java)
                ?: throw IllegalStateException("Unable to parse media information.")
        } catch (error: YoutubeDL.CanceledException) {
            throw IllegalStateException("Metadata extraction timed out.")
        } catch (error: Throwable) {
            if (cookieFile != null) {
                CookieVault.markExpiredIfAuthError(
                    applicationContext,
                    error.message ?: "",
                )
            }
            throw error
        } finally {
            timeout.cancel(false)
            cookieFile?.delete()
        }
    }

    private fun fetchPlaylistInfo(url: String, useCookies: Boolean): Map<String, Any?> {
        val processId = "playlist-${System.currentTimeMillis()}"
        val request = YoutubeDLRequest(url)
            .addOption("--flat-playlist")
            .addOption("--dump-single-json")

        val cookieFile = if (useCookies) {
            CookieVault.materialize(applicationContext, File(cacheDir, "cookies"))
        } else {
            null
        }
        cookieFile?.let { request.addOption("--cookies", it.absolutePath) }

        val timeout = scheduler.schedule(
            { YoutubeDL.getInstance().destroyProcessById(processId) },
            PLAYLIST_TIMEOUT_SECONDS,
            TimeUnit.SECONDS,
        )

        try {
            val response = YoutubeDL.getInstance().execute(request, processId, false, null)
            val root = YoutubeDL.objectMapper.readTree(response.out)
            val entries = root.path("entries").mapNotNull { entry ->
                val entryUrl = playlistEntryUrl(entry) ?: return@mapNotNull null
                mapOf(
                    "url" to entryUrl,
                    "title" to entry.path("title").asText(null),
                    "durationSeconds" to entry.path("duration").asLong(0)
                        .takeIf { it > 0 },
                    "uploader" to (
                        entry.path("uploader").asText(null)
                            ?: entry.path("channel").asText(null)
                        ),
                )
            }

            return mapOf(
                "url" to (root.path("webpage_url").asText(null) ?: url),
                "title" to (root.path("title").asText(null) ?: "Playlist"),
                "entries" to entries,
            )
        } catch (error: YoutubeDL.CanceledException) {
            throw IllegalStateException("Playlist extraction timed out.")
        } finally {
            timeout.cancel(false)
            cookieFile?.delete()
        }
    }

    private fun playlistEntryUrl(entry: com.fasterxml.jackson.databind.JsonNode): String? {
        val webpage = entry.path("webpage_url").asText(null)
        if (!webpage.isNullOrBlank() && webpage.startsWith("http")) {
            return webpage
        }

        val url = entry.path("url").asText(null)
        if (!url.isNullOrBlank() && url.startsWith("http")) {
            return url
        }

        val id = entry.path("id").asText(null) ?: url
        if (!id.isNullOrBlank()) {
            return when (entry.path("ie_key").asText("").lowercase()) {
                "youtube" -> "https://www.youtube.com/watch?v=$id"
                "dailymotion" -> "https://www.dailymotion.com/video/$id"
                "vimeo" -> "https://vimeo.com/$id"
                else -> null
            }
        }

        return null
    }

    private fun videoInfoToMap(info: VideoInfo, fallbackUrl: String): Map<String, Any?> {
        val formats = (info.formats ?: info.requestedFormats ?: arrayListOf())
            .mapNotNull(::videoFormatToMap)

        return mapOf(
            "url" to (info.webpageUrl ?: fallbackUrl),
            "title" to (info.fulltitle ?: info.title ?: "Untitled media"),
            "uploader" to info.uploader,
            "thumbnailUrl" to info.thumbnail,
            "durationSeconds" to info.duration.takeIf { it > 0 },
            "extractor" to (info.extractorKey ?: info.extractor),
            "formats" to formats,
        )
    }

    private fun videoFormatToMap(format: VideoFormat): Map<String, Any?>? {
        val id = format.formatId ?: return null
        val extension = format.ext?.lowercase() ?: "unknown"
        val imageOnly = format.vcodec.equals("images", ignoreCase = true) ||
            format.formatNote?.contains("storyboard", ignoreCase = true) == true
        val hasVideo = !imageOnly &&
            !format.vcodec.isNullOrBlank() &&
            format.vcodec != "none"
        val hasAudioCodec = !format.acodec.isNullOrBlank() && format.acodec != "none"
        val hasAudio = hasAudioCodec || (!hasVideo && extension in AUDIO_EXTENSIONS)
        if ((!hasVideo && !hasAudio) || extension in NON_MEDIA_EXTENSIONS) {
            return null
        }
        val kind = when {
            hasVideo && hasAudio -> "muxed"
            hasVideo -> "video"
            hasAudio -> "audio"
            else -> "unknown"
        }
        val filesize = when {
            format.fileSize > 0 -> format.fileSize
            format.fileSizeApproximate > 0 -> format.fileSizeApproximate
            else -> null
        }
        val codec = listOfNotNull(
            format.vcodec?.takeUnless { it == "none" },
            format.acodec?.takeUnless { it == "none" },
        ).joinToString(" + ").takeIf { it.isNotBlank() }

        return mapOf(
            "id" to id,
            "extension" to extension,
            "kind" to kind,
            "qualityLabel" to qualityLabelFor(format),
            "width" to format.width.takeIf { it > 0 },
            "height" to format.height.takeIf { it > 0 },
            "audioBitrateKbps" to format.abr.takeIf { it > 0 },
            "videoBitrateKbps" to format.tbr.takeIf { it > 0 && hasVideo },
            "filesizeBytes" to filesize,
            "codec" to codec,
            "note" to format.formatNote,
        )
    }

    private fun qualityLabelFor(format: VideoFormat): String {
        return when {
            !format.formatNote.isNullOrBlank() -> format.formatNote!!
            format.height > 0 -> "${format.height}p"
            format.abr > 0 -> "${format.abr} kbps"
            format.tbr > 0 -> "${format.tbr} kbps"
            !format.format.isNullOrBlank() -> format.format!!
            !format.formatId.isNullOrBlank() -> format.formatId!!
            else -> "Unknown quality"
        }
    }

    private fun startDownload(
        id: String,
        url: String,
        formatId: String,
        outputKind: String,
        tuning: DownloadTuning,
    ) {
        markDownloadStarted(id)

        mediaExecutor.execute {
            var outputDir: File? = null
            var cookieFile: File? = null
            try {
                ensureYoutubeDlInitialized()
                emitProgress(
                    id = id,
                    stage = "Starting",
                    percent = 0.0,
                    downloadedBytes = null,
                    totalBytes = null,
                    speedBytesPerSecond = null,
                    etaSeconds = null,
                    rawLine = null,
                )

                val workingDir = File(cacheDir, "downloads/$id").apply { mkdirs() }
                outputDir = workingDir
                val request = downloadRequest(url, formatId, outputKind, workingDir, tuning)

                // The plain cookie file must stay OUTSIDE the working
                // directory: output detection picks the newest file there,
                // and yt-dlp rewrites the cookie file on exit, which would
                // make it the newest and leak it as the saved output.
                cookieFile = CookieVault.materialize(
                    applicationContext,
                    File(cacheDir, "cookies"),
                )
                cookieFile?.let { request.addOption("--cookies", it.absolutePath) }

                YoutubeDL.getInstance().execute(request, id) { progress, etaSeconds, line ->
                    val percent = progress.takeIf { it >= 0 }?.let { it / 100.0 }
                    val metrics = progressMetricsFromLine(line, percent)
                    emitProgress(
                        id = id,
                        stage = stageFromOutput(line),
                        percent = percent,
                        downloadedBytes = metrics.downloadedBytes,
                        totalBytes = metrics.totalBytes,
                        speedBytesPerSecond = metrics.speedBytesPerSecond,
                        etaSeconds = etaSeconds.takeIf { it >= 0 },
                        rawLine = line,
                    )
                }

                val outputFile = outputDir
                    .walkTopDown()
                    .filter { it.isFile && !it.name.endsWith(".part") }
                    .maxByOrNull { it.lastModified() }
                    ?: throw IllegalStateException("Download finished without an output file.")

                require(outputFile.length() > 0L) {
                    "Download produced an empty output file."
                }
                val outputProbe = probeOutput(outputFile.absolutePath)
                require(outputProbe.hasAudio || outputProbe.hasVideo) {
                    "Download produced a file without a playable audio or video stream."
                }

                if (!wasCanceled(id)) {
                    val (outputLocation, displayName) = saveOutputFile(outputFile, outputKind)
                    emitCompleted(id, outputLocation, displayName)
                }
            } catch (error: YoutubeDL.CanceledException) {
                markCanceled(id)
                emitCanceled(id)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                markCanceled(id)
                emitCanceled(id)
            } catch (error: Throwable) {
                if (wasCanceled(id)) {
                    emitCanceled(id)
                } else {
                    if (cookieFile != null) {
                        CookieVault.markExpiredIfAuthError(
                            applicationContext,
                            error.message ?: "",
                        )
                    }
                    emitFailed(id, sanitizeNativeError(error))
                }
            } finally {
                cookieFile?.delete()
                outputDir?.deleteRecursively()
                markDownloadFinished(id)
            }
        }
    }

    private fun downloadRequest(
        url: String,
        formatId: String,
        outputKind: String,
        outputDir: File,
        tuning: DownloadTuning,
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
            .addOption("--no-playlist")
            .addOption("--newline")
            .addOption("--restrict-filenames")
            .addOption("--embed-metadata")
            .addOption("--embed-thumbnail")
            .addOption("--retries", tuning.retries)
            .addOption("--fragment-retries", tuning.fragmentRetries)
            .addOption("-f", formatId)
            // The title is byte-limited inside the template itself:
            // --trim-filenames splits the whole path on its last two dots,
            // so a title containing "." (e.g. "Walk..._was_._WAIT") escaped
            // trimming and thumbnails failed with Errno 36. -P keeps the
            // directory out of the template so the limit covers the name only.
            .addOption("-P", outputDir.absolutePath)
            .addOption("-o", OUTPUT_TEMPLATE)

        if (tuning.sleepRequestsSeconds > 0) {
            request.addOption("--sleep-requests", tuning.sleepRequestsSeconds)
        }
        if (tuning.sleepIntervalSeconds > 0) {
            request.addOption("--sleep-interval", tuning.sleepIntervalSeconds)
            if (tuning.maxSleepIntervalSeconds > tuning.sleepIntervalSeconds) {
                request.addOption("--max-sleep-interval", tuning.maxSleepIntervalSeconds)
            }
        }

        when (outputKind) {
            "mp3" -> request
                .addOption("-x")
                .addOption("--audio-format", "mp3")
                .addOption("--audio-quality", "0")

            "m4a" -> request
                .addOption("-x")
                .addOption("--audio-format", "m4a")

            "mp4" -> request.addOption("--merge-output-format", "mp4")
        }

        return request
    }

    private fun cancelDownload(id: String) {
        val wasActive = synchronized(downloadLock) {
            val active = activeDownloadIds.contains(id)
            canceledDownloadIds.add(id)
            active
        }
        controlExecutor.execute {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
            if (!wasActive) {
                emitCanceled(id)
            }
        }
    }

    private fun stageFromOutput(line: String): String {
        return when {
            line.contains("[ExtractAudio]") -> "Converting"
            line.contains("[Merger]") -> "Merging"
            line.contains("[download]") -> "Downloading"
            line.contains("[ffmpeg]") -> "Finalizing"
            else -> "Working"
        }
    }

    private fun emitProgress(
        id: String,
        stage: String,
        percent: Double?,
        downloadedBytes: Long?,
        totalBytes: Long?,
        speedBytesPerSecond: Long?,
        etaSeconds: Long?,
        rawLine: String?,
    ) {
        mainHandler.post {
            downloaderEvents?.success(
                mapOf(
                    "type" to "progress",
                    "id" to id,
                    "stage" to stage,
                    "percent" to percent,
                    "downloadedBytes" to downloadedBytes,
                    "totalBytes" to totalBytes,
                    "speedBytesPerSecond" to speedBytesPerSecond,
                    "etaSeconds" to etaSeconds,
                    "message" to rawLine?.let(::safeProgressLine),
                ),
            )
        }
    }

    private fun emitCompleted(id: String, outputLocation: String, displayName: String?) {
        mainHandler.post {
            downloaderEvents?.success(
                mapOf(
                    "type" to "completed",
                    "id" to id,
                    "outputLocation" to outputLocation,
                    "outputDisplayName" to displayName,
                ),
            )
        }
    }

    private fun emitFailed(id: String, message: String) {
        mainHandler.post {
            downloaderEvents?.success(
                mapOf(
                    "type" to "failed",
                    "id" to id,
                    "message" to message,
                ),
            )
        }
    }

    private fun emitCanceled(id: String) {
        mainHandler.post {
            downloaderEvents?.success(
                mapOf(
                    "type" to "canceled",
                    "id" to id,
                ),
            )
        }
    }

    private fun markCanceled(id: String) {
        synchronized(downloadLock) {
            canceledDownloadIds.add(id)
        }
    }

    private fun markDownloadStarted(id: String) {
        val shouldStartService = synchronized(downloadLock) {
            val firstDownload = activeDownloadIds.isEmpty()
            activeDownloadIds.add(id)
            canceledDownloadIds.remove(id)
            firstDownload
        }

        if (shouldStartService) {
            DownloadForegroundService.start(applicationContext)
        }
    }

    private fun markDownloadFinished(id: String) {
        val shouldStopService = synchronized(downloadLock) {
            activeDownloadIds.remove(id)
            canceledDownloadIds.remove(id)
            activeDownloadIds.isEmpty()
        }

        if (shouldStopService) {
            DownloadForegroundService.stop(applicationContext)
        }
    }

    private fun wasCanceled(id: String): Boolean {
        return synchronized(downloadLock) {
            canceledDownloadIds.contains(id)
        }
    }

    private fun progressMetricsFromLine(line: String, percent: Double?): ProgressMetrics {
        val match = progressMetricsRegex.find(line) ?: return ProgressMetrics()
        val totalBytes = bytesFromUnitValue(
            match.groups["totalValue"]?.value,
            match.groups["totalUnit"]?.value,
        )
        val speedBytes = bytesFromUnitValue(
            match.groups["speedValue"]?.value,
            match.groups["speedUnit"]?.value,
        )
        val downloadedBytes = if (totalBytes != null && percent != null) {
            (totalBytes * percent).toLong()
        } else {
            null
        }

        return ProgressMetrics(
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            speedBytesPerSecond = speedBytes,
        )
    }

    private fun bytesFromUnitValue(value: String?, unit: String?): Long? {
        val number = value?.toDoubleOrNull() ?: return null
        val multiplier = when (unit?.lowercase()) {
            "b" -> 1.0
            "kb" -> 1000.0
            "kib" -> 1024.0
            "mb" -> 1000.0 * 1000.0
            "mib" -> 1024.0 * 1024.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "tb" -> 1000.0 * 1000.0 * 1000.0 * 1000.0
            "tib" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> return null
        }

        return (number * multiplier).toLong()
    }

    private fun sanitizeNativeError(error: Throwable): String {
        // Walk the cause chain so a wrapper exception without a message still
        // produces something actionable instead of a bare class name.
        val raw = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf(String::isNotBlank) }
            .firstOrNull()
            ?: error.javaClass.name
        // yt-dlp output mixes WARNING lines into the failure message; surface
        // only the ERROR lines to the user when they are present.
        val errorLines = raw.lines().filter { it.trimStart().startsWith("ERROR:") }
        val message = if (errorLines.isEmpty()) raw else errorLines.joinToString("\n")
        return message
            .replace(
                Regex("(?i)(cookie|token|auth|session)[^\\s&=]*=([^\\s&]+)"),
                "$1=<redacted>",
            )
            .replace(Regex("https?://\\S+"), "<url>")
            .take(800)
    }

    private fun safeProgressLine(line: String): String {
        return line
            .replace(Regex("https?://\\S+"), "<url>")
            .take(240)
    }

    private fun saveOutputFile(file: File, outputKind: String): Pair<String, String> {
        outputTreeUri()?.let { tree ->
            // If the chosen folder became unavailable (deleted, unmounted),
            // fall back to the default MediaStore path instead of failing.
            runCatching {
                val saved = saveToDocumentTree(file, outputKind, tree)
                return saved.toString() to
                    (queryDisplayName(saved) ?: displayNameFor(file, outputKind))
            }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val saved = saveOutputFileToMediaStore(file, outputKind)
            saved.toString() to
                (queryDisplayName(saved) ?: displayNameFor(file, outputKind))
        } else {
            val saved = saveOutputFileToAppExternalStorage(file, outputKind)
            saved.absolutePath to saved.name
        }
    }

    /// Display name recorded by the storage backend, which may differ from
    /// the requested one when duplicates get " (1)" suffixes.
    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun renameOutputFile(location: String, newName: String): Pair<String, String> {
        require(!newName.contains(Regex("[\\\\/:*?\"<>|]"))) { "Invalid file name." }

        if (!location.startsWith("content://")) {
            val source = File(location)
            if (!source.isFile) {
                throw IllegalStateException("The file no longer exists at this location.")
            }
            val target = File(source.parentFile, newName)
            if (target.exists()) {
                throw IllegalStateException("A file with that name already exists.")
            }
            if (!source.renameTo(target)) {
                throw IllegalStateException("Could not rename this file.")
            }
            return target.absolutePath to target.name
        }

        val uri = Uri.parse(location)
        return if (DocumentsContract.isDocumentUri(this, uri)) {
            val renamed = DocumentsContract.renameDocument(contentResolver, uri, newName)
                ?: throw IllegalStateException("Could not rename this file.")
            renamed.toString() to (queryDisplayName(renamed) ?: newName)
        } else {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
            }
            val updated = contentResolver.update(uri, values, null, null)
            if (updated <= 0) {
                throw IllegalStateException("Could not rename this file.")
            }
            location to (queryDisplayName(uri) ?: newName)
        }
    }

    /// Permanently deletes a saved output. Returns false only when the file is
    /// known to be gone already; anything uncertain throws instead.
    private fun deleteOutputFile(location: String): Boolean {
        if (!location.startsWith("content://")) {
            val file = File(location)
            if (!file.exists()) {
                if (file.parentFile?.isDirectory != true) {
                    throw IllegalStateException("The folder with this file is not reachable.")
                }
                return false
            }
            if (!file.isFile || !file.delete()) {
                throw IllegalStateException("Could not delete this file.")
            }
            return true
        }

        val uri = Uri.parse(location)
        return if (DocumentsContract.isDocumentUri(this, uri)) {
            deleteDocumentOutput(uri)
        } else {
            deleteMediaStoreOutput(uri)
        }
    }

    private fun deleteDocumentOutput(uri: Uri): Boolean {
        val tree = DocumentsContract.buildTreeDocumentUri(
            uri.authority,
            DocumentsContract.getTreeDocumentId(uri),
        )
        val writable = contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isWritePermission
        }
        if (!writable) {
            throw IllegalStateException(
                "The app no longer has access to the folder with this file. " +
                    "Select that folder again in Settings, then retry.",
            )
        }

        val deleted = try {
            DocumentsContract.deleteDocument(contentResolver, uri)
        } catch (error: Exception) {
            // The storage provider reports a deleted file as "Missing file
            // for ...", sometimes wrapped in another exception. A removed SD
            // card fails with a different message and must stay an error.
            val missing = generateSequence<Throwable>(error) { it.cause }
                .any { it.message?.contains("Missing file for") == true }
            if (missing) {
                return false
            }
            throw IllegalStateException("Could not delete this file.", error)
        }
        if (!deleted) {
            throw IllegalStateException("Could not delete this file.")
        }
        return true
    }

    private fun deleteMediaStoreOutput(uri: Uri): Boolean {
        val exists = contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns._ID),
            null,
            null,
            null,
        )?.use { it.moveToFirst() }
            ?: throw IllegalStateException("Could not access the media library.")
        if (!exists) {
            return false
        }

        val deleted = try {
            contentResolver.delete(uri, null, null)
        } catch (error: SecurityException) {
            throw IllegalStateException("Android did not allow deleting this file.", error)
        }
        if (deleted <= 0) {
            throw IllegalStateException("Could not delete this file.")
        }
        return true
    }

    private fun outputThumbnail(location: String, size: Int): ByteArray? {
        return runCatching {
            embeddedArtwork(location)?.let { return it }
            val bitmap = (if (location.startsWith("content://")) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(
                        Uri.parse(location),
                        Size(size, size),
                        null,
                    )
                } else {
                    null
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.media.ThumbnailUtils.createVideoThumbnail(
                    File(location),
                    Size(size, size),
                    null,
                )
            } else {
                null
            }) ?: return null

            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, stream)
            bitmap.recycle()
            stream.toByteArray()
        }.getOrNull()
    }

    private fun embeddedArtwork(location: String): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            if (location.startsWith("content://")) {
                retriever.setDataSource(this, Uri.parse(location))
            } else {
                retriever.setDataSource(location)
            }
            retriever.embeddedPicture
        } finally {
            retriever.release()
        }
    }

    private fun readOutputBytes(location: String, maxBytes: Long): ByteArray {
        if (!location.startsWith("content://")) {
            val file = File(location)
            if (!file.isFile) {
                throw IllegalStateException("The file no longer exists at this location.")
            }
            if (file.length() > maxBytes) {
                throw IllegalStateException("The file is too large to edit on this device.")
            }
            return file.readBytes()
        }

        val uri = Uri.parse(location)
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            if (descriptor.length != -1L && descriptor.length > maxBytes) {
                throw IllegalStateException("The file is too large to edit on this device.")
            }
        }

        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("The file no longer exists at this location.")
        input.use { stream ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(chunk)
                if (read == -1) {
                    break
                }
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("The file is too large to edit on this device.")
                }
                buffer.write(chunk, 0, read)
            }
            return buffer.toByteArray()
        }
    }

    private fun writeOutputBytes(location: String, bytes: ByteArray) {
        if (!location.startsWith("content://")) {
            File(location).writeBytes(bytes)
            return
        }

        val output = contentResolver.openOutputStream(Uri.parse(location), "wt")
            ?: throw IllegalStateException("Could not write to this file.")
        output.use { it.write(bytes) }
    }

    private fun prepareOutputForEditing(location: String): Map<String, Any?> {
        val previewFile = if (location.startsWith("content://")) {
            val displayName = queryDisplayName(Uri.parse(location)) ?: "dbase-media"
            copyLocationToEditingCache(location, displayName)
        } else {
            val file = File(location)
            if (!file.isFile) {
                throw IllegalStateException("The file no longer exists at this location.")
            }
            file
        }
        val probe = probeOutput(previewFile.absolutePath)

        return mapOf(
            "location" to location,
            "previewLocation" to previewFile.absolutePath,
            "displayName" to previewFile.name,
            "durationSeconds" to probe.durationSeconds,
            "hasAudio" to probe.hasAudio,
            "hasVideo" to probe.hasVideo,
            "temporaryPreview" to location.startsWith("content://"),
        )
    }

    private fun releaseEditableOutput(previewLocation: String) {
        val root = File(cacheDir, "editing").canonicalFile
        val target = File(previewLocation).canonicalFile
        if (target.path.startsWith(root.path + File.separator)) {
            target.delete()
        }
    }

    private fun outputWaveform(location: String, width: Int, height: Int): ByteArray? {
        val probe = probeOutput(location)
        if (!probe.hasAudio) {
            return null
        }

        val workingDir = File(cacheDir, "editing/waveforms").apply { mkdirs() }
        val output = uniqueFile(workingDir, "waveform.png")
        return try {
            val result = runNativeProcess(
                listOf(
                    ffmpegTool("ffmpeg"),
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-y",
                    "-i",
                    location,
                    "-filter_complex",
                    "showwavespic=s=${width}x$height:split_channels=0:colors=0x15347A",
                    "-frames:v",
                    "1",
                    output.absolutePath,
                ),
                EDIT_TIMEOUT_SECONDS,
            )
            if (result.exitCode == 0 && output.isFile) output.readBytes() else null
        } finally {
            output.delete()
        }
    }

    private fun trimOutput(
        trimId: String,
        location: String,
        startSeconds: Double,
        endSeconds: Double,
        outputBaseName: String,
        outputKind: String,
    ): Map<String, Any?> {
        require(startSeconds >= 0.0 && endSeconds > startSeconds) {
            "Choose a valid start and end time."
        }

        val source = if (location.startsWith("content://")) {
            copyLocationToEditingCache(location, queryDisplayName(Uri.parse(location)) ?: "dbase-media")
        } else {
            val file = File(location)
            if (!file.isFile) {
                throw IllegalStateException("The file no longer exists at this location.")
            }
            file
        }
        val cleanupSource = location.startsWith("content://")
        val workingDir = File(cacheDir, "editing/trims").apply { mkdirs() }

        try {
            val probe = probeOutput(source.absolutePath)
            if (probe.durationSeconds > 0.0 && endSeconds > probe.durationSeconds + 0.25) {
                throw IllegalStateException("The selected end time is outside the file.")
            }
            val actualOutputKind = if (probe.hasVideo) "mp4" else outputKind
            val extension = trimExtension(actualOutputKind, source, probe)
            val output = uniqueFile(workingDir, "${safeBaseName(outputBaseName)}.$extension")
            val totalUs = ((endSeconds - startSeconds) * 1_000_000).toLong()
            emitTrimProgress(trimId, null)
            val result = runFfmpegWithProgress(
                listOf(
                    ffmpegTool("ffmpeg"),
                    "-hide_banner",
                    "-y",
                    "-ss",
                    ffmpegTime(startSeconds),
                    "-i",
                    source.absolutePath,
                    "-t",
                    ffmpegTime(endSeconds - startSeconds),
                ) + trimCodecArgs(actualOutputKind, probe) +
                    listOf("-progress", "pipe:1", output.absolutePath),
                EDIT_TIMEOUT_SECONDS,
                trimId,
                totalUs,
            )

            if (result.exitCode != 0 || !output.isFile) {
                throw IllegalStateException(sanitizeNativeErrorText(result.stderr))
            }

            val (savedLocation, displayName) = saveOutputFile(output, actualOutputKind)
            return mapOf(
                "location" to savedLocation,
                "displayName" to displayName,
                "outputKind" to actualOutputKind,
                "hasAudio" to probe.hasAudio,
                "hasVideo" to probe.hasVideo,
            )
        } finally {
            if (cleanupSource) {
                source.delete()
            }
            workingDir.deleteRecursively()
        }
    }

    private fun setAsRingtone(location: String): Uri {
        val displayName = displayNameForLocation(location)
        require(displayName.lowercase().endsWith(".mp3")) {
            "Only MP3 files can be set as ringtones."
        }

        val ringtoneUri = copyToRingtoneMediaStore(location, displayName)
        RingtoneManager.setActualDefaultRingtoneUri(
            applicationContext,
            RingtoneManager.TYPE_RINGTONE,
            ringtoneUri,
        )
        return ringtoneUri
    }

    private fun copyToRingtoneMediaStore(location: String, displayName: String): Uri {
        val resolver = applicationContext.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
            put(MediaStore.Audio.Media.TITLE, displayName.removeSuffix(".mp3"))
            put(MediaStore.Audio.Media.IS_RINGTONE, 1)
            put(MediaStore.Audio.Media.IS_MUSIC, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_RINGTONES}/DBase Downloader")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("Could not create ringtone entry.")

        try {
            openLocationInputStream(location).use { input ->
                resolver.openOutputStream(uri)?.use { output ->
                    input.copyTo(output)
                } ?: throw IllegalStateException("Could not write ringtone file.")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun copyLocationToEditingCache(location: String, displayName: String): File {
        val outputDir = File(cacheDir, "editing/previews").apply { mkdirs() }
        val output = uniqueFile(outputDir, displayNameForCache(displayName))
        openLocationInputStream(location).use { input ->
            output.outputStream().use { fileOutput -> input.copyTo(fileOutput) }
        }
        return output
    }

    private fun openLocationInputStream(location: String) =
        if (location.startsWith("content://")) {
            contentResolver.openInputStream(Uri.parse(location))
                ?: throw IllegalStateException("The file no longer exists at this location.")
        } else {
            val file = File(location)
            if (!file.isFile) {
                throw IllegalStateException("The file no longer exists at this location.")
            }
            file.inputStream()
        }

    private fun displayNameForLocation(location: String): String {
        return if (location.startsWith("content://")) {
            queryDisplayName(Uri.parse(location)) ?: "dbase-ringtone.mp3"
        } else {
            File(location).name
        }
    }

    private fun displayNameForCache(displayName: String): String {
        val clean = displayName
            .replace(Regex("[\\\\/:*?\"<>|]+"), "_")
            .trim()
            .ifBlank { "dbase-media" }
            .take(180)
        return clean.ifBlank { "dbase-media" }
    }

    private fun probeOutput(location: String): OutputProbe {
        val result = runNativeProcess(
            listOf(
                ffmpegTool("ffprobe"),
                "-v",
                "error",
                "-print_format",
                "json",
                "-show_format",
                "-show_streams",
                location,
            ),
            PROBE_TIMEOUT_SECONDS,
        )
        if (result.exitCode != 0) {
            throw IllegalStateException(sanitizeNativeErrorText(result.stderr))
        }

        val root = YoutubeDL.objectMapper.readTree(result.stdout)
        var hasAudio = false
        var hasVideo = false
        var duration = root.path("format").path("duration").asDouble(Double.NaN)
        root.path("streams").forEach { stream ->
            when (stream.path("codec_type").asText("")) {
                "audio" -> hasAudio = true
                "video" -> if (stream.path("disposition").path("attached_pic").asInt(0) != 1) {
                    hasVideo = true
                }
            }
            val streamDuration = stream.path("duration").asDouble(Double.NaN)
            if (!streamDuration.isNaN() && (duration.isNaN() || streamDuration > duration)) {
                duration = streamDuration
            }
        }
        if (!hasAudio && !hasVideo) {
            throw IllegalStateException("This file does not contain audio or video streams.")
        }

        return OutputProbe(
            durationSeconds = if (duration.isNaN()) 0.0 else duration,
            hasAudio = hasAudio,
            hasVideo = hasVideo,
        )
    }

    private fun ffmpegTool(name: String): String {
        // youtubedl-android ships ffmpeg and ffprobe as jniLibs, extracted to
        // nativeLibraryDir as lib<name>.so with execute permission - the same
        // binaries yt-dlp itself runs. Prefer those; they are always present
        // and executable. Fall back to the extracted package path for older
        // layouts that place a plain binary under usr/bin.
        val nativeBinary = File(applicationInfo.nativeLibraryDir, "lib$name.so")
        if (nativeBinary.isFile) {
            nativeBinary.setExecutable(true)
            return nativeBinary.absolutePath
        }

        val packaged = File(
            applicationContext.noBackupFilesDir,
            "youtubedl-android/packages/ffmpeg/usr/bin/$name",
        )
        if (packaged.isFile) {
            packaged.setExecutable(true)
            return packaged.absolutePath
        }

        throw IllegalStateException("$name was not found in the FFmpeg package.")
    }

    private fun runNativeProcess(command: List<String>, timeoutSeconds: Long): NativeProcessResult {
        // ffmpeg/ffprobe are the youtubedl-android native binaries in
        // nativeLibraryDir; their shared libraries (libavcodec, ...) live in
        // the extracted package's usr/lib, so LD_LIBRARY_PATH must point there
        // the same way youtubedl-android runs them.
        val builder = ProcessBuilder(command)
        // ffmpeg/ffprobe pull shared libs from the extracted ffmpeg package
        // (libavcodec, librubberband, ...) and the C++ runtime lives in the
        // python package (libc++_shared.so) - the same layout youtubedl-android
        // links against when yt-dlp shells out to ffmpeg.
        builder.environment()["LD_LIBRARY_PATH"] = ffmpegLibraryPath()
        val process = builder.start()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("${File(command.first()).name} timed out.")
        }

        return NativeProcessResult(
            exitCode = process.exitValue(),
            stdout = process.inputStream.bufferedReader().readText(),
            stderr = process.errorStream.bufferedReader().readText(),
        )
    }

    /**
     * Runs an ffmpeg command that writes `-progress pipe:1` key/value output to
     * stdout, streaming trim progress to the Flutter events channel. stderr is
     * drained on a separate thread to avoid pipe-buffer deadlock.
     */
    private fun runFfmpegWithProgress(
        command: List<String>,
        timeoutSeconds: Long,
        trimId: String,
        totalUs: Long,
    ): NativeProcessResult {
        val builder = ProcessBuilder(command)
        builder.environment()["LD_LIBRARY_PATH"] = ffmpegLibraryPath()
        val process = builder.start()

        val stderrBuffer = StringBuilder()
        val stderrThread = Thread {
            process.errorStream.bufferedReader().forEachLine { line ->
                synchronized(stderrBuffer) { stderrBuffer.append(line).append('\n') }
            }
        }.apply { isDaemon = true; start() }

        val stdoutThread = Thread {
            process.inputStream.bufferedReader().forEachLine { line ->
                val match = FFMPEG_OUT_TIME_REGEX.find(line)
                if (match != null && totalUs > 0) {
                    val us = match.groupValues[1].toLongOrNull()
                    if (us != null) {
                        val fraction = (us.toDouble() / totalUs).coerceIn(0.0, 1.0)
                        emitTrimProgress(trimId, fraction)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("ffmpeg timed out.")
        }
        stdoutThread.join(1000)
        stderrThread.join(1000)

        return NativeProcessResult(
            exitCode = process.exitValue(),
            stdout = "",
            stderr = synchronized(stderrBuffer) { stderrBuffer.toString() },
        )
    }

    private fun ffmpegLibraryPath(): String {
        val packagesDir = File(
            applicationContext.noBackupFilesDir,
            "youtubedl-android/packages",
        )
        return listOf(
            File(packagesDir, "ffmpeg/usr/lib").absolutePath,
            File(packagesDir, "python/usr/lib").absolutePath,
            applicationInfo.nativeLibraryDir,
        ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
    }

    private fun emitTrimProgress(trimId: String, fraction: Double?) {
        mainHandler.post {
            downloaderEvents?.success(
                mapOf(
                    "type" to "trimProgress",
                    "id" to trimId,
                    "fraction" to fraction,
                ),
            )
        }
    }

    private fun trimCodecArgs(outputKind: String, probe: OutputProbe): List<String> {
        if (probe.hasVideo) {
            return listOf(
                "-map",
                "0:v:0",
                "-map",
                "0:a:0?",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-crf",
                "20",
                "-c:a",
                "aac",
                "-b:a",
                "192k",
                "-movflags",
                "+faststart",
            )
        }

        return when (outputKind) {
            "mp3" -> listOf("-vn", "-c:a", "libmp3lame", "-q:a", "2")
            "m4a", "mp4" -> listOf("-vn", "-c:a", "aac", "-b:a", "192k")
            else -> listOf("-vn", "-c:a", "copy")
        }
    }

    private fun trimExtension(outputKind: String, source: File, probe: OutputProbe): String {
        if (probe.hasVideo || outputKind == "mp4") {
            return "mp4"
        }
        return when (outputKind) {
            "mp3" -> "mp3"
            "m4a" -> "m4a"
            else -> source.extension
                .lowercase()
                .replace(Regex("[^a-z0-9]"), "")
                .takeIf { it.matches(Regex("[a-z0-9]{1,5}")) }
                ?: "media"
        }
    }

    private fun safeBaseName(value: String): String {
        val clean = value
            .replace(Regex("[\\\\/:*?\"<>|]+"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(Regex("[. ]+$"), "")
            .take(180)
        return clean.ifBlank { "dbase-clip" }
    }

    private fun ffmpegTime(seconds: Double): String {
        return String.format(Locale.US, "%.3f", seconds)
    }

    private fun sanitizeNativeErrorText(raw: String): String {
        val errorLines = raw.lines().filter { it.trimStart().startsWith("ERROR:") }
        val message = if (errorLines.isEmpty()) raw.trim() else errorLines.joinToString("\n")
        return message
            .ifBlank { "Media processing failed." }
            .replace(
                Regex("(?i)(cookie|token|auth|session)[^\\s&=]*=([^\\s&]+)"),
                "$1=<redacted>",
            )
            .replace(Regex("https?://\\S+"), "<url>")
            .take(800)
    }

    private fun saveOutputFileToMediaStore(file: File, outputKind: String): Uri {
        val audio = isAudioOutput(file, outputKind)
        val resolver = applicationContext.contentResolver
        val displayName = displayNameFor(file, outputKind)
        val collection = if (audio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (audio) {
            "${Environment.DIRECTORY_MUSIC}/DBase Downloader"
        } else {
            "${Environment.DIRECTORY_MOVIES}/DBase Downloader"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeFor(file, outputKind))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert failed.")

        try {
            file.inputStream().use { input ->
                resolver.openOutputStream(uri)?.use { output ->
                    input.copyTo(output)
                } ?: throw IllegalStateException("MediaStore output stream failed.")
            }

            val completeValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, completeValues, null, null)
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun saveOutputFileToAppExternalStorage(file: File, outputKind: String): File {
        val directoryType = if (isAudioOutput(file, outputKind)) {
            Environment.DIRECTORY_MUSIC
        } else {
            Environment.DIRECTORY_MOVIES
        }
        val baseDir = getExternalFilesDir(directoryType) ?: filesDir
        val outputDir = File(baseDir, "DBase Downloader").apply { mkdirs() }
        val target = uniqueFile(outputDir, displayNameFor(file, outputKind))

        file.copyTo(target, overwrite = false)
        return target
    }

    private fun uniqueFile(directory: File, displayName: String): File {
        val cleanName = displayName.ifBlank { "dbase-download" }
        val extension = cleanName.substringAfterLast('.', "")
        val baseName = if (extension.isBlank()) {
            cleanName
        } else {
            cleanName.removeSuffix(".$extension")
        }
        var candidate = File(directory, cleanName)
        var index = 1

        while (candidate.exists()) {
            val nextName = if (extension.isBlank()) {
                "$baseName ($index)"
            } else {
                "$baseName ($index).$extension"
            }
            candidate = File(directory, nextName)
            index++
        }

        return candidate
    }

    private fun displayNameFor(file: File, outputKind: String): String {
        val extension = when (outputKind) {
            "mp3", "m4a", "mp4" -> outputKind
            else -> file.extension.ifBlank { "media" }
        }
        val baseName = file.nameWithoutExtension
            .ifBlank { "dbase-download" }
            .replace(Regex("[\\\\/:*?\"<>|]+"), "_")
            .take(180)

        return "$baseName.$extension"
    }

    private fun mimeTypeFor(file: File, outputKind: String): String {
        val extension = when (outputKind) {
            "mp3", "m4a", "mp4" -> outputKind
            else -> file.extension.lowercase()
        }

        return when (extension) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> if (isAudioOutput(file, outputKind)) {
                "audio/*"
            } else {
                "video/*"
            }
        }
    }

    private fun isAudioOutput(file: File, outputKind: String): Boolean {
        if (outputKind == "mp3" || outputKind == "m4a") {
            return true
        }
        if (outputKind == "mp4") {
            return false
        }

        return file.extension.lowercase() in setOf("mp3", "m4a", "aac", "opus", "ogg", "wav")
    }

    companion object {
        private const val DOWNLOADER_CHANNEL = "rs.in.dbase.downloader/downloader"
        private const val DOWNLOADER_EVENTS_CHANNEL = "rs.in.dbase.downloader/events"
        private const val SHARE_CHANNEL = "rs.in.dbase.downloader/share"
        private const val SHARE_EVENTS_CHANNEL = "rs.in.dbase.downloader/share_events"
        private const val METADATA_TIMEOUT_SECONDS = 60L
        private const val PLAYLIST_TIMEOUT_SECONDS = 120L
        private const val FOLDER_PICK_REQUEST_CODE = 4001
        private const val OUTPUT_TREE_KEY = "output_tree_uri"
        // 150 bytes leaves room for yt-dlp suffixes (.f137, .temp, .webp)
        // under the 255-byte filename limit of Android/Linux filesystems.
        private const val OUTPUT_TEMPLATE = "%(title,id|media).150B.%(ext)s"
        private const val PROBE_TIMEOUT_SECONDS = 30L
        private const val EDIT_TIMEOUT_SECONDS = 900L
        private val PAGE_ALIGNED_FFMPEG_LIBS = listOf(
            "libsharpyuv.so",
            "libwebp.so",
            "libwebpdecoder.so",
            "libwebpdemux.so",
            "libwebpmux.so",
        )
        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "opus", "ogg", "wav", "flac")
        private val NON_MEDIA_EXTENSIONS = setOf("xml", "json", "url", "mhtml", "html")
        private val FFMPEG_OUT_TIME_REGEX = Regex("""out_time_us=(\d+)""")
        private val progressMetricsRegex = Regex(
            """of\s+~?\s*(?<totalValue>[0-9.]+)\s*(?<totalUnit>[KMGT]?i?B|[KMGT]?B)\s+at\s+(?<speedValue>[0-9.]+)\s*(?<speedUnit>[KMGT]?i?B|[KMGT]?B)/s""",
        )
    }
}

private data class ProgressMetrics(
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val speedBytesPerSecond: Long? = null,
)

private data class NativeProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

private data class OutputProbe(
    val durationSeconds: Double,
    val hasAudio: Boolean,
    val hasVideo: Boolean,
)

/** User-tunable yt-dlp politeness and retry options from the Dart side. */
private data class DownloadTuning(
    val retries: Int = 10,
    val fragmentRetries: Int = 10,
    val sleepRequestsSeconds: Double = 0.0,
    val sleepIntervalSeconds: Int = 0,
    val maxSleepIntervalSeconds: Int = 0,
)
