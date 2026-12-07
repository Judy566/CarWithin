package com.example.carwithin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF

internal enum class InstrumentModel(val title: String, val profile: StreamProfile, val note: String = "") {
    NINEBOT_FIVE("九号 5 寸", StreamProfile.defaults()),
    NINEBOT_SEVEN("九号 7 寸（实验）", StreamProfile.sevenInch()),
    TAILING("台铃 4.3 寸", StreamProfile.tailing43()),
    ZEEHO("极核 6.2 寸", StreamProfile.zeeho62()),
    NINEBOT_JPEG("九号 4.3 寸（实验）", StreamProfile.jpeg43()),
    /** 常量名保持 CFMOTO_FIVE：存档里按 name 存机型，改名会让老用户读不回来。 */
    CFMOTO_FIVE("春风 5 寸 · 800×386", StreamProfile.cfmoto5(), "新 5 寸面板 · 500SR · 25fps"),
    CFMOTO_FIVE_480("春风 5 寸 · 800×480", StreamProfile.cfmoto480(), "5 寸老面板 · 800MT · 700MT · 25fps"),
    CFMOTO_FIVE_400("春风 5 寸 · 800×400", StreamProfile.cfmoto400(), "675SR-R · MotoPlay · 实机协商值"),
    CFMOTO_SIX("春风 6.2 寸 · 1024×516", StreamProfile.cfmoto62(), "新 6.2 寸面板 · 30fps · 4.5M"),
    CFMOTO_SIX_480("春风 6.2 寸 · 1024×480", StreamProfile.cfmoto6Old(), "老 6.2 寸面板 · 25fps · 3M"),
    OTHER_PXC("其它 PXC 车型（自动）", StreamProfile.pxcAuto(), "跟随仪表上报，默认");

    val cfmoto get() = this == CFMOTO_FIVE || this == CFMOTO_FIVE_480 || this == CFMOTO_FIVE_400
        || this == CFMOTO_SIX || this == CFMOTO_SIX_480 || this == OTHER_PXC

    /** 是否跟随仪表自动定尺寸/帧率/码率（只有“其它 PXC”开启）。 */
    val autoProfile get() = this == OTHER_PXC

    fun matches(name: String?) = when (this) {
        NINEBOT_SEVEN -> name?.matches(Regex("DIRECT-[A-Za-z0-9]{8}")) == true
        TAILING -> DeviceCatalog.tailingCandidate(name)
        ZEEHO -> DeviceCatalog.zeehoCandidate(name)
        CFMOTO_FIVE, CFMOTO_FIVE_480, CFMOTO_FIVE_400, CFMOTO_SIX, CFMOTO_SIX_480, OTHER_PXC -> false
        else -> DeviceCatalog.ninebotCandidate(name)
    }
}

/** The decoder owns its input bitmap. Copy once only for an active instrument output. */
internal class VideoPreview {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private var bitmap: Bitmap? = null
    private var serial = 0L
    private var placeholderLogged = false
    private var restoreLogged = false
    private var placementLogged = false
    /** 由 InstrumentOutput 装上的日志回调：预览为空/恢复画面时各打一行。 */
    internal var logger: ((String) -> Unit)? = null

    @Synchronized
    fun update(frame: Bitmap) {
        val previous = bitmap
        val target = if (previous?.width == frame.width && previous.height == frame.height) {
            previous
        } else {
            previous?.recycle()
            Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        }
        Canvas(target).drawBitmap(frame, 0f, 0f, paint)
        serial++
        if (!restoreLogged) {
            restoreLogged = true
            logger?.invoke("预览已获得画面 " + target.width + "×" + target.height)
        }
    }

    /**
     * libyuv 直写路径：ARGB 缓冲直接拷进预览位图。
     * 以前是 libyuv → 解码器中间位图 → Canvas.drawBitmap 再画一遍，这里省掉那次整帧绘制，
     * 一加实测能省 1.1ms，联发科那台省得更多。
     */
    @Synchronized
    fun updateBuffer(buffer: java.nio.ByteBuffer, width: Int, height: Int) {
        val previous = bitmap
        val target = if (previous != null && previous.width == width && previous.height == height) {
            previous
        } else {
            previous?.recycle()
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        }
        buffer.rewind()
        target.copyPixelsFromBuffer(buffer)
        serial++
        if (!restoreLogged) {
            restoreLogged = true
            logger?.invoke("预览已获得画面 " + target.width + "×" + target.height)
        }
    }

