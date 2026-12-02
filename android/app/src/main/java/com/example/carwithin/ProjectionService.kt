package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.handlebar.HandlebarController
import com.example.carwithin.handlebar.HandlebarDispatch
import com.example.carwithin.handlebar.HandlebarPrefs
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    val wifiSsid: String? = null,
    val wifiAddress: String? = null,
    val cfmotoTarget: String = "",
    val cfmotoSavedSsid: String? = null,
    val cfmotoBridged: Boolean = false,
    /** 码率档位：0=标准（按仪表预设），1=流畅，2=省流，3=极省。 */
    val bitrateLevel: Int = 0,
    val sender: String = "",
    val senderInstalled: Boolean = true,
    val carWithInstalled: Boolean = false,
    val handlebarEnabled: Boolean = false,
    val handlebarQuiet: Int = 140,
    val carComponentReady: Boolean = false,
    val logs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    private var route: P2pController.Route? = null
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var foreground = false
    private var autoOutput = false
    private var cfmotoRetry = 0
    private var cfmotoRetrySince = 0L
    private var manualStop = false
    private var pendingRetry = false
    private var previewWaitToken = 0
    private var pendingModes: java.util.ArrayDeque<Int>? = null
    private var attemptInstrument = false
    private var attemptReconnect = false

    /**
     * 连 127.0.0.1 时临时解绑进程网络：投屏期间进程被绑到仪表热点，那个网络里没有回环路由，
     * 不解绑就连不上本机的 CarLife 发送端。
     */
    private val loopbackGate = object : CarLifeLink.NetworkGate {
        private var bound: Network? = null

        override fun unbind() {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return
            val current = manager.boundNetworkForProcess ?: return
            bound = current
            runCatching { manager.bindProcessToNetwork(null) }
        }

        override fun rebind() {
            val current = bound ?: return
            bound = null
            runCatching { getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(current) }
        }
    }
    private var cfmotoNetwork: Network? = null
    private var cfmotoRequest: ConnectivityManager.NetworkCallback? = null
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        CarLifeLink.setSink { line ->
            if (line.contains("硬键") || line.contains("语音")) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { record(line) }
            }
        }
        super.onCreate()

        // 输出选项只保留春风两档：存档若是别的型号（或首次安装），一律回落到春风 5 寸并写回，
        // 否则会出现“当前输出是九号、菜单里却选不到”的死状态。
        val savedName = settings.getString("model", null)
        val savedModel = InstrumentModel.entries.find { it.name == savedName }?.takeIf { it.cfmoto }
            ?: InstrumentModel.CFMOTO_FIVE
        if (savedName != savedModel.name) settings.edit().putString("model", savedModel.name).apply()
        mutableState.update {
            it.copy(fps = settings.getInt("fps", 0).takeIf { fps -> fps in listOf(0, 20, 25, 30) } ?: 0,
                bitrateLevel = settings.getInt("bitrate_level", 0),
                model = savedModel)
        }
        refreshSender()
        if (state.value.model.cfmoto) {
            refreshCfmoto()
            restoreCfmotoSuggestion()
        }
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) {
                if (next != route) stopOutput()
                route = next
                mutableState.update { it.copy(
                    connected = next != null,
                    connecting = false,
                    connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
                    output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                ) }
                if (next != null) {
                    val key = state.value.model.name
                    settings.edit().putString("target_name_" + key, next.target().name())
                        .putString("target_mac_" + key, next.target().mac()).apply()
                    if (autoOutput) startOutput(false)
                }
            }
            override fun connectionStatus(message: String, connecting: Boolean) {
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopOutput()
            stopCarLife()
        }
        // 车把开着时要尽量被系统拉回来，其它情况保持原来的不粘性。
        return if (HandlebarPrefs.isEnabled(this)) START_STICKY else START_NOT_STICKY
    }

    /** 从最近任务里划掉 App 时，车把还在开就立刻把自己拉起来。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (HandlebarPrefs.isEnabled(this)) {
            keepRunning()
            val alarm = getSystemService(android.app.AlarmManager::class.java)
            runCatching {
                alarm?.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 1000,
                    android.app.PendingIntent.getService(
                        this, 7, Intent(this, ProjectionService::class.java),
                        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
            }
            record("车把控制中：App 被划掉后正在自动恢复")
        }
        super.onTaskRemoved(rootIntent)
    }

    /** 车把开着时每分钟写一条存活记录，配合诊断页判断进程有没有被系统冻结/杀掉。 */
    private fun armHandlebarHeartbeat() {
        main.postDelayed(object : Runnable {
            override fun run() {
                if (!HandlebarPrefs.isEnabled(this@ProjectionService)) return
                if (!state.value.handlebarEnabled) return
                val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date())
                record("车把控制中 · 进程存活 " + stamp)
                main.postDelayed(this, 60_000L)
            }
        }, 60_000L)
    }

    internal fun scan() {
        if (state.value.model.cfmoto) {
            refreshCfmoto()
            return
        }
        p2p.scan()
    }

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null || output != null) return
        mutableState.update { it.copy(model = model) }
        settings.edit().putString("model", model.name).apply()
        if (model.cfmoto) {
            refreshCfmoto()
            restoreCfmotoSuggestion()
        } else {
            releaseCfmotoWifi()
            if (route == null) mutableState.update {
                it.copy(connected = false, wifiSsid = null, wifiAddress = null, connection = "仪表未连接")
            }
        }
    }

    /** 春风不用 Wi-Fi Direct：手机加入仪表热点后，本机地址来自 Wi-Fi 网络，仪表默认在网段 .1。 */
    internal fun refreshCfmoto() {
        val address = wifiAddress()
        val ssid = wifiSsid()
        val target = settings.getString("cfmoto_target", null)?.takeIf { CfmotoProtocol.validIpv4(it) }
            ?: address?.hostAddress?.let { CfmotoProtocol.gateway(it) }.orEmpty()
        val saved = settings.getString("cfmoto_ssid", null)
        val bridged = state.value.cfmotoBridged
        // 新款热点是 CFMOTO-xxxxxx；老款是 DIRECT-go-CFMOTO-xxxxxx，两种都认。
        // “其它 PXC 车型”的热点名不一定是春风前缀，此时只要求连上热点即可，不乱拦。
        val named = (ssid != null && CfmotoQr.isCfmotoSsid(ssid)) || bridged ||
            (state.value.model.autoProfile && address != null)
        // 读不到 SSID（权限/定位关闭）时不阻断投屏，能读到且不是 CFMOTO 才拒绝。
        val ready = address != null && CfmotoProtocol.validIpv4(target) &&
            (ssid == null || named || ssid.equals(saved, ignoreCase = true))
        val previous = state.value
        mutableState.update {
            it.copy(
                wifiSsid = ssid,
                wifiAddress = address?.hostAddress,
                cfmotoTarget = target,
                cfmotoSavedSsid = settings.getString("cfmoto_ssid", null),
                connected = ready,
                connecting = false,
                connection = when {
                    address == null -> "未加入热点，点「连接车机 Wi-Fi」或扫码"
                    !CfmotoProtocol.validIpv4(target) -> "仪表地址无效，请填写仪表热点网关"
                    ssid != null && !named -> "当前 Wi-Fi「" + ssid + "」不是 CFMOTO 热点"
                    ssid == null -> "已加入热点（系统隐藏热点名）· 本机 " + address.hostAddress
                    else -> "春风 Wi-Fi 已就绪 · 本机 " + address.hostAddress + " · 仪表 " + target
                },
            )
        }
        if (address != null && (previous.wifiAddress != address.hostAddress || previous.wifiSsid != ssid)) record(
            "春风网络：SSID=" + (ssid ?: "未知") + "，本机 " + address.hostAddress + "，仪表 " + target
        )
    }

    /** 记住车机热点，并向系统登记自动连接建议；之后只要热点出现就会自动加入。 */
    internal fun rememberCfmotoWifi(ssid: String, password: String) {
        val name = ssid.trim()
        if (name.isEmpty()) {
            record("车机 Wi-Fi 名称不能为空")
            return
        }
        settings.edit().putString("cfmoto_ssid", name).putString("cfmoto_password", password).apply()
        dropSuggestions(name, password)
        record("已记住车机 Wi-Fi " + name + "，现在尝试直接连接（退出后不会再自动连回）")
        refreshCfmoto()
        connectCfmotoWifi(name, password)
        // 系统加入热点有延迟，短时间内多次刷新地址，连上后自动进入就绪状态。
        for (step in 1..15) {
            main.postDelayed({
                if (state.value.model.cfmoto && !state.value.connected) refreshCfmoto()
            }, step * 2_000L)
        }
    }

    internal fun selectBitrate(level: Int) {
        val value = level.coerceIn(0, 3)
        settings.edit().putInt("bitrate_level", value).apply()
        mutableState.update { it.copy(bitrateLevel = value) }
        record("低码率模式：" + bitrateLabel(value) + " · " + bitrateSummary(value))
    }

    internal fun bitrateLabel(level: Int): String = when (level.coerceIn(0, 3)) {
        1 -> "流畅"
        2 -> "省流"
        3 -> "极省"
        else -> "标准"
    }

    private fun bitrateSummary(level: Int): String = when (level) {
        1 -> "2.5~3 Mbps"
        2 -> "1.8~2 Mbps"
        3 -> "1~1.2 Mbps"
        else -> "按仪表预设"
    }

    /** 低码率模式只压码率，帧率不动（仪表按帧率逐帧拉取，欠帧会被判超时）。 */
    private fun effectiveProfile(model: InstrumentModel): StreamProfile {
        val base = if (model.autoProfile) {
            val w = savedCanvasWidth()
            val h = savedCanvasHeight()
            if (w in 16..3840 && h in 16..2160) StreamProfile.pxcManual(w, h) else model.profile
        } else model.profile
        val level = state.value.bitrateLevel.coerceIn(0, 3)
        // 帧率设置 0 表示跟随仪表；非 0 作为上限，会被会话里的自动帧率再压一次。
        val fps = state.value.fps.takeIf { it in 15..30 } ?: base.fps()
        val bitrate = when {
            level == 0 -> base.bitrate()
            base.width() <= 800 -> when (level) {
                1 -> 1_500_000
                2 -> 1_000_000
                else -> 600_000
            }
            else -> when (level) {
                1 -> 3_000_000
                2 -> 2_000_000
                else -> 1_200_000
            }
        }
        if (fps == base.fps() && bitrate == base.bitrate()) return base
        // 档位只降码率，帧率保持原值：仪表逐帧拉取时帧率不够会被判超时。
        return StreamProfile(base.width(), base.height(), fps, bitrate, base.rotation(),
            base.scale(), base.codec(), base.jpegQuality(), base.transport(), base.manualSize())
    }

    internal fun savedCfmotoSsid(): String = settings.getString("cfmoto_ssid", null).orEmpty()

    internal fun savedCfmotoPassword(): String = settings.getString("cfmoto_password", "").orEmpty()

    /** 首页「连接车机 Wi-Fi」按钮：用记住的名称密码主动连一次，不必扫码。 */
    internal fun connectSavedCfmoto() {
        val ssid = savedCfmotoSsid().trim()
        if (ssid.isEmpty()) {
            record("还没有记录车机 Wi-Fi，请先扫码或手动填写名称和密码")
            return
        }
        connectCfmotoWifi(ssid, savedCfmotoPassword())
    }

    /** 扫码/填写后立刻连接，不必等系统在后台自己挑时间；系统会弹一次「连接到此网络」确认。 */
    private fun connectCfmotoWifi(ssid: String, password: String) {
        if (state.value.wifiSsid.equals(ssid, ignoreCase = true)) {
            record("已在车机热点 " + ssid + " 上")
            refreshCfmoto()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            record("Android 10 以下无法自动连接，请在系统 Wi-Fi 列表选择 " + ssid)
            return
        }
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (password.isNotEmpty()) setWpa2Passphrase(password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        releaseCfmotoWifi()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cfmotoNetwork = network
                mutableState.update { it.copy(cfmotoBridged = true) }
                // 仪表是回连我们的 10920~10922（ServerSocket 入站），只能靠进程绑定让入站落到这张网；
                // 出站探测 socket 另外用 Network.bindSocket() 单独绑定，见 CfmotoConnection。
                runCatching { manager.bindProcessToNetwork(network) }
                CfmotoConnection.setBindNetwork(network)
                record("已连接车机热点 " + ssid)
                refreshCfmoto()
                for (step in 1..10) {
                    main.postDelayed({ if (state.value.model.cfmoto && !state.value.connected) refreshCfmoto() }, step * 2_000L)
                }
            }

            override fun onLost(network: Network) {
                if (cfmotoNetwork == network) cfmotoNetwork = null
                CfmotoConnection.setBindNetwork(null)
                runCatching { getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null) }
                mutableState.update { it.copy(cfmotoBridged = false) }
                record("车机热点连接已断开，可再点「连接车机 Wi-Fi」")
                refreshCfmoto()
            }

            override fun onUnavailable() {
                record("系统没有连上 " + ssid + "：请在弹窗点「连接」，或允许通知里的自动加入")
            }
        }
        cfmotoRequest = callback
        record("正在连接车机热点 " + ssid + "，系统会弹一次确认")
        try {
            manager.requestNetwork(request, callback, 45_000)
        } catch (error: SecurityException) {
            record("连接车机热点被系统拒绝（缺少网络状态权限）：" + error.message)
            connectFallback(manager)
        } catch (error: Exception) {
            record("连接车机热点失败：" + error.message)
        }
    }

    /** 系统不让直接请求时，只能反复刷新地址；不再登记系统级建议网络，避免退出后还赖在车机热点上。 */
    @Suppress("UNUSED_PARAMETER")
    private fun connectFallback(manager: ConnectivityManager) {
        val saved = settings.getString("cfmoto_ssid", null) ?: return
        record("系统拒绝了本次热点请求，请在系统 Wi-Fi 列表里手动选择 " + saved + " 再回来点连接")
        for (step in 1..10) {
            main.postDelayed({ if (state.value.model.cfmoto && !state.value.connected) refreshCfmoto() }, step * 3_000L)
        }
    }

    private fun releaseCfmotoWifi() {
        cfmotoRequest?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        cfmotoRequest = null
        if (cfmotoNetwork != null) {
            runCatching { getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null) }
            cfmotoNetwork = null
        }
        CfmotoConnection.setBindNetwork(null)
        if (state.value.cfmotoBridged) mutableState.update { it.copy(cfmotoBridged = false) }
    }

    /** 老版本把车机热点登记成了系统建议网络，这里统一撤掉，避免 App 不在前台也自动连回没外网的热点。 */
    private fun restoreCfmotoSuggestion() {
        val ssid = settings.getString("cfmoto_ssid", null)?.takeIf { it.isNotBlank() } ?: return
        val password = settings.getString("cfmoto_password", "").orEmpty()
        dropSuggestions(ssid, password)
    }

    private fun dropSuggestions(ssid: String, password: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (password.isNotEmpty()) builder.setWpa2Passphrase(password)
            val manager = getSystemService(WifiManager::class.java) ?: return
            manager.removeNetworkSuggestions(listOf(builder.build()))
        } catch (error: Exception) {
            record("清理历史热点建议失败：" + error.message)
        }
    }

    internal fun setCfmotoTarget(text: String) {
        val value = text.trim()
        if (value.isEmpty()) {
            settings.edit().remove("cfmoto_target").apply()
            refreshCfmoto()
            return
        }
        if (!CfmotoProtocol.validIpv4(value)) {
            record("春风仪表地址无效：" + value)
            return
        }
        settings.edit().putString("cfmoto_target", value).apply()
        refreshCfmoto()
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess { p2p.connect(it, false) }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() {
        if (state.value.model.cfmoto) {
            manualStop = true
            pendingRetry = false
            releaseCfmotoWifi()
            stopOutput("春风仪表已断开")
            refreshCfmoto()
            return
        }
        p2p.disconnect()
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(0, 20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
        record(if (fps == 0) "画面帧率：跟随仪表" else "画面帧率：" + fps + " FPS（仅作上限）")
    }

    /** 手动画布尺寸：0 表示不设置，按「其它 PXC」自动档推导。 */
    internal fun savedCanvasWidth(): Int = settings.getInt("cfmoto_canvas_w", 0)

    internal fun savedCanvasHeight(): Int = settings.getInt("cfmoto_canvas_h", 0)

    internal fun setCanvasSize(width: Int, height: Int) {
        if (source != null || output != null) return
        if (width !in 16..3840 || height !in 16..2160) {
            record("画布尺寸无效：" + width + "×" + height)
            return
        }
        settings.edit().putInt("cfmoto_canvas_w", width).putInt("cfmoto_canvas_h", height).apply()
        record("分辨率：" + width + "×" + height + "（向仪表请求）")
    }

    internal fun clearCanvasSize() {
        if (source != null || output != null) return
        settings.edit().remove("cfmoto_canvas_w").remove("cfmoto_canvas_h").apply()
        record("分辨率：跟随仪表自动")
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false) {
        if (source != null) return
        if (state.value.testPattern) stopOutput()
        keepRunning()
        attemptInstrument = withInstrument
        attemptReconnect = canReconnect
        pendingModes = java.util.ArrayDeque(senderOrder())
        resetLogs("=== 开始连接 " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date()) + " ===")
        startAttempt()
    }

    /**
     * 发送端档位顺序：OPPO Car+ 走 4.0 + 身份证明 + AES；小米 CarWith / 百度 CarLife+ 走明文 3.0。
     * 上次成功的档位记在 last_sender，下次先试它，避免每次都要等上一档超时。
     */
    private fun senderOrder(): List<Int> {
        val other = { mode: Int -> if (mode == CarLifeLink.MODE_PLAIN) CarLifeLink.MODE_OPPO else CarLifeLink.MODE_PLAIN }
        SenderPrefs.forPreference(settings.getInt("sender_mode", 0))?.let { sender ->
            val mode = SenderPrefs.modeOf(sender)
            return listOf(mode, other(mode))
        }
        val detected = SenderPrefs.detect(this)
        val first = when {
            detected != null -> SenderPrefs.modeOf(detected)
            settings.getInt("last_sender", CarLifeLink.MODE_OPPO) == CarLifeLink.MODE_PLAIN -> CarLifeLink.MODE_PLAIN
            else -> CarLifeLink.MODE_OPPO
        }
        return listOf(first, other(first))
    }

    /** 当前识别到的发送端名称，用于界面文案。 */
    internal fun senderName(): String = SenderPrefs.describe(this)

    /** 重算发送端名称、是否装了车联应用、以及 CarLife 组件是否已经可用。 */
    internal fun refreshSender() {
        val sender = SenderPrefs.detect(this)
        val hasCarWith = com.example.carwithin.sender.CarWithSender.isInstalled(this)
        mutableState.update {
            it.copy(
                sender = sender?.displayName ?: "未检测到车联应用",
                senderInstalled = sender != null,
                carWithInstalled = hasCarWith,
                handlebarEnabled = HandlebarPrefs.isEnabled(this),
                handlebarQuiet = HandlebarPrefs.quietMs(this).toInt(),
            )
        }
        // 端口在不在要连一下才知道，别卡住界面线程
        receiver.execute {
            val ready = loopbackReady()
            mutableState.update { it.copy(carComponentReady = ready) }
        }
    }

    /** 发送端偏好：0 自动，1 小米 CarWith，2 百度 CarLife+，3 OPPO Car+。 */
    internal fun senderPreference(): Int = settings.getInt("sender_mode", 0)

    internal fun selectSender(preference: Int) {
        settings.edit().putInt("sender_mode", if (preference in 0..5) preference else 0).apply()
        refreshSender()
        record("发送端偏好：" + preferenceLabel(preference))
    }

    private fun preferenceLabel(preference: Int): String = when (preference) {
        1 -> "小米 CarWith"
        2 -> "百度 CarLife+"
        3 -> "OPPO Car+"
        4 -> "vivo 智能车载"
        5 -> "荣耀车联"
        else -> "自动 · " + senderName()
    }

    /** 拉起发送端连接页；已在回环就绪时不打扰用户。 */
    internal fun launchSender(): Boolean {
        if (loopbackReady()) {
            record("本机 CarLife 端口已就绪，不必再拉起发送端")
            return true
        }
        return SenderPrefs.launch(this, { record(it) })
    }

    /** 试一下 127.0.0.1:7240 有没有人监听。 */
    private fun loopbackReady(): Boolean {
        loopbackGate.unbind()
        return try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", 7240), 400)
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            loopbackGate.rebind()
        }
    }

    private fun startAttempt() {
        val queue = pendingModes ?: return
        val mode = queue.pollFirst() ?: return
        val fallback = queue.isNotEmpty()
        val session = CarLifeSession(state.value.fps, mode)
        source = session
        autoOutput = attemptInstrument
        session.attach(previewSurface)
        mutableState.update {
            it.copy(
                carLifeRunning = true,
                source = if (mode == CarLifeLink.MODE_PLAIN) "等待小米 CarWith / CarLife+ 进入无线连接页"
                else "等待 Car+ 的本机 CarLife 连接",
            )
        }
        receiver.execute { session.link.connect(if (fallback) 12_000 else 45_000) }
        if (autoOutput) prepareInstrument(attemptReconnect)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, if (fallback) 14_000L else 50_000L)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                if (pendingModes?.isNotEmpty() == true) {
                    record(if (mode == CarLifeLink.MODE_OPPO) "Car+ 档没有出画面，改试小米 CarWith 档" else "小米档没有出画面，改试 Car+ 档")
                    source = null
                    session.close()
                    startAttempt()
                    return@postDelayed
                }
                finishSource(session, if (mode == CarLifeLink.MODE_PLAIN) "等待 CarLife 首帧超时，请让 CarWith 停在无线连接页" else "等待 CarLife 首帧超时，请检查 Car+ 版本和车联界面")
            }
        }, if (fallback) 20_000L else 75_000L)
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        if (state.value.model.cfmoto) {
            refreshCfmoto()
            val ready = state.value.connected
            if (!ready && savedCfmotoSsid().isNotBlank()) {
                mutableState.update { it.copy(output = "正在连接车机 Wi-Fi，连上后自动投送") }
                connectCfmotoWifi(savedCfmotoSsid(), savedCfmotoPassword())
                main.postDelayed({
                    if (state.value.model.cfmoto && state.value.connected && output == null) startOutput(false)
                }, 8_000L)
                return
            }
            mutableState.update { it.copy(output = if (ready) "等待春风仪表逐帧拉流" else "请先在当前输出中加入仪表 Wi-Fi") }
            if (ready) startOutput(false)
            return
        }
        if (route != null) {
            startOutput(false)
            return
        }
        val model = state.value.model
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (name != null && mac != null && model.matches(name)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            state.value.connecting -> "等待连接仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    private var handlebar: HandlebarController? = null

    /** 设置页开关：车把按键默认关闭，打开后才注册 MediaSession 抢 AVRCP 按键。 */
    internal fun setHandlebar(enabled: Boolean) {
        HandlebarPrefs.setEnabled(this, enabled)
        mutableState.update { it.copy(handlebarEnabled = enabled) }
        record(if (enabled) "车把控制已开启" else "车把控制已关闭")
        if (enabled) armHandlebarHeartbeat()
        if (enabled) {
            // 车把靠进程里的音量观察者工作：没有前台服务就会被冻结，按键收不到。
            keepRunning()
            source?.let { startHandlebar(it) }
            if (source == null) record("车把控制已就绪，连接车机并启动 CarLife 后生效")
        } else {
            stopHandlebar()
            releaseForegroundIfIdle()
        }
    }

    /** 设置页下拉：连击判断窗口，快 180 / 适中 250 / 慢 320 毫秒。 */
    internal fun setHandlebarQuiet(ms: Int) {
        HandlebarPrefs.setQuietMs(this, ms.toLong())
        mutableState.update { it.copy(handlebarQuiet = ms) }
        record("连击判断窗口：${ms}ms")
        handlebar?.restart()
    }

    private fun startHandlebar(session: CarLifeSession) {
        if (!HandlebarPrefs.isEnabled(this)) return
        stopHandlebar()
        val link = session.link
        val controller = HandlebarController(
            context = this,
            log = { record(it) },
            onAction = { action ->
                HandlebarDispatch.hardKeyOf(action)?.let { link.hardKey(it) }
                Unit
            },
        )
        handlebar = controller
        controller.start()
    }

    private fun stopHandlebar() {
        handlebar?.stop()
        handlebar = null
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        pendingModes = null
        autoOutput = false
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, source = message) }
        record(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(testPattern: Boolean, retry: Boolean = false) {
        if (!retry) {
            cfmotoRetry = 0
            manualStop = false
        }
        if ((!testPattern && source == null) || output != null) return
        val model = state.value.model
        val target: P2pController.Route?
        var local: Inet4Address? = null
        var remote: Inet4Address? = null
        if (model.cfmoto) {
            target = null
            local = wifiAddress()
            if (local == null) {
                record("春风投屏缺少本机 Wi-Fi 地址，请先加入仪表热点")
                return
            }
            val currentSsid = state.value.wifiSsid
            if (currentSsid != null && !CfmotoQr.isCfmotoSsid(currentSsid) &&
                !currentSsid.equals(state.value.cfmotoSavedSsid, ignoreCase = true)) {
                record("当前 Wi-Fi「" + currentSsid + "」不是 CFMOTO 热点，请先连接仪表热点或扫仪表二维码")
                return
            }
            val address = state.value.cfmotoTarget
            if (!CfmotoProtocol.validIpv4(address)) {
                record("春风仪表地址无效，请先在当前输出填写地址")
                return
            }
            remote = runCatching { InetAddress.getByName(address) as? Inet4Address }.getOrNull()
            if (remote == null) {
                record("无法解析春风仪表地址")
                return
            }
        } else {
            target = route ?: return
        }
        keepRunning()
        lateinit var session: InstrumentOutput
        val settings = state.value
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
        } else effectiveProfile(model)
        var failed: String? = null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview, local, remote,
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = {
                main.post {
                    if (output === session) {
                        stopOutput(failed ?: "仪表投屏会话已结束")
                        retryCfmoto(testPattern, failed)
                    }
                }
            },
            allowPlaceholder = model.cfmoto,
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        if (!testPattern) source?.let { awaitPreview(it) }
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = if (testPattern) "正在发送动态测试图" else "等待 CarLife 画面",
        ) }
        sender.execute { session.run() }
    }

    /**
     * C 版：仪表开流后约 100~500ms 就会来第一个 114，等不到画面就在 7.2 秒后清会话。
     * 这里在会话刚起、预览还没画面时，每 300ms 补一次关键帧请求，最多 20 次（约 6 秒）。
     */
    private fun awaitPreview(session: CarLifeSession) {
        previewWaitToken++
        val token = previewWaitToken
        fun step(tries: Int) {
            if (token != previewWaitToken || output == null || source !== session) return
            if (preview.hasFrame()) {
                if (tries > 0) record("预览已归位：补请求关键帧 " + tries + " 次后拿到画面")
                return
            }
            if (tries >= 20) {
                record("连续 20 次请求关键帧仍无画面，改用占位帧维持会话")
                return
            }
            if (tries == 0 || tries % 5 == 0) record("预览仍为空，正在补请求关键帧（第 " + (tries + 1) + " 次）")
            receiver.execute { session.requestFrame() }
            main.postDelayed({ step(tries + 1) }, 300L)
        }
        step(0)
    }

    internal fun pauseOutput() {
        autoOutput = false
        manualStop = true
        pendingRetry = false
        stopOutput()
    }

    /** 春风会话失败后自动重连：退避对齐 iOS 的 1.5 / 3 / 5 秒，并像 iOS 一样最长追 3 分钟。 */
    private fun retryCfmoto(testPattern: Boolean, failed: String?) {
        if (!state.value.model.cfmoto || manualStop) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (cfmotoRetry == 0) cfmotoRetrySince = now
        if (now - cfmotoRetrySince > 180_000L) return
        if (!testPattern && source == null) return
        cfmotoRetry++
        pendingRetry = true
        val delay = when (cfmotoRetry) { 1 -> 1_500L; 2 -> 3_000L; else -> 5_000L }
        record("春风会话中断（" + (failed ?: "仪表断开") + "），" + delay / 1000 + " 秒后第 " + cfmotoRetry + " 次重连")
        main.postDelayed({
            pendingRetry = false
            if (output == null && !manualStop && (testPattern || source != null)) startOutput(testPattern, true)
            else releaseForegroundIfIdle()
        }, delay)
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        previewWaitToken++
        session.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        // 先落盘再做噪音过滤：诊断页只显示关键行，文件里要保留完整时序。
        DiagnosticLog.append(this, message)
        if (NOISE.any { message.startsWith(it) }) return
        mutableState.update { it.copy(logs = (listOf(message) + it.logs).take(24)) }
    }

    /** 每次开始连接前清一次日志，诊断页只看这一次的内容。 */
    private fun resetLogs(note: String) {
        mutableState.update { it.copy(logs = listOf(note)) }
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText(
                if (HandlebarPrefs.isEnabled(this)) "车把控制中 · 单击上下键切换" else "车联会话运行中",
            )
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && !pendingRetry && foreground &&
            !HandlebarPrefs.isEnabled(this)
        ) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        releaseCfmotoWifi()
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(fps: Int, private val mode: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        private val model = state.value.model

        /** 设置里的 0 表示跟随仪表；CarLife 请求必须给具体值，否则仪表回 @0 直接判无效参数。 */
        private val requestFps: Int = fps.takeIf { it in 15..30 }
            ?: model.profile.fps().takeIf { it in 15..30 }
            ?: 20

        /** 「其它 PXC」档允许手动画布；春风两档仍走预设，避免比例被改乱。 */
        private val manualCanvas: Pair<Int, Int>? = run {
            if (!model.autoProfile) return@run null
            val w = savedCanvasWidth()
            val h = savedCanvasHeight()
            if (w in 16..3840 && h in 16..2160) w to h else null
        }

        /**
         * 春风仪表比例接近 2:1，直接向 CarLife 请求仪表编码尺寸。
         * OPPO Car+ 对非 16 对齐的高度会自行放大到 16:9（1024×576），所以那一档按 16 对齐；
         * CarWith / CarLife+ 的明文档尊重真实高度（1024×515 这类），按原尺寸请求才不会多一层缩放。
         */
        private val requestWidth: Int = manualCanvas?.first ?: model.profile.width()
        private val requestHeight: Int = manualCanvas?.second ?: if (mode == CarLifeLink.MODE_PLAIN) {
            model.profile.height()
        } else {
            (model.profile.height() / 16) * 16
        }
        val link = if (model.cfmoto) {
            CarLifeLink(this, requestWidth, requestHeight, requestFps, mode, loopbackGate)
        } else {
            CarLifeLink(this, InstrumentOutput.WIDTH, InstrumentOutput.HEIGHT, requestFps, mode, loopbackGate)
        }

        init {
            if (model.cfmoto) {
                record(
                    "请求尺寸 " + requestWidth + "×" + requestHeight + "@" + requestFps +
                        (if (manualCanvas != null) "（手动画布）" else if (fps == 0) "（帧率跟随仪表）" else ""),
                )
            }
        }
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = InstrumentOutput.WIDTH
        private var height = InstrumentOutput.HEIGHT
        private var lastPts = 0L
        private var lastReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            settings.edit().putInt("last_sender", mode).apply()
            dispatch { mutableState.update { it.copy(width = width, height = height) } }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
            startHandlebar(this)
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        override fun onClosed(reason: String) = dispatch { finishSource(this, reason) }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            // 保留上一张画面：仪表开流后 ~100ms 就会来第一个 114，手里必须立刻有帧可交（C 版）。
            preview.clear(retain = true)
            record("预览状态：" + preview.describe() + (if (preview.hasFrame()) "（沿用上一帧）" else "（为空，等关键帧）"))
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            stopHandlebar()
            link.stop()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiAddress(): Inet4Address? {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return null
        manager.allNetworks.firstOrNull {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }?.let { network ->
            val address = manager.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            return address as? Inet4Address
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun wifiSsid(): String? = try {
        val manager = getSystemService(WifiManager::class.java)
        val ssid = manager?.connectionInfo?.ssid?.trim('"')
        if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") null else ssid
    } catch (error: Exception) {
        null
    }

    companion object {
        /** 诊断页不需要的噪音行：统计、心跳、抓包细节。 */
        private val NOISE = listOf(
            "FPS", "手机耗时", "新来源帧", "封包", "节奏", "RTCP", "KCP待确认",
            "心跳", "TX 触控", "audio ", "PCM", "统计",
        )
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
    }
}
