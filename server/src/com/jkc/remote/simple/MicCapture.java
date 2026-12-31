package com.jkc.remote.simple;

import android.media.AudioFormat;
import android.media.AudioRecord;

/**
 * 麦克风采集（v0.4.1）：
 * 不再开独立音频端口、不再用 REMOTE_SUBMIX，而是用系统原生 AudioRecord 麦克风接口（MIC / DEFAULT）
 * 采集目标机周围/扬声器外放声音，由 Server 在现有视频 TCP 连接上以 S_AUDIO 包发送给控制端播放。
 *
 * 采集失败（典型：Android 9/10 的 Shell 进程没有 RECORD_AUDIO 权限）只回调 onMicFailed，不影响视频/触控/音量同步。
 */
final class MicCapture implements Runnable {
    interface Sink {
        void onMicReady(int rate, int channels);
        void onMicFailed(String error);
        void offerAudio(byte[] data, int len);
    }

    private static final int SRC_MIC = 1;      // MediaRecorder.AudioSource.MIC
    private static final int SRC_DEFAULT = 0;  // MediaRecorder.AudioSource.DEFAULT（部分设备兜底）

    private final Sink sink;
    private volatile boolean running = true;
    private volatile AudioRecord record;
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
        AudioRecord r = record;
        if (r != null) {
            try { r.stop(); } catch (Throwable ignored) {}
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    @Override public void run() {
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
            if (running) {
                log("mic capture stopped unexpectedly");
                sink.onMicFailed("capture stopped");
            }
        }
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
