package com.jkc.remote.simple;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.view.Surface;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * 极简远端服务端：只做两件事——屏幕采集编码 + 触控注入。
 *
 * 码率：优先不设码率（系统自动），只有 ROM 拒绝自动配置时才逐级回退到带码率的硬件编码配置。
 * 协议（大端）：
 *   服务端 -> 客户端 (TCP 5556)
 *     S_CONFIG=16: [1B type][4B len=16][4B magic "JKS1"][4B width][4B height][4B rotation]
 *     S_VIDEO=17 : [1B type][4B len=12+N][8B ptsUs][4B flags][N 字节 H.264 Annex-B]
 *   触控独立 TCP 5557，见 TouchServer。
 *
 * 启动：命令行参数 1 = 视频端口（默认 5556），触控端口 = 视频端口 + 1。
 */
public final class Server {
    public static final int DEFAULT_PORT = 5556;
    private static final byte S_CONFIG = 16;
    private static final byte S_VIDEO = 17;
    private static final int MAGIC = 0x4A4B5331;

    private Server() {}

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
                try {
                    session.run();
                } catch (Throwable t) {
                    log("session ended: " + t);
                } finally {
                    session.closeQuietly();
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

    /** 编码器候选：全部显式给出码率（部分 EMUI/OMX 编码器缺码率会直接 configure 失败）。 */
    private static final String[] ENCODER_MODES = {
            "CBR-8M-essential-60fps",
            "CBR-8M-baseline-60fps",
            "CBR-60M-high-60fps",
            "CBR-8M-high-60fps",
            "CBR-8M-default-30fps"
    };

    private static IBinder createDisplay() throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        boolean own = Build.VERSION.SDK_INT < 30
                || (Build.VERSION.SDK_INT == 30 && !"S".equals(Build.VERSION.CODENAME));
        Method m = sc.getMethod("createDisplay", String.class, boolean.class);
        return (IBinder) m.invoke(null, "jkc-simple", own);
    }

