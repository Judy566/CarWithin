package com.example.carwithin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue

/**
 * CarLife 音频本地播放：把 MEDIA / TTS 通道的 PCM 从手机扬声器（或已连的蓝牙）放出来。
 * 只在「声音通过手机发声」打开时工作；仪表那侧没有音频通道，不做转发。
 */
internal class CarAudioPlayer(private val context: android.content.Context, private val log: (String) -> Unit) {

    /** 已验证包边界是连续的（边界差分约等于包内差分），淡入没有对象，先关掉避免干扰判断。 */
    private val SMOOTH_ON = false

    /** 接缝淡入长度：3ms，足够把硬跳变磨成斜坡，又短到听不出。 */
    private val SEAM_MS = 3

    /** 同声道端点跳变超过约 18% 满量程就算接缝：之前定 20000 太高，95% 的咔都漏过去了。 */
    private val SEAM_JUMP = 6000

    private class Lane(val sampleRate: Int, val channelCount: Int) {
        val queue = LinkedBlockingQueue<ByteArray>()
        @Volatile var running = false
        var thread: Thread? = null
        var track: AudioTrack? = null
        var fed = 0L
        var dropped = 0
        var writeErrors = 0
        var lastSample = 0
        var zeros = 0L
        var smalls = 0L
        var seams = 0L
        var clips = 0L
        var samples = 0L
        // 上一包左声道最后样本，用来判断这一包是不是接缝（必须同声道比，左右声道本来就不同）
        var prevLastL = 0
        var smooths = 0L
        // 边界差分 vs 包内差分：判断那些“接缝”是真断点还是音乐内容本身的起伏
        var bndSum = 0L
        var bndCnt = 0L
        var intraSum = 0L
        var intraCnt = 0L
        var edgeDiagDone = false
        // 纯诊断：包内跳变（含位置分布）、写入速率与写耗时、包长分布
        var jumps = 0L
        var jumpHead = 0L
        var jumpMid = 0L
        var jumpTail = 0L
        var writtenBytes = 0L
        var maxWriteMs = 0L
        var sizeMin = 1 shl 20
        var sizeMax = 0
        var sizeOdd = 0L
        var emptyPolls = 0L
        var queuedBytes = 0L
        var pulses = 0L
        var pulseMax = 0L
        var arrivalSpikes = 0L
        var lastFeedNanos = 0L
        var sumSq = 0L
        var zc = 0L
        var sigCnt = 0L
        // 坏包（随机字节）筛查：命中就静音占位，并让下一包淡入
        var badPackets = 0L
        var fadeNext = false
    }

    private val lanes = HashMap<Int, Lane>()

    // 一次性抓取：把开始播放后的头 4 秒媒体 PCM 存成 WAV。排查期用，默认关，不往「下载」写文件。
    private val CAPTURE_ON = false
    private var capture: java.io.ByteArrayOutputStream? = null
    private var captureRate = 0
    private var captureCh = 0
    private var captureDone = false
    private val captureLimit = 4

    /** ADTS/AAC 解码器（按通道各一份），发送端换编码时用。 */
    private class Aac(val kind: Int) {
        var codec: android.media.MediaCodec? = null
        var rate = 0
        var channels = 0
    }

    private val aacs = HashMap<Int, Aac>()

    /** 音频焦点：Android 14+ 后台播媒体不申请会被静音。 */
    private var focusRequest: android.media.AudioFocusRequest? = null

    @Volatile private var enabled = false

    /** 被主动停止过（会话结束/关开关）后，不再被“每包自愈”重新拉起。 */
    @Volatile private var halted = false

    fun isEnabled(): Boolean = enabled

    /** 供每包自愈用：只有没被主动停掉时才补启动。 */
    fun trySelfStart(): Boolean {
        if (halted) return false
        enabled = true
        return true
    }

    fun start() {
        enabled = true
        halted = false
    }

    fun stop() {
        enabled = false
        halted = true
        val copy: List<Lane> = synchronized(lanes) {
            lanes.values.toList().also { lanes.clear() }
        }
        copy.forEach { lane ->
            lane.running = false
            lane.track?.let { runCatching { it.pause() } }
            lane.thread?.interrupt()
            lane.thread = null
            lane.queue.clear()
            lane.track?.let { runCatching { it.flush(); it.release() } }
            lane.track = null
        }
        synchronized(aacs) {
            aacs.values.forEach { runCatching { it.codec?.stop(); it.codec?.release() } }
            aacs.clear()
        }
        abandonFocus()
    }

