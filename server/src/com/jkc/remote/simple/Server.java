package com.jkc.remote.simple;

import android.graphics.Rect;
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
                + " sdk=" + Build.VERSION.SDK_INT + " device=" + Build.MANUFACTURER + " " + Build.MODEL);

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
                    display = createDisplay();
                    // v0.1.2 修复：华为 OMX 编码器缺 KEY_I_FRAME_INTERVAL 会直接 configure 报 0x80001001。
                    codec = createEncoder(width, height, display, layerStack);
                    log("encoder started " + codec.getName() + " " + width + "x" + height);
                    sendConfig();
                    restart = encodeLoop();
                } finally {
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
        String[] names = {
                "auto-default(no bitrate)",
                "auto-CQ-quality90(no bitrate)",
                "proven-CBR-high-8M",
                "proven-CBR-8M"
        };
        Throwable last = null;
        for (int mode = 0; mode < names.length; mode++) {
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
                log("encoder started via " + names[mode] + " codec=" + c.getName());
                return c;
            } catch (Throwable t) {
                last = t;
                log("encoder failed via " + names[mode] + "@" + step + ": " + t);
                if (inputSurface != null) try { inputSurface.release(); } catch (Throwable ignored) {}
                if (c != null) {
                    try { c.stop(); } catch (Throwable ignored) {}
                    try { c.release(); } catch (Throwable ignored) {}
                }
            }
        }
        throw new IOException("all encoder configs failed, last=" + last);
    }

    /** mode 0/1 不写码率让系统自动；mode 2/3 复用完整版验证过的 CBR 8Mbps 配置（仅作兜底）。 */
    private static MediaFormat buildFormat(int width, int height, int mode) {
        MediaFormat f = new MediaFormat();
        f.setString(MediaFormat.KEY_MIME, "video/avc");
        f.setInteger(MediaFormat.KEY_WIDTH, width);
        f.setInteger(MediaFormat.KEY_HEIGHT, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, 0x7F000789); // COLOR_FormatSurface
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        // 极简版没有 request-sync 控制通道；I 帧间隔设 2s，旋转重建解码器/漏首帧时能快速自愈。
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        tryInt(f, MediaFormat.KEY_PRIORITY, 0);
        tryFloat(f, MediaFormat.KEY_OPERATING_RATE, 60f);
        tryLong(f, MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000L);
        tryInt(f, "latency", 1);
        if (mode == 1) {
            tryInt(f, MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
            tryInt(f, "quality", 90);
        } else if (mode >= 2) {
            f.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000);
            tryInt(f, MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            tryInt(f, "max-b-frames", 0);
            tryFloat(f, "max-fps-to-encoder", 60f);
        }
        if (mode == 2) {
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