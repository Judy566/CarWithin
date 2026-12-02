// SPDX-License-Identifier: AGPL-3.0-or-later
package com.example.carwithin.sender

import android.content.Context
import android.os.Build
import android.os.SystemClock

/**
 * 发送端路由器：自动探测已安装的 CarLife 发送端并拉起。
 *
 * 优先级按机型品牌走：本机厂商自带的车联优先（小米 CarWith / OPPO·一加·realme Car+ /
 * vivo 智能车载 / 荣耀车联），再退到品牌无关的百度 CarLife+，最后才是其余兜底。
 * 固定顺序会让装了多个车联的机器选错宿主——OPPO 上被 CarLife+ 顶掉 Car+ 就是这么来的。
 */
object SenderRouter {
    private const val LAUNCH_COOLDOWN_MS = 5_000L

    private val senders: List<Sender> = listOf(
        CarWithSender,
        CarLifeSender,
        CarPlusSender,
        VivoSender,
        HonorSender,
    )

    @Volatile private var lastLaunchAt = 0L

    /** 按本机品牌排出的候选顺序；detect 与 launch 共用，保证两边选中的是同一个。 */
    private fun ordered(context: Context): List<Sender> {
        val brand = (Build.BRAND + " " + Build.MANUFACTURER).lowercase()
        val native = when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> CarWithSender
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ||
                brand.contains("oplus") -> CarPlusSender
            brand.contains("vivo") || brand.contains("iqoo") -> VivoSender
            brand.contains("honor") || brand.contains("hihonor") -> HonorSender
            else -> null
        }
        // CarLife+ 独立版永远垫底：组件能用就不该让独立版插队
        val tail = senders.filter { it !== native && it !== CarLifeSender } + CarLifeSender
        return if (native != null) listOf(native) + tail else tail
    }

    /** 返回优先级最高且已安装的发送端；均未安装时返回 null。 */
    fun detect(context: Context): Sender? = ordered(context).firstOrNull { it.isInstalled(context) }

    /** 用于界面文案的发送端名称；未检测到时返回「发送端」。 */
    fun displayName(context: Context): String = detect(context)?.displayName ?: "发送端"

    /** 指导用户在发送端里开启无线车机模式的操作提示。 */
    fun wirelessHint(context: Context): String =
        detect(context)?.wirelessHint ?: "请在发送端中开启「无线连接」"

    /**
     * 探测并拉起发送端；全部未安装或拉起失败时返回 false。
     *
     * `force = false` 时带冷却时间，供前台服务自动补拉使用，
     * 避免与用户手动触发的拉起重复；用户显式操作应传 `force = true`。
     */
    fun launch(context: Context, log: (String) -> Unit, force: Boolean = true): Boolean {
        if (!force) {
            val last = lastLaunchAt
            if (last != 0L && SystemClock.elapsedRealtime() - last < LAUNCH_COOLDOWN_MS) {
                log("[SENDER] 发送端刚已拉起，跳过重复启动")
                return true
            }
        }
        val installed = ordered(context).filter { it.isInstalled(context) }
        if (installed.isEmpty()) {
            log("[SENDER] 未安装发送端：请安装小米 CarWith（com.miui.carlink）或百度 CarLife+（com.baidu.carlife）")
            return false
        }
        if (installed.size > 1) {
            log("[SENDER] 已安装多个发送端：" + installed.joinToString { it.displayName })
        }
        val sender = installed.first()
        log("[SENDER] 选用发送端：${sender.displayName}")
        val ok = sender.launch(context, log)
        if (ok) lastLaunchAt = SystemClock.elapsedRealtime()
        return ok
    }
}
