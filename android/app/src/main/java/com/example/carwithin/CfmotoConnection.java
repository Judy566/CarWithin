package com.example.carwithin;

import android.net.ConnectivityManager;
import android.net.Network;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;

/**
 * 春风 CFMOTO 仪表（MotoPlay / PXC）会话，对应 iOS 的 PxcConnection。
 *
 * 拓扑与台铃/极核的 P2P 直连不同：手机先加入仪表热点，自己做服务端
 * 监听 10920（视频）/10921（媒体）/10922（控制），向仪表 10930 发一次探测帧，
 * 仪表回 {"status":true} 后反向回连；控制面完成通道选择、身份与 SN 校验，
 * 媒体面下发采集配置与开流，最后在 10920 上用 114 逐帧拉取裸 H.264。
 */
final class CfmotoConnection implements AutoCloseable {
    private final Context context;
    private final Inet4Address local;
    private final Inet4Address remote;
    private final StreamProfile profile;
    private final MirrorSession.Listener listener;
    private final List<Closeable> resources = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch identified = new CountDownLatch(1);
    private final CountDownLatch configured = new CountDownLatch(1);
    private final CountDownLatch mediaStarted = new CountDownLatch(1);
    private final CountDownLatch videoArrived = new CountDownLatch(1);
    /** 仪表 114 逐帧拉取请求：容量 1，多余的请求合并，真正的消费发生在 sendAvc 写帧之前。 */
    private final BlockingQueue<Integer> frameRequests = new ArrayBlockingQueue<>(1);
    private volatile int videoEpoch;
    /** 最近一次 114 拉取请求的时间：开流只丢“上一轮遗留”的旧请求，不丢刚到的这一个。 */
    private final java.util.concurrent.atomic.AtomicLong pullAt = new java.util.concurrent.atomic.AtomicLong();
    private volatile Socket video;
    private volatile boolean closed;
    private volatile IOException failure;
    private KeyPair keys;
    private String phoneId;
    private volatile int width;
    private volatile int height;
    private volatile int fps;
    private volatile int bitrate;
    /** 第二条控制连接上的心跳命令（协议里没有名字），只计数不打日志。 */
    private static final int CMD_HEARTBEAT_ALT = 0x70000001;
    private volatile long lastHeartbeatLog;
    /** 同一端口的“连接结束”只报一次：10922 上可能挂着两条控制连接，断开会各报一遍。 */
    private final Set<Integer> reportedClosures = ConcurrentHashMap.newKeySet();
    /** 待命模式：仪表自己退出投屏后只监听、不探测——那个 status:true 会把仪表重新拽回投屏页。 */
    private final boolean passive;
    /** 本次连接是第几次会话：连测两三次时，导出日志里能直接数出来。 */
    private static final java.util.concurrent.atomic.AtomicInteger SESSIONS = new java.util.concurrent.atomic.AtomicInteger();
    private final int sessionNo;
    private int framesSent;
    private long bytesSent;
    private int stallCount;
    private int keyFrames;
    private int peakFrameBytes;
    /** 开流（113）时刻：拉帧看门狗用它算“开流后多久没动静”。 */
    private final java.util.concurrent.atomic.AtomicLong videoStartedAt = new java.util.concurrent.atomic.AtomicLong();
    private volatile String instrument = "春风";
    /** 通知类控制命令与时间同步/查询一律回包（对齐参考实现，不再做成诊断开关）。 */
    private static final boolean replyNotify = true;
    private static final boolean replyTime = true;
    /** 每条控制连接各自的心跳状态，不再用全局布尔（第二条连接曾因此永不启动心跳）。 */
    /** 诊断用：会话起点、控制/媒体连接序号、心跳收发计数、拉帧来源、上次写帧时刻。 */
    private final long sessionStartAt = SystemClock.elapsedRealtime();
    private final AtomicInteger controlConnections = new AtomicInteger();
    private final AtomicInteger heartbeatIn = new AtomicInteger();
    /** 仪表断电看门狗：连续这么久收不到任何报文就判会话失败；0 = 关闭。 */
    private static volatile int idleStopSeconds = 0;
    /** 最近一次收到仪表报文的时间（elapsedRealtime），0 表示这次会话还没收到过。 */
    private final java.util.concurrent.atomic.AtomicLong inboundAt = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicInteger heartbeatOut = new AtomicInteger();
    private final AtomicInteger pullsFromVideo = new AtomicInteger();
    private final AtomicInteger pullsFromMedia = new AtomicInteger();
    private volatile long lastFrameAt;
    /** 车机热点对应的 Network；出站探测/回连的 socket 显式绑到它，进程默认网络仍可留给移动数据。 */
    private static volatile Network bindNetwork;
    /** 10920 是否还连着：仪表退出投屏页只会关这一条，控制链照旧，会话不能因此判死。 */
    private volatile boolean mediaOpen;
    /** 还活着的控制连接条数：全为 0 且长时间无报文，才允许兜底探测一次。 */
    private final AtomicInteger liveControls = new AtomicInteger();
    /** 媒体通道空闲的提示只打一次，恢复连接后重新放行。 */
    private volatile boolean mediaIdleLogged;
    /** 是否曾经出现过“仪表退出投屏页”（10920 断过一次）：之后的 10920 接入都算恢复。 */
    private volatile boolean mediaClosedOnce;
    /** 媒体通道每断一次就换代：看门狗靠它把“告警只打一次”的标记一起复位。 */
    private volatile long mediaEpochAt;
    /** 兜底探测只做一次：Wi-Fi 还在、但 60 秒一条控制连接都没有（多半是仪表自己重启了 PXC）。 */
    private volatile boolean escapeProbed;
    private volatile long lastMediaIdleLogAt;

    static void setBindNetwork(Network network) { bindNetwork = network; }

    static void setIdleStopSeconds(int seconds) { idleStopSeconds = Math.max(0, seconds); }

    CfmotoConnection(Context context, Inet4Address local, Inet4Address remote, StreamProfile profile,
                     MirrorSession.Listener listener) {
        this(context, local, remote, profile, listener, false);
    }