    /** kind: 0 = 媒体音，1 = TTS 播报；规格由调用方按 CarLife 的格式包给出。 */
    fun feed(kind: Int, pcm: ByteArray, sampleRate: Int, channelCount: Int, ts: Long = 0) {
        if (!enabled || pcm.size < 2) return
        // 发送端改用 AAC/ADTS 时不能按 PCM 硬播（否则满耳噪声），先解码成 PCM 再进轨道。
        if (isAdts(pcm) && decodeAac(kind, pcm)) return
        playPcm(kind, pcm, sampleRate, channelCount, fromAac = false)
    }

    private fun playPcm(kind: Int, pcm: ByteArray, sampleRate: Int, channelCount: Int, fromAac: Boolean) {
        val frameBytes = maxOf(1, channelCount) * 2
        val usable = pcm.size - pcm.size % frameBytes
        if (usable <= 0) return
        val frame = if (usable == pcm.size) pcm else pcm.copyOf(usable)
        val lane = synchronized(lanes) {
            val existing = lanes[kind]
            if (existing != null && existing.sampleRate != sampleRate || existing != null && existing.channelCount != channelCount) {
                existing.running = false
                existing.thread?.interrupt()
                existing.queue.clear()
                existing.track?.let { runCatching { it.flush(); it.release() } }
                lanes.remove(kind)
            }
            lanes.getOrPut(kind) {
                Lane(sampleRate, channelCount).also { startLane(it, kind) }
            }
        }
        if (lane.fed == 0L) {
            log("音频首包：" + (if (kind == 0) "媒体" else "TTS") + " " + lane.sampleRate + "Hz/" +
                lane.channelCount + "ch · " + pcm.size + " 字节")
        }
        // 音频纯直通：不用时间戳推断“洞”（实测间隔 1~65 抖动，任何阈值都会伪造洞）。
        // 只在波形端点跳得接近满量程时给这一包开头 1ms 淡入：不改时长、不补静音、不加延迟。
        if (SMOOTH_ON && lane.fed > 0 &&
            kotlin.math.abs(firstSampleOf(frame, lane.channelCount) - lane.prevLastL) > SEAM_JUMP) {
            fadeIn(frame, lane, SEAM_MS)
            lane.smooths++
        }
        // 坏包筛查：有些包是明文却被 AES 解过，解出来是均匀随机字节，按 PCM 播就是 23ms 满量程噪声。
        // 特征：平均相邻差近 1 万（正常音乐约 1800）、峰值顶满、左右声道几乎不相关。
        val bad = !fromAac && lane.fed > 0 &&
            (isNoisePacket(frame, lane.channelCount) || (kind == 0 && frame.size != 4096))
        val play: ByteArray = if (bad) {
            lane.badPackets++
            if (lane.badPackets == 1L) log("音频坏包：开始静音（" + frame.size + " 字节，后续只计数）")
            lane.fadeNext = true
            buildSilence(lane, frame.size, lane.prevLastL)
        } else {
            if (lane.fadeNext) {
                fadeIn(frame, lane, SEAM_MS)
                lane.fadeNext = false
            }
            frame
        }
        val now = System.nanoTime()
        if (lane.lastFeedNanos != 0L && (now - lane.lastFeedNanos) / 1_000_000L > 50) lane.arrivalSpikes++
        lane.lastFeedNanos = now
        lane.prevLastL = lastSampleOf(play, lane.channelCount)
        lane.fed++
        // 积压只计数，不再打日志。
        if (lane.queue.size > 200) lane.dropped++
        if (CAPTURE_ON && kind == 0 && !captureDone) {
            val sink = capture ?: java.io.ByteArrayOutputStream(800_000).also {
                capture = it
                captureRate = lane.sampleRate
                captureCh = lane.channelCount
            }
            sink.write(play)
            if (sink.size() >= captureRate * captureCh * 2 * captureLimit) {
                captureDone = true
                capture = null
                writeWav(sink.toByteArray(), captureRate, captureCh)
            }
        }
        lane.queuedBytes += play.size.toLong()
        lane.queue.offer(play)
    }

