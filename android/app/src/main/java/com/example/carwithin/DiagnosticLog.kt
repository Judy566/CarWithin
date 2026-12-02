package com.example.carwithin

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 持久化诊断日志：诊断页只留 24 行滚动内容，出问题时截图留言常常对不上时序。
 * 这里把所有 record() 原文按毫秒时间戳落到 files/logs/carwithin.log，超过 1MB 轮转一次，
 * 导出时把上一份和当前一份按时间正序拼起来，头部队列版本、机型、系统。
 */
internal object DiagnosticLog {
    private const val MAX_BYTES = 1024 * 1024L
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lock = Any()
    private var writer: FileWriter? = null

    private fun dir(context: Context) = File(context.filesDir, "logs").apply { mkdirs() }

    private fun ensure(context: Context): FileWriter? = synchronized(lock) {
        writer?.let { return it }
        val folder = dir(context)
        val live = File(folder, "carwithin.log")
        if (live.exists() && live.length() > MAX_BYTES) {
            val previous = File(folder, "carwithin.1.log")
            runCatching {
                if (previous.exists()) previous.delete()
                live.renameTo(previous)
            }
        }
        runCatching { FileWriter(live, true).also { writer = it } }.getOrNull()
    }

    @JvmStatic
    fun append(context: Context, message: String) {
        if (message.isBlank()) return
        val line = stamp.format(Date()) + " " + message.replace('\n', ' ') + "\n"
        synchronized(lock) {
            val out = ensure(context) ?: return
            runCatching {
                out.write(line)
                out.flush()
            }
        }
    }

    fun currentFile(context: Context): File = File(dir(context), "carwithin.log")

    /** 导出成单个文件：头部加版本与机型，正文先轮转的旧文件、再当前文件。 */
    fun export(context: Context): File {
        val folder = dir(context)
        val merged = File(folder, "carwithin-export.log")
        val header = buildString {
            append("CarWithin ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("机型 ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            append(" · Android ").append(Build.VERSION.RELEASE)
            append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("导出 ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append("\n\n")
        }
        runCatching {
            merged.writeText(header)
            File(folder, "carwithin.1.log").takeIf { it.exists() }?.let { merged.appendText(it.readText()) }
            File(folder, "carwithin.log").takeIf { it.exists() }?.let { merged.appendText(it.readText()) }
        }
        return merged
    }

    fun clear(context: Context) = synchronized(lock) {
        runCatching { writer?.close() }
        writer = null
        val folder = dir(context)
        runCatching { File(folder, "carwithin.log").delete() }
        runCatching { File(folder, "carwithin.1.log").delete() }
    }
}