    CfmotoConnection(Context context, Inet4Address local, Inet4Address remote, StreamProfile profile,
                     MirrorSession.Listener listener, boolean passive) {
        this.passive = passive;
        this.context = context;
        this.local = local;
        this.remote = remote;
        this.profile = profile;
        this.listener = listener;
        this.sessionNo = SESSIONS.incrementAndGet();
        this.width = profile.width();
        this.height = profile.height();
        this.fps = profile.fps();
        this.bitrate = profile.bitrate();
    }

    int width() { return width; }
    int height() { return height; }
    int fps() { return fps; }
    int bitrate() { return bitrate; }

    void start() throws Exception {
        loadIdentity();
        for (int port : new int[]{CfmotoProtocol.PORT_CONTROL, CfmotoProtocol.PORT_MEDIA, CfmotoProtocol.PORT_VIDEO}) {
            ServerSocket server = track(new ServerSocket());
            server.setReuseAddress(true);
            try {
                // 绑通配地址：正常车机连本机热点 IP，同一台手机装 mock 仪表时 127.0.0.1 也要能进。
                server.bind(new InetSocketAddress(port));
            } catch (BindException e) {
                throw new IOException(instrument + " TCP " + port + " 被占用，请退出官方投屏 App 后重试", e);
            }
            threads.execute(() -> accept(server, port));
        }
        if (passive) {
            listener.log(instrument + " 会话#" + sessionNo + " 待命 · 监听 " + local.getHostAddress()
                    + ":10922/10921/10920，不主动请求，等仪表回投屏页自己接上");
            listener.stats(instrument + " 待命中 · 等仪表回投屏页");
            // 仪表回投屏页会自己发起控制/媒体连接；等到媒体配置（或会话被关）再往下走。
            // 不用探测，也不设 20 秒死线：待命可以很长，一旦超时（10 分钟）就交给上层收摊。
            long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
            while (!closed && failure == null && configured.getCount() != 0) {
                if (System.nanoTime() >= until) throw new IOException(instrument + " 待命 10 分钟没等到仪表回投屏页");
                Thread.sleep(50);
            }
            check();
            listener.log(instrument + " 待命中等到仪表回连，媒体协商完成 " + width + "×" + height + "@" + fps);
            watchStall();
            listener.stats(instrument + " 已连接 · " + width + "×" + height + " · 等待逐帧拉流");
            return;
        }
        listener.log(instrument + " 会话#" + sessionNo + " 开始 · TCP 已监听 " + local.getHostAddress()
                + ":10922/10921/10920 · 探测 " + remote.getHostAddress() + ":10930");
        listener.stats(instrument + " Wi-Fi 已连接 · 正在探测仪表");
        // 10930 探测在很多仪表上根本没开端口（ECONNREFUSED）。七条通道此时已经可能连上了，
        // 所以探测失败只记日志，不判会话失败；真没数据进来由下面 20 秒的媒体协商超时兜底。
        try {
            probe();
        } catch (IOException probeError) {
            listener.log(instrument + " 探测仪表未通过（" + probeError.getMessage() + "），通道已连通则继续");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!closed && failure == null
                && (identified.getCount() != 0 || configured.getCount() != 0
                || mediaStarted.getCount() != 0 || videoArrived.getCount() != 0)) {
            if (System.nanoTime() >= deadline) {
                // 四个协商标记里只要有一个没置位就超时；但此时数据可能已经在流（音频/视频/心跳都在动），
                // 这种情况不该杀会话——杀了就等于每 20 秒重连一次，音频流每次重启都会在接缝处咔一声。
                boolean alive = lastFrameAt > 0 || pullsFromMedia.get() > 0 || pullsFromVideo.get() > 0
                        || heartbeatIn.get() > 0;
                listener.log(instrument + " 协商标记超时：identified=" + (identified.getCount() == 0)
                        + " configured=" + (configured.getCount() == 0)
                        + " media=" + (mediaStarted.getCount() == 0)
                        + " video=" + (videoArrived.getCount() == 0)
                        + (alive ? " · 已有数据在流，继续" : " · 无数据"));
                // 绝不因为协商标记没置位而杀会话：实测这套仪表根本不会发这些报文，
                // 杀会话等于每 20 秒把投屏和音频整套重启一次。
                if (!alive)
                    listener.log(instrument + " 仪表侧没有任何报文，会话继续挂着，等仪表连上");
                break;
            }
            Thread.sleep(50);
        }
        check();
        listener.log(instrument + " 媒体协商完成，" + width + "×" + height + "@" + fps + "，等待仪表逐帧请求");
        watchIdle();
        watchStall();
        watchControls();
        watchEscapeProbe();
        listener.stats(instrument + " 已连接 · " + width + "×" + height + " · 等待逐帧拉流");
    }

