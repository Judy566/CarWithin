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
import com.example.carwithin.vendor.media.YuvConverter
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
    val sender: String = "",
    val senderInstalled: Boolean = true,
    val carWithInstalled: Boolean = false,
    val handlebarEnabled: Boolean = false,
    val handlebarQuiet: Int = 140,
    val carComponentReady: Boolean = false,
    /** 是否在打开 App 时自动连接并投屏（成功投出过一次画面后才显示开关）。 */
    val autoConnect: Boolean = false,
    /** 是否成功投出过画面：用于决定是否显示自动连接开关。 */
    val cfmotoProjected: Boolean = false,
    /** 缺 Wi-Fi 权限时递增：界面据此主动弹一次权限框，避免 requestNetwork 被系统静默拒绝。 */
    val permissionAlert: Int = 0,
    /** 上次启动投屏卡在“还没连上车机 Wi-Fi”：授权并连上后要接着把这单投出去。 */
    val pendingWifiStart: Boolean = false,
    /** 投屏时是否由本 App 接管 CarLife 音频并放到手机/蓝牙；默认关闭，打开后才有声音。 */
    val soundOnPhone: Boolean = false,
    /** 是否把系统通知画到投屏画面上（需要系统“通知使用权”，未授权时恒为 false）。 */
    val notifyBanner: Boolean = false,
    /** 通知使用权是否已授予。 */
    val notifyGranted: Boolean = false,
    /** 仪表是否已经回连上来（10920 的 accept 成功）：用来区分“手机有画面”和“车机有画面”。 */
    val dashConnected: Boolean = false,
    /** 开流后 8 秒仍没等到仪表回连：首页提示检查仪表是否开机、是否在车机热点上。 */
    val dashSlow: Boolean = false,
    /** 本次投屏的统计（每秒刷新一次）：帧数/均帧率/均码率/断供/峰值帧/关键帧/仪表拉帧次数。 */
    val statFrames: Int = 0,
    val statSeconds: Int = 0,
    val statFps: Float = 0f,
    val statMbps: Float = 0f,
    val statStalls: Int = 0,
    val statKeys: Int = 0,
    val statPeakKiB: Int = 0,
    val statPulls: Int = 0,
    /** 统计是否属于“正在投屏”；停投后保留上一次的数值，首页显示为“上次投屏”。 */
    val statLive: Boolean = false,
    /** 仪表自己退出了投屏页：会话在待命，不主动请求，等它回投屏页。 */
    val dashPassive: Boolean = false,
    /** 仪表退出了投屏页，但会话和控制链还在（不重开、不探测）：画面暂停，回来即续。 */
    val dashPaused: Boolean = false,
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
    /** 仪表主动关闭连接后的重连次数：这种断开最常见是它退出投屏页，最多试 3 次就收摊。 */
    private var cfmotoCloseRetry = 0
    /** 待命会话的连续次数：仪表一直不回来就别无限挂着。 */
    private var passiveTries = 0
    private var manualStop = false
    private var pendingRetry = false
    private var previewWaitToken = 0
    private var pendingModes: java.util.ArrayDeque<Int>? = null
    private var attemptInstrument = false
    private var attemptReconnect = false

    /** 每秒把会话内部的帧统计搬到首页状态里；只读快照，不参与收发。 */
    private val statsTick = object : Runnable {
        override fun run() {
            val live = output?.stats()
            // 仪表退出投屏页期间不刷新统计：帧数停在那儿，首页显示“停在 N 帧”，别把均帧率越拖越低。
            val paused = state.value.dashPaused
            if (live != null && !paused) {
                mutableState.update {
                    it.copy(
                        statLive = true,
                        statFrames = live.frames,
                        statSeconds = live.seconds,
                        statFps = live.fps,
                        statMbps = live.mbps,
                        statStalls = live.stalls,
                        statKeys = live.keys,
                        statPeakKiB = live.peakKiB,
                        statPulls = live.pulls,
                    )
                }
            }
            if (state.value.outputRunning) main.postDelayed(this, 1_000L)
        }
    }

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
    /** 监听系统自己连上来的 Wi-Fi（建议网络走系统，不经过 requestNetwork 回调）。 */
    private var wifiWatch: ConnectivityManager.NetworkCallback? = null
    private var lastNetEventRefresh = 0L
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
        // 仪表断电自动停止：默认 15 秒无报文判定熄火/断电，0 = 关闭
        CfmotoConnection.setIdleStopSeconds(savedIdleStopSeconds())
        mutableState.update {
            it.copy(fps = settings.getInt("fps", 0).takeIf { fps -> fps in listOf(0, 20, 25, 30) } ?: 0,
                model = savedModel,
                autoConnect = settings.getBoolean("auto_connect", false),
                notifyBanner = NotificationAccess.isEnabled(this) && NotificationAccess.isGranted(this),
                notifyGranted = NotificationAccess.isGranted(this),
                soundOnPhone = settings.getBoolean("sound_on_phone", false),
                cfmotoProjected = settings.getBoolean("cfmoto_projected", false))
        }
        refreshSender()
        if (state.value.soundOnPhone) audioPlayer.start()
        if (state.value.model.cfmoto) {
            refreshCfmoto()
            clearOldSuggestions()
            startWifiWatch()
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
            clearOldSuggestions()
            startWifiWatch()
        } else {
            stopWifiWatch()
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
        val saved = settings.getString("cfmoto_ssid", null)?.takeIf { it.isNotBlank() }
        // 不再按 SSID 名字判断“是不是车机热点”：只要本机有 Wi-Fi 地址、仪表地址有效就算可投。
        // 真车机靠地址区分（默认就是热点网关 .1，不在同一网段根本连不上）；
        // 局域网里拿另一台手机做 mock 仪表时，也不用再伪造 CFMOTO-xxxx 的 SSID。
        val ready = address != null && CfmotoProtocol.validIpv4(target)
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
                    address == null -> "未连接 Wi-Fi，去设置页连上车机热点或局域网"
                    !CfmotoProtocol.validIpv4(target) -> "仪表地址无效，请填写仪表 IP"
                    else -> "Wi-Fi 已就绪 · 本机 " + address.hostAddress + " · 仪表 " + target
                },
            )
        }
        // 之前在车机热点上，现在确实离开了（没有 Wi-Fi，或 SSID 变成别的）：解除手动停止的锁。
        // 只判 connected 会误伤：地址瞬时读不到时也会 false，那样一锁就自己解开了。
        if (manualStop && previous.connected) {
            val leftBike = address == null ||
                (ssid != null && saved != null && !ssid.equals(saved, ignoreCase = true))
            if (leftBike) {
                manualStop = false
                record("车机热点已断开，自动投屏锁定解除（重连后会自动投屏）")
            }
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
        refreshCfmoto()
        clearOldSuggestions()
        record("已记住车机 Wi-Fi " + name + "，现在尝试连接")
        connectCfmotoWifi(name, password)
        // 系统加入热点有延迟，短时间内多次刷新地址，连上后自动进入就绪状态。
        for (step in 1..15) {
            main.postDelayed({
                if (state.value.model.cfmoto && !state.value.connected) refreshCfmoto()
            }, step * 2_000L)
        }
    }

    /** 低码率模式只压码率，帧率不动（仪表按帧率逐帧拉取，欠帧会被判超时）。 */
    private fun effectiveProfile(model: InstrumentModel): StreamProfile {
        val base = if (model.autoProfile) {
            val w = savedCanvasWidth()
            val h = savedCanvasHeight()
            if (w in 16..3840 && h in 16..2160) StreamProfile.pxcManual(w, h) else model.profile
        } else model.profile
        // 帧率设置 0 表示跟随仪表；非 0 作为上限，会被会话里的自动帧率再压一次。
        // 码率一律用机型预设的标准值：低码率档位已经取消，压码率换来的是明显发糊。
        val fps = state.value.fps.takeIf { it in 15..30 } ?: base.fps()
        if (fps == base.fps()) return base
        return StreamProfile(base.width(), base.height(), fps, base.bitrate(), base.rotation(),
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

    /**
     * 扫码/填写后立刻连接：requestNetwork 临时绑定这张网。热点若已存进系统，系统不会再弹确认。
     */
    private fun connectCfmotoWifi(ssid: String, password: String, outputWhenReady: Boolean = false,
                                  forceRequest: Boolean = false) {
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
                if (state.value.pendingWifiStart) {
                    main.postDelayed({
                        if (state.value.pendingWifiStart && state.value.connected && output == null) {
                            record("车机 Wi-Fi 已就绪，继续刚才的投屏")
                            startProjection(userStart = false)
                        }
                    }, 1_500L)
                }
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
                stopForBikeWifi()
                refreshCfmoto()
            }

            override fun onUnavailable() {
                record("系统没有连上 " + ssid + "：请在弹窗点「连接」，或允许通知里的自动加入")
            }
        }
        cfmotoRequest = callback
        record("热点请求：" + ssid + " · API " + Build.VERSION.SDK_INT + " · 附近 Wi-Fi 设备权限 " + wifiPermissionState())
        record("正在连接车机热点 " + ssid + "，系统会弹一次确认")
        try {
            manager.requestNetwork(request, callback, 45_000)
        } catch (error: SecurityException) {
            record("连接车机热点被系统拒绝（缺附近 Wi-Fi 设备权限）：" + error.message)
            mutableState.update { it.copy(permissionAlert = it.permissionAlert + 1) }
        } catch (error: Exception) {
            record("连接车机热点失败（" + error.javaClass.simpleName + "）：" + error.message)
        }
    }

    /** 权限自检：NEARBY_WIFI_DEVICES（33+）与 ACCESS_FINE_LOCATION 的实际授予状态，随日志带出。 */
    private fun wifiPermissionState(): String {
        val local = if (Build.VERSION.SDK_INT >= 37)
            checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == android.content.pm.PackageManager.PERMISSION_GRANTED
        else true
        val nearby = if (Build.VERSION.SDK_INT >= 33)
            checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) == android.content.pm.PackageManager.PERMISSION_GRANTED
        else true
        val fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return (if (local) "LOCAL=有" else "LOCAL=无") + " · " +
            (if (nearby) "NEARBY=有" else "NEARBY=无") + " · " + (if (fine) "FINE=有" else "FINE=无")
    }

    /** 建议网络由系统加入，可能要十几秒：期间每 2 秒刷新一次地址，就绪后按需开始投送。 */
    private fun waitWifiThenOutput(outputWhenReady: Boolean) {
        for (step in 1..30) {
            main.postDelayed({
                if (!state.value.model.cfmoto) return@postDelayed
                refreshCfmoto()
                if (outputWhenReady && state.value.connected && output == null && !state.value.outputRunning) {
                    startOutput(false)
                }
            }, step * 2_000L)
        }
    }

    /** 系统不让直接请求时，只能反复刷新地址；不在系统里留建议网络，避免退出后还赖在车机热点上。 */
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
        // 只撤自己这次 requestNetwork 的绑定；wifiWatch 认到的车机网由它自己的 onLost 处理，
        // 两边都无条件解绑会把对方正在用的网一起拆掉（这正是 1.0.68 掉线的原因之一）。
        if (wifiWatch == null && cfmotoNetwork != null) {
            runCatching { getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null) }
            cfmotoNetwork = null
            CfmotoConnection.setBindNetwork(null)
        }
        if (wifiWatch == null && state.value.cfmotoBridged) mutableState.update { it.copy(cfmotoBridged = false) }
    }

    /**
     * 建议网络是系统建立的，不会走 requestNetwork 的 onAvailable：
     * 这里单独监听 Wi-Fi，命名为车机热点（或读不到名字但无互联网）就把这张网认成车机网，
     * 绑定进程与出站 socket，入站 10920~10922 才落到热点上。
     */
    private fun startWifiWatch() {
        if (wifiWatch != null) return
        val saved = savedCfmotoSsid()
        if (saved.isBlank()) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // 不管认不认成车机网，都刷新一次：开关 Wi‑Fi、切热点时首页状态要跟着变。
                refreshFromNetworkEvent()
                if (cfmotoNetwork == network) return
                val ssid = runCatching { (caps.transportInfo as? android.net.wifi.WifiInfo)?.ssid?.trim('"') }.getOrNull()
                val named = !ssid.isNullOrBlank() && ssid.equals(saved, ignoreCase = true)
                val noInternet = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                // 名字对得上就直接认；名字读不到（系统隐藏）时，只认「有 Wi-Fi 但没有互联网」这张网，避免误绑家里的路由。
                if (!named && !(ssid.isNullOrBlank() && noInternet)) return
                cfmotoNetwork = network
                mutableState.update { it.copy(cfmotoBridged = true) }
                runCatching { manager.bindProcessToNetwork(network) }
                CfmotoConnection.setBindNetwork(network)
                record("已接入车机热点" + (if (ssid.isNullOrBlank()) "（系统隐藏热点名）" else " " + ssid) + "：出站走这张网")
                refreshCfmoto()
            }

            override fun onLost(network: Network) {
                if (cfmotoNetwork != network) {
                    // 断的不是车机网（比如关了 Wi‑Fi 或切到别的热点）：状态同样要更新。
                    refreshFromNetworkEvent()
                    return
                }
                cfmotoNetwork = null
                CfmotoConnection.setBindNetwork(null)
                runCatching { getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null) }
                mutableState.update { it.copy(cfmotoBridged = false) }
                record("车机热点已断开")
                stopForBikeWifi()
                refreshCfmoto()
            }
        }
        wifiWatch = callback
        runCatching {
            manager.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                callback,
            )
        }.onFailure {
            wifiWatch = null
            record("监听 Wi-Fi 失败：" + it.message)
        }
    }

    /** 网络事件可能刷得很密（能力变化会反复回调），800ms 内只重算一次，避免界面抖动。 */
    private fun refreshFromNetworkEvent() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastNetEventRefresh < 800L) return
        lastNetEventRefresh = now
        refreshCfmoto()
    }

    private fun stopWifiWatch() {
        val callback = wifiWatch ?: return
        wifiWatch = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    /** 1.0.67/68 曾把热点登记成系统建议网络，升级后统一清掉，回到 requestNetwork。 */
    private fun clearOldSuggestions() {
        val ssid = settings.getString("cfmoto_ssid", null)?.takeIf { it.isNotBlank() } ?: return
        dropSuggestions(ssid, settings.getString("cfmoto_password", "").orEmpty())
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
    /** 默认关闭：熄火/断电本来就先由“热点断开”兜住，静默判定只留给仪表休眠这种边缘情况。 */
    internal fun savedIdleStopSeconds(): Int =
        settings.getInt("idle_stop_seconds", 0).takeIf { it in listOf(0, 15, 30, 60) } ?: 0

    /** 仪表断电自动停止投屏的等待秒数，0 表示关闭。 */
    internal fun setIdleStopSeconds(seconds: Int) {
        if (seconds !in listOf(0, 15, 30, 60)) return
        settings.edit().putInt("idle_stop_seconds", seconds).apply()
        CfmotoConnection.setIdleStopSeconds(seconds)
        record(if (seconds == 0) "仪表断电自动停止：已关闭" else "仪表断电自动停止：" + seconds + " 秒无报文即停")
    }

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

    private var foregroundPoll: Runnable? = null
    /** CarLife 音频本地播放器：把 MEDIA/TTS 的 PCM 从手机或已连蓝牙放出来。 */
    private val audioPlayer by lazy { CarAudioPlayer(this) { message -> record(message) } }

    internal fun setSoundOnPhone(on: Boolean) {
        settings.edit().putBoolean("sound_on_phone", on).apply()
        mutableState.update { it.copy(soundOnPhone = on) }
        if (on) audioPlayer.start() else audioPlayer.stop()
        record(if (on) "声音：通过手机发声（接管 CarLife 音频）" else "声音：不接管 CarLife 音频")
    }

    /** 通知卡片开关：没有授权时不生效。 */
    internal fun setNotifyBanner(on: Boolean) {
        val granted = NotificationAccess.isGranted(this)
        if (on && !granted) {
            NotificationAccess.setEnabled(this, false)
            mutableState.update { it.copy(notifyBanner = false, notifyGranted = false) }
            record("通知投屏：还没授予“通知使用权”，先去系统设置里打开")
            return
        }
        NotificationAccess.setEnabled(this, on)
        mutableState.update { it.copy(notifyBanner = on, notifyGranted = granted) }
        record(if (on) "通知投屏：开（投屏时右上角显示通知卡片）" else "通知投屏：关")
    }

    /** 从系统设置授予/撤销后回到 App：以系统实际状态为准同步开关。 */
    internal fun refreshNotificationAccess() {
        val granted = NotificationAccess.isGranted(this)
        val on = NotificationAccess.isEnabled(this) && granted
        if (!granted) NotificationAccess.setEnabled(this, false)
        val old = mutableState.value
        if (old.notifyGranted != granted || old.notifyBanner != on)
            mutableState.update { it.copy(notifyGranted = granted, notifyBanner = on) }
    }

    internal fun setAutoConnect(on: Boolean) {
        settings.edit().putBoolean("auto_connect", on).apply()
        mutableState.update { it.copy(autoConnect = on) }
        if (state.value.model.cfmoto && savedCfmotoSsid().isNotBlank()) {
            // 只走 requestNetwork（进程内临时绑定这张热点），不用系统建议网络；
            // 顺手清掉 1.0.67/68 遗留在系统里的建议登记，否则系统会背着我们自动加入。
            clearOldSuggestions()
            refreshCfmoto()
            startWifiWatch()
        }
        record(if (on) "自动连接投屏：开（进前台未连热点时立刻请求连接，会弹一次系统确认）"
        else "自动连接投屏：关（不再自动连接热点）")
    }

    /**
     * App 进入前台：自动连接开着时只在这里判断一次。
     * 已连上车机热点就直接投；没连且存过热点，**立刻** requestNetwork（会弹系统确认），
     * 再用前台轮询兜底最多 90 秒（连接慢/系统延迟回调时也能接上）。切后台立刻停轮询。
     */
    internal fun onAppForeground() {
        // 装完组件/进过 CarWith 之后切回来，状态要重新算一次，提示才会自己消掉。
        refreshSender()
        val snapshot = state.value
        if (!snapshot.autoConnect || !snapshot.model.cfmoto) return
        if (!snapshot.cfmotoProjected || savedCfmotoSsid().isBlank()) return
        if (source != null || output != null || snapshot.carLifeRunning) return
        if (manualStop) {
            record("自动投屏已暂停：手动停止过，热点断开重连前不再自动启动")
            return
        }
        cancelForegroundPoll()
        refreshCfmoto()
        if (state.value.connected) {
            if (manualStop) {
                record("自动投屏已暂停：手动停止过，热点断开重连前不再自动启动")
                return
            }
            record("自动投屏：已在车机热点，开始投屏")
            startProjection()
            return
        }
        val ssid = savedCfmotoSsid()
        record("自动投屏：未连车机热点，立刻请求连接 " + ssid)
        // 有保存的 SSID 就马上请求，不再等 15 秒静默加入。
        connectCfmotoWifi(ssid, savedCfmotoPassword(), forceRequest = true)
        startForegroundPoll(ssid)
    }

    /** App 退到后台：只停前台轮询，后台不做任何检测。 */
    internal fun onAppBackground() {
        cancelForegroundPoll()
    }

    private fun cancelForegroundPoll() {
        foregroundPoll?.let { main.removeCallbacks(it) }
        foregroundPoll = null
    }

    private fun startForegroundPoll(ssid: String) {
        val started = android.os.SystemClock.elapsedRealtime()
        // 进前台已经主动请求过了，轮询只负责“等它连上”。
        val task = object : Runnable {
            override fun run() {
                foregroundPoll = null
                if (!state.value.autoConnect || !state.value.model.cfmoto) return
                refreshCfmoto()
                if (state.value.connected) {
                    cancelForegroundPoll()
                    if (manualStop) return
                    record("自动投屏：已连上 " + ssid + "，开始投屏")
                    startProjection()
                    return
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                if (elapsed >= 90_000L) {
                    record("自动投屏：90 秒内没连上 " + ssid + "，走近车机后回到 App 会立刻再请求一次")
                    return
                }
                // 请求发出后迟迟没连上（用户没点确认、或系统把请求丢了）：30 秒后再请求一次。
                if (elapsed >= 30_000L && cfmotoRequest == null) {
                    record("自动投屏：请求 30 秒仍未连上，再请求一次（会弹确认）")
                    connectCfmotoWifi(ssid, savedCfmotoPassword(), forceRequest = true)
                }
                foregroundPoll = this
                main.postDelayed(this, 2_000L)
            }
        }
        foregroundPoll = task
        main.postDelayed(task, 2_000L)
    }

    /** 首次真正把画面送进仪表后调用：决定是否显示「打开 App 自动连接」开关。 */
    private fun markProjected() {
        if (state.value.cfmotoProjected) return
        settings.edit().putBoolean("cfmoto_projected", true).apply()
        mutableState.update { it.copy(cfmotoProjected = true) }
    }

    /** 首页主按钮：先起 CarLife 会话让预览出画面，同时尝试连接车机热点并投送仪表。 */
    internal fun startProjection(userStart: Boolean = false) {
        if (userStart) {
            manualStop = false
            pendingRetry = false
        }
        if (source != null || output != null || state.value.carLifeRunning) return
        val model = state.value.model
        if (model.cfmoto && savedCfmotoSsid().isBlank()) {
            record("还没有记录车机 Wi-Fi：仍会启动本机 CarLife，但没有仪表可投")
        }
        record("启动投屏：先起 CarLife，车机未连接时会自动尝试连热点")
        launchSender()
        startCarLife(withInstrument = true, canReconnect = wifiPermissionGranted())
    }

    private fun wifiPermissionGranted(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            android.Manifest.permission.ACCESS_FINE_LOCATION
        }
        return checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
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
    /** 试一下本机 CarLife 端口有没有人监听：不同发送端/版本监听的端口不一样，任一通即算就绪。 */
    private fun loopbackReady(): Boolean {
        loopbackGate.unbind()
        try {
            for (port in LOOPBACK_PORTS) {
                val ok = try {
                    java.net.Socket().use { socket ->
                        socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 300)
                    }
                    true
                } catch (_: Exception) {
                    false
                }
                if (ok) return true
            }
            return false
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
                mutableState.update { it.copy(output = "正在连接车机 Wi-Fi，连上后自动投送", pendingWifiStart = true) }
                connectCfmotoWifi(savedCfmotoSsid(), savedCfmotoPassword(), outputWhenReady = true)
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

    /** 首页主按钮：用户手动停止投屏，同样要上锁，热点断开重连前不再自动启动。 */
    internal fun stopCarLife() {
        audioPlayer.stop()
        manualStop = true
        pendingRetry = false
        autoOutput = false
        mutableState.update { it.copy(pendingWifiStart = false) }
        source?.let { finishSource(it, "CarLife 已停止") }
        mutableState.update { it.copy(output = "投屏已停止") }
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

    internal fun startOutput(testPattern: Boolean, retry: Boolean = false, userStart: Boolean = false,
                             passive: Boolean = false) {
        if (!retry) {
            cfmotoRetry = 0
            // 只有用户主动点「投送/启动」才解除手动停止的锁；内部自动流程不得解锁。
            if (userStart) manualStop = false
        }
        if (manualStop && !userStart) {
            record("已手动停止投屏：不自动重启（断开热点重连或手动点启动才会恢复）")
            return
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
            // 不限制 SSID 名字：只要本机 Wi-Fi 地址能到达填写的仪表地址就允许投屏。
            // 真车机还是靠地址校验（默认 192.168.0.1，不在热点网段根本连不上）；
            // 局域网里拿另一台手机做 mock 仪表时，也就不用再伪造 CFMOTO-xxxx 的 SSID。
            // 读不到 SSID 不算“没连 Wi-Fi”：没给定位权限时系统只回 <unknown ssid>，
            // 但本机 Wi-Fi 地址是真的有，投屏能不能成由地址和仪表地址决定。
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
                    if (output === session) mutableState.update {
                        // 仪表回连 10920 时会由 CfmotoConnection 打一条带这个标记的状态，
                        // 收到即认为“车机已连上”，首页那句提示随之切回“投屏中”。
                        it.copy(output = status,
                            dashConnected = it.dashConnected || status.contains(DASH_LINKED),
                            dashPassive = if (status.contains(DASH_LINKED)) false else it.dashPassive,
                            dashPaused = when {
                                status.contains(DASH_PAUSED) -> true
                                status.contains(DASH_RESUMED) || status.contains(DASH_LINKED) -> false
                            else -> it.dashPaused
                            })
                    }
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
                        // 这一轮活过 20 秒就算“真投起来过”，把主动关闭的重试配额还回去。
                        if (state.value.statSeconds >= 20) cfmotoCloseRetry = 0
                        val closedByDash = failed?.let {
                            it.contains("EOF") || it.contains("对端已关闭") || it.contains("仪表关闭连接") ||
                                it.contains("待命")
                        } ?: false
                        // 本机根本没有能用的 H.264 编码器（或者打开编码器就失败）：重试一百次也一样，
                        // 以前这种情况下 CarLife 还在后台一帧一帧解，预览、音频、CPU 全在空转。
                        val permanent = failed?.let {
                            it.contains("没有可用的 H.264 编码器") || it.contains("没有支持此配置") ||
                                it.contains("编码器不可用") || it.contains("打开编码器失败")
                        } ?: false
                        stopOutput(failed ?: "仪表投屏会话已结束", keepAudio = true)
                        when {
                            closedByDash -> enterPassive(testPattern)
                            permanent -> {
                                record("本机编码器不可用，不再重连，一并结束 CarLife 以免空转解码")
                                source?.let { finishSource(it, "编码器不可用，已结束 CarLife") }
                            }
                            failed != null -> retryCfmoto(testPattern, failed)
                        }
                    }
                }
            },
            allowPlaceholder = model.cfmoto,
            passive = passive,
        )
        output = session
        main.removeCallbacks(statsTick)
        mutableState.update {
            it.copy(statLive = true, statFrames = 0, statSeconds = 0, statFps = 0f, statMbps = 0f,
                statStalls = 0, statKeys = 0, statPeakKiB = 0, statPulls = 0)
        }
        main.postDelayed(statsTick, 1_000L)
        if (!testPattern) source?.enableInstrument(true)
        if (!testPattern) source?.let { awaitPreview(it) }
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            pendingWifiStart = false,
            dashConnected = false,
            dashSlow = false,
            dashPaused = false,
            output = when {
                passive -> "待命中：等仪表回投屏页"
                testPattern -> "正在发送动态测试图"
                else -> "正在等车机出画面…"
            },
            dashPassive = passive,
        ) }
        if (state.value.soundOnPhone) audioPlayer.start()
        sender.execute { session.run() }
        // 手机侧画面很快就有了，车机那边还要走热点关联 + PXC 握手，8 秒没回连就给一句可执行的提示。
        main.postDelayed({
            if (output === session && !state.value.dashConnected) {
                mutableState.update { it.copy(dashSlow = true, output = "正在等车机出画面…") }
            }
        }, 8_000L)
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
        if (!state.value.model.cfmoto) return
        if (manualStop) { record("不再重连：手动停止过，等你下次点「启动投屏」"); return }
        // 仪表已断电 / 没连上：不再自动重连，避免“熄火了还在一直重试”。
        if (failed?.contains("已停止投屏") == true) { record("不再重连：仪表已停止投屏"); return }
        val now = android.os.SystemClock.elapsedRealtime()
        if (cfmotoRetry == 0) cfmotoRetrySince = now
        if (now - cfmotoRetrySince > 180_000L) { record("不再重连：已连续重试超过 180 秒"); return }
        if (!testPattern && source == null) { record("不再重连：CarLife 发送端已退出，没有画面可投"); return }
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

    /**
     * 仪表自己退出投屏页（EOF）：不再探测把它拽回来，改成“待命”。
     * CarLife 发送端、预览、音频都不停，只静默重开 10920~10922 监听；仪表回投屏页自己连上来就无缝接上。
     * 连续 3 次都没等到它回来就收摊，避免无限挂着。
     */
    private fun enterPassive(testPattern: Boolean) {
        if (!state.value.model.cfmoto) return
        if (manualStop) { record("不再待命：手动停止过，等你下次点「启动投屏」"); return }
        if (!testPattern && source == null) { record("不再待命：CarLife 发送端已退出，没有画面可投"); return }
        // 上一轮真投起来过（≥20 秒）就把待命配额还回去。
        if (state.value.statSeconds >= 20) passiveTries = 0
        if (passiveTries >= 3) {
            record("不再待命：仪表连续 3 次没回投屏页，已停止投屏，需要时点「启动投屏」")
            return
        }
        passiveTries++
        record("仪表退出了投屏，进入待命（第 " + passiveTries + " 次）：不主动请求，等它回投屏页")
        main.postDelayed({
            if (output == null && !manualStop) startOutput(testPattern, retry = true, passive = true)
            else releaseForegroundIfIdle()
        }, 800L)
    }

    /** keepAudio = true 用于自动重连：只停会话，不释放音轨，避免每 5 秒重建一次造成静音和咔哒。 */
    private fun stopOutput(message: String = "投屏已停止", keepAudio: Boolean = false) {
        if (!keepAudio) audioPlayer.stop()
        main.removeCallbacks(statsTick)
        val session = output ?: return
        output = null
        previewWaitToken++
        session.stop()
        source?.enableInstrument(false)
        mutableState.update {
            it.copy(outputRunning = false, testPattern = false, dashConnected = false, dashSlow = false,
                dashPaused = false, statLive = false, output = message)
        }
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

    /**
     * 车机热点断开等同熄火断电：立刻停投屏，别让会话挂在已经不存在的网段上假装还在投。
     * 不置 manualStop，热点回来后（自动投屏开着）还能自己恢复。
     */
    private fun stopForBikeWifi() {
        if (output == null && source == null && !state.value.carLifeRunning) return
        pendingRetry = false
        audioPlayer.stop()
        mutableState.update { it.copy(pendingWifiStart = false) }
        // 整条收摊：先停仪表会话，再停 CarLife，最后撤前台通知，按钮才会回到「启动投屏」。
        if (output != null) stopOutput("车机热点已断开，已停止投屏")
        source?.let { finishSource(it, "车机热点已断开，已停止投屏") }
        mutableState.update { it.copy(output = "车机热点已断开，已停止投屏") }
        record("车机热点已断开，已停止投屏")
        releaseForegroundIfIdle()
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
        stopWifiWatch()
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
        private var projectedOnce = false
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = InstrumentOutput.WIDTH
        private var height = InstrumentOutput.HEIGHT
        private var lastPts = 0L
        private var lastReport = 0L
        private var timingTick = 0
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

        private var audioSeen = 0
        private var mediaSeen = 0
        private var mediaRate = 44_100
        private var mediaChannels = 2

        override fun onAudioFrame(kind: Int, pcm: ByteArray, timestampSec: Long) {
            audioSeen++
            // 手机先发一条 8 字节左右的 protobuf：{1:采样率, 2:声道, 3:位深}，不是音频数据。
            if (kind == 0 && pcm.size <= 32) {
                val spec = audioSpec(pcm)
                if (spec != null) {
                    mediaRate = spec[0]
                    mediaChannels = spec[1]
                    record("音频格式：" + mediaRate + "Hz/" + mediaChannels + "ch/" + spec[2] + "bit")
                    return
                }
            }
            if (!state.value.soundOnPhone) {
                if (audioSeen == 2) record("音频接收：媒体在推流，但开关是关的")
                return
            }
            // 自愈补启动：只在用户没主动停过时补，避免停会话瞬间被重新拉起一次
            if (!audioPlayer.isEnabled()) audioPlayer.trySelfStart()
            mediaSeen = 1
            if (kind == 0) audioPlayer.feed(0, pcm, mediaRate, mediaChannels, timestampSec)
            else audioPlayer.feed(1, pcm, 16_000, 1, timestampSec)
        }

        /** 解析 {1:采样率 varint, 2:声道 varint, 3:位深 varint} 的格式包；不是这种就返回 null。 */
        private fun audioSpec(pcm: ByteArray): IntArray? {
            var i = 0
            val out = IntArray(3)
            var field = 0
            while (i < pcm.size) {
                val tag = pcm[i].toInt() and 0xFF
                i++
                val id = tag ushr 3
                if (tag and 7 != 0) return null
                if (i >= pcm.size) return null
                var value = 0
                var shift = 0
                var done = false
                while (i < pcm.size && shift < 28) {
                    val b = pcm[i].toInt() and 0xFF
                    i++
                    value = value or ((b and 0x7F) shl shift)
                    shift += 7
                    if (b and 0x80 == 0) {
                        done = true
                        break
                    }
                }
                if (!done) return null
                if (id in 1..3) out[id - 1] = value
                field++
            }
            if (field < 3) return null
            if (out[0] !in 8_000..96_000 || out[1] !in 1..2 || out[2] != 16) return null
            return out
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
                // 只有这一轮真投够 20 秒才算“重连成功”，把重连预算还回去；
                // 以前每来一帧就清零，短命会话因此永远算“第 1 次”，能把重连上限吃穿。
                if (cfmotoRetry > 0 && state.value.statSeconds >= 20) {
                    cfmotoRetry = 0
                    cfmotoRetrySince = 0L
                }
                if (!projectedOnce) {
                    projectedOnce = true
                    dispatch { markProjected() }
                }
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
        override fun onFrameBuffer(buffer: java.nio.ByteBuffer, width: Int, height: Int) =
            preview.updateBuffer(buffer, width, height)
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
            if (enabled) {
                // 打一行就能判断加速路径当前是哪种形态：没生效就说明退回 Java 循环了。
                val order = if (YuvConverter.bitmapByteOrder() == 1) "R,G,B,A" else "B,G,R,A"
                record(
                    "YUV 转换：" + (if (YuvConverter.available()) "libyuv（NEON）· 位图字节序 $order" else "libyuv 不可用，退回 Java 循环"),
                )
            }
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
            // 解码 + YUV 转换 + 位图拷贝的真实耗时：每 5 秒一行就够看趋势，每秒一行太刷屏。
            timingTick++
            if (timingTick % 5 == 0) instrumentDecoder?.takeTiming()?.let { record(it) }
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
        cfmotoNetwork?.let { bound ->
            manager.getLinkProperties(bound)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.let { return it as? Inet4Address }
        }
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
        /** 发送端可能监听的本地端口：任一通即说明 CarLife 服务已经起来。 */
        private val LOOPBACK_PORTS = listOf(7240, 8240, 9240, 9241, 9340)

        /** 诊断页不需要的噪音行：统计、心跳、抓包细节。 */
        private val NOISE = listOf(
            "FPS", "手机耗时", "新来源帧", "封包", "节奏", "RTCP", "KCP待确认",
            "心跳", "TX 触控", "audio ", "PCM", "统计", "解码耗时",
        )
        /** 仪表 10920 回连成功时打在状态里的标记，首页和这里都认这一句。 */
        private const val DASH_LINKED = "车机已连上"
        /** 仪表退出投屏页、控制链还在：画面暂停，不重开不探测。 */
        private const val DASH_PAUSED = "控制链保持"
        /** 仪表回到投屏页、10920 重连：恢复送帧。 */
        private const val DASH_RESUMED = "回到投屏页"
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
    }
}
