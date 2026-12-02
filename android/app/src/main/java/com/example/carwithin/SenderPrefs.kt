package com.example.carwithin

import android.content.Context
import com.example.carwithin.sender.CarLifeSender
import com.example.carwithin.sender.CarPlusSender
import com.example.carwithin.sender.CarWithSender
import com.example.carwithin.sender.HonorSender
import com.example.carwithin.sender.Sender
import com.example.carwithin.sender.SenderRouter
import com.example.carwithin.sender.VivoSender
import com.example.carwithin.vendor.carlife.CarLifeLink

/**
 * 发送端偏好（0 自动 / 1 小米 CarWith / 2 百度 CarLife+ / 3 OPPO Car+）与协议档位的桥梁。
 *
 * 具体探测与拉起逻辑在 sender/ 下：那是 MotoScreen（AGPL-3.0）的发送端实现，整段引入后
 * 仅改了包名；协议档位仍用本项目的 CarLifeLink。
 */
internal object SenderPrefs {
    fun forPreference(preference: Int): Sender? = when (preference) {
        1 -> CarWithSender
        2 -> CarLifeSender
        3 -> CarPlusSender
        4 -> VivoSender
        5 -> HonorSender
        else -> null
    }

    /** OPPO Car+ 走 4.0 加密档，其余发送端一律走明文 3.0。 */
    fun modeOf(sender: Sender): Int =
        if (sender.id == CarPlusSender.id) CarLifeLink.MODE_OPPO else CarLifeLink.MODE_PLAIN

    fun describe(context: Context): String = SenderRouter.displayName(context)

    fun detect(context: Context): Sender? = SenderRouter.detect(context)

    fun launch(context: Context, log: (String) -> Unit, force: Boolean = true): Boolean =
        SenderRouter.launch(context, log, force)
}
