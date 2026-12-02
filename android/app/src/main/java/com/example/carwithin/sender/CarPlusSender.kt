// SPDX-License-Identifier: AGPL-3.0-or-later
package com.example.carwithin.sender

import android.content.Context
import com.example.carwithin.carplus.CarPlusLauncher

/** OPPO Car+ 发送端：沿用上游检测与拉起逻辑，作为 CarLife+ 之外的兼容路径。 */
object CarPlusSender : Sender {
    override val id = "carplus"
    override val displayName = "OPPO Car+"
    override val wirelessHint = "请在 OPPO Car+ 中开启无线连接"

    private val PACKAGES = listOf(
        "com.oplus.ocar",
        "com.coloros.ocar",
        "com.oppo.ocar",
        "com.oplus.car",
    )

    override fun isInstalled(context: Context): Boolean =
        PACKAGES.any { isSenderPackageInstalled(context, it) }

    override fun launch(context: Context, log: (String) -> Unit): Boolean =
        CarPlusLauncher.launch(context, log)
}
