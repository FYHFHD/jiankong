package com.jkc.remote.simple;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Build;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * 麦克风采集（v0.4.7）：
 * - 只做一件事：把麦克风 PCM 原样交给上层发送；不做任何人声/杂音/静音/音量等内容检测。
 * - 传音开关由用户手动控制；开启后采集线程不会因为读取异常、回环断开或助手掉线而退出，
 *   只会在用户关闭传音（stop()）或连接断开时停止。
 * - Android 11+（SDK >= 30）：ADB Shell 自带 RECORD_AUDIO，直接用系统原生 AudioRecord(MIC) 采集。
 * - Android 9/10（SDK <= 29）：由控制端安装并授权「简控麦克风助手」APK（com.jkc.mic），
 *   助手用原生 AudioRecord(MIC) 采集后经本机回环 127.0.0.1:5560 持续送来 PCM；本类保持监听，
 *   助手断线/重连都不影响用户开关与播放端，重连后继续原样转发。
 */
final class MicCapture implements Runnable {
    interface Sink {
        void onMicReady(int rate, int channels);
        void offerAudio(byte[] data, int len);
    }

    private static final int SRC_MIC = 1;      // MediaRecorder.AudioSource.MIC
    private static final int SRC_DEFAULT = 0;  // MediaRecorder.AudioSource.DEFAULT（部分设备兜底）
    private static final int HELPER_PORT = 5560;
    private static final int MIC_MAGIC = 0x4A4B4341; // "JKCA"

    private final Sink sink;
    private volatile boolean running = true;
    private volatile AudioRecord record;
    private volatile ServerSocket helperServer;
    private volatile Socket helperSocket;
    private Thread thread;

    MicCapture(Sink sink) {
        this.sink = sink;
    }

    void start() {
        thread = new Thread(this, "jkc-mic-capture");
        thread.setDaemon(true);
        thread.start();
    }

