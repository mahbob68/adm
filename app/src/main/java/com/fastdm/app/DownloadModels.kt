package com.fastdm.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

enum class DownloadStatus(val faLabel: String) {
    QUEUED("در صف"),
    DOWNLOADING("در حال دانلود"),
    PAUSED("متوقف‌شده"),
    COMPLETED("تکمیل‌شده"),
    ERROR("خطا")
}

data class ChunkInfo(
    val start: Long,
    val end: Long,
    @Volatile var downloaded: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("start", start)
        put("end", end)
        put("downloaded", downloaded)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChunkInfo = ChunkInfo(
            start = obj.getLong("start"),
            end = obj.getLong("end"),
            downloaded = obj.optLong("downloaded", 0L)
        )
    }
}

class DownloadTask(
    val id: String,
    val url: String,
    var finalUrl: String? = null,
    var filename: String = "در حال بررسی...",
    var tempFilePath: String? = null,
    var savedDisplayPath: String? = null,
    @Volatile var status: DownloadStatus = DownloadStatus.QUEUED,
    var threads: Int = 8,
    var supportsRange: Boolean = false,
    var totalSize: Long = 0L,
    val downloadedBytes: AtomicLong = AtomicLong(0L),
    @Volatile var speedBytesPerSec: Long = 0L,
    @Volatile var etaSeconds: Long = 0L,
    var error: String? = null,
    val chunks: MutableList<ChunkInfo> = mutableListOf(),
    val createdAt: Long = System.currentTimeMillis()
) {
    @Volatile
    var lastSampleBytes: Long = downloadedBytes.get()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("finalUrl", finalUrl ?: JSONObject.NULL)
        put("filename", filename)
        put("tempFilePath", tempFilePath ?: JSONObject.NULL)
        put("savedDisplayPath", savedDisplayPath ?: JSONObject.NULL)
        put("status", status.name)
        put("threads", threads)
        put("supportsRange", supportsRange)
        put("totalSize", totalSize)
        put("downloaded", downloadedBytes.get())
        put("error", error ?: JSONObject.NULL)
        put("createdAt", createdAt)
        val arr = JSONArray()
        synchronized(chunks) {
            chunks.forEach { arr.put(it.toJson()) }
        }
        put("chunks", arr)
    }

    companion object {
        fun fromJson(obj: JSONObject): DownloadTask {
            val savedStatus = runCatching {
                DownloadStatus.valueOf(obj.optString("status", "PAUSED"))
            }.getOrDefault(DownloadStatus.PAUSED)

            val restoredStatus = if (savedStatus == DownloadStatus.DOWNLOADING) {
                DownloadStatus.PAUSED
            } else {
                savedStatus
            }

            val task = DownloadTask(
                id = obj.getString("id"),
                url = obj.getString("url"),
                finalUrl = obj.optString("finalUrl").takeIf { it.isNotEmpty() && it != "null" },
                filename = obj.optString("filename", "download.bin"),
                tempFilePath = obj.optString("tempFilePath").takeIf { it.isNotEmpty() && it != "null" },
                savedDisplayPath = obj.optString("savedDisplayPath").takeIf { it.isNotEmpty() && it != "null" },
                status = restoredStatus,
                threads = obj.optInt("threads", 8),
                supportsRange = obj.optBoolean("supportsRange", false),
                totalSize = obj.optLong("totalSize", 0L),
                downloadedBytes = AtomicLong(obj.optLong("downloaded", 0L)),
                error = obj.optString("error").takeIf { it.isNotEmpty() && it != "null" },
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
            val arr = obj.optJSONArray("chunks")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    task.chunks.add(ChunkInfo.fromJson(arr.getJSONObject(i)))
                }
            }
            return task
        }
    }
}