    private static void setDisplaySurface(IBinder display, Surface surface, int layerStack, int w, int h) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Method open = sc.getMethod("openTransaction");
        Method close = sc.getMethod("closeTransaction");
        Method setSurface = sc.getMethod("setDisplaySurface", IBinder.class, Surface.class);
        Method setProjection = sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
        Method setLayerStack = sc.getMethod("setDisplayLayerStack", IBinder.class, int.class);
        open.invoke(null);
        try {
            setSurface.invoke(null, display, surface);
            setProjection.invoke(null, display, 0, new Rect(0, 0, w, h), new Rect(0, 0, w, h));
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

    private static final class DisplaySpec {
        int width, height, rotation, layerStack;
    }

    // ---------------- 极简视频会话 ----------------

    private static final class Session {
        final Socket socket;
        final OutputStream out;
        byte[] txBuf = new byte[64 * 1024];
        volatile boolean alive = true;
        volatile boolean displayChangePending;
        volatile int width, height, rotation, layerStack;
        int baseWidth, baseHeight, baseRotation;
        boolean baseKnown;
        MediaCodec codec;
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
            width = sz[0];
            height = sz[1];
            rotation = d.rotation;
            layerStack = d.layerStack;
            if (width <= 0 || height <= 0) throw new IOException("bad display size " + d.width + "x" + d.height);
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
                                    || sz[0] != width || sz[1] != height) {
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
            applyDisplaySpec(getDisplaySpec());
            startDisplayWatcher();
            while (alive) {
                log("display " + width + "x" + height + " rotation=" + rotation + " layerStack=" + layerStack);
                displayChangePending = false;
                boolean restart;
                try {
                    Throwable mirrorErr = null;
                    if (hasMirrorDisplayApi()) {
                        try {
                            codec = createMirrorEncoder(width, height);
                            log("encoder started " + codec.getName() + " " + width + "x" + height + " via DisplayManager mirror");
                        } catch (Throwable me) {
                            mirrorErr = me;
                            codec = null;
                            releaseVirtualDisplay();
                            log("DisplayManager mirror unavailable, fallback SurfaceControl: " + describe(me));
                        }
                    }
                    if (codec == null) {
                        try {
                            display = createDisplay();
                            codec = createEncoder(width, height, display, layerStack);
                            log("encoder started " + codec.getName() + " " + width + "x" + height + " via SurfaceControl");
                        } catch (Throwable se) {
                            throw new IOException("创建虚拟显示/编码器失败: "
                                    + (mirrorErr == null ? "" : "DisplayManager=" + describe(mirrorErr) + "; ")
                                    + "SurfaceControl=" + describe(se));
                        }
                    }
                    sendConfig();
                    restart = encodeLoop();
                } finally {
                    releaseVirtualDisplay();
                    try { if (codec != null) codec.stop(); } catch (Throwable ignored) {}
                    try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
                    codec = null;
                    if (display != null) {
                        try { destroyDisplay(display); } catch (Throwable ignored) {}
                        display = null;
                    }
                }
                if (!alive || !restart) break;
                try { Thread.sleep(80L); } catch (InterruptedException ignored) {}
                applyDisplaySpec(getDisplaySpec());
            }
        }

        /** Android 14+：先启动编码器拿到输入 Surface，再用 DisplayManager 创建自动镜像虚拟显示。 */
        MediaCodec createMirrorEncoder(int width, int height) throws Exception {
            // 方法不存在（Android 13 及以下）立刻抛出，让调用方快速回退 SurfaceControl。
            Class.forName("android.hardware.display.DisplayManager").getMethod("createVirtualDisplay",
                    String.class, int.class, int.class, int.class, Surface.class);
            Throwable last = null;
            for (int mode = 0; mode < ENCODER_MODES.length; mode++) {
                MediaCodec c = null;
                Surface inputSurface = null;
                VirtualDisplay vd = null;
                String step = "create";
                try {
                    MediaFormat fmt = buildFormat(width, height, mode);
                    c = MediaCodec.createEncoderByType("video/avc");
                    step = "configure";
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    step = "createInputSurface";
                    inputSurface = c.createInputSurface();
                    step = "start";
                    c.start();
                    step = "createVirtualDisplay";
                    vd = createMirrorDisplay(width, height, inputSurface);
                    virtualDisplay = vd;
                    log("encoder started via " + ENCODER_MODES[mode]);
                    return c;
                } catch (Throwable t) {
                    last = t;
                    log("mirror encoder failed via " + ENCODER_MODES[mode] + "@" + step + ": " + describe(t));
                    if (vd != null) try { vd.release(); } catch (Throwable ignored) {}
                    if (inputSurface != null) try { inputSurface.release(); } catch (Throwable ignored) {}
                    if (c != null) {
                        try { c.stop(); } catch (Throwable ignored) {}
                        try { c.release(); } catch (Throwable ignored) {}
                    }
                }
            }
            throw new IOException("DisplayManager mirror all encoder configs failed, last=" + describe(last));
        }

        void releaseVirtualDisplay() {
            VirtualDisplay vd = virtualDisplay;
            virtualDisplay = null;
            if (vd != null) {
                try { vd.release(); } catch (Throwable ignored) {}
            }
        }

        void sendConfig() throws IOException {
            // S_CONFIG=16: [4B magic][4B width][4B height][4B rotation]
            byte[] cfg = new byte[16];
            putInt(cfg, 0, MAGIC);
            putInt(cfg, 4, width);
            putInt(cfg, 8, height);
            putInt(cfg, 12, rotation);
            sendPacket(S_CONFIG, cfg, 0, cfg.length);
        }

        boolean encodeLoop() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (alive) {
                if (displayChangePending) {
                    displayChangePending = false;
                    log("restart encoder for rotation/size change");
                    return true;
                }
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, 10000L);
                } catch (Throwable t) {
                    log("dequeue failed", t);
                    return false;
                }
                if (idx >= 0) {
                    try {
                        ByteBuffer buf = codec.getOutputBuffer(idx);
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            sendPacket(S_VIDEO, buf, info.presentationTimeUs, info.flags, info.size);
                        }
                    } catch (Throwable t) {
                        log("send failed", t);
                        alive = false;
                    } finally {
                        try { codec.releaseOutputBuffer(idx, false); } catch (Throwable ignored) {}
                    }
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try { log("output format " + codec.getOutputFormat()); } catch (Throwable ignored) {}
                }
            }
            return false;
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
            try { socket.close(); } catch (Throwable ignored) {}
            releaseVirtualDisplay();
            try { if (codec != null) codec.stop(); } catch (Throwable ignored) {}
            try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
            codec = null;
            if (display != null) {
                try { destroyDisplay(display); } catch (Throwable ignored) {}
                display = null;
            }
        }
    }

    private static MediaCodec createEncoder(int width, int height, IBinder display, int layerStack) throws Exception {
        Throwable last = null;
        for (int mode = 0; mode < ENCODER_MODES.length; mode++) {
            MediaCodec c = null;
            Surface inputSurface = null;
            String step = "create";
            try {
                MediaFormat fmt = buildFormat(width, height, mode);
                c = MediaCodec.createEncoderByType("video/avc");
                step = "configure";
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                step = "createInputSurface";
                inputSurface = c.createInputSurface();
                step = "setDisplaySurface";
                setDisplaySurface(display, inputSurface, layerStack, width, height);
                step = "start";
                c.start();
                log("encoder started via " + ENCODER_MODES[mode] + " codec=" + c.getName());
                return c;
            } catch (Throwable t) {
                last = t;
                log("encoder failed via " + ENCODER_MODES[mode] + "@" + step + ": " + describe(t));
                if (inputSurface != null) try { inputSurface.release(); } catch (Throwable ignored) {}
                if (c != null) {
                    try { c.stop(); } catch (Throwable ignored) {}
                    try { c.release(); } catch (Throwable ignored) {}
                }
            }
        }
        throw new IOException("all encoder configs failed, last=" + last);
    }

    /**
     * 5 组编码参数从兼容到稳妥依次尝试：
     * 0 最精简（仅必要键 + 8Mbps）；1 加 CBR/Baseline；2 完整版验证过的 60M CBR High；
     * 3 8M High；4 降到 30fps 默认 profile。
     * 所有模式都显式写入 KEY_BIT_RATE —— 华为 EMUI 10（API 29）等编码器缺码率会在 configure 直接失败。
     */
    private static MediaFormat buildFormat(int width, int height, int mode) {
        MediaFormat f = new MediaFormat();
        f.setString(MediaFormat.KEY_MIME, "video/avc");
        f.setInteger(MediaFormat.KEY_WIDTH, width);
        f.setInteger(MediaFormat.KEY_HEIGHT, height);
        int fps = (mode == 4) ? 30 : 60;
        f.setInteger(MediaFormat.KEY_BIT_RATE, mode == 2 ? 60_000_000 : 8_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, 0x7F000789); // COLOR_FormatSurface
        // 极简版没有 request-sync 控制通道；I 帧间隔设 2s，旋转重建解码器/漏首帧时能快速自愈。
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        if (mode == 0) return f;
        tryInt(f, MediaFormat.KEY_PRIORITY, 0);
        tryFloat(f, MediaFormat.KEY_OPERATING_RATE, (float) fps);
        tryLong(f, MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000L);
        tryInt(f, "latency", 1);
        tryInt(f, MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        tryInt(f, "max-b-frames", 0);
        tryFloat(f, "max-fps-to-encoder", (float) fps);
        if (mode == 1) {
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