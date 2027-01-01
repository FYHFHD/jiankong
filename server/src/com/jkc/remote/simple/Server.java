package com.jkc.remote.simple;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.util.Range;
import android.view.Surface;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.List;

/**
 * 极简远端服务端：只做两件事——屏幕采集编码 + 触控注入。
 *
 * 码率：优先不设码率（系统自动），只有 ROM 拒绝自动配置时才逐级回退到带码率的硬件编码配置。
 * 协议（大端）：
 *   服务端 -> 客户端 (TCP 5556)
 *     S_CONFIG=16: [1B type][4B len=24][4B magic "JKS1"][4B 编码宽][4B 编码高][4B rotation]
 *                  [4B 触控宽][4B 触控高]（编码分辨率可能为 720p 兜底，触控坐标始终按目标原分辨率）
 *     S_VIDEO=17 : [1B type][4B len=12+N][8B ptsUs][4B flags][N 字节 H.264 Annex-B]
 *    S_VOLUME=18: [1B type][4B len=8][4B cur][4B max]（目标机 STREAM_MUSIC 音量变化，用于双向音量同步）
 *    S_AUDIO_CONFIG=19: [1B type][4B len=16][4B magic "JKCA"][4B sampleRate][4B channels][4B bits=16]
 *                       sampleRate=0 表示麦克风采集不可用（如无 RECORD_AUDIO 权限）
 *    S_AUDIO=20: [1B type][4B len=N][N 字节原始 PCM（16-bit，按 S_AUDIO_CONFIG 的采样率/声道）]
 *   音频复用视频 TCP 连接（不开独立音频端口），由 MicCapture 麦克风采集后进入会话队列，encodeLoop 按序发送。
 *   触控独立 TCP 5557，见 TouchServer。
 *
 * 启动：命令行参数 1 = 视频端口（默认 5556），触控端口 = 视频端口 + 1。
 */
public final class Server {
    public static final int DEFAULT_PORT = 5556;
    private static final byte S_CONFIG = 16;
    private static final byte S_VIDEO = 17;
    private static final byte S_VOLUME = 18;
    private static final byte S_AUDIO_CONFIG = 19;
    private static final byte S_AUDIO = 20;
    private static final int MAGIC = 0x4A4B5331;
    private static final int MIC_MAGIC = 0x4A4B4341; // "JKCA"

    /** 当前视频会话。触控通道收到客户端的「麦克风传音开关」命令后，通过它开启/关闭本会话的麦克风采集。 */
    private static volatile Session currentSession;

    private Server() {}

    /** TouchServer 收到 C_AUDIO_MIC 后调用；只切换麦克风采集，不影响画面/触控/音量同步。 */
    static void setMicEnabledFromClient(boolean enabled) {
        Session s = currentSession;
        if (s == null) {
            log("mic switch ignored: no active video session");
            return;
        }
        s.setMicEnabled(enabled);
    }

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        try {
            if (args != null && args.length > 0) port = Integer.parseInt(args[0]);
        } catch (Throwable ignored) {}
        if (port <= 0 || port > 65535) port = DEFAULT_PORT;

        try { allowHiddenApis(); } catch (Throwable ignored) {}
        try { Looper.prepareMainLooper(); } catch (Throwable ignored) {}
        log("simple server port=" + port + " touchPort=" + (port + 1)
                + " sdk=" + Build.VERSION.SDK_INT + " release=" + Build.VERSION.RELEASE
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL);