    /** 只有用户关闭传音或连接断开才会调用；正常采集过程中不会调用。 */
    void stop() {
        running = false;
        closeQuietly(helperServer);
        helperServer = null;
        closeQuietly(helperSocket);
        helperSocket = null;
        AudioRecord r = record;
        if (r != null) {
            try { r.stop(); } catch (Throwable ignored) {}
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    @Override public void run() {
        if (Build.VERSION.SDK_INT < 30) {
            runHelperBridge();
        } else {
            runDirect();
        }
    }

    /** Android 9/10：常驻监听本机回环，助手断线/重连都不退出；只由 stop() 结束。 */
    private void runHelperBridge() {
        byte[] buf = null;
        while (running) {
            ServerSocket ss = null;
            Socket sock = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), HELPER_PORT));
                helperServer = ss;
                // 1s 超时只用来周期性检查 running，不代表采集失败，也不会关闭传音。
                ss.setSoTimeout(1000);
                log("mic helper bridge listening on 127.0.0.1:" + HELPER_PORT + " sdk=" + Build.VERSION.SDK_INT);
                while (running) {
                    sock = null;
                    try {
                        sock = ss.accept();
                    } catch (SocketTimeoutException te) {
                        continue;
                    }
                    if (!running) break;
                    helperSocket = sock;
                    sock.setTcpNoDelay(true);
                    try {
                        DataInputStream in = new DataInputStream(sock.getInputStream());
                        int magic = in.readInt();
                        int rate = in.readInt();
                        int channels = in.readInt();
                        int bits = in.readInt();
                        if (magic != MIC_MAGIC) {
                            log("mic helper bad magic 0x" + Integer.toHexString(magic) + " (keep listening)");
                        } else if (rate <= 0 || channels <= 0 || channels > 2 || bits != 16) {
                            log("mic helper audio unavailable (rate=" + rate + " ch=" + channels
                                    + " bits=" + bits + "; keep listening)");
                        } else {
                            log("mic helper stream started " + rate + "Hz " + channels
                                    + "ch source=MIC (continuous)");
                            sink.onMicReady(rate, channels);
                            if (buf == null || buf.length < (rate / 50) * channels * 2) {
                                buf = new byte[Math.max(1024, (rate / 50) * channels * 2)];
                            }
                            int n;
                            // 原样转发每一块 PCM；不检查是否全零、是否有声音/杂音，读到断开为止。
                            while (running && (n = in.read(buf)) > 0) {
                                sink.offerAudio(buf, n);
                            }
                            if (running) log("mic helper stream interrupted (keep listening for reconnect)");
                        }
                    } catch (Throwable t) {
                        if (running) log("mic helper stream error: " + describe(t) + " (keep listening)");
                    } finally {
                        if (helperSocket == sock) helperSocket = null;
                        closeQuietly(sock);
                    }
                }
            } catch (Throwable t) {
                if (running) log("mic helper bridge unavailable: " + describe(t) + " (retry)");
            } finally {
                if (helperServer == ss) helperServer = null;
                closeQuietly(ss);
            }
            if (running) sleepQuietly(300L);
        }
    }

    /** Android 11+：Shell 有 RECORD_AUDIO，直接原生 AudioRecord(MIC) 持续采集；出错自动重开，不退出。 */
    private void runDirect() {
        byte[] buf = null;
        long lastLogNs = 0L;
        while (running) {
            DirectRecord dr = null;
            try {
                dr = openDirectRecord(lastLogNs);
                if (dr == null) {
                    lastLogNs = System.nanoTime();
                    sleepQuietly(500L);
                    continue;
                }
                lastLogNs = 0L;
                final AudioRecord rec = dr.record;
                record = rec;
                log("mic capture started " + dr.rate + "Hz " + dr.channels + "ch source="
                        + (dr.source == SRC_MIC ? "MIC" : "DEFAULT") + " (continuous)");
                sink.onMicReady(dr.rate, dr.channels);
                int chunk = Math.max(1024, (dr.rate / 50) * dr.channels * 2);
                if (buf == null || buf.length < chunk) buf = new byte[chunk];
                boolean interrupted = false;
                while (running) {
                    int n;
                    try {
                        n = rec.read(buf, 0, buf.length);
                    } catch (Throwable t) {
                        log("mic read failed: " + describe(t) + " (reopening capture)");
                        interrupted = true;
                        break;
                    }
                    if (n > 0) {
                        // 原样转发：不判断人声、杂音、静音或音量大小。
                        sink.offerAudio(buf, n);
                    } else if (n < 0) {
                        log("mic read error " + n + " (reopening capture)");
                        interrupted = true;
                        break;
                    } else {
                        sleepQuietly(5L);
                    }
                }
                if (running && interrupted) {
                    log("mic capture reopening without touching switch");
                    sleepQuietly(200L);
                }
            } finally {
                if (dr != null) {
                    if (record == dr.record) record = null;
                    try { dr.record.stop(); } catch (Throwable ignored) {}
                    try { dr.record.release(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static final class DirectRecord {
        AudioRecord record;
        int rate, channels, source;
    }

    /** 打开系统原生 AudioRecord；失败返回 null（调用方会持续重试，不关闭开关）。 */
    private DirectRecord openDirectRecord(long lastLogNs) {
        // 优先系统麦克风 MIC；48k 立体声/单声道、44.1k 立体声/单声道依次回退；最后 DEFAULT 单声道兜底。
        int[][] candidates = {
                {48000, 2, SRC_MIC},
                {48000, 1, SRC_MIC},
                {44100, 2, SRC_MIC},
                {44100, 1, SRC_MIC},
                {48000, 1, SRC_DEFAULT},
                {44100, 1, SRC_DEFAULT}
        };
        Throwable lastErr = null;
        for (int[] c : candidates) {
            if (!running) return null;
            int rRate = c[0], rCh = c[1], rSrc = c[2];
            int mask = rCh == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
            AudioRecord r = null;
            try {
                int min = AudioRecord.getMinBufferSize(rRate, mask, AudioFormat.ENCODING_PCM_16BIT);
                if (min <= 0) continue;
                r = new AudioRecord(rSrc, rRate, mask, AudioFormat.ENCODING_PCM_16BIT,
                        Math.max(min * 2, 4096));
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("AudioRecord state=" + r.getState());
                }
                r.startRecording();
                if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("AudioRecord not recording state=" + r.getRecordingState());
                }
                DirectRecord dr = new DirectRecord();
                dr.record = r;
                dr.rate = rRate;
                dr.channels = rCh;
                dr.source = rSrc;
                return dr;
            } catch (Throwable t) {
                lastErr = t;
                if (r != null) try { r.release(); } catch (Throwable ignored) {}
            }
        }
        long now = System.nanoTime();
        if (lastLogNs == 0L || now - lastLogNs > 2_000_000_000L) {
            log("mic capture unavailable (RECORD_AUDIO denied or unsupported): " + describe(lastErr)
                    + " (retrying)");
        }
        return null;
    }

    private static void closeQuietly(ServerSocket ss) {
        if (ss == null) return;
        try { ss.close(); } catch (Throwable ignored) {}
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (Throwable ignored) {}
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static String describe(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + m;
    }

    private static void log(String msg) {
        System.out.println("[JKC-SIMPLE-AUDIO] " + msg);
        System.out.flush();
    }
}
