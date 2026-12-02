package com.example.carwithin.handlebar

import android.content.Context

/** 车把按键的语义动作，与物理键位解耦，方便以后改映射。 */
internal enum class HbAction(val id: String) {
    NONE("none"),
    PREV("prev"),
    NEXT("next"),
    UP("up"),
    DOWN("down"),
    LEFT("left"),
    RIGHT("right"),
    OK("ok"),
    BACK("back"),
    HOME("home"),
    VOICE("voice"),
    PLAY("play"),
    PAUSE("pause"),
    /** CarLife 旋钮：逆时针=上一项、顺时针=下一项，走它自己的 FocusArea 焦点框架。 */
    ROTATE_PREV("rotatePrev"),
    ROTATE_NEXT("rotateNext"),
    /** 自绘界面里的焦点移动与激活，不走 CarLife 的方向键。 */
    FOCUS_PREV("focusPrev"),
    FOCUS_NEXT("focusNext"),
    ACTIVATE("activate"),
}

/**
 * 车把按键偏好。默认关闭——用户必须在设置里手动打开，避免一升级就抢蓝牙媒体按键。
 */
internal object HandlebarPrefs {
    private const val PREF = "handlebar"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_RESTORE = "restore_volume"
    private const val KEY_DOUBLE = "double_ms"
    private const val KEY_LONG = "long_ms"
    private const val KEY_QUIET = "quiet_ms"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 按完立刻把媒体音量设回去，避免按车把改掉手机音量。 */
    fun restoresVolume(context: Context): Boolean = prefs(context).getBoolean(KEY_RESTORE, true)


    fun doubleTapMs(context: Context): Long = prefs(context).getLong(KEY_DOUBLE, 320L).coerceIn(180L, 900L)

    /** 连击判断窗口：一档之后等多久没有下一档就判单击。默认 140ms（快），滑块可调到 400。 */
    fun quietMs(context: Context): Long = prefs(context).getLong(KEY_QUIET, 140L).coerceIn(130L, 400L)

    fun setQuietMs(context: Context, ms: Long) {
        prefs(context).edit().putLong(KEY_QUIET, ms.coerceIn(130L, 400L)).apply()
    }

    fun longPressMs(context: Context): Long = prefs(context).getLong(KEY_LONG, 550L).coerceIn(300L, 1_500L)

    /**
     * 默认映射：上下键单击翻上一项/下一项；三击上键确认、三击下键返回
     * （双击留给误触，不触发任何动作）。
     */
    fun actionOf(channel: Channel, gesture: Gesture, context: Context): HbAction {
        val key = "${channel.id}.${gesture.id}"
        val override = prefs(context).getString(key, null)
        override?.let { HbAction.entries.firstOrNull { a -> a.id == it } }?.let { return it }
        return when (channel) {
            // CarLife 车机端对 0x0F/0x10（上一曲/下一曲）在列表界面没有反应，
            // 但方向键 0x17/0x18/0x15/0x16 能真正移动焦点，所以单击走方向键。
            // 不做长按、不做语音，只保留单击/三击两档。
            Channel.PREV -> when (gesture) {
                Gesture.SINGLE -> HbAction.ROTATE_PREV
                Gesture.DOUBLE -> HbAction.NONE
                Gesture.TRIPLE -> HbAction.OK
                Gesture.LONG -> HbAction.NONE
            }

            Channel.NEXT -> when (gesture) {
                Gesture.SINGLE -> HbAction.ROTATE_NEXT
                Gesture.DOUBLE -> HbAction.NONE
                Gesture.TRIPLE -> HbAction.BACK
                Gesture.LONG -> HbAction.NONE
            }

            // 播放键完全不接管：单击仍由系统做播放/暂停
            Channel.SELECT -> HbAction.NONE
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}

/** 一次按键落在哪个语义通道上。 */
internal enum class Channel(val id: String) {
    PREV("prev"),
    NEXT("next"),
    SELECT("select"),
}

internal enum class Gesture(val id: String) {
    SINGLE("single"),
    DOUBLE("double"),
    TRIPLE("triple"),
    LONG("long"),
}
