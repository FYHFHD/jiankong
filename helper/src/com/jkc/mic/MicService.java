package com.jkc.mic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 简控麦克风助手（v0.4.2；v0.4.4 改为 START_STICKY 自动重建）：
 * 由控制端通过 ADB 自动安装并 pm install -g 授权 RECORD_AUDIO，再由 am start-foreground-service 启动。
 * 只做一件事：用系统原生 AudioRecord(MIC) 采集声音，通过 127.0.0.1:5560 回环流式交给目标机上的简控服务端，
 * 服务端再复用现有视频 TCP 连接发给控制端（不新增局域网端口）。
 */
public class MicService extends Service {
    private static final String TAG = "JkcMicHelper";
    private static final int MAGIC = 0x4A4B4341; // "JKCA"
    private static final int DEFAULT_PORT = 5560;
    private static final int NOTIFY_ID = 1001;

    private volatile boolean running = false;
    private volatile Socket socket;
    private volatile AudioRecord record;
    private volatile Thread worker;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel("jkc_mic", "简控麦克风助手",
                        NotificationManager.IMPORTANCE_LOW);
                if (nm != null) nm.createNotificationChannel(ch);
                b = new Notification.Builder(this, "jkc_mic");
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("简控麦克风助手")
                    .setContentText("正在采集目标机麦克风声音");
            startForeground(NOTIFY_ID, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int port = DEFAULT_PORT;
        if (intent != null && intent.hasExtra("port")) {
            port = intent.getIntExtra("port", DEFAULT_PORT);
        }
        final int usePort = port;
        stopWorker();
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { work(usePort); }
        }, "jkc-mic-helper");
        worker = t;
        t.start();
        return START_STICKY; // v0.4.4：被系统回收时自动重建，不因中途停止而永久断音
    }

    private void stopWorker() {
        running = false;
        Socket s = socket;
        socket = null;
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try { r.stop(); } catch (Throwable ignored) {}
        }
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
    }

    private void work(int port) {
        Socket s = null;
        AudioRecord rec = null;
        boolean wasRunning = running;
        try {
            // 等服务端 127.0.0.1:5560 就绪（最多 10 秒）。
            for (int i = 0; i < 200 && running; i++) {
                Socket cand = null;
                try {
                    cand = new Socket();
                    cand.setTcpNoDelay(true);
                    cand.connect(new InetSocketAddress("127.0.0.1", port), 500);
                    s = cand;
                    socket = cand;
                    break;
                } catch (Throwable e) {
                    if (cand != null) try { cand.close(); } catch (Throwable ignored) {}
                    if (i == 199) Log.w(TAG, "connect loopback failed", e);
                    try { Thread.sleep(100L); } catch (InterruptedException ie) { return; }
                }
            }
            if (s == null) {
                Log.w(TAG, "server loopback not ready");
                return;
            }
            OutputStream out = s.getOutputStream();

            int rate = 0, ch = 0;
            Throwable lastErr = null;
            int[][] candidates = {{48000, 2}, {48000, 1}, {44100, 2}, {44100, 1}};
            for (int[] c : candidates) {
                if (!running) break;
                int rRate = c[0], rCh = c[1];
                int mask = rCh == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                AudioRecord r = null;
                try {
                    int min = AudioRecord.getMinBufferSize(rRate, mask, AudioFormat.ENCODING_PCM_16BIT);
                    if (min <= 0) continue;
                    r = new AudioRecord(1 /* MIC */, rRate, mask, AudioFormat.ENCODING_PCM_16BIT,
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
                    ch = rCh;
                    break;
                } catch (Throwable t) {
                    lastErr = t;
                    if (r != null) try { r.release(); } catch (Throwable ignored) {}
                }
            }

            byte[] hdr = new byte[16];
            putInt(hdr, 0, MAGIC);
            putInt(hdr, 4, rate);
            putInt(hdr, 8, ch);
            putInt(hdr, 12, 16);
            out.write(hdr);
            out.flush();
            if (rec == null) {
                Log.w(TAG, "mic unavailable", lastErr);
                return;
            }
            Log.i(TAG, "mic helper started " + rate + "Hz " + ch + "ch");
            byte[] buf = new byte[Math.max(1024, (rate / 50) * ch * 2)];
            while (running) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    out.write(buf, 0, n);
                } else if (n < 0) {
                    Log.w(TAG, "mic read error " + n);
                    break;
                } else {
                    try { Thread.sleep(10L); } catch (InterruptedException ie) { break; }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "mic helper ended", t);
        } finally {
            if (record == rec) record = null;
            if (rec != null) {
                try { rec.stop(); } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
            }
            if (socket == s) socket = null;
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
            if (wasRunning) {
                running = false;
                try { stopSelf(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override public void onDestroy() {
        stopWorker();
        super.onDestroy();
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