    /**
     * 会话结束只认“Wi-Fi 真没了”这种硬事实（由上层在热点断开时关掉本会话）。
     * 但还有一种死锁：Wi-Fi 一直在，仪表自己重启了 PXC，它只会等探测、不会主动回连。
     * 兜底：Wi-Fi 在、60 秒一条控制连接都没有、也没有任何报文，才探测一次，失败不再重试。
     */
    private void watchEscapeProbe() {
        threads.execute(() -> {
            while (!closed && failure == null) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed || failure != null) return;
                if (escapeProbed || liveControls.get() > 0) continue;
                long now = SystemClock.elapsedRealtime();
                if (now - sessionStartAt < 60_000L) continue;
                long inbound = inboundAt.get();
                if (inbound > 0 && now - inbound < 60_000L) continue;
                escapeProbed = true;
                listener.log(instrument + " Wi-Fi 还在但 60 秒没有任何控制连接：兜底探测一次，不循环" + clock());
                try {
                    probe();
                } catch (IOException error) {
                    listener.log(instrument + " 兜底探测未通过（" + error.getMessage() + "），继续监听，不再重试");
                }
            }
        });
    }

    /**
     * 仪表断电看门狗：熄火后仪表不会再发任何报文，但 TCP 不会收到 RST（不是优雅关闭），
     * 连接会一直挂着 ESTABLISHED，上层就一直以为还在投屏。
     * 判据只有一条——“全静默”：心跳、114 拉帧、控制/媒体报文任意一种都算活着，全都停了才算断电。
     * 从没收到过报文的会话也不能无限挂着（那是重连到一台已经关机的仪表），45 秒后同样判死。
     */
    private void watchIdle() {
        if (idleStopSeconds <= 0) return;
        threads.execute(() -> {
            long armed = SystemClock.elapsedRealtime();
            while (!closed && failure == null) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed || failure != null) return;
                long last = inboundAt.get();
                long now = SystemClock.elapsedRealtime();
                if (last == 0) {
                    // 这条会话一条报文都没收到：多半是熄火后又自动重连到了已断电的仪表。
                    if (now - armed >= 45_000L) {
                        fail(new IOException(instrument + " 45 秒没有收到任何报文，仪表可能已断电或未进「手机互联」页，已停止投屏"));
                        return;
                    }
                    continue;
                }
                long idle = now - last;
                // 仪表退出投屏页后可能连心跳一起停（10920 已断），这时不能按原来的 15 秒杀会话：
                // 它随时可能按 SET 回来，杀掉就要整套重启。放宽到 3 倍，仍能兜住真断电。
                long limit = (mediaOpen ? idleStopSeconds : Math.max(idleStopSeconds * 3, 45)) * 1000L;
                if (idle > limit) {
                    fail(new IOException(instrument + " 已 " + (idle / 1000) + " 秒没有任何报文，判定仪表已断电，已停止投屏"));
                    return;
                }
            }
        });
    }

    /**
     * 拉帧看门狗：只告警，不杀会话。
     * 实测这台面板会自己暂停拉帧几十秒（切页面、刷仪表自己的 UI），但控制心跳照旧每 2 秒一次；
     * 这种时候断会话要连 CarLife 一起重起，恢复要 19 秒，代价远大于等待。
     * 只有“心跳也停”才算断电，由上面的 watchIdle 负责。
     */
    private void watchStall() {
        threads.execute(() -> {
            boolean warnedNoPull = false;
            boolean warnedNoSource = false;
            long lastPauseLogAt = 0;
            long epoch = mediaEpochAt;
            while (!closed && failure == null) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed || failure != null) return;
                long started = videoStartedAt.get();
                if (started == 0) continue;
                long now = SystemClock.elapsedRealtime();
                if (epoch != mediaEpochAt) {
                    // 媒体通道断过一次又接回来：上一轮的告警标记作废，重新按新基准算。
                    epoch = mediaEpochAt;
                    warnedNoPull = false;
                    warnedNoSource = false;
                }
                long sincePull = now - Math.max(pullAt.get(), started);
                int pulls = pullsFromVideo.get() + pullsFromMedia.get();
                if (pulls > 0) {
                    if (sincePull >= 10_000L && now - lastPauseLogAt >= 30_000L) {
                        lastPauseLogAt = now;
                        listener.log(instrument + " 仪表暂停拉帧 " + (sincePull / 1000)
                                + " 秒（控制心跳仍在，继续等待，不重连）");
                    }
                    if (!warnedNoSource && lastFrameAt > 0 && now - lastFrameAt >= 12_000L) {
                        warnedNoSource = true;
                        listener.log(instrument + " 仪表持续拉帧但 12 秒没有新画面：源端未出流，请检查手机车联是否进入 CarLife 会话");
                    }
                } else if (!warnedNoPull && now - started >= 5000L) {
                    warnedNoPull = true;
                    listener.log(instrument + " 开流 5 秒未收到 114 拉帧：画布 " + width + "×" + height + " 可能不被这台面板接受");
                }
            }
        });
    }

    /**
     * 控制链（10921/10922）全断、画面却还在送：以前首页一直显示“投屏中”，看不出控制链已经没了。
     * 这里把状态降级成“画面在 · 控制链已断开”，等新控制连接进来再恢复。
     */
    private void watchControls() {
        threads.execute(() -> {
            boolean lost = false;
            while (!closed && failure == null) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed || failure != null) return;
                int controls = liveControls.get();
                if (controls == 0 && mediaOpen) {
                    if (!lost) {
                        lost = true;
                        listener.log(instrument + " 控制链已断开（10921/10922 全无连接），画面仍在发送，收到新连接即恢复" + clock());
                        listener.stats(instrument + " 画面在 · 控制链已断开");
                    }
                } else if (controls > 0 && lost) {
                    lost = false;
                    listener.log(instrument + " 控制链已恢复（" + controls + " 条）" + clock());
                    listener.stats(instrument + " 已连接 · " + width + "×" + height + " · 等待逐帧拉流");
                }
            }
        });
    }

    private <T extends Closeable> T track(T resource) throws IOException {
        resources.add(resource);
        if (closed) {
            resource.close();
            throw new IOException(instrument + " 会话已停止");
        }
        return resource;
    }

    private void loadIdentity() throws Exception {
        synchronized (CfmotoConnection.class) {
            SharedPreferences prefs = context.getSharedPreferences("tailing_identity", Context.MODE_PRIVATE);
            String pub = prefs.getString("public", null), priv = prefs.getString("private", null);
            if (pub != null && priv != null) {
                KeyFactory factory = KeyFactory.getInstance("RSA");
                keys = new KeyPair(
                        factory.generatePublic(new X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                        factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP))));
            } else {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                keys = generator.generateKeyPair();
            }
            phoneId = prefs.getString("phone_id", null);
            if (phoneId == null) phoneId = UUID.randomUUID().toString();
            SharedPreferences.Editor editor = prefs.edit()
                    .putString("public", Base64.encodeToString(keys.getPublic().getEncoded(), Base64.NO_WRAP))
                    .putString("private", Base64.encodeToString(keys.getPrivate().getEncoded(), Base64.NO_WRAP))
                    .putString("phone_id", phoneId);
            if (!editor.commit()) throw new IOException("无法保存" + instrument + "本机身份");
        }
    }

    private void probe() throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            Socket socket = new Socket();
            resources.add(socket);
            try {
                boolean loopback = remote.isLoopbackAddress();
                if (loopback) {
                    // 本机回环不进 Wi-Fi 网卡：既不能绑网卡地址，也不能绑到某个 Network，
                    // 进程一旦被 bindProcessToNetwork 钉在 Wi-Fi 上，连 127.0.0.1 会直接报不可达。
                    ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
                    Network pinned = manager == null ? null : manager.getBoundNetworkForProcess();
                    if (manager != null && pinned != null) manager.bindProcessToNetwork(null);
                    try {
                        socket.connect(new InetSocketAddress(remote, CfmotoProtocol.PORT_PROBE), 3000);
                    } finally {
                        if (manager != null && pinned != null) manager.bindProcessToNetwork(pinned);
                    }
                } else {
                    Network net = bindNetwork;
                    if (net != null) {
                        try { net.bindSocket(socket); }
                        catch (Exception ignored) { }
                    }
                    socket.bind(new InetSocketAddress(local, 0));
                    socket.connect(new InetSocketAddress(remote, CfmotoProtocol.PORT_PROBE), 3000);
                }
                socket.setSoTimeout(4000);
                String body = new JSONObject().put("phoneType", "Android")
                        .put("packageName", context.getPackageName()).toString();
                OutputStream out = socket.getOutputStream();
                out.write(TailingProtocol.message(CfmotoProtocol.CMD_PROBE, body));
                out.flush();
                CfmotoProtocol.Control reply = CfmotoProtocol.readControl(socket.getInputStream());
                String text = new String(reply.payload(), StandardCharsets.UTF_8);
                listener.log(instrument + " 探测#" + attempt + " ← 0x"
                        + Integer.toHexString(reply.command()) + " " + text);
                boolean accepted = reply.command() == CfmotoProtocol.CMD_PROBE_ACK
                        && new JSONObject(text.isEmpty() ? "{}" : text).optBoolean("status");
                if (!accepted) throw new IOException("仪表拒绝了投屏探测：" + text);
                listener.log(instrument + " 仪表同意投屏，正在等它回连 10922/10921/10920");
                return;
            } catch (Exception e) {
                last = e instanceof IOException ? (IOException) e : new IOException(e);
                // 探测失败不再逐次打日志：PXC 上 10930 本来就不开，四次失败是常态，最后由调用方汇总一行
                if (attempt < 4) {
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
        throw last != null ? last : new IOException("探测" + instrument + "仪表失败");
    }

    private void accept(ServerSocket server, int port) {
        try {
            while (!closed) {
                Socket socket = track(server.accept());
                String peer = socket.getInetAddress().getHostAddress();
                listener.log(instrument + " ★ 仪表回连 TCP" + port + "（来自 " + peer
                        + (peer.equals(remote.getHostAddress()) ? "" : "，与填写的仪表地址不同") + "）");
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(0);
                Network net = bindNetwork;
                if (net != null && !socket.getInetAddress().isLoopbackAddress()) {
                    // 入站连接也尽量钉在车机热点上，避免默认网络切走时回包走错网卡（失败不影响会话）。
                    try { net.bindSocket(socket); } catch (Exception ignored) { }
                }
                if (port == CfmotoProtocol.PORT_VIDEO) {
                    Socket previous = video;
                    if (previous != null && !previous.isClosed()) {
                        socket.close();
                        continue;
                    }
                    boolean resumed = mediaClosedOnce;
                    video = socket;
                    mediaOpen = true;
                    mediaIdleLogged = false;
                    // 旧一轮的拉帧请求已经作废，留着会让第一帧写给一个不存在的 114。
                    frameRequests.clear();
                    videoArrived.countDown();
                    if (resumed) {
                        videoEpoch++;
                        listener.log(instrument + " ★ 仪表回到投屏页，媒体流重连（10920）" + clock());
                        listener.stats(instrument + " 车机已回到投屏页 · 恢复送帧");
                        // videoEpoch 变化会让 MirrorSession 立刻补一个关键帧请求，旧 IDR 不再复用。
                    } else {
                        // 这一句是“车机真的连上了”的硬证据：首页据此把“等车机出画面”切回“投屏中”。
                        listener.stats(instrument + " 车机已连上 · 正在协商画面");
                    }
                }
                threads.execute(() -> handle(socket, port));
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void handle(Socket socket, int port) {
        int index = port == CfmotoProtocol.PORT_CONTROL ? controlConnections.incrementAndGet() : 0;
        if (port == CfmotoProtocol.PORT_CONTROL) liveControls.incrementAndGet();
        try {
            if (port == CfmotoProtocol.PORT_CONTROL) {
                listener.log(instrument + " ★ 控制连接#" + index + " 接入 " + clock());
                boolean pulsing = false;
                while (!closed) {
                    CfmotoProtocol.Control request = CfmotoProtocol.readControl(socket.getInputStream());
                    inboundAt.set(android.os.SystemClock.elapsedRealtime());
                    int cmd = request.command();
                    // 心跳每 2 秒一条、还分两条连接，逐条打会让日志全是这两行，改成每分钟一句汇总。
                    if (cmd != CfmotoProtocol.CMD_HEARTBEAT && cmd != CMD_HEARTBEAT_ALT)
                        listener.log(instrument + " 控制连接#" + index + " ← 0x" + String.format("%08x", cmd)
                                + "（" + request.payload().length + " 字节）" + clock());
                    control(socket, request);
                    if ((request.command() == CfmotoProtocol.CMD_CHANNEL_CONTROL
                            || request.command() == CfmotoProtocol.CMD_CHANNEL_DATA) && !pulsing) {
                        // 每条控制连接各自起心跳：仪表为每条连接单独计 9 秒反向读超时。
                        pulsing = true;
                        startHeartbeat(socket, index);
                    }
                }
            } else {
                InputStream in = socket.getInputStream();
                while (!closed) {
                    media(socket, port, TailingProtocol.readAuxiliary(in));
                    inboundAt.set(android.os.SystemClock.elapsedRealtime());
                }
            }
        } catch (Exception e) {
            // 控制/媒体通道断开只是这一条连接结束，仪表会自己重连；
            // 视频通道断开也**不算会话失败**——那是仪表退出了投屏页，控制链还活着，等它回来自动接上。
            String text = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            if (port == CfmotoProtocol.PORT_VIDEO) {
                mediaGone(socket, text);
            } else if (reportedClosures.add(port)) {
                listener.log(instrument + " TCP" + port + " 连接结束：" + text + clock()
                        + "（心跳累计 " + heartbeatIn.get() + " 次）");
            }
        } finally {
            if (port == CfmotoProtocol.PORT_CONTROL) liveControls.decrementAndGet();
        }
    }

    /**
     * 10920 断开 = 仪表退出了投屏页（返回键/切页面/SET 前），不是车机没了。
     * 这里只停画面：编码器、预览、CarLife、10921/10922 心跳全部保留，等仪表自己重新连 10920。
     */
    private void mediaGone(Socket socket, String reason) {
        // 超级容错：这条旧连接被新连接顶替时，别把新连接的状态清掉。
        if (socket != video) return;
        video = null;
        mediaOpen = false;
        mediaClosedOnce = true;
        frameRequests.clear();
        // 看门狗的基准必须跟着媒体一起复位：以前只清了排队请求，pullAt/lastFrameAt 还是上一轮的旧值，
        // 仪表回投屏页之后会被判成“暂停拉帧 10 秒”“持续拉帧但 12 秒没有新画面”，纯属误报。
        videoStartedAt.set(0);
        pullAt.set(0);
        lastFrameAt = 0;
        mediaEpochAt = SystemClock.elapsedRealtime();
        long now = SystemClock.elapsedRealtime();
        // 异常类原因（尺寸变化、IO 报错）不能被“退出投屏页”那 5 秒节流吃掉，
        // 之前媒体流静默死掉、日志里一行都没有，就是这么丢的。
        boolean abnormal = reason != null && (reason.contains("Exception") || reason.contains("Illegal")
                || reason.contains("IOException") || reason.contains("变化"));
        if (abnormal || now - lastMediaIdleLogAt >= 5000L) {
            lastMediaIdleLogAt = now;
            listener.log(instrument + (abnormal ? " 媒体流异常断开（" : " 仪表退出投屏页：媒体流断开（") + reason
                    + "）· 控制链保持（10921/10922 与心跳仍在），CarLife 与预览继续跑，不探测、不重开，等它回投屏页");
        }
        listener.stats(instrument + " 仪表已退出投屏 · 控制链保持");
    }

    private String clock() { return " [" + (SystemClock.elapsedRealtime() - sessionStartAt) + "ms]"; }

    private void control(Socket socket, CfmotoProtocol.Control request) throws Exception {
        int command = request.command();
        String text = new String(request.payload(), StandardCharsets.UTF_8);
        switch (command) {
            case CfmotoProtocol.CMD_CHANNEL_CONTROL:
            case CfmotoProtocol.CMD_CHANNEL_DATA:
                listener.log(instrument + " ★ 选通 0x" + String.format("%08x", command)
                        + " → 回 0x" + String.format("%08x", command + 1) + clock());
                reply(socket, command, request.identifier(), new byte[0]);
                break;
            case CfmotoProtocol.CMD_HEARTBEAT:
                noteHeartbeat();
                reply(socket, command, request.identifier(), new byte[0]);
                break;
            case CfmotoProtocol.CMD_QUERY_SPEED:
                // 和 iOS 实现保持一致：只回空包，不编造带宽数字。
                listener.log(instrument + " 仪表查询链路速度：" + text + " → 回空包");
                reply(socket, command, request.identifier(), new byte[0]);
                break;
            case CfmotoProtocol.CMD_CLIENT_INFO:
                clientInfo(socket, request, text);
                break;
            case CfmotoProtocol.CMD_CHECK_SN:
                checkSerialNumber(socket, request, text);
                break;
            default:
                if (command == CfmotoProtocol.CMD_LOG_REPORT || command == CfmotoProtocol.CMD_OTA_FTP_INFO
                        || command == CfmotoProtocol.CMD_MEDIA_FEATURE || command == CfmotoProtocol.CMD_SOCK_SERVER_INFO) {
                    // 部分固件等这类通知的回包，不回会让链路停滞；默认关，诊断页可开。
                    if (replyNotify) {
                        listener.log(instrument + " 控制通道通知 0x" + Integer.toHexString(command)
                                + " → 回空包（诊断开关已开）");
                        reply(socket, command, request.identifier(), new byte[0]);
                    } else {
                        listener.log(instrument + " 控制通道通知 0x" + Integer.toHexString(command)
                                + "（" + request.payload().length + " 字节，默认不回包）");
                    }
                    break;
                }
                if (command == CfmotoProtocol.CMD_TIME_SYNC || command == CfmotoProtocol.CMD_QUERY_TIME) {
                    if (replyTime) {
                        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + "000000";
                        listener.log(instrument + " 仪表时间同步/查询 0x" + String.format("%08x", command)
                                + " → 回 " + now + clock());
                        reply(socket, command, request.identifier(), now.getBytes(StandardCharsets.US_ASCII));
                    } else {
                        listener.log(instrument + " 仪表查询时间（默认不回包）");
                    }
                    break;
                }
                // 0x70000001 是第二条控制连接的心跳，只计数、不回包，也不逐条打日志。
                if (command == CMD_HEARTBEAT_ALT) {
                    noteHeartbeat();
                    break;
                }
                // 其余不认识的命令只记日志，不回包（乱回会让仪表判定协议违规）。
                listener.log(instrument + " 控制通道未命名命令 0x" + Integer.toHexString(command)
                        + "（" + request.payload().length + " 字节）载荷预览=" + preview(request.payload()));
                break;
        }
    }

    /** 心跳计数并按分钟汇总输出：60 秒内只打一行，避免每 2 秒刷两行。 */
    private void noteHeartbeat() {
        int count = heartbeatIn.incrementAndGet();
        long now = SystemClock.elapsedRealtime();
        if (now - lastHeartbeatLog >= 60_000L) {
            lastHeartbeatLog = now;
            listener.log(instrument + " 心跳正常 · 累计 " + count + " 次" + clock());
        }
    }

    /** 控制通道每 2 秒主动发一条 0x70000000 心跳，持续到会话结束或连接断开。 */
    private void startHeartbeat(Socket socket, int index) {
        listener.log(instrument + " 控制连接#" + index + " 开始每 2 秒主动心跳" + clock());
        threads.execute(() -> {
            try {
                while (!closed && !socket.isClosed()) {
                    Thread.sleep(2000);
                    if (closed || socket.isClosed()) return;
                    write(socket, CfmotoProtocol.control(CfmotoProtocol.CMD_HEARTBEAT, 0, new byte[0]));
                    heartbeatOut.incrementAndGet();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                listener.log(instrument + " 主动心跳停止：" + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            }
        });
    }

    private void clientInfo(Socket socket, CfmotoProtocol.Control request, String text) throws Exception {
        JSONObject info = new JSONObject(text);
        String name = info.optString("HUName", info.optString("huName", "-"));
        String huid = info.optString("HUID", info.optString("huid", ""));
        // 仪表这包有 1400+ 字节、四五十个字段，全打出来会淹掉真正的关键节点，只留必要的几个。
        listener.log(instrument + " ★ 仪表身份：HUID=" + huid + " · 名=" + name
                + " · pxc=" + info.optString("pxcVersion", "-")
                + " · 反向超时=" + info.optString("socketTimeoutPeriodWifi", "-") + "s"
                + " · 触摸=" + info.optString("supportMirrorOverlayTouch", "-")
                + " · HID=" + info.optString("supportHID", "-")
                + " · 通道=" + info.optString("channel", "-") + clock());
        if (huid.isEmpty()) throw new IOException("仪表自报身份缺少 HUID");
        if (!name.startsWith("CFMOTO")) listener.log(instrument + " 仪表名与预期不同：" + name + "（继续握手）");
        instrument = name;
        JSONObject reply = new JSONObject()
                .put("pxcVersion", "1.0.2")
                .put("phoneUUID", phoneId)
                .put("phoneBrand", Build.BRAND)
                .put("phoneModel", Build.MODEL)
                .put("phoneOsVersion", Build.VERSION.RELEASE)
                .put("phoneOs", "Android")
                .put("package", context.getPackageName())
                .put("versionCode", BuildConfig.VERSION_CODE)
                .put("token", 0)
                .put("pubkey", Base64.encodeToString(keys.getPublic().getEncoded(), Base64.NO_WRAP))
                .put("encryptedHUID", Base64.encodeToString(sign(huid), Base64.NO_WRAP))
                .put("bluetoothName", "CarWithin")
                // 上游 iOS 原版就是布尔型；仪表按强类型 schema 解析，数字可能让整包反序列化失败。
                .put("supportH264IFrame", true)
                .put("supportFunction", 0)
                .put("supportSyncCorrectTime", false)
                // 仪表把它 ×1000 当作反向通道读超时；不填会退回 9 秒，导致会话十来秒就被判死。
                .put("socketTimeoutPeriodWifi", 15)
                .put("appVersionFingerPrint", "carwithin");
        String outbound = reply.toString();
        reply(socket, request.command(), request.identifier(), outbound.getBytes(StandardCharsets.UTF_8));
        identified.countDown();
        listener.log(instrument + " 本机已回身份：H264=" + reply.opt("supportH264IFrame")
                + " · 反向超时=" + reply.opt("socketTimeoutPeriodWifi") + "s"
                + " · 签名=" + Base64.decode(reply.getString("encryptedHUID"), Base64.NO_WRAP).length + "字节"
                + " · 回包 " + outbound.length() + " 字" + clock());
    }

    private void checkSerialNumber(Socket socket, CfmotoProtocol.Control request, String text) throws Exception {
        JSONObject object = new JSONObject(text.isEmpty() ? "{}" : text);
        String sn = object.optString("sn", "");
        listener.log(instrument + " SN 校验：" + text);
        reply(socket, request.command(), request.identifier(), new byte[0]);
        JSONObject result = new JSONObject().put("isOk", true).put("errCode", 0)
                .put("errMsg", "").put("id", sn).put("client_set", "easy_conn");
        write(socket, CfmotoProtocol.control(CfmotoProtocol.CMD_SN_RESULT, 0,
                result.toString().getBytes(StandardCharsets.UTF_8)));
        listener.log(instrument + " → SN 校验通过");
    }

    /** 载荷预览：尽量按文本截前 200 字符，否则给十六进制。 */
    private static String preview(byte[] payload) {
        if (payload == null || payload.length == 0) return "(空)";
        String text = new String(payload, StandardCharsets.UTF_8);
        boolean printable = text.chars().noneMatch(c -> c < 32 && c != '\n' && c != '\r' && c != '\t');
        if (printable) return text.length() > 200 ? text.substring(0, 200) + "…" : text;
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(payload.length, 64); i++) hex.append(String.format("%02x", payload[i]));
        return hex + (payload.length > 64 ? "…" : "");
    }

    private void reply(Socket socket, int command, int identifier, byte[] payload) throws IOException {
        // 与官方实现一致：控制帧第 4 个 int 恒为 0，不回显仪表的 identifier。
        write(socket, CfmotoProtocol.control(command + 1, 0, payload));
    }

    private static void write(Socket socket, byte[] packet) throws IOException {
        synchronized (socket) {
            OutputStream out = socket.getOutputStream();
            out.write(packet);
            out.flush();
        }
    }

    private void media(Socket socket, int port, TailingProtocol.Auxiliary request) throws Exception {
        switch (request.command()) {
            case CfmotoProtocol.MEDIA_CONFIG_CAPTURE: {
                byte[] body = request.payload();
                listener.log(instrument + " 媒体配置 command=16，长度=" + body.length + "，原始字节=" + hex(body, 64));
                CfmotoProtocol.Capture capture = CfmotoProtocol.parseCapture(body);
                {
                    // 「其它 PXC」手动画布：编码尺寸也按用户填的来，并把同一个尺寸回给仪表，
                    // 否则只改 CarLife 源分辨率，画面仍按仪表报的尺寸放，屏上会留黑边。
                    boolean autoProfile = profile.fps() == 0 && profile.bitrate() == 0;
                    boolean manual = autoProfile && profile.manualSize();
                    if (configured.getCount() != 0) {
                        if (manual) {
                            width = profile.width();
                            height = profile.height();
                            listener.log(instrument + " 手动画布生效：仪表报 " + capture.width() + "×"
                                    + capture.height() + " → 编码 " + width + "×" + height);
                        } else {
                            width = capture.width();
                            height = capture.height();
                            // 有的硬件编码器只接受 16 对齐的边长（联发科的 c2.mtk.avc.encoder 就是），
                            // 而春风面板会报 516 这种非 16 对齐的高度。本机吃不下时，直接把真实编码尺寸
                            // 报回仪表（528），让它按这个尺寸解码；不要在编码器那一层偷偷放大再拉伸画面。
                            if ((width % 16 != 0 || height % 16 != 0) && !MirrorSession.encoderSupports(width, height)) {
                                int alignedWidth = (width + 15) / 16 * 16;
                                int alignedHeight = (height + 15) / 16 * 16;
                                listener.log(instrument + " 本机编码器不支持 " + width + "×" + height
                                        + "（需 16 对齐），编码尺寸改为 " + alignedWidth + "×" + alignedHeight + " 并据此回 17");
                                width = alignedWidth;
                                height = alignedHeight;
                            }
                        }
                        // 先按当前编码尺寸算“自动值”：800 宽是 5 寸；宽 ≥1000 且高 ≤484 是
                        // 1024×480 的 6 寸窄屏，只给 25 帧；其余按面积×帧率估码率（0.30 bit/像素）。
                        int requested = Math.max(1, capture.fps());
                        int autoFps = width >= 1000 && height <= 484 ? Math.min(requested, 25) : requested;
                        autoFps = Math.max(15, Math.min(30, autoFps));
                        // 仪表只报尺寸和帧率、不报码率：按面积×帧率估一个（0.25 bit/像素），
                        // 比 0.30 略低，给 2.4G 车机热点留带宽余量。
                        long autoBitrate = StreamProfile.estimateBitrate(width, height, autoFps);
                        // 帧率只允许往下压，避免拉帧跟不上编码。
                        fps = profile.fps() > 0 ? Math.min(profile.fps(), autoFps) : autoFps;
                        fps = Math.max(15, Math.min(30, fps));
                        // 码率必须按最终编码尺寸和帧率再算一次：仪表报的 515 会被我们补成 516，
                        // 而且编码器是在这里之后才创建的，只有把值写回 bitrate，编码器才会真按它配。
                        bitrate = StreamProfile.estimateBitrate(width, height, fps);
                        listener.log(instrument + " 尺寸取仪表 帧率=" + autoFps + " 估算码率=" + bitrate
                                + " → 编码 " + fps + "fps / " + bitrate / 1000 + "kbps"
                                + (manual ? "（手动画布）" : autoProfile ? "（其它 PXC 自动档）" : ""));
                    } else if (width != capture.width() || height != capture.height()) {
                        // 我们自己把高度对齐过 16（516→528）时，仪表回投屏页会按它原本的 516 再报一次——
                        // 这是同一块屏，不是“尺寸变了”，直接按当前编码尺寸再回一次 17 就行。
                        int alignedW = (capture.width() + 15) / 16 * 16;
                        int alignedH = (capture.height() + 15) / 16 * 16;
                        boolean sameScreen = (capture.width() == width || alignedW == width)
                                && (capture.height() == height || alignedH == height);
                        if (!sameScreen) {
                            throw new IOException("仪表会话内媒体尺寸发生变化，请重新连接");
                        }
                        listener.log(instrument + " 仪表回报 " + capture.width() + "×" + capture.height()
                                + "，仍按编码尺寸 " + width + "×" + height + " 应答（本机 16 对齐）");
                    }
                }
                auxiliary(socket, port, CfmotoProtocol.MEDIA_CONFIG_CAPTURE + 1, request.token(),
                        CfmotoProtocol.captureReply(width == capture.width() && height == capture.height()
                                ? capture
                                : new CfmotoProtocol.Capture(width, height, capture.fps(), capture.encoder(),
                                capture.extension(), capture.requestedWidth(), capture.requestedHeight(),
                                capture.reportedFps())));
                configured.countDown();
                listener.log(instrument + " 仪表要求 " + capture.requestedWidth() + "×" + capture.requestedHeight()
                        + "，原始帧率=" + (capture.reportedFps() > 0 ? capture.reportedFps() : "缺省")
                        + "，帧率参考=" + capture.fps() + "，回应编码字段=" + capture.encoder()
                        + " → 回 17（" + width + "×" + height + "）");
                break;
            }
            case CfmotoProtocol.MEDIA_GET_VERSION:
                auxiliary(socket, port, CfmotoProtocol.MEDIA_GET_VERSION + 1, request.token(), CfmotoProtocol.versionReply());
                break;
            case CfmotoProtocol.MEDIA_HEARTBEAT:
                auxiliary(socket, port, CfmotoProtocol.MEDIA_HEARTBEAT + 1, request.token(), new byte[0]);
                break;
            case CfmotoProtocol.MEDIA_CONFIG_EXTEND:
                auxiliary(socket, port, CfmotoProtocol.MEDIA_CONFIG_EXTEND + 1, request.token(),
                        CfmotoProtocol.captureExtendReply());
                listener.log(instrument + " 扩展采集配置 " + request.payload().length + " 字节 → 回 97");
                break;
            case CfmotoProtocol.MEDIA_DATA_START:
                if (configured.getCount() != 0) throw new IOException("仪表在媒体配置前请求开流");
                videoEpoch++;
                // 新一轮开流：只丢上一轮遗留的旧拉帧请求。仪表常在“114 → 113”之间只隔十几毫秒，
                // 无条件清空会把刚到的那个 114 一起吃掉，仪表等不到帧就在 7 秒后关会话。
                long since = android.os.SystemClock.elapsedRealtime() - pullAt.get();
                if (since > 1000L) {
                    frameRequests.clear();
                    listener.log(instrument + " 开流：丢弃上一轮遗留的拉帧请求");
                }
                auxiliary(socket, port, CfmotoProtocol.MEDIA_DATA_START + 1, request.token(), new byte[0]);
                mediaStarted.countDown();
                if (videoStartedAt.get() == 0) videoStartedAt.set(android.os.SystemClock.elapsedRealtime());
                listener.log(instrument + " 仪表要求开流，已回 113（等待仪表逐帧拉画面）");
                break;
            case CfmotoProtocol.MEDIA_DATA_NEXT: {
                int from = port == CfmotoProtocol.PORT_VIDEO ? pullsFromVideo.incrementAndGet() : pullsFromMedia.incrementAndGet();
                if (from <= 2 || from % 1000 == 0)
                    listener.log(instrument + " 114 累计 " + from + " 次（TCP" + port + "）" + clock());
                pullAt.set(android.os.SystemClock.elapsedRealtime());
                frameRequests.offer(1);
                break;
            }
            default:
                listener.log(instrument + " 媒体通道 TCP" + port + " 未命名命令 " + request.command()
                        + "（" + request.payload().length + " 字节）");
                break;
        }
    }

    private static void auxiliary(Socket socket, int port, int command, int token, byte[] payload) throws IOException {
        write(socket, TailingProtocol.auxiliary(command, token, payload));
    }

    int videoEpoch() { return videoEpoch; }

    /** 窥视：仪表手上是否已经有一个待回的 114（不移除，真正消费在 sendAvc 里）。 */
    boolean frameRequestPending() { return !frameRequests.isEmpty(); }

    boolean mediaOpen() { return mediaOpen; }

    /**
     * 送一帧：只有仪表真的在逐帧拉取时才写。
     * 仪表退出投屏页（10920 没了）或十秒不来拉帧时，这一帧直接丢弃并返回 false——
     * 这是“画面暂时没人要”，不是会话失败：编码器、预览、控制链都留着，仪表回到投屏页立刻继续。
     */
    boolean sendAvc(byte[] annexB) throws IOException {
        check();
        Socket socket = video;
        if (socket == null) {
            noteMediaIdle(instrument + " 媒体流未连接（仪表在投屏页外）");
            return false;
        }
        // 与官方实现一致：一帧只回一个 114，且必须等仪表来拉才写。
        try {
            if (frameRequests.poll(10, TimeUnit.SECONDS) == null) {
                noteMediaIdle(instrument + " 10 秒没有逐帧拉取请求（仪表不在拉帧）");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        check();
        long now = SystemClock.elapsedRealtime();
        if (lastFrameAt > 0 && now - lastFrameAt > 2000) {
            stallCount++;
            listener.log(instrument + " 写帧间隔 " + (now - lastFrameAt) + "ms（超过 2 秒，画面曾断供）" + clock());
        }
        try {
            write(socket, CfmotoProtocol.frame(annexB));
        } catch (IOException broken) {
            // 写失败说明这条 10920 已经废了：按“仪表退出投屏页”处理，不牵连整个会话。
            mediaGone(socket, broken.getClass().getSimpleName() + (broken.getMessage() == null ? "" : ": " + broken.getMessage()));
            return false;
        }
        lastFrameAt = now;
        framesSent++;
        bytesSent += annexB.length;
        if (annexB.length > peakFrameBytes) peakFrameBytes = annexB.length;
        if (Avc.hasNal(annexB, 5)) keyFrames++;
        if (framesSent <= 3 || framesSent % 1000 == 0)
            listener.log(instrument + " 已送 " + framesSent + " 帧 · 本帧 " + Math.round(annexB.length / 1024.0) + " KiB");
        return true;
    }

    /** 媒体通道空闲的提示每轮只打一次，别让“丢帧”变成每帧一行日志。 */
    private void noteMediaIdle(String reason) {
        if (!mediaIdleLogged) {
            mediaIdleLogged = true;
            listener.log(instrument + " 暂停送帧：" + reason + " · 会话与控制链保持，仪表回来即继续" + clock());
        }
    }

    /** 首页统计用的快照：这里只统计“已送到仪表”的帧，真正的空口/解码丢帧只有仪表有账。 */
    static final class Stats {
        final int seconds;
        final int frames;
        final int pulls;
        final int stalls;
        final int keys;
        final int peakKiB;
        final float fps;
        final float mbps;

        Stats(int seconds, int frames, int pulls, int stalls, int keys, int peakKiB, float fps, float mbps) {
            this.seconds = seconds;
            this.frames = frames;
            this.pulls = pulls;
            this.stalls = stalls;
            this.keys = keys;
            this.peakKiB = peakKiB;
            this.fps = fps;
            this.mbps = mbps;
        }
    }

    Stats stats() {
        long elapsed = Math.max(1L, SystemClock.elapsedRealtime() - sessionStartAt);
        int frames = framesSent;
        long bytes = bytesSent;
        return new Stats((int) (elapsed / 1000L), frames, pullsFromVideo.get() + pullsFromMedia.get(),
                stallCount, keyFrames, peakFrameBytes / 1024,
                frames * 1000f / elapsed, bytes * 8f / 1000f / elapsed);
    }

    void check() throws IOException {
        IOException error = failure;
        if (error != null) throw error;
        if (closed) throw new IOException(instrument + " 会话已停止");
    }

    private void fail(Exception error) {
        if (closed) return;
        String text = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        // 仪表退出投屏/熄火时会正常关闭连接，这种情况不算“失败”，一句话收尾就够。
        boolean normal = text.contains("EOF") || text.contains("已关闭") || text.contains("已停止");
        listener.log(instrument + " 会话结束（" + (normal ? "仪表关闭连接" : text) + "）：存活 "
                + (SystemClock.elapsedRealtime() - sessionStartAt) + "ms · 送出 " + framesSent + " 帧 · 114 "
                + (pullsFromVideo.get() + pullsFromMedia.get()) + " 次（20=" + pullsFromVideo.get()
                + " / 21=" + pullsFromMedia.get() + "）· 心跳 " + heartbeatIn.get() + " 次");
        failure = error instanceof IOException ? (IOException) error : new IOException(error);
        close();
    }

    private byte[] sign(String huid) throws Exception {
        byte[] message = huid.getBytes(StandardCharsets.UTF_8);
        int modulus = ((java.security.interfaces.RSAPrivateKey) keys.getPrivate()).getModulus().bitLength() / 8;
        if (message.length > modulus - 11) throw new IOException("仪表身份长度异常");
        // 协议是原始 HUID 加 PKCS#1 type 1 填充，不是 SHA 摘要签名。
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, keys.getPrivate());
        return rsa.doFinal(message);
    }

    private static String hex(byte[] bytes, int limit) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < Math.min(bytes.length, limit); i++) text.append(String.format("%02x", bytes[i]));
        return text.toString();
    }

    @Override
    public void close() {
        closed = true;
        mediaOpen = false;
        // 唤醒还阻塞在 sendAvc 里等 114 的线程，让它走 check() 退出。
        frameRequests.offer(1);
        for (Closeable resource : resources) {
            try {
                resource.close();
            } catch (IOException ignored) {
            }
        }
        threads.shutdownNow();
    }
}