    /**
     * 判断一包是不是“随机字节噪声”：正常音乐平均相邻样本差约 1800，均匀随机字节约 1 万；
     * 峰值顶满量程（±32000 以上）；左右声道相关系数近乎 0（正常立体声约 0.7）。
     */
    private fun isNoisePacket(data: ByteArray, ch: Int): Boolean {
        val frameBytes = maxOf(1, ch) * 2
        if (data.size < frameBytes * 8) return false
        var prevL = 0
        var peak = 0
        var cnt = 0L
        var sumDiff = 0.0
        var sumL2 = 0.0
        var sumR2 = 0.0
        var sumLR = 0.0
        var i = 0
        while (i + frameBytes - 1 < data.size) {
            val l = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
            val r = if (ch == 2) ((data[i + 3].toInt() shl 8) or (data[i + 2].toInt() and 0xFF)).toShort().toInt() else l
            if (cnt > 0) sumDiff += kotlin.math.abs(l - prevL)
            peak = maxOf(peak, kotlin.math.abs(l))
            if (ch == 2) peak = maxOf(peak, kotlin.math.abs(r))
            sumL2 += l.toDouble() * l
            sumR2 += r.toDouble() * r
            sumLR += l.toDouble() * r
            prevL = l
            cnt++
            i += frameBytes
        }
        if (cnt < 8) return false
        val meanDiff = sumDiff / (cnt - 1).toDouble()
        val corr = if (sumL2 > 0 && sumR2 > 0) sumLR / Math.sqrt(sumL2 * sumR2) else 1.0
        return meanDiff > 7000.0 && peak >= 30000 && corr < 0.25
    }

