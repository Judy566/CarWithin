package com.example.carwithin.handlebar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.IntentCompat

/**
 * 车把按键捕获。按键走蓝牙 AVRCP，不走仪表那条 Wi-Fi/PXC 链路——必须与仪表蓝牙配对，
 * 并且我们注册一个"正在播放"的 MediaSession，仪表才会发键。
 *
 * 判定方式：看音量跳变跳了几格（不同 ROM 刻度不同，运行时校准"一档=几格"），
 * 用一个 250ms 的静默窗口把"很短时间内的追加"并进同一次动作：
 * 累计 1 档=单击、2 档=双击、3 档=三击；2/3 档立即发出，只有 1 档要等窗口结束。
 *
 * 音量按完立即回写原值，避免连按把手机音量越推越高，也避免档数失真。
 * 播放键完全不接管，单击仍是系统原生播放/暂停。
 */
internal class HandlebarController(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onAction: (HbAction) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)

    private var session: MediaSession? = null
    private var volumeObserver: ContentObserver? = null
    private var started = false
    private var selfAdjusting = false

    /**
     * 车把键最终调哪条音量流由系统决定：有通知时会跳到通知流。
     * 只盯媒体与铃/通知两条——Android 7 之后铃声与通知同流，多监听几条只会把一次按下放大成多次。
     */
    private val watchedStreams = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_RING,
    )

    /** 回写会再触发一次 onChange（回声），这段时间内一律忽略。 */
    private var ignoreUntil = 0L

    /** 记下"音量判定已处理过这一下"，键兜底到点时就用它去重。 */
    private val volumeHitAt = HashMap<Channel, Long>()
    private val baseline = HashMap<Int, Int>()

    /** 每条流各自校准"一档等于几格"，避免通知流和媒体流刻度不同互相污染。 */
    private val units = HashMap<Int, Int>()
    private var maxVolume = 15

    private var batchChannel: Channel? = null
    private var batchSteps = 0
    private var batchTimer: Runnable? = null

    private val lastKeyAt = HashMap<Channel, Long>()
    private val keyFallback = HashMap<Channel, Runnable>()
    private val lastEmit = HashMap<Channel, Pair<HbAction, Long>>()

    private val playbackState = PlaybackState.Builder()
        .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
        .build()

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: android.content.Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(
                mediaButtonIntent, android.content.Intent.EXTRA_KEY_EVENT, KeyEvent::class.java,
            ) ?: return false
            // 播放键交还系统：直接放行，不消费
            if (key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                key.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                key.keyCode == KeyEvent.KEYCODE_MEDIA_STOP ||
                key.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
            ) {
                return false
            }
            val channel = channelOf(key.keyCode) ?: return false
            when (key.action) {
                KeyEvent.ACTION_DOWN -> lastKeyAt[channel] = SystemClock.elapsedRealtime()
                KeyEvent.ACTION_UP -> armKeyFallback(channel)
            }
            return true
        }
    }

    fun start() {
        if (started) return
        if (!HandlebarPrefs.isEnabled(context)) {
            log("[BTN] 车把按键未开启，跳过")
            return
        }
        started = true
        maxVolume = (audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        // 一档不能用量程估：vivo 是 160 档、按一次跳 10，max/10 会算成 16。
        // 每条流只认第一次观测到的跳变作为一档。
        log("[BTN] ===== 车把按键启动 · 音量上限=$maxVolume 档，一档待首次按键校准 =====")
        logBluetooth()
        handler.post { initOnMain() }
    }

    private fun initOnMain() {
        if (!started) return
        try {
            val s = MediaSession(context, "CarWithin Handlebar")
            s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            s.setCallback(callback)
            s.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "CarWithin")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "车把控制中")
                    .build(),
            )
            s.isActive = true
            s.setPlaybackState(playbackState)
            session = s
            snapshot()
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) = onVolumeChanged()
            }
            volumeObserver = observer
            context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
            log("[BTN] MediaSession 就绪，音量基准=" + watchedStreams.joinToString("/") { "${streamName(it)}=${baseline[it] ?: -1}" })
        } catch (error: Throwable) {
            log("[BTN] 启动失败：${error.javaClass.simpleName}: ${error.message}")
        }
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacksAndMessages(null)
        batchTimer = null
        batchChannel = null
        batchSteps = 0
        keyFallback.clear()
        volumeObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        baseline.clear()
        units.clear()
        volumeObserver = null
        session?.isActive = false
        session?.release()
        session = null
        log("[BTN] ===== 车把按键停止 =====")
    }

    // ---------------------------------------------------------------- 音量 → 击数

    private fun onVolumeChanged() {
        if (selfAdjusting) return
        if (SystemClock.elapsedRealtime() < ignoreUntil) return
        if (baseline.isEmpty()) {
            snapshot()
            return
        }
        var hit = -1
        var from = 0
        var to = 0
        for (stream in watchedStreams) {
            val now = volumeOf(stream) ?: continue
            val old = baseline[stream] ?: continue
            if (now != old) {
                hit = stream
                from = old
                to = now
                break
            }
        }
        if (hit < 0) return
        // 一次按下可能同时改到两条流，直接全量刷新基准，别留下"待触发"的旧值。
        snapshot()
        val up = to > from
        val jump = kotlin.math.abs(to - from)
        val channel = if (up) Channel.PREV else Channel.NEXT
        val channelKey = channel
        volumeHitAt[channelKey] = SystemClock.elapsedRealtime()
        val one = unitFor(hit, jump)
        val steps = if (one <= 0) 1 else maxOf(1, Math.round(jump.toFloat() / one))
        restore(hit, from)
        log("[BTN] ${streamName(hit)}音量 ${if (up) "+" else "-"}$jump 档 = $steps 次（一档=$one 档，上限=$maxVolume）→ ${channel.id}")
        // 键事件已经代表这次按下时不再重复计数
        keyFallback.remove(channel)?.let { handler.removeCallbacks(it) }
        accumulate(channel, steps)
    }

    /** 每条流各自校准一档；观测到非整倍数时按 1 次计，不去缩一档。 */
    private fun unitFor(stream: Int, jump: Int): Int {
        if (jump <= 0) return 1
        val known = units[stream] ?: 0
        if (known <= 0) {
            units[stream] = jump
            log("[BTN] 校准：${streamName(stream)}首次跳 $jump 档 → 一档=$jump 档")
            return jump
        }
        if (jump % known == 0) return known
        log("[BTN] ${streamName(stream)}跳 $jump 不是一档($known)的整倍数，按 1 次计")
        return jump
    }

    private fun snapshot() {
        baseline.clear()
        for (stream in watchedStreams) volumeOf(stream)?.let { baseline[stream] = it }
    }

    private fun volumeOf(stream: Int): Int? = runCatching { audio?.getStreamVolume(stream) }.getOrNull()

    @Suppress("DEPRECATION")
    private fun streamName(stream: Int): String = when (stream) {
        AudioManager.STREAM_MUSIC -> "媒体"
        AudioManager.STREAM_RING -> "铃声"
        AudioManager.STREAM_NOTIFICATION -> "通知"
        AudioManager.STREAM_ALARM -> "闹钟"
        AudioManager.STREAM_SYSTEM -> "系统"
        AudioManager.STREAM_VOICE_CALL -> "通话"
        else -> "流$stream"
    }

    /** 累计档数：3 档立刻判三击（防误触），1/2 档等静默窗口结束再判，超过 3 档丢弃。 */
    private fun accumulate(channel: Channel, steps: Int) {
        if (batchChannel != channel || batchSteps + steps > 3) {
            batchTimer?.let { handler.removeCallbacks(it) }
            batchTimer = null
            batchChannel = channel
            batchSteps = 0
        }
        batchSteps += steps
        batchTimer?.let { handler.removeCallbacks(it) }
        if (batchSteps > 3) {
            batchTimer = null
            batchChannel = null
            batchSteps = 0
            log("[BTN] ${channel.id} 连按超过 3 次，丢弃")
            return
        }
        if (batchSteps == 3) {
            batchTimer = null
            batchChannel = null
            batchSteps = 0
            emit(channel, Gesture.TRIPLE)
            return
        }
        val total = batchSteps
        val timer = Runnable {
            batchTimer = null
            batchChannel = null
            batchSteps = 0
            emit(channel, if (total >= 2) Gesture.DOUBLE else Gesture.SINGLE)
        }
        batchTimer = timer
        handler.postDelayed(timer, HandlebarPrefs.quietMs(context))
    }

    /** 只发键事件、不改音量的设备（少数仪表把按键做成媒体键）走这条兜底。 */
    private fun armKeyFallback(channel: Channel) {
        keyFallback.remove(channel)?.let { handler.removeCallbacks(it) }
        val timer = Runnable {
            keyFallback.remove(channel)
            val hit = volumeHitAt[channel]
            if (hit != null && SystemClock.elapsedRealtime() - hit < 600L) {
                log("[BTN] ${channel.id} 键事件晚到，这次已由音量判定处理，丢弃")
                return@Runnable
            }
            log("[BTN] ${channel.id} 只有键事件、没有音量变化 → 按 1 档计")
            accumulate(channel, 1)
        }
        keyFallback[channel] = timer
        handler.postDelayed(timer, KEY_ONLY_MS)
    }

    private fun emit(channel: Channel, gesture: Gesture) {
        val action = HandlebarPrefs.actionOf(channel, gesture, context)
        if (action == HbAction.NONE) return
        val last = lastEmit[channel]
        if (last != null && last.first == action &&
            SystemClock.elapsedRealtime() - last.second < DEDUPE_MS
        ) {
            return
        }
        lastEmit[channel] = action to SystemClock.elapsedRealtime()
        log("[BTN] ${channel.id}/${gesture.id} → ${action.id}")
        onAction(action)
    }

    private fun channelOf(keyCode: Int): Channel? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_VOLUME_UP,
        -> Channel.PREV

        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        -> Channel.NEXT

        else -> null
    }

    // ---------------------------------------------------------------- 音量回写

    /** 后台时这条流一旦证明 setStreamVolume 无效，就记住，之后直接走补调，不再白试。 */
    private val setBroken = HashSet<Int>()

    private fun restore(stream: Int, target: Int) {
        if (!HandlebarPrefs.restoresVolume(context)) return
        val am = audio ?: return
        val at = SystemClock.elapsedRealtime()
        var afterSet = -1
        var steps = 0
        try {
            selfAdjusting = true
            // 先把回声窗口打开：写音量是异步回调，等写失败再开就晚了，我们自己的补调会被当成新按键。
            ignoreUntil = SystemClock.elapsedRealtime() + 400
            if (!setBroken.contains(stream)) {
                am.setStreamVolume(stream, target, 0)
                afterSet = volumeOf(stream) ?: -1
                if (afterSet != target) setBroken.add(stream)
            }
            var round = 0
            while (round < 2) {
                val now = volumeOf(stream) ?: break
                if (now == target) break
                while (steps < 20) {
                    val current = volumeOf(stream) ?: break
                    if (current == target) break
                    val dir = if (target > current) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    am.adjustStreamVolume(stream, dir, 0)
                    steps++
                }
                round++
            }
            val final = volumeOf(stream) ?: -1
            log(
                "[BTN] 音量回写 ${streamName(stream)} 目标=$target" +
                    (if (afterSet >= 0) " · 一次写入后=$afterSet" else " · 跳过直接赋值") +
                    (if (steps > 0) " · 补调${steps}次后=$final" else "") +
                    " · 用时 ${SystemClock.elapsedRealtime() - at}ms" +
                    (if (final != target) " · 仍未恢复" else ""),
            )
        } catch (error: Throwable) {
            log("[BTN] 音量回写失败：" + error.message)
        } finally {
            ignoreUntil = SystemClock.elapsedRealtime() + 400
            snapshot()
            selfAdjusting = false
        }
    }

    // ---------------------------------------------------------------- 环境检查

    private fun logBluetooth() {
        val line = runCatching {
            val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            when {
                adapter == null -> "[BTN] 蓝牙：无适配器"
                !hasBluetoothPermission() -> "[BTN] 蓝牙：缺少 BLUETOOTH_CONNECT 权限，仪表按键收不到"
                !adapter.isEnabled -> "[BTN] 蓝牙：未开启，需与仪表配对（AVRCP）"
                else -> {
                    val bonded = runCatching { adapter.bondedDevices }.getOrElse { emptySet() }
                    "[BTN] 蓝牙：已配对 ${bonded.size} 台 [" + bonded.joinToString { it.name ?: "?" } + "]"
                }
            }
        }.getOrElse { "[BTN] 蓝牙：状态不可读（${it.message}）" }
        log(line)
    }

    private fun hasBluetoothPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /** 连击窗口改了之后重启监听，让新窗口立即生效。 */
    fun restart() {
        stop()
        start()
    }

    private companion object {
        const val KEY_ONLY_MS = 400L
        const val DEDUPE_MS = 300L
    }
}
