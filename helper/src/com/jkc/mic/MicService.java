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
 * 简控麦克风助手（v1.1 / 随简控 v0.4.7 发布）：
 * 由控制端通过 ADB 安装并授权 RECORD_AUDIO，再由 am start-foreground-service 启动。
 * 只做一件事：用系统原生 AudioRecord(MIC) 持续采集声音，经 127.0.0.1:5560 回环不断流地交给目标机上的简控服务端。
 *
 * v1.1：
 * - 不做任何人声/杂音/静音/音量等内容检测，只原样转发 PCM。
 * - 采集线程不会自己结束（删除 stopSelf 等自动关闭路径），只在用户关闭传音触发 onDestroy 时停止。
 * - 回环连接断开、读取异常或 AudioRecord 失效时，本服务内部自动重新连接/重新打开录音并继续采集；
 *   重复收到启动命令时用 generation 隔离旧线程，旧线程的收尾不会影响新线程。
 */
public class MicService extends Service {
    private static final String TAG = "JkcMicHelper";
    private static final int MAGIC = 0x4A4B4341; // "JKCA"
    private static final int DEFAULT_PORT = 5560;
    private static final int NOTIFY_ID = 1001;

    private final Object lock = new Object();
    private volatile boolean running = false;
    private int generation = 0;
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
                    .setContentText("正在持续采集目标机麦克风声音");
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
        final int myGen;
        synchronized (lock) {
            generation++;
            myGen = generation;
            running = true;
            // 只断开上一个线程的资源并提升 generation；不在旧线程里改 running / stopSelf。
            Socket oldSocket = socket;
            socket = null;
            closeQuietly(oldSocket);
            AudioRecord oldRecord = record;
            record = null;
            stopQuietly(oldRecord); // 由旧线程的 finally 释放，避免跨线程重复 release
            Thread oldWorker = worker;
            if (oldWorker != null) oldWorker.interrupt();
            Thread t = new Thread(new Runnable() {
                @Override public void run() { work(myGen, usePort); }
            }, "jkc-mic-helper");
            worker = t;
            t.start();
        }
        // 被系统回收后自动重建（仅系统级重启，不是内容检测触发）；用户关闭传音时 onDestroy 会彻底停止。
        return START_STICKY;
    }

    private static final class OpenedRecord {
        AudioRecord record;
        int rate, ch;
    }

    private boolean isActive(int myGen) {
        synchronized (lock) {
            return running && generation == myGen;
        }
    }

    private void work(int myGen, int port) {
        while (isActive(myGen)) {
            Socket s = null;
            AudioRecord rec = null;
            OpenedRecord opened = null;
            try {
                // 持续尝试连接目标机服务端的本机回环（服务端可能稍后才开始监听）。
                while (isActive(myGen)) {
                    Socket cand = null;
                    try {
                        cand = new Socket();
                        cand.setTcpNoDelay(true);
                        cand.connect(new InetSocketAddress("127.0.0.1", port), 500);
                        s = cand;
                        break;
                    } catch (Throwable e) {
                        if (cand != null) try { cand.close(); } catch (Throwable ignored) {}
                        sleepQuietly(200L);
                    }
                }
                if (!isActive(myGen) || s == null) break;
                synchronized (lock) {
                    if (running && generation == myGen) socket = s;
                    else break; // finally 会关闭/释放
                }
                OutputStream out = s.getOutputStream();

                opened = openRecord(myGen);
                if (opened == null) {
                    // 没拿到录音（例如权限被系统临时收回/麦克风被占用）：保持服务运行，稍后重开。
                    if (isActive(myGen)) sleepQuietly(500L);
                    continue;
                }
                rec = opened.record;
                int rate = opened.rate;
                int ch = opened.ch;
                synchronized (lock) {
                    if (running && generation == myGen) record = rec;
                    else break; // finally 会关闭/释放
                }

                byte[] hdr = new byte[16];
                putInt(hdr, 0, MAGIC);
                putInt(hdr, 4, rate);
                putInt(hdr, 8, ch);
                putInt(hdr, 12, 16);
                try {
                    out.write(hdr);
                    out.flush();
                } catch (Throwable t) {
                    Log.w(TAG, "helper header write failed, reconnect", t);
                    continue;
                }
                Log.i(TAG, "mic helper started " + rate + "Hz " + ch + "ch (continuous)");

                byte[] buf = new byte[Math.max(1024, (rate / 50) * ch * 2)];
                while (isActive(myGen)) {
                    int n;
                    try {
                        n = rec.read(buf, 0, buf.length);
                    } catch (Throwable t) {
                        Log.w(TAG, "mic read failed, reopen", t);
                        break;
                    }
                    if (n > 0) {
                        // 原样写出：不检查人声、杂音、静音或音量，不中断采集。
                        try {
                            out.write(buf, 0, n);
                        } catch (Throwable t) {
                            Log.w(TAG, "helper socket write failed, reconnect", t);
                            break;
                        }
                    } else if (n < 0) {
                        Log.w(TAG, "mic read error " + n + ", reopen");
                        break;
                    } else {
                        sleepQuietly(5L);
                    }
                }
            } catch (Throwable t) {
                if (isActive(myGen)) Log.w(TAG, "mic helper loop error, retry", t);
            } finally {
                synchronized (lock) {
                    if (record == rec) record = null;
                    if (socket == s) socket = null;
                }
                releaseQuietly(rec);
                closeQuietly(s);
            }
            if (isActive(myGen)) sleepQuietly(300L);
        }
        // 不调用 stopSelf：只有 onDestroy（用户关闭传音/系统停止服务）才会结束。
    }

    /** 打开 AudioRecord；失败时循环重试直到停止或成功，不退出服务、不影响开关。 */
    private OpenedRecord openRecord(int myGen) {
        int[][] candidates = {{48000, 2}, {48000, 1}, {44100, 2}, {44100, 1}};
        Throwable lastErr = null;
        while (isActive(myGen)) {
            for (int[] c : candidates) {
                if (!isActive(myGen)) return null;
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
                    OpenedRecord o = new OpenedRecord();
                    o.record = r;
                    o.rate = rRate;
                    o.ch = rCh;
                    return o;
                } catch (Throwable t) {
                    lastErr = t;
                    releaseQuietly(r);
                }
            }
            Log.w(TAG, "mic unavailable, keep retrying", lastErr);
            sleepQuietly(500L);
        }
        return null;
    }

    private void stopAll() {
        synchronized (lock) {
            running = false;
            generation++;
            Socket s = socket;
            socket = null;
            closeQuietly(s);
            AudioRecord r = record;
            record = null;
            stopQuietly(r); // 由工作线程的 finally 释放，避免重复 release
            Thread t = worker;
            worker = null;
            if (t != null) t.interrupt();
        }
    }

    @Override public void onDestroy() {
        stopAll();
        super.onDestroy();
    }

    private static void stopQuietly(AudioRecord r) {
        if (r == null) return;
        try { r.stop(); } catch (Throwable ignored) {}
    }

    private static void releaseQuietly(AudioRecord r) {
        if (r == null) return;
        try { r.stop(); } catch (Throwable ignored) {}
        try { r.release(); } catch (Throwable ignored) {}
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (Throwable ignored) {}
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
