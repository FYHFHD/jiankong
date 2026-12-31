package com.jkc.remote.simple;

import android.media.AudioFormat;
import android.media.AudioRecord;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 极简音频服务（v0.4.0）：独立 TCP 5558，目标机系统播放声音（REMOTE_SUBMIX）→ 原始 PCM（16-bit，48k/44.1k 立体声或单声道）→ 控制端 AudioTrack 播放。
 *
 * 协议（大端）：
 *   服务端 -> 客户端，连接后先发 16 字节头：[4B magic "JKCA"][4B sampleRate][4B channels][4B bits=16]
 *   之后连续原始 PCM 字节流。若目标机系统不允许采集（Android 10 及以下无 CAPTURE_AUDIO_OUTPUT 权限），
 *   头里 sampleRate=0，客户端记日志但不影响视频/触控。
 */
public final class AudioServer {
    public static final int DEFAULT_PORT = 5558;
    private static final int MAGIC = 0x4A4B4341; // "JKCA"
    private static final int REMOTE_SUBMIX = 8;

    private AudioServer() {}

    static void startAsync(int port) {
        if (port <= 0 || port > 65535) port = DEFAULT_PORT;
        Thread t = new Thread(new StreamServer(port), "jkc-simple-audio");
        t.setDaemon(true);
        t.start();
    }

    private static final class StreamServer implements Runnable {
        final int port;
        volatile Socket active;

        StreamServer(int port) { this.port = port; }

        @Override public void run() {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", port));
                log("audio listening on 0.0.0.0:" + port);
                while (true) {
                    final Socket s = ss.accept();
                    try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
                    Socket old = active;
                    active = s;
                    if (old != null) try { old.close(); } catch (Throwable ignored) {}
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() { handle(s); }
                    }, "jkc-simple-audio-session");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (Throwable t) {
                log("audio server error: " + describe(t));
            } finally {
                if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
            }
        }

        private void handle(Socket s) {
            AudioRecord rec = null;
            try {
                log("audio client connected " + s.getRemoteSocketAddress());
                OutputStream out = s.getOutputStream();
                int rate = 0, channels = 0;
                Throwable lastErr = null;
                int[][] candidates = {{48000, 2}, {44100, 2}, {48000, 1}, {44100, 1}};
                for (int[] c : candidates) {
                    int chMask = c[1] == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                    AudioRecord r = null;
                    try {
                        int min = AudioRecord.getMinBufferSize(c[0], chMask, AudioFormat.ENCODING_PCM_16BIT);
                        if (min <= 0) continue;
                        r = new AudioRecord(REMOTE_SUBMIX, c[0], chMask,
                                AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 8192));
                        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                            throw new IllegalStateException("AudioRecord state=" + r.getState());
                        }
                        r.startRecording();
                        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                            throw new IllegalStateException("AudioRecord not recording state=" + r.getRecordingState());
                        }
                        rec = r;
                        rate = c[0];
                        channels = c[1];
                        break;
                    } catch (Throwable t) {
                        lastErr = t;
                        if (r != null) try { r.release(); } catch (Throwable ignored) {}
                    }
                }

                byte[] hdr = new byte[16];
                putInt(hdr, 0, MAGIC);
                putInt(hdr, 4, rate);
                putInt(hdr, 8, channels);
                putInt(hdr, 12, 16);
                out.write(hdr);
                out.flush();
                if (rec == null) {
                    log("audio capture unavailable (REMOTE_SUBMIX denied or unsupported): " + describe(lastErr));
                    return;
                }
                log("audio capture started " + rate + "Hz " + channels + "ch source=REMOTE_SUBMIX");
                byte[] buf = new byte[Math.max(2048, (rate / 50) * channels * 2)];
                while (active == s && !s.isClosed()) {
                    int n;
                    try {
                        n = rec.read(buf, 0, buf.length);
                    } catch (Throwable t) {
                        log("audio read failed: " + describe(t));
                        break;
                    }
                    if (n > 0) {
                        try {
                            out.write(buf, 0, n);
                        } catch (Throwable t) {
                            break;
                        }
                    } else if (n < 0) {
                        log("audio read error " + n);
                        break;
                    } else {
                        try { Thread.sleep(10L); } catch (InterruptedException ignored) { break; }
                    }
                }
            } catch (Throwable t) {
                log("audio session ended: " + describe(t));
            } finally {
                if (rec != null) {
                    try { rec.stop(); } catch (Throwable ignored) {}
                    try { rec.release(); } catch (Throwable ignored) {}
                }
                try { s.close(); } catch (Throwable ignored) {}
                if (active == s) active = null;
                log("audio client disconnected");
            }
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static String describe(Throwable t) {
        if (t == null) return "null";
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + m;
    }

    private static void log(String msg) {
        System.out.println("[JKC-SIMPLE-AUDIO] " + msg);
        System.out.flush();
    }
}