    /** retain=true 时只标记换代、不释放位图：新会话可以拿上一张画面应答仪表第一个 114。 */
    @Synchronized
    fun clear(retain: Boolean = false) {
        if (!retain) {
            bitmap?.recycle()
            bitmap = null
        }
        serial++
        placeholderLogged = false
        restoreLogged = false
    }

    @Synchronized
    fun hasFrame(): Boolean = bitmap != null

    @Synchronized
    fun describe(): String {
        val picture = bitmap ?: return "空"
        return picture.width.toString() + "×" + picture.height
    }

    fun source(profile: StreamProfile, placeholder: Boolean = false): MirrorSession.FrameSource = object : MirrorSession.FrameSource {
        private var drawn = -1L
        private var fresh = false
        private var updates = 0L
        private val area = RectF()

        override fun frameSize(): IntArray? = synchronized(this@VideoPreview) {
            bitmap?.let { intArrayOf(it.width, it.height) }
        }

        override fun draw(canvas: Canvas, paint: Paint, frame: Int): Boolean = synchronized(this@VideoPreview) {
            val picture = bitmap
            if (picture == null) {
                // 预览为空且允许兜底：画一帧占位画面交出去，先让仪表把这一轮拉取拿到手，会话才不会在 7 秒后被清。
                if (!placeholder) return@synchronized false
                canvas.drawColor(Color.BLACK)
                placeholderText.textSize = canvas.height / 14f
                canvas.drawText("CarLife 画面连接中…", canvas.width / 2f, canvas.height / 2f, placeholderText)
                if (!placeholderLogged) {
                    placeholderLogged = true
                    logger?.invoke("仪表拉帧时预览为空，已用占位帧应答")
                }
                fresh = true
                return@synchronized true
            }
            if (drawn != serial) {
                // 目标尺寸取真实编码画布（canvas），不是 profile 预设：仪表报 1024×600 时，
                // 用预设 800×386 算区域会把画面缩在左上角。
                val bounds = profile.rect(picture.width, picture.height, canvas.width, canvas.height)
                if (!placementLogged) {
                    placementLogged = true
                    logger?.invoke(
                        "放置区域 目标=" + canvas.width + "×" + canvas.height +
                            " · 源=" + picture.width + "×" + picture.height +
                            " · 缩放=" + profile.scale().name +
                            " · 区域=" + bounds[0].toInt() + "," + bounds[1].toInt() +
                            "→" + bounds[2].toInt() + "," + bounds[3].toInt(),
                    )
                }
                area.set(bounds[0], bounds[1], bounds[2], bounds[3])
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(picture, null, area, this@VideoPreview.paint)
                drawn = serial
                fresh = true
                updates++
            }
            true
        }

        override fun hasFreshFrame(): Boolean = synchronized(this@VideoPreview) {
            (bitmap != null && (drawn != serial || fresh)) || (placeholder && bitmap == null)
        }
        override fun freshFrame() = fresh
        override fun freshFrames() = updates
        override fun submitted() { fresh = false }
    }
}

internal class InstrumentOutput(
    context: Context,
    route: P2pController.Route?,
    profile: StreamProfile,
    preview: VideoPreview?,
    local: java.net.Inet4Address? = null,
    remote: java.net.Inet4Address? = null,
    onStatus: (String) -> Unit,
    onLog: (String) -> Unit,
    onFinished: () -> Unit,
    allowPlaceholder: Boolean = false,
    passive: Boolean = false,
) {
    private val listener = object : MirrorSession.Listener {
        // 全部原样上交：以前这里又过滤了一遍“FPS/手机耗时/…”这类行，
        // 结果画布耗时之类的诊断根本写不进导出文件。哪些行不进首页列表，交给 record() 的 NOISE 判断。
        override fun log(message: String) = onLog(message)
        override fun stats(message: String) = onStatus(message)
        override fun finished() = onFinished()
    }

    private val session = if (route != null)
        MirrorSession(context, route, null, false, profile, preview?.source(profile, allowPlaceholder), listener)
    else
        MirrorSession(context, local, remote, profile, preview?.source(profile, allowPlaceholder), listener, passive)

    init {
        preview?.logger = { message -> onLog(message) }
    }

    fun stats(): CfmotoConnection.Stats? = session.cfmotoStats()

    fun run() = session.run()
    fun stop() = session.stop()

    companion object {
        const val WIDTH = 848
        const val HEIGHT = 480
        const val FPS = 20
    }
}