    /** 坏包占位：等长静音，头部 3ms 从上一包末样本淡到 0，避免“噪声没了但换成一声闷响”。 */
    private fun buildSilence(lane: Lane, size: Int, from: Int): ByteArray {
        val out = ByteArray(size)
        val frameBytes = maxOf(1, lane.channelCount) * 2
        val fadeFrames = minOf(size / frameBytes, maxOf(1, lane.sampleRate * SEAM_MS / 1000))
        for (f in 0 until fadeFrames) {
            val v = (from * (1.0f - f.toFloat() / fadeFrames)).toInt()
            val base = f * frameBytes
            for (c in 0 until lane.channelCount) {
                out[base + c * 2] = (v and 0xFF).toByte()
                out[base + c * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    /** 头部从 0 升到原音量。 */    private fun fadeIn(data: ByteArray, lane: Lane, ms: Int) {
        val frameBytes = lane.channelCount * 2
        if (frameBytes <= 0 || data.size < frameBytes) return
        val framesAll = data.size / frameBytes
        val n = minOf(framesAll, maxOf(1, lane.sampleRate * ms / 1000))
        for (f in 0 until n) {
            val gain = f.toFloat() / n
            val base = f * frameBytes
            for (c in 0 until lane.channelCount) {
                scaleSample(data, base + c * 2, gain)
            }
        }
    }

    private fun scaleSample(data: ByteArray, i: Int, gain: Float) {
        if (i + 1 >= data.size || gain >= 1.0f) return
        val v = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
        val scaled = (v * gain).toInt()
        data[i] = (scaled and 0xFF).toByte()
        data[i + 1] = ((scaled shr 8) and 0xFF).toByte()
    }

    /** 把 PCM 写成标准 WAV，落到系统「下载」目录，日志里打出路径。 */
    private fun writeWav(pcm: ByteArray, rate: Int, ch: Int) {
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + pcm.size)
        header.put("WAVEfmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(ch.toShort())
        header.putInt(rate)
        header.putInt(rate * ch * 2)
        header.putShort((ch * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        val name = "carwithin-audio-" + System.currentTimeMillis() + ".wav"
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val uri = context.contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(header.array())
                        it.write(pcm)
                    }
                    log("音频样本已导出：下载/" + name)
                    return
                }
            }
            val dir = context.getExternalFilesDir(null)
            val file = java.io.File(dir, name)
            file.outputStream().use {
                it.write(header.array())
                it.write(pcm)
            }
            log("音频样本已导出：" + file.absolutePath)
        } catch (e: Exception) {
            log("音频样本导出失败：" + e.message)
        }
    }

    private fun firstSampleOf(data: ByteArray, ch: Int): Int {
        if (data.size < 2) return 0
        return ((data[1].toInt() shl 8) or (data[0].toInt() and 0xFF)).toShort().toInt()
    }

    /** 最后一帧左声道样本，用于同声道比较。 */
    private fun lastSampleOf(data: ByteArray, ch: Int): Int {
        val i = (data.size / (maxOf(1, ch) * 2) - 1) * maxOf(1, ch) * 2
        if (i < 0 || i + 1 >= data.size) return 0
        return ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
    }


    /** ADTS 头判定：12 位同步字 0xFFF + layer=0。 */
    private fun isAdts(data: ByteArray): Boolean =
        data.size > 7 && (data[0].toInt() and 0xFF) == 0xFF &&
            (data[1].toInt() and 0xF0) == 0xF0 && (data[1].toInt() and 0x06) == 0

    private fun adtsRate(data: ByteArray): Int {
        val index = (data[2].toInt() and 0x3C) shr 2
        return intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350,
        ).getOrElse(index) { 44100 }
    }

    private fun adtsChannels(data: ByteArray): Int {
        val channels = ((data[2].toInt() and 0x01) shl 2) or ((data[3].toInt() and 0xC0) shr 6)
        return channels.coerceIn(1, 2)
    }

    /** 从 ADTS 头拼 AudioSpecificConfig（csd-0）：profile + 采样率索引 + 声道。 */
    private fun aacConfig(data: ByteArray, rate: Int, channels: Int): ByteArray {
        val index = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350,
        ).indexOf(rate).takeIf { it >= 0 } ?: 4
        val profile = ((data[2].toInt() and 0xC0) shr 6) + 1
        val value = (profile shl 11) or (index shl 7) or (channels shl 3)
        return byteArrayOf(((value shr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
    }

    /** 解一包 ADTS；成功返回 true（音视频链路继续走 AAC 模式）。失败则退回不播。 */
    private fun decodeAac(kind: Int, data: ByteArray): Boolean {
        val rate = adtsRate(data)
        val channels = adtsChannels(data)
        val aac = synchronized(aacs) {
            val existing = aacs[kind]
            if (existing != null && existing.rate == rate && existing.channels == channels) return@synchronized existing
            existing?.codec?.let { runCatching { it.stop(); it.release() } }
            val fresh = Aac(kind).also { aacs[kind] = it }
            fresh.rate = rate
            fresh.channels = channels
            fresh
        }
        if (aac.codec == null) {
            val format = android.media.MediaFormat.createAudioFormat(
                android.media.MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(aacConfig(data, rate, channels)))
            }
            val codec = runCatching {
                android.media.MediaCodec.createDecoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)
            }.getOrNull()
            if (codec == null) {
                if (!aacFailedLogged) {
                    aacFailedLogged = true
                    log("音频：发送端用 AAC，但本机没有 AAC 解码器，已静音")
                }
                return true
            }
            if (runCatching { codec.configure(format, null, null, 0); codec.start() }.isFailure) {
                runCatching { codec.release() }
                if (!aacFailedLogged) {
                    aacFailedLogged = true
                    log("音频：AAC 解码器启动失败，已静音")
                }
                return true
            }
            aac.codec = codec
            log("音频：发送端用 AAC（" + rate + "Hz/" + channels + "ch），已启用解码")
        }
        val codec = aac.codec ?: return true
        val inputIndex = runCatching { codec.dequeueInputBuffer(5_000) }.getOrDefault(-1)
        if (inputIndex >= 0) {
            val input = codec.getInputBuffer(inputIndex) ?: return true
            input.clear()
            input.put(data, 0, data.size)
            codec.queueInputBuffer(inputIndex, 0, data.size, System.nanoTime() / 1000, 0)
        }
        val info = android.media.MediaCodec.BufferInfo()
        while (true) {
            val index = runCatching { codec.dequeueOutputBuffer(info, 0) }.getOrDefault(-1)
            if (index == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) return true
            if (index == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = codec.outputFormat
                aac.rate = out.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                aac.channels = out.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                continue
            }
            if (index < 0) return true
            val buffer = codec.getOutputBuffer(index)
            if (buffer != null && info.size > 0) {
                val pcm = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(pcm, 0, info.size)
                playPcm(kind, pcm, aac.rate, aac.channels, fromAac = true)
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    private var aacFailedLogged = false

    /** 申请媒体音频焦点；只做音量闪避，绝不 pause（暂停会让 write 阻塞、反压整条链路）。 */
    private fun requestFocus(attributes: AudioAttributes) {
        if (focusRequest != null) return
        val audio = runCatching { context.getSystemService(android.media.AudioManager::class.java) }.getOrNull() ?: return
        val request = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                val volume = when (change) {
                    android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 0.3f
                    android.media.AudioManager.AUDIOFOCUS_GAIN -> 1.0f
                    else -> null
                }
                if (volume != null) {
                    synchronized(lanes) { lanes.values.toList() }.forEach { lane ->
                        runCatching { lane.track?.setVolume(volume) }
                    }
                }
            }
            .build()
        val result = runCatching { audio.requestAudioFocus(request) }.getOrElse { -1 }
        focusRequest = request
        if (result != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            log("音频焦点被拒绝（" + result + "），后台可能被静音")
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        val audio = runCatching { context.getSystemService(android.media.AudioManager::class.java) }.getOrNull()
        audio?.let { runCatching { it.abandonAudioFocusRequest(request) } }
    }

    private fun buildTrack(lane: Lane, kind: Int): AudioTrack? {
        val mask = if (lane.channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = runCatching {
            AudioTrack.getMinBufferSize(lane.sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        }.getOrDefault(0)
        // 音频包是突发到达的，水位实测会在 0~230ms 之间跌，缓冲按 8 倍留余量（约 500ms 上限）
        val bufferSize = if (minBuffer > 0) minBuffer * 8 else lane.sampleRate / 2
        val contentType = if (kind == 0) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH
        return runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(contentType)
                        .apply {
                            // 发送端用 REMOTE_SUBMIX 抓本机声音，声明“不可被采集”把自己摘出去
                            if (android.os.Build.VERSION.SDK_INT >= 29)
                                setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        }
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(lane.sampleRate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
    }

    private fun isLocalDevice(device: android.media.AudioDeviceInfo?): Boolean =
        device != null && (device.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            device.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

    private fun describeDevice(device: android.media.AudioDeviceInfo?): String =
        if (device == null) "未定" else (device.productName?.toString() ?: "未知设备") + "(" + device.type + ")"

    private fun startLane(lane: Lane, kind: Int) {
        val track = buildTrack(lane, kind)
        if (track == null) {
            log("音频输出创建失败（" + lane.sampleRate + "Hz/" + lane.channelCount + "ch）")
            return
        }
        lane.track = track
        lane.running = true
        val audio = runCatching { context.getSystemService(android.media.AudioManager::class.java) }.getOrNull()
        val max = audio?.let { it.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) } ?: -1
        val volumeBefore = audio?.let { it.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) } ?: -1
        if (audio != null && max > 0 && volumeBefore <= 0) {
            val target = maxOf(1, (max * 0.6f).toInt())
            runCatching { audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0) }
            log("媒体音量原来是 0，已调到 " + target + "/" + max)
        }
        runCatching { track.setVolume(1.0f) }
        runCatching { track.play() }
        requestFocus(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(if (kind == 0) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH)
                .apply {
                    if (android.os.Build.VERSION.SDK_INT >= 29)
                        setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                }
                .build(),
        )
        val outputs = runCatching {
            audio?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)?.toList()
        }.getOrNull() ?: emptyList()
        val btDevice = outputs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val speakerDevice = outputs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        var route = runCatching { track.routedDevice }.getOrNull()
        if (!isLocalDevice(route)) {
            val target = btDevice ?: speakerDevice
            if (target != null) {
                runCatching { track.setPreferredDevice(target) }
                route = runCatching { track.routedDevice }.getOrNull()
            }
        }
        val volume = audio?.let { it.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) } ?: -1
        log(
            "音频输出就绪：" + (if (kind == 0) "媒体" else "播报") + " " + lane.sampleRate + "Hz/" +
                lane.channelCount + "ch · 路由 " + describeDevice(route) + " · 媒体音量 " + volume + "/" + max,
        )

        // 投屏期间 CarWith 会在系统层改音频路由，所以每秒复核一次：路由跑了就拉回来，拉不回来就重建轨道
        var live: AudioTrack = track
        var rebuilds = 0
        var rebuildLogs = 0
        var lastRouteText = describeDevice(route)
        var lastUnderrun = runCatching { track.underrunCount }.getOrDefault(0)
        fun rebuild(reason: String) {
            runCatching { live.pause() }
            runCatching { live.flush() }
            runCatching { live.release() }
            val fresh = buildTrack(lane, kind)
            if (fresh == null) {
                log("音频轨道重建失败（" + reason + "）")
                return
            }
            runCatching { fresh.setVolume(1.0f) }
            runCatching { fresh.play() }
            live = fresh
            lane.track = fresh
            var newRoute = runCatching { fresh.routedDevice }.getOrNull()
            if (!isLocalDevice(newRoute)) {
                val target = btDevice ?: speakerDevice
                if (target != null) {
                    runCatching { fresh.setPreferredDevice(target) }
                    newRoute = runCatching { fresh.routedDevice }.getOrNull()
                }
            }
            lastUnderrun = runCatching { fresh.underrunCount }.getOrDefault(0)
            rebuildLogs++
            if (rebuildLogs <= 3) log("音频轨道重建：路由 " + describeDevice(newRoute))
        }
        val thread = Thread ({
            var ticks = 0L
            // 抖动缓冲：上游是突发推流，直接“来一包写一包”会把播放端长期摆到零水位。
            // 先攒 150ms 再开写，之后靠阻塞写自然维持水位。
            val prebuffer = lane.sampleRate * lane.channelCount * 2 / 1000 * 250
            val gateStart = System.nanoTime()
            while (lane.running && lane.queuedBytes < prebuffer.toLong() &&
                (System.nanoTime() - gateStart) / 1_000_000L < 800) {
                Thread.sleep(5)
            }
            while (lane.running) {
                val chunk = lane.queue.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    lane.emptyPolls++
                    continue
                }
                lane.queuedBytes -= chunk.size.toLong()
                if (chunk.isEmpty()) continue
                // 和 MotoLife 一致：写之前检查一次播放状态，不在播放就重建再写
                if (runCatching { live.playState }.getOrDefault(0) != AudioTrack.PLAYSTATE_PLAYING) {
                    rebuild("播放状态 " + runCatching { live.playState }.getOrDefault(0))
                }
                var peak = 0
                var clip = 0
                var firstL = 0
                var lastL = 0
                var frames = 0
                var prevL = 0
                var prevL1 = 0
                var prevL2 = 0
                var prevZc = 0
                var intra = 0L
                var i = 0
                val frameBytes = maxOf(1, lane.channelCount) * 2
                // 统计必须按“同一声道”走：之前按字节步进 2 会把左声道和右声道拿来互相比，接缝/爆音全是假象
                while (i + frameBytes - 1 < chunk.size) {
                    val l = ((chunk[i + 1].toInt() shl 8) or (chunk[i].toInt() and 0xFF)).toShort().toInt()
                    val r = if (lane.channelCount == 2) {
                        ((chunk[i + 3].toInt() shl 8) or (chunk[i + 2].toInt() and 0xFF)).toShort().toInt()
                    } else {
                        l
                    }
                    if (frames == 0) firstL = l else intra += kotlin.math.abs(l - prevL)
                    val aL = if (l < 0) -l else l
                    val aR = if (r < 0) -r else r
                    if (aL > peak) peak = aL
                    if (aR > peak) peak = aR
                    if (aL >= 32000) clip++
                    if (aR >= 32000) clip++
                    lane.sumSq += l.toLong() * l + r.toLong() * r
                    if (l != 0 && prevZc != 0 && (l xor prevZc) < 0) lane.zc++
                    prevZc = l
                    if (frames >= 2) {
                        val d2 = l - 2 * prevL1 + prevL2
                        val a2 = if (d2 < 0) -d2 else d2
                        if (a2 > 20000) {
                            lane.pulses++
                            if (a2.toLong() > lane.pulseMax) lane.pulseMax = a2.toLong()
                        }
                    }
                    prevL2 = prevL1
                    prevL1 = l
                    lane.sigCnt += lane.channelCount.toLong()
                    frames++
                    lastL = l
                    prevL = l
                    i += frameBytes
                }
                // 包内跳变：同样按同声道比较，跨声道比较没有意义
                if (frames > 1 && chunk.size >= 100) {
                    val window = chunk.size
                    var j = frameBytes
                    var prev = ((chunk[1].toInt() shl 8) or (chunk[0].toInt() and 0xFF)).toShort().toInt()
                    while (j + 1 < window) {
                        val v = ((chunk[j + 1].toInt() shl 8) or (chunk[j].toInt() and 0xFF)).toShort().toInt()
                        if (kotlin.math.abs(v - prev) > 6000) {
                            lane.jumps++
                            val pos = j.toFloat() / window
                            when {
                                pos < 0.1f -> lane.jumpHead++
                                pos > 0.9f -> lane.jumpTail++
                                else -> lane.jumpMid++
                            }
                        }
                        prev = v
                        j += frameBytes
                    }
                    if (chunk.size < lane.sizeMin) lane.sizeMin = chunk.size
                    if (chunk.size > lane.sizeMax) lane.sizeMax = chunk.size
                    if (chunk.size != 4096) lane.sizeOdd++
                }
                if (chunk.size < 100) lane.smalls++
                if (peak == 0) lane.zeros++
                if (lane.samples > 0 && kotlin.math.abs(firstL - lane.lastSample) > 8000) lane.seams++
                lane.lastSample = lastL
                lane.samples += frames * lane.channelCount
                lane.clips += clip
                val writeStart = System.nanoTime()
                val written = runCatching { live.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING) }
                val writeMs = (System.nanoTime() - writeStart) / 1_000_000L
                if (writeMs > lane.maxWriteMs) lane.maxWriteMs = writeMs
                lane.writtenBytes += chunk.size
                if (written.isFailure || (written.getOrDefault(0) < 0)) {
                    if (lane.writeErrors++ == 0) log("音频写入失败：" + written.exceptionOrNull()?.message + " / " + written.getOrNull())
                }
                ticks++
                if (ticks % 43 == 0L) {
                    val now = runCatching { live.routedDevice }.getOrNull()
                    val nowText = describeDevice(now)
                    if (nowText != lastRouteText) {
                        log("音频路由变化： " + lastRouteText + " → " + nowText)
                        lastRouteText = nowText
                    }
                    val underrunAll = runCatching { live.underrunCount }.getOrDefault(0)
                    if (ticks % 860 == 0L) {
                        val rms = if (lane.sigCnt > 0) Math.sqrt(lane.sumSq.toDouble() / lane.sigCnt).toInt() else 0
                        val levelMs = lane.queuedBytes * 1000 / (lane.sampleRate * lane.channelCount * 2)
                        val kbPerSec = lane.writtenBytes / 20 / 1024
                        log("音频：包 " + ticks + " · 坏包 " + lane.badPackets + " · 水位 " + levelMs + "ms · RMS " + rms +
                            " · 削顶 " + (if (lane.samples > 0) lane.clips * 100 / lane.samples else 0) + "% · 欠载 " + underrunAll +
                            " · 写入 " + kbPerSec + "KB/s")
                        lane.zeros = 0
                        lane.smalls = 0
                        lane.seams = 0
                        lane.clips = 0
                        lane.samples = 0
                        lane.smooths = 0
                        lane.jumps = 0
                        lane.jumpHead = 0
                        lane.jumpMid = 0
                        lane.jumpTail = 0
                        lane.writtenBytes = 0
                        lane.maxWriteMs = 0
                        lane.sizeMin = 1 shl 20
                        lane.sizeMax = 0
                        lane.sizeOdd = 0
                        lane.sumSq = 0
                        lane.zc = 0
                        lane.sigCnt = 0
                        lane.emptyPolls = 0
                        lane.arrivalSpikes = 0
                        lane.pulses = 0
                        lane.pulseMax = 0
                    }
                    val underrun = underrunAll
                    if (underrun > lastUnderrun) {
                        log("音频欠载：累计 " + underrun + " 次（咔啦声来自播放端）")
                        lastUnderrun = underrun
                    }
                    if (!isLocalDevice(now)) {
                        val target = btDevice ?: speakerDevice
                        if (target != null) runCatching { live.setPreferredDevice(target) }
                        val retry = runCatching { live.routedDevice }.getOrNull()
                        if (!isLocalDevice(retry) && rebuilds < 3) {
                            rebuilds++
                            rebuild("路由被绑到 " + describeDevice(retry))
                            lastRouteText = describeDevice(runCatching { live.routedDevice }.getOrNull())
                        }
                    }
                }
            }
        }, if (kind == 0) "car-audio-media" else "car-audio-tts")
        thread.isDaemon = true
        lane.thread = thread
        thread.start()
    }
}
