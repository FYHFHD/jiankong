package com.jkc.remote.simple;

import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * 极简触控/按键服务：独立 TCP 5557，只做触控注入（多指/滑动/点击）与三大金刚键（返回/主页/多任务）。
 * 协议（大端）：
 *   触控 type=2: [4B action][4B count][count * (4B id, 4B x, 4B y)]
 *   按键 type=3: [4B action][4B keyCode]
 *   音量 type=4: [4B level][4B max]（客户端按本地音量比例发送，服务端按目标机最大音量等比换算后写 STREAM_MUSIC）
 *   麦克风传音开关 type=5: [4B enabled]（1=开启目标机麦克风采集，0=关闭；不重启视频/触控）
 *   延迟探测 type=6: [8B seq] → 服务端原样回显 type=7: [8B seq]（控制端统计面板测 RTT，不经过视频通道）
 */
public final class TouchServer {
    public static final int DEFAULT_PORT = 5557;
    private static final byte C_TOUCH = 2;
    private static final byte C_KEY = 3;
    private static final byte C_VOLUME = 4;
    private static final byte C_AUDIO_MIC = 5;
    private static final byte C_PING = 6;
    private static final byte S_PONG = 7;

    private TouchServer() {}

    static void startAsync(int port) {
        if (port <= 0 || port > 65535) port = DEFAULT_PORT;
        Thread t = new Thread(new TouchStreamServer(port), "jkc-simple-touch");
        t.setDaemon(true);
        t.start();
    }

    private static IBinder getService(String name) throws Exception {
        Method m = Class.forName("android.os.ServiceManager").getDeclaredMethod("getService", String.class);
        m.setAccessible(true);
        return (IBinder) m.invoke(null, name);
    }

    private static Object asInterface(String iface, IBinder binder) throws Exception {
        Class<?> stub = Class.forName(iface + "$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static final class InputInjector {
        final Object inputManager;
        final Method inject;
        final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[10];
        final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[10];
        long downTime;

        InputInjector() throws Exception {
            IBinder binder = getService("input");
            inputManager = asInterface("android.hardware.input.IInputManager", binder);
            inject = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            for (int i = 0; i < 10; i++) {
                MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
                props[i] = pp;
                MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                pc.pressure = 1.0f;
                pc.size = 1.0f;
                coords[i] = pc;
            }
        }

        void key(int action, int keyCode) {
            try {
                long now = SystemClock.uptimeMillis();
                KeyEvent ev = new KeyEvent(now, now, action, keyCode, 0, 0, -1, 0, 0,
                        InputDevice.SOURCE_KEYBOARD);
                inject.invoke(inputManager, ev, 0);
            } catch (Throwable t) {
                log("key inject failed action=" + action + " code=" + keyCode + ": " + t);
            }
        }

        void touch(int action, int count, int[] ids, float[] xs, float[] ys) {
            try {
                long now = SystemClock.uptimeMillis();
                int masked = action & 0xff;
                if (masked == MotionEvent.ACTION_DOWN || downTime == 0) downTime = now;
                if (count > 10) count = 10;
                for (int i = 0; i < count; i++) {
                    props[i].id = ids[i];
                    coords[i].x = xs[i];
                    coords[i].y = ys[i];
                }
                MotionEvent ev = MotionEvent.obtain(downTime, now, action, count, props, coords,
                        0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                inject.invoke(inputManager, ev, 0);
                ev.recycle();
                if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) downTime = 0;
            } catch (Throwable t) {
                log("touch inject failed action=" + action + " pointers=" + count + ": " + t);
            }
        }
    }

    private static final class TouchStreamServer implements Runnable {
        final int port;
        volatile Socket active;

        TouchStreamServer(int port) {
            this.port = port;
        }

        @Override public void run() {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", port));
                log("touch listening on 0.0.0.0:" + port);
                while (true) {
                    final Socket s = ss.accept();
                    try {
                        s.setTcpNoDelay(true);
                    } catch (Throwable ignored) {}
                    Socket old = active;
                    active = s;
                    if (old != null) try { old.close(); } catch (Throwable ignored) {}
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() {
                            try {
                                handle(s);
                            } catch (Throwable t) {
                                log("touch session ended: " + t);
                            } finally {
                                try { s.close(); } catch (Throwable ignored) {}
                                if (active == s) active = null;
                            }
                        }
                    }, "jkc-simple-touch-session");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (Throwable t) {
                log("touch server error: " + t);
            } finally {
                if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
            }
        }

        private void handle(Socket s) throws Exception {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY); }
            catch (Throwable ignored) {}
            InputInjector injector = new InputInjector();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 512));
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            byte[] data = new byte[2048];
            ByteBuffer bb = ByteBuffer.wrap(data);
            int[] ids = new int[10];
            float[] xs = new float[10];
            float[] ys = new float[10];
            while (true) {
                int type;
                try { type = in.readUnsignedByte(); } catch (IOException eof) { return; }
                int len;
                try { len = in.readInt(); } catch (IOException eof) { return; }
                if (len < 0 || len > data.length) throw new IOException("bad touch len " + len);
                in.readFully(data, 0, len);
                bb.clear();
                bb.limit(len);
                if (type == C_KEY && len >= 8) {
                    injector.key(bb.getInt(), bb.getInt());
                    continue;
                }
                if (type == C_AUDIO_MIC && len >= 4) {
                    boolean en = bb.getInt() != 0;
                    log("mic switch from client: " + (en ? "ON" : "OFF"));
                    Server.setMicEnabledFromClient(en);
                    continue;
                }
                if (type == C_PING && len >= 8) {
                    // v0.4.6：原样回显 8B 序号，控制端参数面板用 RTT/2 估算网络延迟。
                    long seq = bb.getLong();
                    out.writeByte(S_PONG);
                    out.writeInt(8);
                    out.writeLong(seq);
                    out.flush();
                    continue;
                }
                if (type == C_VOLUME && len >= 8) {
                    int level = bb.getInt();
                    int max = bb.getInt();
                    if (max > 0) {
                        int targetMax = AudioVolume.getMaxVolume();
                        if (targetMax > 0) {
                            int target = (int) Math.round(level * (double) targetMax / max);
                            if (target < 0) target = 0;
                            if (target > targetMax) target = targetMax;
                            AudioVolume.setVolume(target);
                        }
                    }
                    continue;
                }
                if (type != C_TOUCH || len < 8) continue;
                int action = bb.getInt();
                int count = bb.getInt();
                if (count < 1 || count > 10 || len < 8 + count * 12) continue;
                boolean ok = true;
                for (int i = 0; i < count; i++) {
                    ids[i] = bb.getInt();
                    xs[i] = bb.getFloat();
                    ys[i] = bb.getFloat();
                    if (Float.isNaN(xs[i]) || Float.isNaN(ys[i])
                            || Float.isInfinite(xs[i]) || Float.isInfinite(ys[i])) ok = false;
                }
                if (ok) injector.touch(action, count, ids, xs, ys);
            }
        }
    }

    private static void log(String msg) {
        System.out.println("[JKC-SIMPLE-TOUCH] " + msg);
        System.out.flush();
    }
}