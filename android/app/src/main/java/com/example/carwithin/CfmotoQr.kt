package com.example.carwithin

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 春风仪表二维码：官方页面的链接里带 ssid / pwd / auth，扫码后直接拿来登记 Wi-Fi。
 *
 * 新款（官方 App 页）：
 *   https://c.cfmoto.com/app/download.html?modelid=37416&sn=JWbW&action=9
 *   &ssid=CFMOTO-58a61f&pwd=cfb92edf3e&auth=wpa2-psk&mac=...&name=CFMOTO-58a61f
 *
 * 老款（仪表屏幕直接显示的热点）：
 *   标准 Wi-Fi 二维码 WIFI:T:WPA;S:DIRECT-go-CFMOTO-762EC3;P:12345678;;
 *   有的仪表只把纯热点名编码进去：DIRECT-go-CFMOTO-762EC3
 */
internal object CfmotoQr {
    data class Wifi(val ssid: String, val password: String, val auth: String)

    /** 新款 `CFMOTO-xxxxxx` 与老款 `DIRECT-go-CFMOTO-xxxxxx` 都算春风热点。 */
    fun isCfmotoSsid(ssid: String): Boolean {
        val value = ssid.trim()
        return value.contains("CFMOTO", ignoreCase = true) ||
            (value.startsWith("DIRECT-", ignoreCase = true) && value.contains("CFMOTO", ignoreCase = true))
    }

    fun parse(text: String): Wifi? {
        val value = text.trim()
        if (value.isEmpty()) return null
        wifiQr(value)?.let { return it }
        urlQuery(value)?.let { return it }
        // 老款仪表可能只把热点名编码进二维码，没有密码字段（开放热点）。
        if (value.length <= 32 && !value.contains(' ') && isCfmotoSsid(value)) return Wifi(value, "", "open")
        return null
    }

    /** WIFI:T:WPA;S:ssid;P:pwd;H:false;; 标准格式，反斜杠转义的 ; , : \ " 需要还原。 */
    private fun wifiQr(value: String): Wifi? {
        if (!value.startsWith("WIFI:", ignoreCase = true)) return null
        val fields = HashMap<String, String>()
        val body = value.substring(5)
        val item = StringBuilder()
        var escaped = false
        val parts = ArrayList<String>()
        body.forEach { c ->
            when {
                escaped -> { item.append(c); escaped = false }
                c == '\\' -> escaped = true
                c == ';' -> { if (item.isNotEmpty()) parts.add(item.toString()); item.setLength(0) }
                else -> item.append(c)
            }
        }
        if (item.isNotEmpty()) parts.add(item.toString())
        parts.forEach { pair ->
            val index = pair.indexOf(':').takeIf { it > 0 } ?: return@forEach
            fields.putIfAbsent(pair.substring(0, index).uppercase(), pair.substring(index + 1))
        }
        val ssid = (fields["S"] ?: fields["SSID"])?.trim().orEmpty()
        if (ssid.isEmpty() || ssid.length > 32) return null
        val password = fields["P"] ?: fields["PSK"] ?: ""
        val type = (fields["T"] ?: "WPA").uppercase()
        val open = type == "NOPASS" || type == "OPEN" || type == "NONE"
        if (!open && (password.length < 8 || password.length > 63)) return null
        return Wifi(ssid, if (open) "" else password, if (open) "open" else "wpa2-psk")
    }

    private fun urlQuery(value: String): Wifi? {
        val query = when {
            value.contains('?') -> value.substringAfter('?').substringBefore('#')
            else -> value.substringBefore('#')
        }
        if (!query.contains('=')) return null
        val params = HashMap<String, String>()
        query.split('&').forEach { pair ->
            val index = pair.indexOf('=').takeIf { it > 0 } ?: return@forEach
            val key = decode(pair.substring(0, index)).lowercase()
            val data = decode(pair.substring(index + 1))
            if (data.isNotEmpty()) params.putIfAbsent(key, data)
        }
        val ssid = (params["ssid"] ?: params["name"])?.trim().orEmpty()
        if (ssid.isEmpty() || ssid.length > 32) return null
        val password = params["pwd"] ?: params["password"] ?: params["psk"] ?: ""
        val auth = params["auth"].orEmpty()
        val open = auth.startsWith("open", true) || auth.startsWith("none", true) || auth == "nopass"
        if (!open && password.isNotEmpty() && (password.length < 8 || password.length > 63)) return null
        if (!open && password.isEmpty()) return null
        return Wifi(ssid, if (open) "" else password, if (open) "open" else auth.ifEmpty { "wpa2-psk" })
    }

    private fun decode(text: String): String = try {
        URLDecoder.decode(text, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        text
    }
}