        try { TouchServer.startAsync(port + 1); } catch (Throwable t) { log("touch start failed", t); }
        try { serve(port); } catch (Throwable t) { log("fatal", t); }
    }

    private static void serve(int port) {
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", port));
            log("video listening on 0.0.0.0:" + port);
            while (true) {
                Socket s = ss.accept();
                log("client connected " + s.getRemoteSocketAddress());
                Session session = new Session(s);
                currentSession = session;
                try {
                    session.run();
                } catch (Throwable t) {
                    log("session ended: " + t);
                } finally {
                    session.closeQuietly();
                    if (currentSession == session) currentSession = null;
                }
                log("session closed, waiting next client");
            }
        } catch (Throwable t) {
            log("server socket error", t);
        } finally {
            if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------------- 显示信息 / SurfaceControl 虚拟显示 ----------------

    private static DisplaySpec getDisplaySpec() throws Exception {
        IBinder b = getService("display");
        Object dm = asInterface("android.hardware.display.IDisplayManager", b);
        Object info = dm.getClass().getMethod("getDisplayInfo", int.class).invoke(dm, 0);
        if (info == null) throw new IOException("getDisplayInfo returned null");
        DisplaySpec d = new DisplaySpec();
        d.width = getIntField(info, "logicalWidth");
        d.height = getIntField(info, "logicalHeight");
        d.rotation = getIntField(info, "rotation");
        d.layerStack = getIntField(info, "layerStack");
        if (d.width <= 0 || d.height <= 0) throw new IOException("bad display info");
        return d;
    }

    private static int getIntField(Object obj, String name) throws Exception {
        Field f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(obj);
    }

    private static IBinder getService(String name) throws Exception {
        Method m = Class.forName("android.os.ServiceManager").getDeclaredMethod("getService", String.class);
        m.setAccessible(true);
        return (IBinder) m.invoke(null, name);
    }

    private static Object asInterface(String iface, IBinder b) throws Exception {
        Class<?> stub = Class.forName(iface + "$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    /**
     * Android 14/15/16+ 的镜像虚拟显示：DisplayManager 的静态隐藏方法
     * createVirtualDisplay(name, width, height, displayIdToMirror, surface)，
     * 需要 shell 权限 CAPTURE_VIDEO_OUTPUT（adb shell 自带）。
     * Android 15 已删除 SurfaceControl.createDisplay 等静态方法，所以 14+ 优先走这里。
     */
    private static VirtualDisplay createMirrorDisplay(int w, int h, Surface surface) throws Exception {
        Class<?> dm = Class.forName("android.hardware.display.DisplayManager");
        Method m = dm.getMethod("createVirtualDisplay",
                String.class, int.class, int.class, int.class, Surface.class);
        Object vd = m.invoke(null, "jkc-simple", w, h, 0, surface);
        if (vd == null) throw new IOException("DisplayManager.createVirtualDisplay 返回 null");
        return (VirtualDisplay) vd;
    }

    private static String describe(Throwable t) {
        if (t == null) return "null";
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        String n = t.getClass().getSimpleName();
        return m == null || m.length() == 0 ? n : n + ": " + m;
    }

    /** 镜像虚拟显示方法只在 Android 14+ 存在；低版本直接走 SurfaceControl，避免无谓失败日志。 */
    private static boolean hasMirrorDisplayApi() {
        try {
            Class.forName("android.hardware.display.DisplayManager").getMethod("createVirtualDisplay",
                    String.class, int.class, int.class, int.class, Surface.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 一次编码尝试：codec=null 用系统默认编码器；scaleLong=0 用目标原分辨率，否则把长边缩到该值（720p 兜底）。 */
    private static final class EncAttempt {
        final String codec;
        final int scaleLong;
        final int mode;
        final String label;
        EncAttempt(String codec, int scaleLong, int mode, String label) {
            this.codec = codec;
            this.scaleLong = scaleLong;
            this.mode = mode;
            this.label = label;
        }
    }

    private static final String SW_AVC_OMX = "OMX.google.h264.encoder";
    private static final String SW_AVC_C2 = "c2.android.avc.encoder";

    private static String sysprop(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method m = sp.getMethod("get", String.class);
            Object v = m.invoke(null, key);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 电视/盒子（VIDAA、BRAVIA、Android TV 等）：其 H.264 硬件编码器常虚标 60fps，实际 1080p60 一启动就进错误态。 */
    private static boolean looksLikeTv() {
        String chars = sysprop("ro.build.characteristics");
        if (chars != null && chars.toLowerCase().contains("tv")) return true;
        String[] vals = {Build.MODEL, Build.DEVICE, Build.PRODUCT, Build.BOARD, Build.HARDWARE,
                sysprop("ro.product.category"), sysprop("ro.product.brand")};
        for (String v : vals) {
            if (v == null) continue;
            String s0 = v.toLowerCase();
            if (s0.contains("vidaa") || s0.contains("bravia") || s0.contains("androidtv")
                    || s0.contains("smarttv") || s0.contains("_tv") || s0.endsWith("tv")) return true;
        }
        return false;
    }

    /**
     * 生成本次会话的编码候选：
     * 0. 电视 / Android 9 及以下 / 编码器能力不足 55fps：完全跳过 60fps 组，直接从 30fps 开始（v0.3.8：电视虚标 60fps，60fps 一启动就 dequeue IllegalStateException）；
     * 1. 手机等支持 60fps 的设备：60fps 优先，失败后自动落到 30fps；
     * 2. 30fps 精简/基线/完整；
     * 3. 默认编码器 720p 30fps（原分辨率硬件编码器不可用时的兜底，画面比例不变）；
     * 4. 软件 H.264 编码器 1080p/720p（OMX.google / Codec2，硬件编码器全部失败时）。
     */
    private static List<EncAttempt> buildAttempts(int w, int h) {
        ArrayList<EncAttempt> list = new ArrayList<EncAttempt>();
        String defaultCodec = null;
        Double fpsUpper = null;
        boolean tvLike = looksLikeTv();
        boolean can60 = !tvLike && Build.VERSION.SDK_INT >= 29;
        try {
            MediaCodecList mcl = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            defaultCodec = mcl.findEncoderForFormat(MediaFormat.createVideoFormat("video/avc", w, h));
            if (defaultCodec != null) {
                MediaCodecInfo info = null;
                for (MediaCodecInfo ci : mcl.getCodecInfos()) {
                    if (defaultCodec.equals(ci.getName())) { info = ci; break; }
                }
                MediaCodecInfo.VideoCapabilities vc = info == null ? null
                        : info.getCapabilitiesForType("video/avc").getVideoCapabilities();
                if (vc != null) {
                    Range<Double> rates = vc.getSupportedFrameRatesFor(w, h);
                    if (rates != null && rates.getUpper() != null) {
                        fpsUpper = rates.getUpper();
                        if (fpsUpper < 55.0) can60 = false;
                    }
                }
            }
        } catch (Throwable ignored) {}
        log("encoder plan tvLike=" + tvLike + " sdk=" + Build.VERSION.SDK_INT
                + " default=" + defaultCodec + " fpsUpper=" + fpsUpper + " can60=" + can60);
        if (can60) {
            list.add(new EncAttempt(null, 0, 0, "CBR-8M-essential-60fps"));
            list.add(new EncAttempt(null, 0, 1, "CBR-8M-baseline-60fps"));
            list.add(new EncAttempt(null, 0, 2, "CBR-60M-high-60fps"));
            list.add(new EncAttempt(null, 0, 3, "CBR-8M-high-60fps"));
        }
        list.add(new EncAttempt(null, 0, 5, "CBR-8M-essential-30fps"));
        list.add(new EncAttempt(null, 0, 6, "CBR-8M-baseline-30fps"));
        list.add(new EncAttempt(null, 0, 4, "CBR-8M-default-30fps"));
        int[] s720 = scaledSize(w, h, 1280);
        boolean has720 = s720[0] != w || s720[1] != h;
        if (has720) {
            list.add(new EncAttempt(null, 1280, 5, "720p-essential-30fps"));
            list.add(new EncAttempt(null, 1280, 6, "720p-baseline-30fps"));
        }
        for (String sw : new String[]{SW_AVC_OMX, SW_AVC_C2}) {
            if (sw.equals(defaultCodec) || !hasCodec(sw)) continue;
            list.add(new EncAttempt(sw, 0, 5, "sw-essential-30fps"));
            if (has720) list.add(new EncAttempt(sw, 1280, 5, "sw-720p-essential-30fps"));
        }
        return list;
    }

    private static boolean hasCodec(String name) {
        try {
            MediaCodecList mcl = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo ci : mcl.getCodecInfos()) {
                if (ci.isEncoder() && name.equals(ci.getName())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 按长边等比缩放并按 8 对齐（例如 1920x1080 -> 1280x720），只用于编码兜底，不改变触控坐标系。 */
    private static int[] scaledSize(int w, int h, int longSide) {
        int nw, nh;
        if (w >= h) {
            nw = longSide;
            nh = (int) Math.round((double) h * longSide / w);
        } else {
            nh = longSide;
            nw = (int) Math.round((double) w * longSide / h);
        }
        nw = Math.max(8, (nw + 4) & ~7);
        nh = Math.max(8, (nh + 4) & ~7);
        return new int[]{nw, nh};
    }

    private static IBinder createDisplay() throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Method m = sc.getMethod("createDisplay", String.class, boolean.class);
        // 第二参数是 secure（AOSP screenrecord 用 false）；secure=true 会让部分 Android 9 电视虚拟显示异常。
        return (IBinder) m.invoke(null, "jkc-simple", false);
    }

    /**
     * layerW/layerH 是目标机原始画面尺寸（源矩形），surfaceW/surfaceH 是编码输入 Surface 尺寸（目标矩形）。
     * 720p 兜底时源矩形必须仍是原分辨率，否则 SurfaceFlinger 会裁切而不是缩放。
     */
    private static void setDisplaySurface(IBinder display, Surface surface, int layerStack,
                                          int layerW, int layerH, int surfaceW, int surfaceH) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Method open = sc.getMethod("openTransaction");
        Method close = sc.getMethod("closeTransaction");
        Method setSurface = sc.getMethod("setDisplaySurface", IBinder.class, Surface.class);
        Method setProjection = sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
        Method setLayerStack = sc.getMethod("setDisplayLayerStack", IBinder.class, int.class);
        open.invoke(null);
        try {
            setSurface.invoke(null, display, surface);
            setProjection.invoke(null, display, 0,
                    new Rect(0, 0, layerW, layerH), new Rect(0, 0, surfaceW, surfaceH));
            setLayerStack.invoke(null, display, layerStack);
        } finally {
            close.invoke(null);
        }
    }

    private static void destroyDisplay(IBinder display) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        sc.getMethod("destroyDisplay", IBinder.class).invoke(null, display);
    }

    private static void allowHiddenApis() {
        try {
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Object rt = vm.getMethod("getRuntime").invoke(null);
            vm.getMethod("setHiddenApiExemptions", String[].class).invoke(rt, (Object) new String[]{"L"});
        } catch (Throwable ignored) {}
    }

    private static void log(String msg) {
        System.out.println("[JKC-SIMPLE] " + msg);
        System.out.flush();
    }

    private static void log(String msg, Throwable t) {
        log(msg + ": " + t);
        try { t.printStackTrace(System.out); } catch (Throwable ignored) {}
        System.out.flush();
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static final class DisplaySpec {
        int width, height, rotation, layerStack;
    }

    // ---------------- 极简视频会话 ----------------

    private static final int ENC_FAILED = 0;
    private static final int ENC_DISPLAY_CHANGED = 1;
    private static final int ENC_SOCKET_DEAD = 2;

    private static final class Session implements MicCapture.Sink {
        final Socket socket;
        final OutputStream out;
        byte[] txBuf = new byte[64 * 1024];
        final ArrayBlockingQueue<byte[]> audioQueue = new ArrayBlockingQueue<>(16);
        final Object micLock = new Object();
        MicCapture micCapture;
        boolean micRestartScheduled = false; // 仅 micLock 内访问；采集失败时自动重试用，不关闭开关
        volatile boolean micEnabled = false; // 开关默认关闭，由客户端 C_AUDIO_MIC 命令开启
        volatile int micGeneration = 0;
        volatile int micState = -2; // 0=starting, 1=ready, -1=failed, -2=disabled
        volatile boolean micConfigDirty = true;
        volatile int micRate, micCh;
        volatile String micError = "";
        boolean audioConfigSent;
        int audioConfigRate = -2;
        int audioConfigCh = -1;
        volatile boolean alive = true;
        volatile boolean displayChangePending;
        volatile int displayW, displayH, encW, encH, rotation, layerStack;
        int baseWidth, baseHeight, baseRotation;
        boolean baseKnown;
        boolean mirrorUsable;
        MediaCodec codec;
        Surface inputSurface;
        IBinder display;
        VirtualDisplay virtualDisplay;

        Session(Socket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        int[] displaySizeFor(DisplaySpec d) {
            int w = d.width, h = d.height;
            // 兼容两种 ROM：有的切换横竖屏时 logicalWidth/Height 已互换，有的保持物理尺寸只变 rotation。
            if (baseKnown && ((d.rotation ^ baseRotation) & 1) == 1 && w == baseWidth && h == baseHeight) {
                int t = w; w = h; h = t;
            }
            return new int[]{w & ~7, h & ~7}; // 1080x2340 -> 1080x2336，编码器要求 8 对齐
        }

        void applyDisplaySpec(DisplaySpec d) throws IOException {
            if (!baseKnown) {
                baseWidth = d.width; baseHeight = d.height; baseRotation = d.rotation; baseKnown = true;
            }
            int[] sz = displaySizeFor(d);
            displayW = sz[0];
            displayH = sz[1];
            rotation = d.rotation;
            layerStack = d.layerStack;
            if (displayW <= 0 || displayH <= 0) throw new IOException("bad display size " + d.width + "x" + d.height);
        }

        /** 200ms 轮询目标机旋转/尺寸；变化就重启编码器并把新 S_CONFIG 发给客户端。 */
        void startDisplayWatcher() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (alive) {
                        try { Thread.sleep(200L); } catch (InterruptedException ie) { return; }
                        if (!alive || displayChangePending) continue;
                        try {
                            DisplaySpec d = getDisplaySpec();
                            int[] sz = displaySizeFor(d);
                            if (d.rotation != rotation || d.layerStack != layerStack
                                    || sz[0] != displayW || sz[1] != displayH) {
                                log("display changed -> " + sz[0] + "x" + sz[1]
                                        + " rotation=" + d.rotation + " layerStack=" + d.layerStack);
                                displayChangePending = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }, "jkc-simple-display-watch");
            t.setDaemon(true);
            t.start();
        }

        void run() throws Exception {
            try { socket.setTcpNoDelay(true); } catch (Throwable ignored) {}
            mirrorUsable = hasMirrorDisplayApi();
            applyDisplaySpec(getDisplaySpec());
            startDisplayWatcher();
            // v0.4.3：麦克风传音默认关闭，等客户端通过触控通道发来 C_AUDIO_MIC=1 再启动采集；
            // 默认不采集从根上避免把目标机周围的人声传给控制端。
            while (alive) {
                log("display " + displayW + "x" + displayH + " rotation=" + rotation + " layerStack=" + layerStack);
                displayChangePending = false;
                List<EncAttempt> attempts = buildAttempts(displayW, displayH);
                boolean displayChanged = false;
                for (int i = 0; i < attempts.size() && alive; i++) {
                    if (displayChangePending) { displayChanged = true; break; }
                    EncAttempt at = attempts.get(i);
                    int ew = displayW, eh = displayH;
                    if (at.scaleLong > 0) {
                        int[] s = scaledSize(displayW, displayH, at.scaleLong);
                        ew = s[0]; eh = s[1];
                    }
                    if (!startAttempt(at, ew, eh)) {
                        if (i + 1 < attempts.size()) sleepQuiet(60L);
                        continue;
                    }
                    if (displayChangePending) { displayChanged = true; break; }
                    encW = ew; encH = eh;
                    try {
                        sendConfig();
                    } catch (Throwable t) {
                        log("send config failed: " + describe(t));
                        alive = false;
                        break;
                    }
                    int r = encodeLoop();
                    cleanupEncoder();
                    if (r == ENC_DISPLAY_CHANGED) { displayChanged = true; break; }
                    if (r == ENC_SOCKET_DEAD) { alive = false; break; }
                    log("encoder " + at.label + " failed at runtime (" + ew + "x" + eh + "), trying next config");
                    if (i + 1 < attempts.size()) sleepQuiet(60L);
                }
                cleanupEncoder();
                if (!alive) break;
                if (!displayChanged && displayChangePending) displayChanged = true;
                if (!displayChanged) {
                    log("all encoder configs failed for " + displayW + "x" + displayH + ", closing session");
                    break;
                }
                sleepQuiet(80L);
                try {
                    applyDisplaySpec(getDisplaySpec());
                } catch (Throwable t) {
                    log("refresh display failed: " + describe(t));
                }
            }
        }

        boolean startAttempt(EncAttempt at, int ew, int eh) {
            if (mirrorUsable) {
                try {
                    startMirrorAttempt(at, ew, eh);
                    log("encoder started " + at.label + (at.codec == null ? "" : " codec=" + at.codec)
                            + " " + ew + "x" + eh + " via DisplayManager mirror");
                    return true;
                } catch (Throwable me) {
                    String msg = describe(me);
                    // 只有虚拟显示创建接口本身失败才永久放弃 mirror；编码器参数失败下一次仍可继续用 mirror（Android 15 无 SurfaceControl 回退）。
                    if (msg.contains("@createVirtualDisplay")) {
                        mirrorUsable = false;
                        log("DisplayManager mirror unavailable, fallback SurfaceControl: " + msg);
                    } else {
                        log("mirror attempt " + at.label + " failed: " + msg);
                    }
                    cleanupEncoder();
                }
            }
            try {
                startSurfaceAttempt(at, ew, eh);
                log("encoder started " + at.label + (at.codec == null ? "" : " codec=" + at.codec)
                        + " " + ew + "x" + eh + " via SurfaceControl");
                return true;
            } catch (Throwable se) {
                log("encoder failed via " + at.label + (at.codec == null ? "" : " codec=" + at.codec)
                        + " " + ew + "x" + eh + ": " + describe(se));
                cleanupEncoder();
                return false;
            }
        }

        /** Android 14+：先启动编码器拿到输入 Surface，再用 DisplayManager 创建自动镜像虚拟显示。 */
        void startMirrorAttempt(EncAttempt at, int ew, int eh) throws Exception {
            String step = "createCodec";
            MediaCodec c = null;
            try {
                c = newEncoder(at.codec);
                step = "configure";
                c.configure(buildFormat(ew, eh, at.mode), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                step = "createInputSurface";
                inputSurface = c.createInputSurface();
                step = "start";
                c.start();
                codec = c;
                step = "createVirtualDisplay";
                virtualDisplay = createMirrorDisplay(ew, eh, inputSurface);
            } catch (Throwable t) {
                if (codec == null && c != null) {
                    try { c.stop(); } catch (Throwable ignored) {}
                    try { c.release(); } catch (Throwable ignored) {}
                }
                throw new IOException("failed@" + step + ": " + describe(t));
            }
        }

        /**
         * Android 9/10 等：SurfaceControl 虚拟显示 + 编码器输入 Surface。
         * v0.3.8：完全按 AOSP Android 9 screenrecord 的顺序——configure → createInputSurface → start →
         * createDisplay → setDisplaySurface/projection/layerStack；虚拟显示在 start 之后才创建。
         */
        void startSurfaceAttempt(EncAttempt at, int ew, int eh) throws Exception {
            String step = "createCodec";
            MediaCodec c = null;
            try {
                c = newEncoder(at.codec);
                step = "configure";
                c.configure(buildFormat(ew, eh, at.mode), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                step = "createInputSurface";
                inputSurface = c.createInputSurface();
                step = "start";
                c.start();
                codec = c;
                // 与 AOSP Android 9 screenrecord 完全一致：start 之后才 createDisplay / 挂 Surface / 投影 / layerStack。
                step = "createDisplay";
                display = createDisplay();
                step = "setDisplaySurface";
                setDisplaySurface(display, inputSurface, layerStack, displayW, displayH, ew, eh);
            } catch (Throwable t) {
                if (codec == null && c != null) {
                    try { c.stop(); } catch (Throwable ignored) {}
                    try { c.release(); } catch (Throwable ignored) {}
                }
                throw new IOException("failed@" + step + ": " + describe(t));
            }
        }

        void cleanupEncoder() {
            releaseVirtualDisplay();
            try { if (codec != null) codec.stop(); } catch (Throwable ignored) {}
            try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
            codec = null;
            if (display != null) {
                try { destroyDisplay(display); } catch (Throwable ignored) {}
                display = null;
            }
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Throwable ignored) {}
                inputSurface = null;
            }
        }

        void releaseVirtualDisplay() {
            VirtualDisplay vd = virtualDisplay;
            virtualDisplay = null;
            if (vd != null) {
                try { vd.release(); } catch (Throwable ignored) {}
            }
        }

        /**
         * v0.4.3：客户端麦克风传音开关。
         * v0.4.4：只有客户端明确发来关闭命令才关闭；采集失败/被系统或人声环境导致的音频焦点抢占时
         * 保持开关开启并自动重启 MicCapture，绝不自动关闭传音。
         */
        void setMicEnabled(boolean enabled) {
            synchronized (micLock) {
                if (!alive) return;
                if (!enabled) {
                    if (!micEnabled && micCapture == null && !micRestartScheduled) return;
                    micEnabled = false;
                    micGeneration++;
                    micRestartScheduled = false;
                    micConfigDirty = true;
                    MicCapture old = micCapture;
                    micCapture = null;
                    if (old != null) old.stop();
                    audioQueue.clear();
                    micError = "";
                    micRate = 0;
                    micCh = 0;
                    micState = -2;
                    log("mic switch: OFF (user disabled, capture stopped)");
                    return;
                }
                if (micEnabled && (micCapture != null || micRestartScheduled)) return;
                micEnabled = true;
                micConfigDirty = true;
                MicCapture old = micCapture;
                micCapture = null;
                if (old != null) old.stop();
                audioQueue.clear();
                micError = "";
                micRate = 0;
                micCh = 0;
                startMicLocked();
            }
        }

        /** 必须在 synchronized(micLock) 内调用；启动/重启采集，micEnabled 始终为 true。 */
        private void startMicLocked() {
            final int gen = ++micGeneration;
            micRestartScheduled = false;
            micState = 0;
            micConfigDirty = true;
            MicCapture.Sink sink = new MicCapture.Sink() {
                @Override public void onMicReady(int rate, int channels) {
                    if (!alive || gen != micGeneration || !micEnabled) return;
                    Session.this.onMicReady(rate, channels);
                }
                @Override public void onMicFailed(String error) {
                    if (!alive || gen != micGeneration || !micEnabled) return;
                    log("mic capture interrupted: " + (error == null ? "" : error)
                            + " (switch stays ON, auto-retry)");
                    Session.this.onMicFailed(error);
                    MicCapture cur = micCapture;
                    micCapture = null;
                    if (cur != null) cur.stop();
                    scheduleMicRestartLocked(gen);
                }
                @Override public void offerAudio(byte[] data, int len) {
                    if (!alive || gen != micGeneration || !micEnabled) return;
                    Session.this.offerAudio(data, len);
                }
            };
            micCapture = new MicCapture(sink);
            micCapture.start();
            log("mic switch: ON (capturing microphone)");
        }

        /** 采集中断后延迟自动重建；期间开关状态保持开启，不触发 C_AUDIO_MIC=0/不关闭播放。 */
        private void scheduleMicRestartLocked(final int failedGen) {
            if (!alive || !micEnabled || failedGen != micGeneration || micRestartScheduled) return;
            micRestartScheduled = true;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Thread.sleep(1200L);
                    } catch (InterruptedException ie) {
                        synchronized (micLock) {
                            if (failedGen == micGeneration) micRestartScheduled = false;
                        }
                        return;
                    }
                    synchronized (micLock) {
                        if (!alive || !micEnabled || failedGen != micGeneration) {
                            if (failedGen == micGeneration) micRestartScheduled = false;
                            return;
                        }
                        log("mic capture auto-restart (switch stays ON)");
                        startMicLocked();
                    }
                }
            }, "jkc-mic-auto-retry");
            t.setDaemon(true);
            t.start();
        }

        @Override public void onMicReady(int rate, int channels) {
            micRate = rate;
            micCh = channels;
            micState = 1;
        }

        @Override public void onMicFailed(String error) {
            micError = error == null ? "" : error;
            micState = -1;
        }

        @Override public void offerAudio(byte[] data, int len) {
            if (!alive || len <= 0) return;
            byte[] copy = new byte[len];
            System.arraycopy(data, 0, copy, 0, len);
            while (!audioQueue.offer(copy)) audioQueue.poll();
        }

        /** 在 encodeLoop 单线程内发送音频，复用同一个 txBuf/out，避免与视频包并发写 socket。 */
        void pumpAudio() throws IOException {
            if (micConfigDirty) {
                micConfigDirty = false;
                audioConfigSent = false;
                audioConfigRate = -2;
                audioConfigCh = -1;
            }
            int st = micState;
            if (st == 1) {
                if (!audioConfigSent || audioConfigRate != micRate || audioConfigCh != micCh) {
                    byte[] h = new byte[16];
                    putInt(h, 0, MIC_MAGIC);
                    putInt(h, 4, micRate);
                    putInt(h, 8, micCh);
                    putInt(h, 12, 16);
                    sendPacket(S_AUDIO_CONFIG, h, 0, h.length);
                    audioConfigSent = true;
                    audioConfigRate = micRate;
                    audioConfigCh = micCh;
                }
                for (int i = 0; i < 4; i++) {
                    byte[] chunk = audioQueue.poll();
                    if (chunk == null) break;
                    sendPacket(S_AUDIO, chunk, 0, chunk.length);
                }
            } else if (st == -1 || st == -2) {
                if (!audioConfigSent || audioConfigRate != 0) {
                    byte[] h = new byte[16];
                    putInt(h, 0, MIC_MAGIC);
                    putInt(h, 4, 0);
                    putInt(h, 8, 0);
                    putInt(h, 12, 16);
                    sendPacket(S_AUDIO_CONFIG, h, 0, h.length);
                    audioConfigSent = true;
                    audioConfigRate = 0;
                    audioConfigCh = 0;
                }
            }
        }

        void sendConfig() throws IOException {
            // S_CONFIG: [4B magic][4B encW][4B encH][4B rotation][4B touchW][4B touchH]
            byte[] cfg = new byte[24];
            putInt(cfg, 0, MAGIC);
            putInt(cfg, 4, encW);
            putInt(cfg, 8, encH);
            putInt(cfg, 12, rotation);
            putInt(cfg, 16, displayW);
            putInt(cfg, 20, displayH);
            sendPacket(S_CONFIG, cfg, 0, cfg.length);
        }

        int encodeLoop() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long startNs = System.nanoTime();
            boolean gotFrame = false;
            int lastVol = -1, lastVolMax = -1;
            long lastVolPollNs = 0L;
            while (alive) {
                if (displayChangePending) {
                    displayChangePending = false;
                    log("restart encoder for rotation/size change");
                    return ENC_DISPLAY_CHANGED;
                }
                try {
                    pumpAudio();
                } catch (IOException ioe) {
                    log("send audio failed: " + describe(ioe));
                    alive = false;
                    return ENC_SOCKET_DEAD;
                }
                long volNow = System.nanoTime();
                if (volNow - lastVolPollNs >= 250_000_000L) {
                    lastVolPollNs = volNow;
                    int cur = AudioVolume.getVolume();
                    int max = AudioVolume.getMaxVolume();
                    if (cur >= 0 && max > 0 && (cur != lastVol || max != lastVolMax)) {
                        lastVol = cur;
                        lastVolMax = max;
                        byte[] vp = new byte[8];
                        putInt(vp, 0, cur);
                        putInt(vp, 4, max);
                        try {
                            sendPacket(S_VOLUME, vp, 0, vp.length);
                        } catch (IOException ioe) {
                            log("send volume failed: " + describe(ioe));
                            alive = false;
                            return ENC_SOCKET_DEAD;
                        }
                    }
                }
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, 10000L);
                } catch (Throwable t) {
                    log("dequeue failed: " + describe(t));
                    return ENC_FAILED;
                }
                if (idx >= 0) {
                    try {
                        ByteBuffer buf = codec.getOutputBuffer(idx);
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            try {
                                sendPacket(S_VIDEO, buf, info.presentationTimeUs, info.flags, info.size);
                            } catch (IOException ioe) {
                                log("send failed: " + describe(ioe));
                                alive = false;
                                return ENC_SOCKET_DEAD;
                            }
                            gotFrame = true;
                        }
                    } catch (Throwable t) {
                        log("output buffer failed: " + describe(t));
                        return ENC_FAILED;
                    } finally {
                        try { codec.releaseOutputBuffer(idx, false); } catch (Throwable ignored) {}
                    }
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try { log("output format " + codec.getOutputFormat()); } catch (Throwable ignored) {}
                }
                if (!gotFrame && System.nanoTime() - startNs > 4_000_000_000L) {
                    log("no encoded frame within 4s");
                    return ENC_FAILED;
                }
            }
            return ENC_SOCKET_DEAD;
        }

        /** 视频包：[5B type+len][8B ptsUs][4B flags][H.264 Annex-B]，一次 write 发出。 */
        private void sendPacket(byte type, ByteBuffer data, long ptsUs, int flags, int size) throws IOException {
            int payloadLen = 12 + size;
            int total = 5 + payloadLen;
            if (txBuf.length < total) {
                txBuf = new byte[Math.max(total, txBuf.length * 2)];
            }
            byte[] b = txBuf;
            b[0] = type;
            putInt(b, 1, payloadLen);
            putLong(b, 5, ptsUs);
            putInt(b, 13, flags);
            data.get(b, 17, size);
            out.write(b, 0, total);
        }

        private void sendPacket(byte type, byte[] data, int off, int len) throws IOException {
            int payloadLen = len;
            int total = 5 + len;
            if (txBuf.length < total) {
                txBuf = new byte[Math.max(total, txBuf.length * 2)];
            }
            byte[] b = txBuf;
            b[0] = type;
            putInt(b, 1, payloadLen);
            System.arraycopy(data, off, b, 5, len);
            out.write(b, 0, total);
        }

        void closeQuietly() {
            alive = false;
            synchronized (micLock) {
                micGeneration++;
                micRestartScheduled = false;
                micEnabled = false;
                micState = -2;
                if (micCapture != null) {
                    micCapture.stop();
                    micCapture = null;
                }
            }
            audioQueue.clear();
            try { socket.close(); } catch (Throwable ignored) {}
            cleanupEncoder();
        }
    }

    private static MediaCodec newEncoder(String codecName) throws IOException {
        if (codecName == null) return MediaCodec.createEncoderByType("video/avc");
        return MediaCodec.createByCodecName(codecName);
    }

    /**
     * 编码参数：
     * 0 最精简 60fps（仅必要键 + 8Mbps）；1 加 CBR/Baseline 60fps；2 完整版 60M CBR High 60fps；
     * 3 8M High 60fps；4 30fps 完整参数默认 profile；5 最精简 30fps（电视首选）；6 Baseline+CBR 30fps。
     * 所有模式都显式写入 KEY_BIT_RATE —— 华为 EMUI 10（API 29）等编码器缺码率会在 configure 直接失败。
     */
    private static MediaFormat buildFormat(int width, int height, int mode) {
        MediaFormat f = new MediaFormat();
        f.setString(MediaFormat.KEY_MIME, "video/avc");
        f.setInteger(MediaFormat.KEY_WIDTH, width);
        f.setInteger(MediaFormat.KEY_HEIGHT, height);
        boolean fps30 = (mode == 4 || mode == 5 || mode == 6);
        int fps = fps30 ? 30 : 60;
        f.setInteger(MediaFormat.KEY_BIT_RATE, mode == 2 ? 60_000_000 : 8_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, 0x7F000789); // COLOR_FormatSurface
        // 极简版没有 request-sync 控制通道；I 帧间隔设 2s，旋转重建解码器/漏首帧时能快速自愈。
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        if (mode == 0 || mode == 5) return f;
        tryInt(f, MediaFormat.KEY_PRIORITY, 0);
        tryFloat(f, MediaFormat.KEY_OPERATING_RATE, (float) fps);
        tryLong(f, MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000L);
        tryInt(f, "latency", 1);
        tryInt(f, MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        tryInt(f, "max-b-frames", 0);
        tryFloat(f, "max-fps-to-encoder", (float) fps);
        if (mode == 1 || mode == 6) {
            tryInt(f, MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        } else if (mode == 2 || mode == 3) {
            tryInt(f, MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            tryInt(f, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            tryInt(f, MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            tryInt(f, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        }
        return f;
    }

    private static void tryInt(MediaFormat f, String k, int v) { try { f.setInteger(k, v); } catch (Throwable ignored) {} }
    private static void tryFloat(MediaFormat f, String k, float v) { try { f.setFloat(k, v); } catch (Throwable ignored) {} }
    private static void tryLong(MediaFormat f, String k, long v) { try { f.setLong(k, v); } catch (Throwable ignored) {} }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }
}