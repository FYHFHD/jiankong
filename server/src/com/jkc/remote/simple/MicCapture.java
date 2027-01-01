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
 * 麦克风采集（v0.4.2）：
 * - Android 11+（SDK >= 30）：ADB Shell 自带 RECORD_AUDIO，直接用系统原生 AudioRecord(MIC) 采集。
 * - Android 9/10（SDK <= 29）：AOSP Shell 没有 RECORD_AUDIO，直接采集必被拒。
 *   控制端会通过 ADB 自动安装并授权「简控麦克风助手」APK（com.jkc.mic），由它用原生 AudioRecord(MIC) 采集，
 *   经本机回环 127.0.0.1:5560 把 PCM 交给这里；本类收到后仍复用现有视频 TCP 连接（S_AUDIO 包）发给控制端。
 *   127.0.0.1:5560 只在本机回环监听，不对外网/局域网开放，也不是独立音频传音端口。
 *
 * 采集失败只回调 onMicFailed，不影响视频/触控/音量同步。
 */
final class MicCapture implements Runnable {
    interface Sink {
        void onMicReady(int rate, int channels);
        void onMicFailed(String error);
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

    void stop() {
        running = false;
        ServerSocket ss = helperServer;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        Socket hs = helperSocket;
        if (hs != null) {
            try { hs.close(); } catch (Throwable ignored) {}
        }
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

    /** Android 9/10：从本机回环接「简控麦克风助手」的 PCM 流。 */
    private void runHelperBridge() {
        ServerSocket ss = null;
        Socket sock = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), HELPER_PORT));
            helperServer = ss;
            ss.setSoTimeout(20000);
            log("mic helper bridge listening on 127.0.0.1:" + HELPER_PORT + " sdk=" + Build.VERSION.SDK_INT);
            try {
                sock = ss.accept();
            } catch (SocketTimeoutException te) {
                if (running) {
                    log("mic helper not connected within 20s (is com.jkc.mic installed & granted?)");
                    sink.onMicFailed("mic helper not connected");
                }
                return;
            }
            helperSocket = sock;
            sock.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(sock.getInputStream());
            int magic = in.readInt();
            int rate = in.readInt();
            int channels = in.readInt();
            int bits = in.readInt();
            if (magic != MIC_MAGIC) {
                log("mic helper bad magic 0x" + Integer.toHexString(magic));
                if (running) sink.onMicFailed("mic helper bad header");
                return;
            }
            if (rate <= 0 || channels <= 0 || channels > 2 || bits != 16) {
                log("mic helper audio unavailable (rate=" + rate + " ch=" + channels + " bits=" + bits
                        + "; RECORD_AUDIO denied or mic missing?)");
                if (running) sink.onMicFailed("helper mic unavailable");
                return;
            }
            log("mic helper stream started " + rate + "Hz " + channels + "ch source=MIC");
            sink.onMicReady(rate, channels);
            byte[] buf = new byte[Math.max(1024, (rate / 50) * channels * 2)];
            boolean sawSignal = false;
            long zeroSinceNs = 0L;
            int n;
            while (running && (n = in.read(buf)) > 0) {
                // v0.4.4：有信号后突然变成全零（例如系统语音助手/语音检测抢占麦克风、隐私静音），
                // 视为采集中断，交给上层自动重启；不改变用户开关状态。
                if (hasNonZeroPcm(buf, n)) {
                    sawSignal = true;
                    zeroSinceNs = 0L;
                } else if (sawSignal) {
                    long nowNs = System.nanoTime();
                    if (zeroSinceNs == 0L) {
                        zeroSinceNs = nowNs;
                    } else if (nowNs - zeroSinceNs > 2_500_000_000L) {
                        log("mic helper stream became digital silence for 2.5s (system muted/took over mic), restart capture");
                        if (running) sink.onMicFailed("digital silence");
                        return;
                    }
                }
                sink.offerAudio(buf, n);
            }
            if (running) {
                log("mic helper stream ended");
                sink.onMicFailed("helper stream ended");
            }
        } catch (Throwable t) {
            if (running) {
                String err = describe(t);
                log("mic helper bridge failed: " + err);
                sink.onMicFailed(err);
            }
        } finally {
            if (helperSocket == sock) helperSocket = null;
            if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
            if (helperServer == ss) helperServer = null;
            if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
        }
    }

    /** Android 11+：Shell 有 RECORD_AUDIO，直接原生 AudioRecord(MIC) 采集。 */
    private void runDirect() {
        AudioRecord rec = null;
        int rate = 0, channels = 0, source = 0;
        Throwable lastErr = null;
        // 优先系统麦克风 MIC；48k 立体声/单声道、44.1k 立体声/单声道依次回退；最后 DEFAULT 单声道兜底。
        int[][] candidates = {
                {48000, 2, SRC_MIC},
                {48000, 1, SRC_MIC},
                {44100, 2, SRC_MIC},
                {44100, 1, SRC_MIC},
                {48000, 1, SRC_DEFAULT},
                {44100, 1, SRC_DEFAULT}
        };
        for (int[] c : candidates) {
            if (!running) return;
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
                rec = r;
                record = r;
                rate = rRate;
                channels = rCh;
                source = rSrc;
                break;
            } catch (Throwable t) {
                lastErr = t;
                if (r != null) try { r.release(); } catch (Throwable ignored) {}
            }
        }
        if (rec == null) {
            String err = describe(lastErr);
            log("mic capture unavailable (RECORD_AUDIO denied or unsupported): " + err);
            if (running) sink.onMicFailed(err);
            return;
        }
        log("mic capture started " + rate + "Hz " + channels + "ch source="
                + (source == SRC_MIC ? "MIC" : "DEFAULT"));
        sink.onMicReady(rate, channels);
        byte[] buf = new byte[Math.max(1024, (rate / 50) * channels * 2)];
        boolean sawSignal = false;
        long zeroSinceNs = 0L;
        boolean failureReported = false;
        try {
            while (running) {
                int n;
                try {
                    n = rec.read(buf, 0, buf.length);
                } catch (Throwable t) {
                    log("mic read failed: " + describe(t));
                    break;
                }
                if (n > 0) {
                    // v0.4.4：有信号后突然全零超过 2.5 秒，视为被系统静音/语音助手抢占，自动重启采集。
                    if (hasNonZeroPcm(buf, n)) {
                        sawSignal = true;
                        zeroSinceNs = 0L;
                    } else if (sawSignal) {
                        long nowNs = System.nanoTime();
                        if (zeroSinceNs == 0L) {
                            zeroSinceNs = nowNs;
                        } else if (nowNs - zeroSinceNs > 2_500_000_000L) {
                            log("mic capture became digital silence for 2.5s (system muted/took over mic), restart capture");
                            failureReported = true;
                            sink.onMicFailed("digital silence");
                            break;
                        }
                    }
                    sink.offerAudio(buf, n);
                } else if (n < 0) {
                    log("mic read error " + n);
                    break;
                } else {
                    try { Thread.sleep(10L); } catch (InterruptedException ie) { break; }
                }
            }
        } finally {
            record = null;
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
            if (running && !failureReported) {
                log("mic capture stopped unexpectedly");
                sink.onMicFailed("capture stopped");
            }
        }
    }

    private static boolean hasNonZeroPcm(byte[] buf, int len) {
        int n = Math.min(len, buf == null ? 0 : buf.length);
        for (int i = 0; i < n; i++) {
            if (buf[i] != 0) return true;
        }
        return false;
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
