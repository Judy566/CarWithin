package com.example.carwithin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新：仓库里放 update.json（版本、APK 地址、sha256、说明），APK 放 Release 附件。
 * 三个渠道同一条资源地址，逐个换前缀重试：直连 GitHub → gh-proxy.com → ghproxy.net。
 */
internal object AppUpdater {
    const val REPO = "Judy566/CarWithin"
    private const val BRANCH = "main"
    private const val META = "https://raw.githubusercontent.com/$REPO/$BRANCH/update.json"

    /** 镜像优先：gh-proxy → ghproxy → 直连。直连只作兜底，国内它最容易超时。 */
    val channels: List<Pair<String, String>> = listOf(
        "https://gh-proxy.com/" to "gh-proxy.com",
        "https://ghproxy.net/" to "ghproxy.net",
        "" to "GitHub 直连",
    )

    /** 本次检查命中的渠道，只在内存里，用来让随后的下载先走同一家。 */
    @Volatile
    private var preferred: String? = null

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val sha256: String,
        val notes: String,
        val force: Boolean,
        val channel: String,
    )

    class Failure(message: String) : IOException(message)

    fun check(): Info {
        preferred = null
        var last: Exception? = null
        for ((prefix, name) in channels) {
            try {
                val info = fetch(prefix + META + "?t=" + System.currentTimeMillis(), name)
                preferred = name
                return info
            } catch (e: Exception) {
                last = e
            }
        }
        throw Failure("三个渠道都取不到 update.json：" + (last?.message ?: "未知错误"))
    }

    /** 下载顺序：刚才检查命中的镜像排第一，其余按原顺序兜底。 */
    private fun downloadOrder(): List<Pair<String, String>> {
        val hit = channels.filter { it.second == preferred }
        return hit + channels.filter { it.second != preferred }
    }

    private fun fetch(url: String, channel: String): Info {
        // 镜像正常 1 秒内返回，连接 4 秒、读 8 秒足够；ghproxy 偶发 5 秒也能过。
        val text = http(url, 4000, 8000)
        val json = JSONObject(text)
        val code = json.optInt("versionCode", 0)
        if (code <= 0) throw Failure("update.json 缺少 versionCode")
        return Info(
            versionCode = code,
            versionName = json.optString("versionName", code.toString()),
            apkUrl = json.getString("apk"),
            sha256 = json.optString("sha256", ""),
            notes = json.optString("notes", ""),
            force = json.optBoolean("force", false),
            channel = channel,
        )
    }

    private fun http(url: String, connectMs: Int, readMs: Int): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = connectMs
        connection.readTimeout = readMs
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "CarWithin/${BuildConfig.VERSION_NAME}")
        connection.setRequestProperty("Cache-Control", "no-cache")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw Failure("HTTP $code")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** 下载并校验 sha256；某个渠道失败就换下一个，最后返回落盘文件。 */
    fun download(context: Context, info: Info, onProgress: (Int) -> Unit): File {
        val folder = File(context.filesDir, "update").apply { mkdirs() }
        val target = File(folder, "CarWithin-${info.versionName}.apk")
        var last: Exception? = null
        for ((prefix, name) in downloadOrder()) {
            try {
                val url = prefix + info.apkUrl
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 8000
                connection.readTimeout = 30000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "CarWithin/${BuildConfig.VERSION_NAME}")
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) throw Failure("$name HTTP $code")
                    val total = connection.contentLengthLong
                    var read = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    connection.inputStream.use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n <= 0) break
                                output.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                read += n
                                if (total > 0) onProgress((read * 100 / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                    if (read < 1_000_000) throw Failure("$name 下到的文件太小（$read 字节）")
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (info.sha256.isNotBlank() && !actual.equals(info.sha256, ignoreCase = true)) {
                        target.delete()
                        throw Failure("$name 校验不符：期望 ${info.sha256.take(12)}…，实际 ${actual.take(12)}…")
                    }
                    onProgress(100)
                    return target
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                last = e
            }
        }
        throw Failure("下载失败：" + (last?.message ?: "未知错误"))
    }

    /** 交给系统安装器（普通应用不能静默安装）。未授权「安装未知应用」时先跳设置。 */
    fun install(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            throw Failure("请先允许「安装未知应用」，再回来点一次安装")
        }
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun current(): String = BuildConfig.VERSION_NAME + "（" + BuildConfig.VERSION_CODE + "）"
}
