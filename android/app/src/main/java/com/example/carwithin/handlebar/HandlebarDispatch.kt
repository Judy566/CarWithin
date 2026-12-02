package com.example.carwithin.handlebar

/**
 * 语义动作 → CarLife 线缆命令。
 *
 * 方向/确认/返回/home 走车机硬键：`:9340` touch 通道，消息号 425992（0x00068008），
 * 载荷 protobuf{field1 = 键值}，键值与官方车机端 SDK CommonParams 一致。
 * 语音走 `:7240` cmd 通道的 65638（0x00010066），因为 0x68008 的 VR_START 在新版
 * CarLife+ 上被忽略。
 */
internal object HandlebarDispatch {
    const val MSG_HARD_KEY = 425992
    const val MSG_HU_VOICE_CONTROL = 65638

    const val KEY_HOME = 0x01
    const val KEY_BACK = 0x0E
    const val KEY_PREV = 0x0F
    const val KEY_NEXT = 0x10
    const val KEY_OK = 0x14
    const val KEY_LEFT = 0x15
    const val KEY_RIGHT = 0x16
    const val KEY_UP = 0x17
    const val KEY_DOWN = 0x18
    /** 旋钮：逆时针 / 顺时针。CarLife 收到后走自己的 FocusArea 焦点框架（内部拐成 301/300）。 */
    const val KEY_ROTATE_PREV = 7
    const val KEY_ROTATE_NEXT = 6
    const val KEY_PLAY = 0x1F
    const val KEY_PAUSE = 0x20

    const val VOICE_START_COMMAND = 1
    const val VOICE_START_OPT = 2

    /** 硬键键值；返回 null 表示这条动作要走语音或直接丢弃。 */
    fun hardKeyOf(action: HbAction): Int? = when (action) {
        HbAction.PREV -> KEY_PREV
        HbAction.NEXT -> KEY_NEXT
        HbAction.UP -> KEY_UP
        HbAction.DOWN -> KEY_DOWN
        HbAction.LEFT -> KEY_LEFT
        HbAction.RIGHT -> KEY_RIGHT
        HbAction.OK -> KEY_OK
        HbAction.BACK -> KEY_BACK
        HbAction.ROTATE_PREV -> KEY_ROTATE_PREV
        HbAction.ROTATE_NEXT -> KEY_ROTATE_NEXT
        HbAction.HOME -> KEY_HOME
        HbAction.PLAY -> KEY_PLAY
        HbAction.PAUSE -> KEY_PAUSE
        else -> null
    }

    fun isVoice(action: HbAction): Boolean = action == HbAction.VOICE
}
