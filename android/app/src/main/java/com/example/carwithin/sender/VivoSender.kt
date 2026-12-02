// SPDX-License-Identifier: AGPL-3.0-or-later
// VivoSender is CarWithin's own addition on top of the MotoScreen sender set.
package com.example.carwithin.sender

import android.content.Context

/**
 * vivo / iQOO 智能车载（Jovi InCar）。
 *
 * 没有可靠的"无线连接"导出入口，只能把应用带到前台，由用户自己点无线连接；
 * 端口与协议和别家完全一致。
 */
object VivoSender : Sender {
    override val id = "vivo"
    override val displayName = "vivo 智能车载"
    override val wirelessHint = "请在 vivo 智能车载里开启无线连接"

    private val packages = listOf(
        "com.vivo.car.networking",
        "com.vivo.carlauncher",
    )

    override fun isInstalled(context: Context): Boolean =
        packages.any { isSenderPackageInstalled(context, it) }

    override fun launch(context: Context, log: (String) -> Unit): Boolean {
        for (pkg in packages) {
            if (!isSenderPackageInstalled(context, pkg)) continue
            log("[SENDER] installed vivo host: $pkg")
            if (launchSenderApp(context, pkg, "vivo 智能车载", log)) return true
        }
        log("[SENDER] vivo 智能车载未安装或无法拉起")
        return false
    }
}
