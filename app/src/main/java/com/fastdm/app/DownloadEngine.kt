package com.fastdm.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

object DownloadEngine {

    private const val MAX_CONCURRENT_TASKS = 2
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private lateinit var appContext: Context
    private lateinit var workDir: File
    private lateinit var dbFile: File

    private val tasks = ConcurrentHashMap<String, DownloadTask>()
    private val activeConnections = ConcurrentHashMap<String, CopyOnWriteArrayList<HttpURLConnection>>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val taskExecutor = Executors.newCachedThreadPool()
    private val chunkExecutor = Executors.newCachedThreadPool()
    private val ticker = Executors.newSingleThreadScheduledExecutor()

    @Volatile
    private var initialized = false
    private var tickCounter = 0

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir
        workDir = File(base, "FastDM_Temp").apply { mkdirs() }
        dbFile = File(base, "fastdm_tasks.json")
        loadDb()
        startTicker()
        initialized = true
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun getTasks(): List<DownloadTask> =
        tasks.values.sortedByDescending { it.createdAt }

    fun hasActiveWork(): Boolean =
        tasks.values.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }

    fun getActiveSummary(): Pair<Int, Long> {
        val active = tasks.values.filter { it.status == DownloadStatus.DOWNLOADING }
        return Pair(active.size, active.sumOf { it.speedBytesPerSec })
    }

    fun addUrls(urls: List<String>, threads: Int): Int {
        var added = 0
        val safeThreads = threads.coerceIn(1, 16)
        for (raw in urls) {
            val clean = raw.trim()
            if (!clean.startsWith("http://") && !clean.startsWith("https://")) continue
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            val task = DownloadTask(
                id = id,
                url = clean,
                threads = safeThreads,
                status = DownloadStatus.QUEUED
            )
            tasks[id] = task
            added++
        }
        if (added > 0) {
            saveDb()
            processQueue()
            notifyListeners()
        }
        return added
    }

    fun pause(id: String) {
        val task = tasks[id] ?: return
        task.status = DownloadStatus.PAUSED
        task.speedBytesPerSec = 0L
        task.etaSeconds = 0L
        abortConnections(id)
        saveDb()
        processQueue()
        notifyListeners()
    }

    fun resume(id: String) {
        val task = tasks[id] ?: return
        if (task.status == DownloadStatus.COMPLETED) return
        task.status = DownloadStatus.QUEUED
        task.error = null
        saveDb()
        processQueue()
        notifyListeners()
    }

    fun delete(id: String) {
        val task = tasks.remove(id) ?: return
        task.status = DownloadStatus.PAUSED
        abortConnections(id)
        task.tempFilePath?.let { runCatching { File(it).delete() } }
        saveDb()
        processQueue()
        notifyListeners()
    }

    @Synchronized
    fun processQueue() {
        val runningCount = tasks.values.count { it.status == DownloadStatus.DOWNLOADING }
        var freeSlots = MAX_CONCURRENT_TASKS - runningCount
        if (freeSlots <= 0) return

        val queued = tasks.values
            .filter { it.status == DownloadStatus.QUEUED }
            .sortedBy { it.createdAt }

        for (task in queued) {
            if (freeSlots <= 0) break
            freeSlots--
            task.status = DownloadStatus.DOWNLOADING
            task.error = null
            task.lastSampleBytes = task.downloadedBytes.get()
            activeConnections[task.id] = CopyOnWriteArrayList()
            taskExecutor.submit { runTask(task) }
        }
        if (queued.isNotEmpty()) {
            DownloadService.start(appContext)
        }
    }

    private fun runTask(task: DownloadTask) {
        try {
            if (task.finalUrl == null || task.tempFilePath == null || task.chunks.isEmpty()) {
                probeAndPrepare(task)
                if (task.status != DownloadStatus.DOWNLOADING) return
                saveDb()
                notifyListeners()
            }

            val futures = mutableListOf<Future<*>>()
            val chunksSnapshot = synchronized(task.chunks) { task.chunks.toList() }

            for (chunk in chunksSnapshot) {
                futures.add(chunkExecutor.submit { downloadChunk(task, chunk) })
            }

            var firstError: Throwable? = null
            for (f in futures) {
                try {
                    f.get()
                } catch (e: Exception) {
                    if (firstError == null) firstError = e.cause ?: e
                }
            }

            if (task.status != DownloadStatus.DOWNLOADING) return

            if (firstError != null) {
                throw firstError
            }

            val savedPath = exportToPublicDownloads(task)
            task.savedDisplayPath = savedPath
            if (task.totalSize > 0) task.downloadedBytes.set(task.totalSize)
            task.status = DownloadStatus.COMPLETED
            task.speedBytesPerSec = 0L
            task.etaSeconds = 0L
        } catch (e: Throwable) {
            if (task.status == DownloadStatus.DOWNLOADING) {
                task.status = DownloadStatus.ERROR
                task.error = e.message ?: "خطای شبکه هنگام دانلود"
                task.speedBytesPerSec = 0L
                task.etaSeconds = 0L
            }
        } finally {
            abortConnections(task.id)
            activeConnections.remove(task.id)
            saveDb()
            processQueue()
            notifyListeners()
        }
    }

    private fun probeAndPrepare(task: DownloadTask) {
        val (conn, finalUrl) = openConnectionWithRedirects(
            task.id,
            task.url,
            mapOf("Range" to "bytes=0-0")
        )
        try {
            val code = conn.responseCode
            if (code >= 400 && code != 416) {
                throw RuntimeException("خطای سرور (کد $code)")
            }

            var supportsRange = false
            var totalSize = 0L

            if (code == 206) {
                supportsRange = true
                val contentRange = conn.getHeaderField("Content-Range") ?: ""
                val slashIdx = contentRange.lastIndexOf('/')
                if (slashIdx != -1) {
                    totalSize = contentRange.substring(slashIdx + 1).toLongOrNull() ?: 0L
                }
            } else {
                totalSize = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                val acceptRanges = conn.getHeaderField("Accept-Ranges") ?: ""
                supportsRange = acceptRanges.equals("bytes", ignoreCase = true) && totalSize > 0
            }

            val rawName = extractFilename(conn.getHeaderField("Content-Disposition"), finalUrl)
            val safeName = sanitizeFilename(rawName)

            task.finalUrl = finalUrl
            task.filename = safeName
            task.totalSize = totalSize
            task.supportsRange = supportsRange && totalSize > 512 * 1024

            val tempFile = File(workDir, "${task.id}_$safeName")
            task.tempFilePath = tempFile.absolutePath

            if (task.supportsRange) {
                RandomAccessFile(tempFile, "rw").use { it.setLength(totalSize) }
                val count = task.threads.coerceIn(1, 16)
                val partSize = totalSize / count
                synchronized(task.chunks) {
                    task.chunks.clear()
                    for (i in 0 until count) {
                        val start = i * partSize
                        val end = if (i == count - 1) totalSize - 1 else start + partSize - 1
                        task.chunks.add(ChunkInfo(start, end, 0L))
                    }
                }
            } else {
                synchronized(task.chunks) {
                    task.chunks.clear()
                    task.chunks.add(ChunkInfo(0L, if (totalSize > 0) totalSize - 1 else -1L, 0L))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadChunk(task: DownloadTask, chunk: ChunkInfo) {
        val file = File(task.tempFilePath ?: throw RuntimeException("مسیر فایل نامعتبر است"))
        val maxRetries = 4

        for (attempt in 1..maxRetries) {
            if (task.status != DownloadStatus.DOWNLOADING) return

            val currentPos = if (task.supportsRange) chunk.start + chunk.downloaded else 0L
            if (task.supportsRange && currentPos > chunk.end) return

            if (!task.supportsRange) {
                chunk.downloaded = 0L
                task.downloadedBytes.set(0L)
            }

            var conn: HttpURLConnection? = null
            try {
                val headers = if (task.supportsRange) {
                    mapOf("Range" to "bytes=$currentPos-${chunk.end}")
                } else {
                    emptyMap()
                }
                val result = openConnectionWithRedirects(task.id, task.finalUrl!!, headers)
                conn = result.first

                val code = conn.responseCode
                if (code >= 400) {
                    throw RuntimeException("خطای سرور در دریافت تکه فایل (کد $code)")
                }

                conn.inputStream.use { input ->
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(currentPos)
                        val buffer = ByteArray(32 * 1024)
                        while (task.status == DownloadStatus.DOWNLOADING) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            chunk.downloaded += read
                            task.downloadedBytes.addAndGet(read.toLong())
                        }
                    }
                }

                if (task.status != DownloadStatus.DOWNLOADING) return
                if (task.supportsRange && chunk.start + chunk.downloaded <= chunk.end) {
                    throw RuntimeException("اتصال پیش از اتمام تکه قطع شد")
                }
                return
            } catch (e: Exception) {
                if (task.status != DownloadStatus.DOWNLOADING) return
                if (attempt == maxRetries) throw e
                runCatching { Thread.sleep(1500L * attempt) }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun openConnectionWithRedirects(
        taskId: String,
        startUrl: String,
        headers: Map<String, String>
    ): Pair<HttpURLConnection, String> {
        var current = startUrl
        for (i in 0 until 10) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 25000
                readTimeout = 30000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            activeConnections[taskId]?.add(conn)
            conn.connect()

            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                if (!location.isNullOrBlank()) {
                    conn.disconnect()
                    current = URL(URL(current), location).toString()
                    continue
                }
            }
            return Pair(conn, current)
        }
        throw RuntimeException("تعداد ریدایرکت‌های لینک بیش از حد مجاز است")
    }

    private fun exportToPublicDownloads(task: DownloadTask): String {
        val src = File(task.tempFilePath ?: return "")
        if (!src.exists()) return ""

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, task.filename)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/FastDM")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = appContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out, 64 * 1024) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                src.delete()
                return "Downloads/FastDM/${task.filename}"
            }
        } else {
            runCatching {
                val pubDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "FastDM"
                ).apply { mkdirs() }
                val dest = File(pubDir, task.filename)
                FileInputStream(src).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024) }
                }
                src.delete()
                return dest.absolutePath
            }
        }
        return src.absolutePath
    }

    private fun abortConnections(taskId: String) {
        activeConnections[taskId]?.forEach { runCatching { it.disconnect() } }
        activeConnections[taskId]?.clear()
    }

    private fun startTicker() {
        ticker.scheduleAtFixedRate({
            var anyActive = false
            for (task in tasks.values) {
                if (task.status == DownloadStatus.DOWNLOADING) {
                    anyActive = true
                    val nowBytes = task.downloadedBytes.get()
                    val diff = (nowBytes - task.lastSampleBytes).coerceAtLeast(0L)
                    task.speedBytesPerSec = diff
                    task.lastSampleBytes = nowBytes
                    task.etaSeconds = if (task.totalSize > 0 && diff > 0) {
                        ((task.totalSize - nowBytes).coerceAtLeast(0L)) / diff
                    } else 0L
                }
            }
            if (anyActive) {
                tickCounter++
                if (tickCounter % 3 == 0) saveDb()
                notifyListeners()
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun extractFilename(contentDisposition: String?, finalUrl: String): String {
        if (!contentDisposition.isNullOrBlank()) {
            val utf8Regex = Regex("""filename\*=UTF-8''([^;]+)""", RegexOption.IGNORE_CASE)
            utf8Regex.find(contentDisposition)?.groupValues?.getOrNull(1)?.let {
                return runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
            }
            val simpleRegex = Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE)
            simpleRegex.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { return it }
        }
        val path = runCatching { URL(finalUrl).path }.getOrDefault("")
        val base = path.substringAfterLast('/')
        if (base.isNotBlank()) {
            return runCatching { URLDecoder.decode(base, "UTF-8") }.getOrDefault(base)
        }
        return "file_${System.currentTimeMillis()}.bin"
    }

    private fun sanitizeFilename(name: String): String =
        name.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .trim()
            .ifBlank { "download.bin" }
            .take(120)

    @Synchronized
    private fun saveDb() {
        runCatching {
            val arr = JSONArray()
            tasks.values.forEach { arr.put(it.toJson()) }
            dbFile.writeText(arr.toString())
        }
    }

    private fun loadDb() {
        if (!dbFile.exists()) return
        runCatching {
            val arr = JSONArray(dbFile.readText())
            for (i in 0 until arr.length()) {
                val t = DownloadTask.fromJson(arr.getJSONObject(i))
                tasks[t.id] = t
            }
        }
    }
}
