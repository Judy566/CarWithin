package com.example.carwithin

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import java.io.File
import android.view.SurfaceView
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.remember
import androidx.core.content.FileProvider
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import com.example.carwithin.ui.theme.CarWithinTheme
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight

class MainActivity : ComponentActivity() {
    private var projection by mutableStateOf<ProjectionService?>(null)
    private var bound = false
    private var resumed by mutableStateOf(false)
    private var updateChecking by mutableStateOf(false)
    private var updateInfo by mutableStateOf<AppUpdater.Info?>(null)
    private var updateStatus by mutableStateOf<String?>(null)
    private var updateProgress by mutableStateOf(-1)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            projection = (binder as ProjectionService.LocalBinder).service
            // 服务绑定晚于 onResume 时补一次前台检查，避免冷启动漏掉自动投屏。
            if (resumed) projection?.onAppForeground()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            projection = null
        }
    }
    private val scanWifiCode = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringExtra(ScanActivity.EXTRA_TEXT)
        if (result.resultCode == RESULT_OK && !text.isNullOrBlank()) {
            val wifi = CfmotoQr.parse(text)
            if (wifi == null) {
                projection?.record("二维码里没有可用的 ssid/pwd，请对准仪表屏幕上的连接二维码")
            } else {
                projection?.rememberCfmotoWifi(wifi.ssid, wifi.password)
            }
        }
    }
    /** 首页「启动投屏」缺权限时记一笔：授权后直接启动投屏，而不是只连 Wi-Fi。 */
    private var startAfterWifiGrant = false

    private val wifiPermissionForConnect = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val granted = hasWifiPermission()
        val start = startAfterWifiGrant
        startAfterWifiGrant = false
        if (granted) {
            if (start) projection?.startProjection(userStart = true) else projection?.connectSavedCfmoto()
        } else projection?.record("没有授予本地网络/附近设备权限，Wi-Fi 无法自动连接；可在系统设置里打开后再试")
    }
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        projection?.setHandlebar(granted)
        if (!granted) projection?.record("未授予蓝牙权限，车把按键无法接收仪表按键")
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasWifiPermission()) projection?.scan()
        else projection?.record("请授予附近 Wi-Fi 设备或精确位置权限，然后重新扫描")
    }
    /** 扫码前先要 Wi-Fi 权限：没有它 requestNetwork 会被系统直接拒掉，连确认框都不会弹。 */
    private val scanWifiPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasWifiPermission()) openWifiScanner()
        else projection?.record("请授予附近 Wi-Fi 设备权限，然后再点「扫码连接」")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 每次启动清一次诊断日志，导出文件才不会一轮一轮越滚越大。
        DiagnosticLog.clear(this)
        DiagnosticLog.append(this, "启动：CarWithin " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")")
        enableEdgeToEdge()
        bound = bindService(Intent(this, ProjectionService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent { CarWithinTheme { Interface() } }
        // 进首页时静默查一次，24 小时内不重复打扰。
        checkUpdate(true)
    }

    /** 三渠道（直连 / gh-proxy / ghproxy）依次取 update.json；automatic 时按 24 小时节流。 */
    private fun checkUpdate(automatic: Boolean = false) {
        if (updateChecking) return
        val prefs = getSharedPreferences("update", MODE_PRIVATE)
        if (automatic && System.currentTimeMillis() - prefs.getLong("checked_at", 0L) < 24 * 3600 * 1000L) return
        updateChecking = true
        updateProgress = -1
        updateStatus = if (automatic) null else "正在检查更新…"
        Thread {
            runCatching { AppUpdater.check() }
                .onSuccess { info ->
                    prefs.edit().putLong("checked_at", System.currentTimeMillis()).apply()
                    runOnUiThread {
                        updateChecking = false
                        if (info.versionCode > BuildConfig.VERSION_CODE) {
                            updateInfo = info
                            updateStatus = "发现新版本 " + info.versionName + "（" + info.channel + "）"
                        } else {
                            updateInfo = null
                            updateStatus = "已是最新版本 " + AppUpdater.current()
                        }
                    }
                }
                .onFailure { error ->
                    runOnUiThread {
                        updateChecking = false
                        updateStatus = "检查更新失败：" + (error.message ?: error.javaClass.simpleName)
                    }
                }
        }.start()
    }

    private fun downloadUpdate(info: AppUpdater.Info) {
        if (updateProgress in 0..99) return
        updateProgress = 0
        updateStatus = "正在下载 " + info.versionName + "…"
        Thread {
            runCatching {
                AppUpdater.download(this, info) { percent -> runOnUiThread { updateProgress = percent } }
            }
                .onSuccess { file ->
                    runOnUiThread {
                        updateProgress = 100
                        updateStatus = "下载完成，正在打开安装器"
                        runCatching { AppUpdater.install(this, file) }
                            .onFailure { error -> updateStatus = error.message }
                    }
                }
                .onFailure { error ->
                    runOnUiThread {
                        updateProgress = -1
                        updateStatus = "下载失败：" + (error.message ?: error.javaClass.simpleName)
                    }
                }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        projection?.onAppForeground()
        projection?.refreshNotificationAccess()
    }

    override fun onPause() {
        projection?.onAppBackground()
        resumed = false
        super.onPause()
    }

    private enum class Page { HOME, SETTINGS, OUTPUT, ABOUT, DIAGNOSTICS, FULLSCREEN }

    @Composable
    private fun Interface() {
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        var outputParent by rememberSaveable { mutableStateOf(Page.HOME) }
        // 进全屏投屏页自动转横屏，退出来再放开给系统。
        LaunchedEffect(page) {
            requestedOrientation = if (page == Page.FULLSCREEN)
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        fun showOutput(parent: Page) {
            outputParent = parent
            page = Page.OUTPUT
        }
        fun depth(destination: Page) = when (destination) {
            Page.HOME -> 0
            Page.OUTPUT -> if (outputParent == Page.SETTINGS) 2 else 1
            Page.SETTINGS, Page.FULLSCREEN -> 1
            Page.ABOUT, Page.DIAGNOSTICS -> 2
        }
        var result by remember { mutableStateOf<Detail?>(null) }
        val service = projection
        val state = service?.state?.collectAsState()?.value ?: ProjectionState()
        val idle = service != null && !state.carLifeRunning && !state.outputRunning && !state.connecting
        // 服务里 requestNetwork 被系统以缺权限拒绝时，回到界面补一次权限申请。
        LaunchedEffect(state.permissionAlert) {
            if (state.permissionAlert > 0 && !hasWifiPermission()) wifiPermissionForConnect.launch(wifiPermissions())
        }
        fun back() {
            page = when (page) {
                Page.ABOUT, Page.DIAGNOSTICS -> Page.SETTINGS
                Page.OUTPUT -> outputParent
                else -> Page.HOME
            }
        }
        BackHandler(page != Page.HOME) { back() }
        if (page == Page.FULLSCREEN && service != null) {
            // 横屏时手机高度有限，画面按“可用空间等比收纳”，超出部分不再被裁掉。
            val canvasRatio = if (state.height > 0) state.width.toFloat() / state.height else 16f / 9f
            Box(Modifier.fillMaxSize().background(UiColor(0xFF030819))) {
                BoxWithConstraints(
                    Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                ) {
                    val frameWidth = minOf(maxWidth, maxHeight * canvasRatio)
                    Box(
                        Modifier.align(Alignment.Center)
                            .width(frameWidth).height(frameWidth / canvasRatio),
                    ) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { PreviewView(it, service) })
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { NotificationOverlayView(it) })
                    }
                }
                TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding()) {
                    Text("‹ 完成", color = UiColor.White)
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                // 横屏时挖孔挪到侧边，不要让它变成左侧多出的一块留白；左右边距统一由内容自己给。
                contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Vertical),
                topBar = {
                    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                        .statusBarsPadding().heightIn(min = 58.dp).padding(horizontal = 16.dp)) {
                        val title = when (page) {
                            Page.HOME -> "CarWithin"
                            Page.SETTINGS -> "设置"
                            Page.OUTPUT -> "仪表投屏"
                            Page.ABOUT -> "关于"
                            Page.DIAGNOSTICS -> "诊断与实验"
                            Page.FULLSCREEN -> "CarLife"
                        }
                        Text(
                            title,
                            modifier = Modifier.align(if (page == Page.HOME) Alignment.CenterStart else Alignment.Center),
                            style = if (page == Page.HOME) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        if (page != Page.HOME && page != Page.ABOUT) {
                            IconButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterStart)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (page == Page.ABOUT) {
                            TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterEnd)) { Text("完成") }
                        } else if (page == Page.HOME) {
                            IconButton(onClick = { page = Page.SETTINGS }, modifier = Modifier.align(Alignment.CenterEnd)) {
                                Icon(Icons.Outlined.Settings, "设置", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                },
            ) { padding ->
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.fillMaxSize().padding(padding).clipToBounds(),
                    transitionSpec = {
                        val direction = if (depth(targetState) >= depth(initialState)) 1 else -1
                        (slideInHorizontally(tween(250, easing = FastOutSlowInEasing)) { direction * it / 5 } +
                            fadeIn(tween(200))) togetherWith
                            (slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { -direction * it / 7 } +
                                fadeOut(tween(140)))
                    },
                    label = "CarWithin page transition",
                ) { visiblePage ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        when (visiblePage) {
                            Page.HOME -> {
                                if (service == null) Text("正在启动投屏服务…")
                                else Home(service, state, { showOutput(Page.HOME) }, { page = Page.FULLSCREEN }, visiblePage == page,
                                    openAbout = { page = Page.ABOUT })
                            }
                            Page.OUTPUT -> if (service != null) Output(service, state)
                            Page.SETTINGS -> {
                                Group("连接与画面") {
                                    Setting(Icons.Outlined.Share, Blue, "当前输出", state.model.title) { showOutput(Page.SETTINGS) }
                                    Rule()
                                    var expanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_frame_speed), Indigo, "画面帧率",
                                            if (state.fps == 0) "自动 · 跟仪表" else "${state.fps} FPS（上限）",
                                            enabled = idle) { expanded = true }
                                        DropdownMenu(expanded, { expanded = false }) {
                                            listOf(0, 20, 25, 30).forEach { fps ->
                                                DropdownMenuItem(
                                                    text = { Text(if (fps == 0) "自动 · 跟仪表" else "$fps FPS") },
                                                    onClick = {
                                                        service?.selectFps(fps)
                                                        expanded = false
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    Rule()
                                    var btHint by remember { mutableStateOf(false) }
                                    Setting(
                                        ImageVector.vectorResource(R.drawable.ic_volume_up), Indigo,
                                        "声音通过手机发声",
                                        if (state.soundOnPhone) "已开启 · 先投屏、稳定后再连蓝牙耳机" else "已关闭 · 投屏期间静音手机媒体",
                                        trailing = {
                                            Switch(checked = state.soundOnPhone, onCheckedChange = {
                                                if (it) btHint = true else service?.setSoundOnPhone(false)
                                            })
                                        },
                                    )
                                    if (btHint) {
                                        AlertDialog(
                                            onDismissRequest = { btHint = false },
                                            title = { Text("先用手机发声？") },
                                            text = {
                                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Text("建议到车辆设置中把音频传输通道切换为蓝牙通道，或者关闭互联通道，效果更好。如果实在找不到这些设置，再开启此功能；开启后可能会影响音质。")
                                                    Text("另外，投屏启动时 CarWith 会重新占用蓝牙，已经连着的耳机会被断开。建议先把投屏启动起来，画面稳定之后再连蓝牙耳机。")
                                                }
                                            },
                                            confirmButton = {
                                                TextButton(onClick = {
                                                    btHint = false
                                                    service?.setSoundOnPhone(true)
                                                }) { Text("确定开启") }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = { btHint = false }) { Text("取消") }
                                            },
                                        )
                                    }
                                    Rule()
                                    var idleMenu by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(
                                            Icons.Outlined.Refresh, Indigo,
                                            "仪表断电自动停止",
                                            service?.savedIdleStopSeconds()?.let {
                                                if (it == 0) "已关闭 · 断电后会一直显示投屏中"
                                                else "无报文 " + it + " 秒后自动停止投屏"
                                            } ?: "无报文 15 秒后自动停止投屏",
                                        ) { idleMenu = true }
                                        DropdownMenu(idleMenu, { idleMenu = false }) {
                                            listOf(15, 30, 60, 0).forEach { seconds ->
                                                DropdownMenuItem(
                                                    text = { Text(if (seconds == 0) "关闭 · 不自动停止" else "$seconds 秒") },
                                                    onClick = {
                                                        service?.setIdleStopSeconds(seconds)
                                                        idleMenu = false
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    if (state.model.autoProfile) {
                                        val owner = service
                                        var editCanvas by remember { mutableStateOf(false) }
                                        var canvasW by remember { mutableStateOf("") }
                                        var canvasH by remember { mutableStateOf("") }
                                        Rule()
                                        Setting(Icons.Outlined.Settings, Indigo, "分辨率（宽×高）",
                                            owner?.let {
                                                val w = it.savedCanvasWidth()
                                                val h = it.savedCanvasHeight()
                                                if (w > 0 && h > 0) "$w×$h" else "自动 · 由仪表决定"
                                            } ?: "自动 · 由仪表决定",
                                            enabled = idle && owner != null) {
                                            canvasW = owner?.savedCanvasWidth()?.takeIf { it > 0 }?.toString().orEmpty()
                                            canvasH = owner?.savedCanvasHeight()?.takeIf { it > 0 }?.toString().orEmpty()
                                            editCanvas = true
                                        }
                                        if (editCanvas && owner != null) {
                                            AlertDialog(
                                                onDismissRequest = { editCanvas = false },
                                                title = { Text("分辨率（宽×高）") },
                                                text = {
                                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        Text("编码与 CarLife 画布都用这个尺寸；不改时按仪表上报的尺寸走。画面不满屏时可用它试 1024×600、800×480 这类数值。",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                        OutlinedTextField(
                                                            value = canvasW,
                                                            onValueChange = { canvasW = it.filter(Char::isDigit).take(4) },
                                                            singleLine = true,
                                                            label = { Text("宽") },
                                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                                        )
                                                        OutlinedTextField(
                                                            value = canvasH,
                                                            onValueChange = { canvasH = it.filter(Char::isDigit).take(4) },
                                                            singleLine = true,
                                                            label = { Text("高") },
                                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                                        )
                                                    }
                                                },
                                                confirmButton = {
                                                    TextButton(onClick = {
                                                        val w = canvasW.toIntOrNull()
                                                        val h = canvasH.toIntOrNull()
                                                        if (w == null || h == null) {
                                                            owner.record("请输入完整的宽和高")
                                                        } else {
                                                            owner.setCanvasSize(w, h)
                                                            editCanvas = false
                                                        }
                                                    }) { Text("保存") }
                                                },
                                                dismissButton = {
                                                    Row {
                                                        TextButton(onClick = {
                                                            owner.clearCanvasSize()
                                                            editCanvas = false
                                                        }) { Text("跟随自动") }
                                                        TextButton(onClick = { editCanvas = false }) { Text("取消") }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                Group("项目") {
                                    Setting(Icons.Outlined.Build, Indigo, "诊断与实验") { page = Page.DIAGNOSTICS }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Blue, "关于", BuildConfig.VERSION_NAME) { page = Page.ABOUT }
                                }
                            }
                            Page.ABOUT -> {
                                val logoTaps = remember { intArrayOf(0) }
                                val logoAt = remember { longArrayOf(0L) }
                                var notifyWarn by remember { mutableStateOf(false) }
                                var notifyWarned by remember {
                                    mutableStateOf(getSharedPreferences("notifications", MODE_PRIVATE)
                                        .getBoolean("notify_banner_warned", false))
                                }
                                Group {
                                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        ) {
                                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                                Modifier.size(60.dp).clip(RoundedCornerShape(16.dp))
                                                    .clickable {
                                                        if (service?.state?.value?.outputRunning == true) {
                                                            Toast.makeText(this@MainActivity,
                                                                "投屏中不响应这个手势，停车后再试",
                                                                Toast.LENGTH_SHORT).show()
                                                            return@clickable
                                                        }
                                                        val now = System.currentTimeMillis()
                                                        if (now - logoAt[0] > 5000) logoTaps[0] = 0
                                                        logoAt[0] = now
                                                        logoTaps[0]++
                                                        if (logoTaps[0] < 10) {
                                                            if (logoTaps[0] >= 6) Toast.makeText(this@MainActivity,
                                                                "再点 ${10 - logoTaps[0]} 次", Toast.LENGTH_SHORT).show()
                                                            return@clickable
                                                        }
                                                        logoTaps[0] = 0
                                                        val svc = service ?: return@clickable
                                                        when {
                                                            !NotificationAccess.isGranted(this@MainActivity) -> Toast.makeText(
                                                                this@MainActivity,
                                                                "未授予通知使用权，投屏时不会显示通知",
                                                                Toast.LENGTH_LONG).show()
                                                            svc.state.value.notifyBanner -> {
                                                                svc.setNotifyBanner(false)
                                                                Toast.makeText(this@MainActivity,
                                                                    "通知投屏已关闭", Toast.LENGTH_SHORT).show()
                                                            }
                                                            notifyWarned -> {
                                                                svc.setNotifyBanner(true)
                                                                Toast.makeText(this@MainActivity,
                                                                    "通知投屏已开启", Toast.LENGTH_SHORT).show()
                                                            }
                                                            else -> notifyWarn = true
                                                        }
                                                    })
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("CarWithin", style = MaterialTheme.typography.titleLarge,
                                                    fontWeight = FontWeight.Bold)
                                                Text("Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
                                        Text("在安卓手机上运行本机 CarLife，并把画面投送到兼容仪表。",
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                if (notifyWarn) {
                                    AlertDialog(
                                        onDismissRequest = { notifyWarn = false },
                                        confirmButton = {
                                            TextButton({
                                                notifyWarn = false
                                                notifyWarned = true
                                                getSharedPreferences("notifications", MODE_PRIVATE)
                                                    .edit().putBoolean("notify_banner_warned", true).apply()
                                                service?.setNotifyBanner(true)
                                                Toast.makeText(this@MainActivity,
                                                    "通知投屏已开启", Toast.LENGTH_SHORT).show()
                                            }) { Text("仍然开启") }
                                        },
                                        dismissButton = { TextButton({ notifyWarn = false }) { Text("取消") } },
                                        title = { Text("驾驶中显示通知有风险") },
                                        text = {
                                            Text(
                                                "通知卡片会盖在投屏画面上，骑行中看它会分散注意力。建议只在停车、等待时使用；" +
                                                    "开启后每条通知显示 3 秒，内容旁人也能看到。",
                                            )
                                        },
                                    )
                                }
                                Group("应用更新") {
                                    Setting(
                                        if (updateChecking) Icons.Outlined.Refresh else Icons.Outlined.Refresh,
                                        Blue,
                                        if (updateChecking) "正在检查更新…" else "检查更新",
                                        updateStatus ?: ("当前 " + AppUpdater.current()),
                                    ) { if (!updateChecking) checkUpdate() }
                                    val info = updateInfo
                                    if (info != null) {
                                        Rule()
                                        if (updateProgress in 0..99) {
                                            Setting(Icons.Outlined.PlayArrow, Indigo, "正在下载 " + info.versionName,
                                                "${updateProgress}% · ${info.channel} · ${info.apkUrl.substringAfterLast('/')}")
                                        } else {
                                            val downloaded = updateProgress >= 100
                                            Setting(
                                                Icons.Outlined.PlayArrow,
                                                Indigo,
                                                if (downloaded) "安装 " + info.versionName else "下载并安装 " + info.versionName,
                                                (if (info.notes.isBlank()) "" else info.notes.take(120) + " · ") +
                                                    "来源 " + info.channel,
                                            ) {
                                                if (downloaded) {
                                                    val file = java.io.File(filesDir, "update/CarWithin-" + info.versionName + ".apk")
                                                    runCatching { AppUpdater.install(this@MainActivity, file) }
                                                        .onFailure { error -> updateStatus = error.message }
                                                } else downloadUpdate(info)
                                            }
                                        }
                                    }
                                }
                                Group("项目") {
                                    Setting(Icons.Outlined.Share, Indigo, "GitHub 项目", "Judy566/CarWithin", external = true) {
                                        open("https://github.com/Judy566/CarWithin")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Indigo, "第三方许可") {
                                        val text = listOf("CarNine-NOTICE.txt", "KCP-LICENSE.txt", "MotoScreen-NOTICE.txt").joinToString("\n\n") { file ->
                                            assets.open("licenses/$file").bufferedReader().use { it.readText() }
                                        }
                                        result = Detail("第三方许可", text, url = "https://github.com/xiaolu5hao/CarNine-Ninebot/blob/main/LICENSE")
                                    }
                                }
                            }
                            Page.DIAGNOSTICS -> {
                                Group("诊断文件") {
                                    Setting(Icons.Outlined.Share, Indigo, "导出诊断日志", "含版本、机型与毫秒时间戳，按时间正序") {
                                        shareFile(DiagnosticLog.export(this@MainActivity), "诊断日志")
                                    }
                                }
                                Group("连接日志") {
                                    if (state.logs.isEmpty()) Text("暂无日志", Modifier.padding(16.dp))
                                    else state.logs.forEach { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                        style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                            Page.FULLSCREEN -> Unit
                        }
                    }
                }
            }
        }
        result?.let { detail ->
            AlertDialog(
                onDismissRequest = { result = null },
                title = { Text(detail.title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(detail.message)
                    }
                },
                confirmButton = {
                    if (detail.url != null) {
                        TextButton(onClick = { result = null; open(detail.url!!) }) { Text("打开链接") }
                    } else {
                        TextButton(onClick = { result = null }) { Text("完成") }
                    }
                },
                dismissButton = if (detail.url != null) {
                    { TextButton(onClick = { result = null }) { Text("关闭") } }
                } else null,
            )
        }
    }

    private data class Detail(
        val title: String,
        val message: String,
        val url: String? = null,
    )


    @Composable
    private fun Home(
        service: ProjectionService, state: ProjectionState, showOutput: () -> Unit, fullScreen: () -> Unit, showLiveSurface: Boolean,
        openAbout: () -> Unit,
    ) {
        var updatePromptClosed by remember { mutableStateOf(false) }
        val pendingUpdate = updateInfo?.takeIf { info ->
            !updatePromptClosed && info.versionCode > getSharedPreferences("update", MODE_PRIVATE).getInt("skip_version", 0)
        }
        if (pendingUpdate != null) {
            AlertDialog(
                onDismissRequest = { updatePromptClosed = true },
                title = { Text("发现新版本 " + pendingUpdate.versionName) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("当前 " + AppUpdater.current() + " · 来源 " + pendingUpdate.channel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (pendingUpdate.notes.isBlank()) "点「查看更新」可下载并安装。" else pendingUpdate.notes.take(160))
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        updatePromptClosed = true
                        openAbout()
                    }) { Text("查看更新") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        getSharedPreferences("update", MODE_PRIVATE).edit()
                            .putInt("skip_version", pendingUpdate.versionCode).apply()
                        updatePromptClosed = true
                    }) { Text("跳过本次") }
                },
            )
        }
        Group("画面") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("本机 CarLife", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(state.sender.ifEmpty { "正在识别车联应用…" },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.carLifeRunning) TextButton(onClick = fullScreen) { Text("全屏") }
                }
                val canvasRatio = if (state.height > 0) state.width.toFloat() / state.height else 16f / 9f
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    // 预览只占屏高一半左右，给下面的连接卡片留位置，避免首页被拉得很长。
                    val frameWidth = minOf(maxWidth, LocalConfiguration.current.screenHeightDp.dp * 0.50f * canvasRatio)
                    Box(
                        Modifier.width(frameWidth).height(frameWidth / canvasRatio)
                            .clip(RoundedCornerShape(14.dp)).background(UiColor(0xFF080F24)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (state.carLifeRunning && showLiveSurface) {
                            AndroidView(modifier = Modifier.fillMaxSize(), factory = { PreviewView(it, service) })
                            AndroidView(modifier = Modifier.fillMaxSize(), factory = { NotificationOverlayView(it) })
                        } else {
                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                Modifier.size(62.dp).clip(RoundedCornerShape(14.dp)))
                        }
                    }
                }
                val statusText = when {
                    // 手机画面是本机解码出来的，早就有了；车机还要走热点关联和握手，所以分开说。
                    state.outputRunning && state.dashPassive -> "待命中 · 等仪表回投屏页"
                    state.outputRunning && state.dashPaused -> "仪表已退出投屏 · 控制链保持"
                    state.outputRunning && !state.dashConnected && state.dashSlow ->
                        "车机没连上：请确认已打开车机二维码界面"
                    state.outputRunning && !state.dashConnected -> "正在等车机出画面…"
                    state.outputRunning -> "投屏中 · " + state.width + "×" + state.height
                    else -> state.source
                }
                Text(statusText, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                var statsOpen by remember { mutableStateOf(false) }
                if (state.statFrames > 0) {
                    val clock = fun(seconds: Int): String =
                        if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
                        else "%d:%02d".format(seconds / 60, seconds % 60)
                    val smooth = state.statFps >= state.fps * 0.85f
                    Text(
                        (if (state.dashPaused) "已暂停 · " else if (state.statLive) "" else "上次投屏 · ") +
                            clock(state.statSeconds) + " · " +
                            state.statFrames + " 帧 · " + "%.1f".format(state.statFps) + " fps · " +
                            "%.1f".format(state.statMbps) + " Mbps",
                        style = MaterialTheme.typography.bodySmall,
                        // 帧率掉到目标 85% 以下说明仪表拉不快了（空口或解码跟不上），点开看细节。
                        color = if (smooth || !state.statLive || state.dashPaused)
                            MaterialTheme.colorScheme.onSurfaceVariant else Orange,
                        modifier = Modifier.clickable { statsOpen = true },
                    )
                    if (statsOpen) {
                        AlertDialog(
                            onDismissRequest = { statsOpen = false },
                            confirmButton = { TextButton({ statsOpen = false }) { Text("知道了") } },
                            title = { Text(if (state.statLive) "本次投屏统计" else "上次投屏统计") },
                            text = {
                                Text(
                                    "时长 " + clock(state.statSeconds) + " · 目标 " + state.fps + " fps\n" +
                                        "已送 " + state.statFrames + " 帧 · 平均 " + "%.1f".format(state.statFps) +
                                        " fps · 关键帧 " + state.statKeys + " 个\n" +
                                        "平均码率 " + "%.1f".format(state.statMbps) + " Mbps · 峰值帧 " +
                                        state.statPeakKiB + " KiB\n" +
                                        "断供（间隔超 2 秒）" + state.statStalls + " 次 · 仪表拉帧 " +
                                        state.statPulls + " 次\n\n" +
                                        "注：这套协议是仪表逐帧拉取，我们只统计送到仪表的帧；" +
                                        "真正的空口丢包和仪表解码丢帧只有车机自己有数。帧率明显低于目标，" +
                                        "通常就是车机拉不动了。",
                                )
                            },
                        )
                    }
                }
                var noScanOpen by remember { mutableStateOf(false) }
                Button(
                    onClick = {
                        // 还没扫码存过车机 Wi‑Fi：直接拦住，不然会起一套 CarLife 却投不出仪表，界面还显示投屏中。
                        if (!state.carLifeRunning && state.model.cfmoto && state.cfmotoSavedSsid.isNullOrBlank()) {
                            noScanOpen = true
                            return@Button
                        }
                        if (state.carLifeRunning) {
                            service.stopCarLife()
                        } else if (!hasWifiPermission()) {
                            startAfterWifiGrant = true
                            wifiPermissionForConnect.launch(wifiPermissions())
                        } else service.startProjection(userStart = true)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (state.carLifeRunning) "停止投屏" else "启动投屏") }
                if (noScanOpen) {
                    AlertDialog(
                        onDismissRequest = { noScanOpen = false },
                        confirmButton = { TextButton({ noScanOpen = false }) { Text("知道了") } },
                        title = { Text("还没扫码连接车机") },
                        text = {
                            Text(
                                "当前还没有连接过车机。请先在「车机 Wi‑Fi」里扫码连接车机，再点「启动投屏」——" +
                                    "不连车机的话，画面只会停在手机上，仪表是空的。",
                            )
                        },
                    )
                }
                if (!state.senderInstalled) {
                    OutlinedButton(
                        onClick = { if (state.carWithInstalled) service.launchSender() else installCarLife() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(if (state.carWithInstalled) "打开 CarWith 装 CarLife 组件" else "去应用商店装百度 CarLife+")
                    }
                    Text(
                        if (state.carWithInstalled) {
                            "推荐用 CarLife+ 组件版：进 CarWith 的「CarLife → 无线连接」，它会提示安装组件，装上就能投屏。"
                        } else {
                            "没有可用的 CarLife+ 组件时，再单独装百度 CarLife+ 也可以，小米、OPPO 都通用。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (state.carWithInstalled && !state.carComponentReady) {
                    // 组件已装、只是还没拉起：不再提示「安装」，只提示进哪一步。
                    Text(
                        "CarWith 已安装。进 CarWith 的「CarLife → 无线连接」并停在那一页，回来自动连。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { service.launchSender() }) { Text("打开 CarWith") }
                }
            }
        }
        if (state.model.cfmoto) {
            Group("车机连接") {
                val savedSsid = state.cfmotoSavedSsid.orEmpty()
                val currentSsid = state.wifiSsid.orEmpty()
                // 颜色与文案统一用服务算好的 connected：建议网络下 SSID 常被系统隐藏，不能靠名字比对。
                val detail = when {
                    savedSsid.isEmpty() -> "未记录 · 点此扫码连接车机"
                    state.connected && currentSsid.isNotEmpty() -> "已连接 · " + currentSsid
                    state.connected -> state.wifiAddress?.let { "已连接 · 本机 " + it } ?: ("已连接 · " + savedSsid)
                    currentSsid.isEmpty() -> "未连接 · 车机 " + savedSsid
                    else -> "当前 " + currentSsid + " · 车机 " + savedSsid
                }
                Setting(
                    Icons.Outlined.Share, Blue, "车机 Wi-Fi", detail,
                    detailColor = if (state.connected) null else MaterialTheme.colorScheme.error,
                    // 只有“未记录”时这一行可点：直接拉起扫码，省掉去设置页那一步；有记录/已连接保持不变。
                    onClick = if (savedSsid.isEmpty()) {
                        {
                            if (hasWifiPermission()) openWifiScanner()
                            else scanWifiPermission.launch(wifiPermissions())
                        }
                    } else null,
                )
                Rule()
                var noNetOpen by remember { mutableStateOf(false) }
                Setting(
                    Icons.Outlined.Info, Orange, "手机没网？", "其它 App 断网的处理方法",
                    onClick = { noNetOpen = true },
                )
                if (noNetOpen) {
                    AlertDialog(
                        onDismissRequest = { noNetOpen = false },
                        confirmButton = { TextButton({ noNetOpen = false }) { Text("知道了") } },
                        title = { Text("手机没网的处理方法") },
                        text = {
                            Text(
                                "手机没网一般是你自己手动连接车机 Wi-Fi 导致的。\n\n" +
                                    "1. 打开手机「设置 → Wi-Fi」，找到车机热点，先点断开连接，再点取消保存。\n\n" +
                                    "2. 回到 CarWithin，首次扫码连接；之后直接点首页「启动投屏」，App 会自动连车机 Wi-Fi，" +
                                    "这样不影响其它 App 使用手机流量。",
                            )
                        },
                    )
                }
                if (state.cfmotoProjected) {
                    Rule()
                    Setting(
                        Icons.Outlined.Settings, Indigo, "自动连接投屏",
                        if (state.autoConnect) "已开启" else "已关闭",
                        trailing = {
                            Switch(checked = state.autoConnect, onCheckedChange = { service.setAutoConnect(it) })
                        },
                    )
                }
                Rule()
                var helpOpen by remember { mutableStateOf(false) }
                Setting(
                    Icons.Outlined.Settings, Indigo, "车把控制",
                    if (state.handlebarEnabled) "已开启" else "未开启 · 需要车机蓝牙",
                    trailing = {
                        Switch(checked = state.handlebarEnabled, onCheckedChange = { on ->
                            if (!on) service.setHandlebar(false)
                            else if (!hasBluetoothPermission()) bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                            else {
                                service.setHandlebar(true)
                                requestIgnoreBatteryOptimization()
                            }
                        })
                    },
                )
                Rule()
                Setting(Icons.Outlined.Info, Blue, "操作说明", "车把按键的使用方式") { helpOpen = true }
                if (helpOpen) {
                    AlertDialog(
                        onDismissRequest = { helpOpen = false },
                        confirmButton = { TextButton({ helpOpen = false }) { Text("知道了") } },
                        title = { Text("车把控制说明") },
                        text = {
                            Text(
                                "需要在车机蓝牙中连接手机才能使用车把控制功能。\n\n" +
                                    "开启车把控制前如播放音乐请先调整好音乐音量，否则开启后无法调整。\n\n" +
                                    "单击上下键切换，三击上键确认，三击下键返回。\n\n" +
                                    "上下键长按切换音乐，SET 键播放暂停等原按键功能正常使用。",
                            )
                        },
                    )
                }
            }
        }
        Group("输出") {
            Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title) { showOutput() }
            if (state.carLifeRunning || state.connected || state.outputRunning) {
                Rule()
                val status = when {
                    state.outputRunning -> "仪表投屏中"
                    state.carLifeRunning -> state.output
                    else -> "仪表已连接"
                }
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Blue, status) { showOutput() }
            }
        }
    }

    @Composable
    private fun Output(service: ProjectionService, state: ProjectionState) {
        var showModels by remember { mutableStateOf(false) }
        var editTarget by remember { mutableStateOf(false) }
        var targetText by remember(state.cfmotoTarget) { mutableStateOf(state.cfmotoTarget) }
        var editWifi by remember { mutableStateOf(false) }
        var wifiText by remember { mutableStateOf("") }
        var passwordText by remember { mutableStateOf("") }
        var senderPref by remember { mutableStateOf(service.senderPreference()) }
        var senderMenu by remember { mutableStateOf(false) }
        Group("输出设置") {
            Box {
                Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title,
                    enabled = state.model.cfmoto || (!state.connected && !state.connecting)) { showModels = true }
                DropdownMenu(showModels, { showModels = false }) {
                    InstrumentModel.entries.filter { it.cfmoto }.forEach { model ->
                        DropdownMenuItem(text = {
                            Column {
                                Text(model.title)
                                if (model.note.isNotEmpty()) Text(model.note,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }, onClick = {
                            service.selectModel(model)
                            showModels = false
                        })
                    }
                }
            }
            Rule()
            Box {
                Setting(Icons.Outlined.Share, Blue, "发送端",
                    when (senderPref) {
                        1 -> "小米 CarWith"
                        2 -> "百度 CarLife+"
                        3 -> "OPPO Car+"
                        4 -> "vivo 智能车载"
                        5 -> "荣耀车联"
                        else -> if (state.senderInstalled) "自动 · " + state.sender else "自动 · 未检测到"
                    }) { senderMenu = true }
                DropdownMenu(senderMenu, { senderMenu = false }) {
                    listOf(
                        0 to "自动 · " + state.sender,
                        1 to "小米 CarWith",
                        2 to "百度 CarLife+",
                        3 to "OPPO Car+",
                        4 to "vivo 智能车载",
                        5 to "荣耀车联",
                    ).forEach { (value, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            service.selectSender(value)
                            senderPref = value
                            senderMenu = false
                        })
                    }
                }
            }
            if (!state.senderInstalled) {
                Rule()
                if (state.carWithInstalled) {
                    Setting(Icons.Outlined.Share, Indigo, "安装 CarLife+ 组件", "进 CarWith 无线连接页") {
                        service.launchSender()
                    }
                } else {
                    Setting(Icons.Outlined.Share, Indigo, "安装百度 CarLife+", "应用商店") { installCarLife() }
                }
            } else if (state.carWithInstalled && !state.carComponentReady) {
                Rule()
                Setting(Icons.Outlined.Share, Indigo, "打开 CarWith", "进「CarLife → 无线连接」后即可投屏") {
                    service.launchSender()
                }
            }
            if (state.model.cfmoto) {
                Rule()
                Setting(Icons.Outlined.Share, Indigo, "刷新网络状态",
                    state.wifiSsid ?: state.wifiAddress?.let { "已连接 · " + it } ?: "未加入热点") {
                    service.refreshCfmoto()
                }
                Rule()
                Setting(Icons.Outlined.Settings, Indigo, "手动连接",
                    state.cfmotoSavedSsid?.let {
                        if (service.savedCfmotoPassword().isEmpty()) it + "（无密码）" else it + " · 密码已记住"
                    } ?: "未记住") {
                    if (hasWifiPermission()) {
                        wifiText = state.cfmotoSavedSsid ?: state.wifiSsid.orEmpty()
                        passwordText = service.savedCfmotoPassword()
                        editWifi = true
                    } else {
                        permissions.launch(
                            if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        )
                        service.record("允许附近 Wi-Fi 设备权限后，再点一次「手动连接」")
                    }
                }
                Rule()
                Setting(
                    Icons.Outlined.Search, Blue, "扫码连接", "识别仪表二维码",
                ) {
                    if (hasWifiPermission()) openWifiScanner()
                    else scanWifiPermission.launch(wifiPermissions())
                }

                Rule()
                Setting(Icons.Outlined.Settings, Indigo, "仪表地址",
                    state.cfmotoTarget.ifBlank { "自动（网段 .1）" }) {
                    targetText = state.cfmotoTarget
                    editTarget = true
                }
                var quiet by remember(state.handlebarQuiet) { mutableStateOf(state.handlebarQuiet.toFloat()) }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).fillMaxWidth(),
                ) {
                    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("车把按键连击判断", style = MaterialTheme.typography.bodyMedium)
                                Text("两次按键之间的判定窗口",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(quiet.toInt().toString() + " ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Slider(
                            value = quiet,
                            onValueChange = { quiet = it },
                            valueRange = 130f..320f,
                            onValueChangeFinished = {
                                service.setHandlebarQuiet(quiet.toInt())
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = MaterialTheme.colorScheme.primary,
                                activeTrackColor = MaterialTheme.colorScheme.primary,
                                inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                            ),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            listOf("快 150", "适中 230", "慢 320").forEach {
                                Text(it, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else if (!state.connected && !state.connecting) {
                Rule()
                Setting(Icons.Outlined.Search, Blue, "扫描仪表", onClick = ::scan)
                state.peers.filter { state.model.matches(it.deviceName) }
                    .sortedBy { it.deviceName.orEmpty() }.forEach { device ->
                        Rule()
                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) {
                            service.connect(device)
                        }
                    }
            }
            if (!state.model.cfmoto && (state.connected || state.connecting)) {
                Rule()
                Setting(Icons.Outlined.Close, Red, "断开仪表", onClick = service::disconnect)
            }
        }
        Group("投屏") {
            Text(state.output, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            Rule()
            if (state.outputRunning) {
                Setting(ImageVector.vectorResource(R.drawable.ic_stop_screen), Red, "停止仪表投屏") { service.pauseOutput() }
            } else {
                Setting(Icons.Outlined.PlayArrow, Blue, "投送 CarLife", enabled = state.connected && state.carLifeRunning) {
                    service.startOutput(false, userStart = true)
                }
                Rule()
                Setting(ImageVector.vectorResource(R.drawable.ic_test_grid), Orange, "动态测试图", enabled = state.connected) { service.startOutput(true, userStart = true) }
            }
        }
        if (editTarget) {
            AlertDialog(
                onDismissRequest = { editTarget = false },
                title = { Text("春风仪表地址") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = targetText,
                            onValueChange = { targetText = it },
                            singleLine = true,
                            label = { Text("IPv4") },
                        )
                        Text("留空则由本机地址推出网段 .1；连不上时填仪表实际 IP。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        service.setCfmotoTarget(targetText)
                        editTarget = false
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = { editTarget = false }) { Text("取消") } },
            )
        }
        if (editWifi) {
            AlertDialog(
                onDismissRequest = { editWifi = false },
                title = { Text("手动连接车机 Wi-Fi") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = wifiText,
                            onValueChange = { wifiText = it },
                            singleLine = true,
                            label = { Text("热点名称（SSID）") },
                        )
                        OutlinedTextField(
                            value = passwordText,
                            onValueChange = { passwordText = it },
                            singleLine = true,
                            label = { Text("热点密码，开放热点留空") },
                            supportingText = {
                                Text(
                                    if (passwordText.isEmpty()) "首次连接请填写仪表二维码里的 pwd"
                                    else "已从上次记录带出，可直接保存；要换热点再改",
                                )
                            },
                        )
                        Text("保存后可直接用首页「连接车机 Wi-Fi」一键连上，不用再扫码；想彻底零点击，在系统 Wi-Fi 里把它存成已保存网络。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        service.rememberCfmotoWifi(wifiText, passwordText)
                        editWifi = false
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = { editWifi = false }) { Text("取消") } },
            )
        }
    }

    /** 去应用商店装百度 CarLife+；没有商店就退到网页。 */
    private fun installCarLife() {
        val market = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=com.baidu.carlife"))
        if (runCatching { startActivity(market) }.isSuccess) return
        open("https://carlife.baidu.com/")
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { android.widget.Toast.makeText(this, "找不到可打开此链接的应用", android.widget.Toast.LENGTH_SHORT).show() }
    }


    private fun shareFile(file: File?, chooser: String) {
        if (file == null || !file.exists()) {
            projection?.record("没有可导出的文件，先复现一次问题再导出")
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, packageName + ".files", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, chooser))
        }.onFailure { projection?.record("导出失败：" + it.message) }
    }

    private fun hasBluetoothPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /** 车把靠后台进程里的音量观察者工作，部分 ROM 会连前台服务一起省电掉，申请一次白名单。 */
    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT < 23) return
        val power = getSystemService(android.os.PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:" + packageName)),
            )
        }.onFailure {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /** Android 17（API 37）起「附近的设备」组的实际钥匙是 ACCESS_LOCAL_NETWORK，NEARBY 已不再弹框。 */
    private fun localNetworkPermission(): String = "android.permission.ACCESS_LOCAL_NETWORK"

    private fun hasWifiPermission(): Boolean {
        val permission = when {
            Build.VERSION.SDK_INT >= 37 -> localNetworkPermission()
            Build.VERSION.SDK_INT >= 33 -> Manifest.permission.NEARBY_WIFI_DEVICES
            else -> Manifest.permission.ACCESS_FINE_LOCATION
        }
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun wifiPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 37 -> arrayOf(localNetworkPermission(), Manifest.permission.NEARBY_WIFI_DEVICES)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    private fun openWifiScanner() {
        runCatching {
            scanWifiCode.launch(android.content.Intent(this@MainActivity, ScanActivity::class.java))
        }.onFailure { projection?.record("无法启动相机扫码：" + it.message) }
    }

    private fun scan() {
        if (hasWifiPermission()) projection?.scan()
        else permissions.launch(
            if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

}


private val Blue = UiColor(0xFF1575D4)
private val Indigo = UiColor(0xFF5759D4)
private val Orange = UiColor(0xFFAC5314)
private val Red = UiColor(0xFFBE3854)

@Composable
private fun Group(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun Rule() = HorizontalDivider(Modifier.padding(start = 66.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))

@Composable
private fun Setting(
    icon: ImageVector, accent: UiColor, label: String, detail: String? = null,
    enabled: Boolean = true, external: Boolean = false, trailing: (@Composable () -> Unit)? = null,
    detailColor: UiColor? = null, onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick)
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 62.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tileColor = if (enabled) accent else accent.copy(alpha = .48f)
        Box(Modifier.size(36.dp).background(tileColor, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = UiColor.White, modifier = Modifier.size(22.dp))
        }
        // 统一行结构：标题单行 + 副标题单行，右侧只放一个控件，避免三块内容互相挤。
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (!detail.isNullOrEmpty()) Text(detail,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = detailColor ?: MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) trailing()
        else if (onClick != null && enabled) Icon(
            if (external) ImageVector.vectorResource(R.drawable.ic_external_link)
            else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = if (external) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * 预览上的通知叠加层：预览是解码结果直接贴到 SurfaceView，不经过编码用的 Bitmap，
 * 所以卡片单独画在这一层上，尺寸跟着预览走，和仪表那份共用同一套计时与队列。
 */
private class NotificationOverlayView(context: Context) : android.view.View(context) {
    private var ticking = false
    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            if (NotificationBanner.isShowing()) postDelayed(this, 33) else ticking = false
        }
    }
    private val wake = Runnable {
        if (!ticking) { ticking = true; post(ticker) }
    }

    init { setWillNotDraw(false) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        NotificationBanner.addListener(wake)
    }

    override fun onDetachedFromWindow() {
        NotificationBanner.removeListener(wake)
        removeCallbacks(ticker)
        ticking = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (width <= 0 || height <= 0) return
        NotificationBanner.draw(canvas, width, height)
    }
}

private class PreviewView(context: Context, private val service: ProjectionService) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var surface: android.view.Surface? = null
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    init {
        holder.addCallback(this)
        contentDescription = "CarLife 画面与触控区域"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        service.attachPreview(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelTouch()
        surface?.let(service::detachPreview)
        surface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = send(event, MotionEvent.ACTION_DOWN)
                if (dragging) parent.requestDisallowInterceptTouchEvent(true)
                return dragging
            }
            MotionEvent.ACTION_MOVE -> if (dragging) send(event, MotionEvent.ACTION_MOVE)
            MotionEvent.ACTION_UP -> {
                if (!dragging) return false
                send(event, MotionEvent.ACTION_UP)
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
                return true
            }
        }
        return dragging
    }

    override fun performClick(): Boolean = super.performClick()

    private fun send(event: MotionEvent, action: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        lastX = (event.x / width).coerceIn(0f, 1f)
        lastY = (event.y / height).coerceIn(0f, 1f)
        return service.touch(action, lastX, lastY)
    }

    private fun cancelTouch() {
        if (dragging) {
            service.touch(MotionEvent.ACTION_UP, lastX, lastY)
            parent?.requestDisallowInterceptTouchEvent(false)
            dragging = false
        }
    }
}
