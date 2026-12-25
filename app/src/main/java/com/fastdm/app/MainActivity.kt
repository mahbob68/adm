package com.fastdm.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.button.MaterialButton
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var etUrls: EditText
    private lateinit var spThreads: Spinner
    private lateinit var tvEmpty: TextView
    private lateinit var rvDownloads: RecyclerView
    private lateinit var adapter: DownloadAdapter

    private val threadOptions = listOf(4, 8, 12, 16)

    private val engineListener: () -> Unit = {
        runOnUiThread { refreshList() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        DownloadEngine.init(applicationContext)
        requestRuntimePermissions()

        etUrls = findViewById(R.id.etUrls)
        spThreads = findViewById(R.id.spThreads)
        tvEmpty = findViewById(R.id.tvEmpty)
        rvDownloads = findViewById(R.id.rvDownloads)

        val threadLabels = threadOptions.map { "$it اتصال هم‌زمان" }
        spThreads.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, threadLabels)
        spThreads.setSelection(1)

        adapter = DownloadAdapter()
        rvDownloads.layoutManager = LinearLayoutManager(this)
        (rvDownloads.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        rvDownloads.adapter = adapter

        findViewById<MaterialButton>(R.id.btnPaste).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clipText.isNotBlank()) {
                val cur = etUrls.text.toString().trim()
                etUrls.setText(if (cur.isEmpty()) clipText else "$cur\n$clipText")
            }
        }

        findViewById<MaterialButton>(R.id.btnAdd).setOnClickListener {
            val lines = etUrls.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            val threads = threadOptions[spThreads.selectedItemPosition]
            val added = DownloadEngine.addUrls(lines, threads)
            if (added > 0) {
                etUrls.text.clear()
                Toast.makeText(this, "$added لینک به صف اضافه شد", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "لینک معتبر http یا https وارد کنید", Toast.LENGTH_SHORT).show()
            }
        }

        refreshList()
    }

    override fun onStart() {
        super.onStart()
        DownloadEngine.addListener(engineListener)
        refreshList()
    }

    override fun onStop() {
        DownloadEngine.removeListener(engineListener)
        super.onStop()
    }

    private fun refreshList() {
        val list = DownloadEngine.getTasks()
        tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        adapter.submit(list)
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }
    }

    inner class DownloadAdapter : RecyclerView.Adapter<DownloadAdapter.VH>() {
        private var items: List<DownloadTask> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun submit(newItems: List<DownloadTask>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            val downloaded = t.downloadedBytes.get()
            val pct = when {
                t.status == DownloadStatus.COMPLETED -> 100.0
                t.totalSize > 0 -> (downloaded * 100.0 / t.totalSize).coerceIn(0.0, 99.9)
                else -> 0.0
            }

            holder.tvFilename.text = t.filename
            holder.tvStatus.text = t.status.faLabel
            holder.tvStatus.setBackgroundColor(
                when (t.status) {
                    DownloadStatus.DOWNLOADING -> Color.parseColor("#1D4ED8")
                    DownloadStatus.COMPLETED -> Color.parseColor("#047857")
                    DownloadStatus.PAUSED -> Color.parseColor("#B45309")
                    DownloadStatus.ERROR -> Color.parseColor("#B91C1C")
                    DownloadStatus.QUEUED -> Color.parseColor("#475569")
                }
            )

            val sizeText = if (t.totalSize > 0) {
                "${formatSize(downloaded)} / ${formatSize(t.totalSize)}"
            } else {
                formatSize(downloaded)
            }

            val connCount = if (t.supportsRange) t.threads else 1
            val metaParts = mutableListOf(
                String.format(Locale.US, "%.1f%%", pct),
                sizeText,
                "اتصال: $connCount"
            )
            if (t.status == DownloadStatus.DOWNLOADING) {
                metaParts.add("سرعت: ${formatSize(t.speedBytesPerSec)}/s")
                if (t.etaSeconds > 0) metaParts.add("زمان: ${formatTime(t.etaSeconds)}")
            }
            holder.tvMeta.text = metaParts.joinToString("  •  ")
            holder.progressBar.progress = (pct * 10).toInt()

            when {
                t.error != null -> {
                    holder.tvExtra.visibility = View.VISIBLE
                    holder.tvExtra.setTextColor(Color.parseColor("#FCA5A5"))
                    holder.tvExtra.text = "خطا: ${t.error}"
                }
                t.status == DownloadStatus.COMPLETED && !t.savedDisplayPath.isNullOrBlank() -> {
                    holder.tvExtra.visibility = View.VISIBLE
                    holder.tvExtra.setTextColor(Color.parseColor("#6EE7B7"))
                    holder.tvExtra.text = "ذخیره شد در: ${t.savedDisplayPath}"
                }
                else -> holder.tvExtra.visibility = View.GONE
            }

            when (t.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                    holder.btnToggle.visibility = View.VISIBLE
                    holder.btnToggle.text = "توقف"
                    holder.btnToggle.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D97706"))
                    holder.btnToggle.setOnClickListener { DownloadEngine.pause(t.id) }
                }
                DownloadStatus.PAUSED, DownloadStatus.ERROR -> {
                    holder.btnToggle.visibility = View.VISIBLE
                    holder.btnToggle.text = "ادامه"
                    holder.btnToggle.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#059669"))
                    holder.btnToggle.setOnClickListener { DownloadEngine.resume(t.id) }
                }
                DownloadStatus.COMPLETED -> {
                    holder.btnToggle.visibility = View.GONE
                }
            }

            holder.btnDelete.setOnClickListener { DownloadEngine.delete(t.id) }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvFilename: TextView = v.findViewById(R.id.tvFilename)
            val tvStatus: TextView = v.findViewById(R.id.tvStatus)
            val tvMeta: TextView = v.findViewById(R.id.tvMeta)
            val progressBar: ProgressBar = v.findViewById(R.id.progressBar)
            val tvExtra: TextView = v.findViewById(R.id.tvExtra)
            val btnToggle: MaterialButton = v.findViewById(R.id.btnToggle)
            val btnDelete: MaterialButton = v.findViewById(R.id.btnDelete)
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var n = bytes.toDouble()
        var i = 0
        while (n >= 1024 && i < units.lastIndex) {
            n /= 1024.0
            i++
        }
        return if (i == 0) "${bytes} B" else String.format(Locale.US, "%.2f %s", n, units[i])
    }

    private fun formatTime(sec: Long): String {
        val m = sec / 60
        val s = sec % 60
        return if (m > 0) "${m}m ${s}s" else "${s}s"
    }
}
