// SPDX-License-Identifier: AGPL-3.0-or-later
// HonorSender is CarWithin's own addition on top of the MotoScreen sender set.
package com.example.carwithin.sender

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * 荣耀车联。必须从官方连接页进入：直接启动 CarLife+ 的欢迎页不会创建投屏 Surface，
 * 只有荣耀车联自己的「开始连接」页才会把虚拟屏和 CarLife 发送引擎带起来。
 */
object HonorSender : Sender {
    override val id = "honor"
    override val displayName = "荣耀车联"
    override val wirelessHint = "请在荣耀车联里点「开始连接」，等出桌面再返回"

    private const val HONOR_PKG = "com.hihonor.auto"
    private const val HONOR_MANAGER = "com.hihonor.auto.settings.ManagerActivity"
    private const val HONOR_ACTION = "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW"
    private const val CARLIFE_HONOR = "com.baidu.carlife.honor"
    private const val CARLIFE_HONOR_ACTIVITY = "com.baidu.carlife.CarlifeActivity"

    override fun isInstalled(context: Context): Boolean =
        isSenderPackageInstalled(context, HONOR_PKG) ||
            isSenderPackageInstalled(context, CARLIFE_HONOR)

    override fun launch(context: Context, log: (String) -> Unit): Boolean {
        if (!isSenderPackageInstalled(context, HONOR_PKG)) {
            log("[SENDER] 荣耀车联未安装")
            return false
        }
        val ok = runCatching {
            context.startActivity(
                Intent(HONOR_ACTION).apply {
                    component = ComponentName(HONOR_PKG, HONOR_MANAGER)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                },
            )
        }
        if (ok.isSuccess) {
            log("[SENDER] 已打开荣耀车联连接页，请点「开始连接」")
            return true
        }
        log("[SENDER] 荣耀车联连接页被拒：" + (ok.exceptionOrNull()?.javaClass?.simpleName ?: "unknown"))
        if (isSenderPackageInstalled(context, CARLIFE_HONOR)) {
            val fallback = runCatching {
                context.startActivity(
                    Intent().apply {
                        component = ComponentName(CARLIFE_HONOR, CARLIFE_HONOR_ACTIVITY)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    },
                )
            }
            if (fallback.isSuccess) {
                log("[SENDER] 已打开 CarLife+ 荣耀版，注意这里只有欢迎页，需从荣耀车联进入才出画面")
                return true
            }
        }
        return launchSenderApp(context, HONOR_PKG, "荣耀车联", log)
    }
}
