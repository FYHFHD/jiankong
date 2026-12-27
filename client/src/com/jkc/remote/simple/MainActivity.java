package com.jkc.remote.simple;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 简控客户端 v0.2.0：连接 + 显示 + 触控 + 侧边可拖动三大金刚键（可隐藏）+ 跟随目标横竖屏 + 局域网 ADB 扫描。
 *
 * 每次连接使用临时 RSA 密钥，目标机每次弹一次授权（不落盘、无持久化代码）。
 * 扫描只做一件事：扫同一 Wi-Fi 网段的 5555 端口，列出可连接的 IP:端口，点一下填入输入框。
 * 码率保持之前的极简策略：优先不写码率由系统编码器自动决定；ROM 强制要求时才由服务端使用 8M 兜底。
 * 没有：码率调节 UI、帧缓冲/VSYNC 队列、丢帧追帧、按需同步、统计面板、扫描历史、音频、旋转重建、硬件解码器筛选。
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "JkcSimple";
    private static final int DEFAULT_ADB_PORT = 5555;
    private static final int VIDEO_PORT = 5556;
    private static final int TOUCH_PORT = 5557;
    private static final byte S_CONFIG = 16;
    private static final byte S_VIDEO = 17;
    private static final int MAGIC = 0x4A4B5331;
    private static final byte C_TOUCH = 2;
    private static final byte C_KEY = 3;
    private static final int MAX_PACKET = 16 * 1024 * 1024;
    private static final int TOUCH_QUEUE_MAX = 48;
    private static final String REMOTE_DEX = "/data/local/tmp/jkc_simple_server.dex";
    private static final String ASSET_DEX = "jkc_simple_server.dex";
    private static final String UI_PREFS = "jkc_simple_ui";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView surfaceView;
    private LinearLayout panel;
    private LinearLayout navBar;
    private TextView navShowBtn;
    private EditText ipEdit, portEdit;
    private Button connectBtn;
    private Button scanBtn;
    private TextView scanStatus;
    private LinearLayout scanResults;
    private TextView statusText;
    private FrameLayout.LayoutParams navLp, navShowLp;
    private boolean navPlaced, navShowPlaced;
    private volatile boolean scanning;
    private volatile int scanGen;

    private volatile boolean surfaceReady;
    private volatile boolean connected;
    private volatile boolean connecting;
    private volatile boolean destroyed;
    private volatile int videoW, videoH;

    private volatile SelfAdb adb;
    private volatile SelfAdb.Stream serverLogStream;
    private volatile Socket videoSocket;
    private volatile Socket touchSocket;
    private volatile MediaCodec decoder;
    private volatile byte[] csd;
    private volatile String lastServerLine = "";
    private int lastRequestedOrientation = -1;

    private final LinkedBlockingQueue<byte[]> touchQueue = new LinkedBlockingQueue<byte[]>();
    // 4KB 复用读缓冲：替代原来的 256KB 整帧缓冲，视频数据直接读进 MediaCodec 输入 ByteBuffer。
    private final byte[] scratch = new byte[4096];

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 旧版持久化的 ADB 密钥文件已不再使用，升级后顺手清掉，避免旧私钥留在磁盘上。
        File dir = getFilesDir();
        String[] old = dir.list();
        if (old != null) {
            for (String n : old) {
                if (n.startsWith("jkc_adbkey")) new File(dir, n).delete();
            }
        }
        buildUi();
        // 上次连过的 IP/端口直接回填，下次不用重新输入。
        SharedPreferences sp = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        String lastIp = sp.getString("ip", "");
        String lastPort = sp.getString("port", "");
        if (lastIp.length() > 0) ipEdit.setText(lastIp);
        if (lastPort.length() > 0) portEdit.setText(lastPort);
        setContentView(root);
        // 横竖屏切换后把悬浮按键条/小标签拉回屏幕内，避免跑出边界。
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l == or - ol && b - t == ob - ot) return;
                if (navPlaced && navBar.getVisibility() == View.VISIBLE) applyPos(navBar, navLp, navLp.leftMargin, navLp.topMargin);
                if (navShowPlaced && navShowBtn.getVisibility() == View.VISIBLE) applyPos(navShowBtn, navShowLp, navShowLp.leftMargin, navShowLp.topMargin);
            }
        });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                return handleTouch(event);
            }
        });

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xCC101010);
        panel.setPadding(dp(10), dp(10), dp(10), dp(10));
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(13);
        statusText.setText("简控 v0.2.0：连接 + 显示 + 触控\n每次连接在目标机点“允许”；跟随目标横竖屏；侧边按键条可拖动");
        panel.addView(statusText);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);

        ipEdit = new EditText(this);
        ipEdit.setHint("目标IP");
        ipEdit.setText("192.168.1.15");
        ipEdit.setTextColor(Color.WHITE);
        ipEdit.setHintTextColor(0xFF888888);
        ipEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        ipEdit.setSingleLine(true);
        row.addView(ipEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f));

        portEdit = new EditText(this);
        portEdit.setHint("ADB端口");
        portEdit.setText(String.valueOf(DEFAULT_ADB_PORT));
        portEdit.setTextColor(Color.WHITE);
        portEdit.setHintTextColor(0xFF888888);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setSingleLine(true);
        row.addView(portEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));

        connectBtn = new Button(this);
        connectBtn.setText("连接");
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startConnect(); }
        });
        row.addView(connectBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(row);

        // 扫描同一 Wi-Fi 网段的 ADB 设备（5555 端口）；点结果一键填入 IP 和端口。
        LinearLayout scanRow = new LinearLayout(this);
        scanRow.setOrientation(LinearLayout.HORIZONTAL);
        scanRow.setPadding(0, dp(4), 0, 0);
        scanRow.setGravity(Gravity.CENTER_VERTICAL);
        scanBtn = new Button(this);
        scanBtn.setText("扫描 ADB 设备");
        scanBtn.setAllCaps(false);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startScan(); }
        });
        scanRow.addView(scanBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scanStatus = new TextView(this);
        scanStatus.setText("同一 Wi-Fi 扫描 5555 端口");
        scanStatus.setTextColor(0xFFBBBBBB);
        scanStatus.setTextSize(12);
        scanStatus.setPadding(dp(8), 0, 0, 0);
        scanRow.addView(scanStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(scanRow);

        scanResults = new LinearLayout(this);
        scanResults.setOrientation(LinearLayout.VERTICAL);
        panel.addView(scanResults);

        // 三大金刚键：侧边竖排悬浮条，半透明、可拖动（拖顶部“拖动”手柄）；点“隐藏”后缩成可拖动的小“按键”标签。
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.VERTICAL);
        navBar.setBackgroundColor(0x99000000);
        navBar.setGravity(Gravity.CENTER);
        navBar.setPadding(dp(3), dp(2), dp(3), dp(2));
        navBar.setClickable(true);
        navBar.setVisibility(View.GONE);
        navLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        root.addView(navBar, navLp);

        TextView dragHandle = makeNavButton("拖动");
        dragHandle.setTextSize(12);
        dragHandle.setPadding(0, dp(7), 0, dp(7));
        bindDrag(dragHandle, navBar, navLp, null, "navx", "navy");
        navBar.addView(dragHandle, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView backKey = makeNavButton("返回");
        bindNavKey(backKey, KeyEvent.KEYCODE_BACK);
        navBar.addView(backKey, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView homeKey = makeNavButton("主页");
        bindNavKey(homeKey, KeyEvent.KEYCODE_HOME);
        navBar.addView(homeKey, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView recentKey = makeNavButton("多任务");
        bindNavKey(recentKey, KeyEvent.KEYCODE_APP_SWITCH);
        navBar.addView(recentKey, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hideKey = makeNavButton("隐藏");
        hideKey.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showNavBarOnUi(false); }
        });
        navBar.addView(hideKey, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));

        navShowBtn = new TextView(this);
        navShowBtn.setText("按键");
        navShowBtn.setTextColor(Color.WHITE);
        navShowBtn.setTextSize(13);
        navShowBtn.setGravity(Gravity.CENTER);
        navShowBtn.setBackgroundColor(0x99000000);
        navShowBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
        navShowBtn.setVisibility(View.GONE);
        navShowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        root.addView(navShowBtn, navShowLp);
        bindDrag(navShowBtn, navShowBtn, navShowLp, new Runnable() {
            @Override public void run() { showNavBarOnUi(true); }
        }, "btnx", "btny");
    }

    private TextView makeNavButton(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundColor(0x22000000);
        t.setPadding(0, dp(11), 0, dp(11));
        t.setClickable(true);
        return t;
    }

    private void bindNavKey(TextView v, final int keyCode) {
        v.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                sendKey(KeyEvent.ACTION_DOWN, keyCode);
                sendKey(KeyEvent.ACTION_UP, keyCode);
            }
        });
    }

    /** 把悬浮条或小标签拖到任意位置：拖动移动并记住位置，轻点（仅小标签）触发 onClick。 */
    private void bindDrag(final View touchView, final View moveView, final FrameLayout.LayoutParams moveLp,
                          final Runnable onClick, final String kx, final String ky) {
        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        touchView.setClickable(true);
        touchView.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startX, startY;
            boolean moved;

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = moveLp.leftMargin;
                        startY = moveLp.topMargin;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - downRawX);
                        int dy = (int) (e.getRawY() - downRawY);
                        if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) moved = true;
                        if (moved) applyPos(moveView, moveLp, startX + dx, startY + dy);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                                    .putInt(kx, moveLp.leftMargin).putInt(ky, moveLp.topMargin).apply();
                        } else if (onClick != null) {
                            onClick.run();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                }
                return false;
            }
        });
    }

    /** 设置位置并限制在屏幕内（横竖屏切换后也不会丢到屏幕外）。 */
    private void applyPos(View v, FrameLayout.LayoutParams lp, int x, int y) {
        int maxX = Math.max(0, root.getWidth() - v.getWidth());
        int maxY = Math.max(0, root.getHeight() - v.getHeight());
        if (x < 0) x = 0; else if (x > maxX) x = maxX;
        if (y < 0) y = 0; else if (y > maxY) y = maxY;
        if (lp.leftMargin == x && lp.topMargin == y) return;
        lp.leftMargin = x;
        lp.topMargin = y;
        v.setLayoutParams(lp);
    }

    /** 第一次显示时恢复上次拖动位置，没有记录就放在屏幕右侧居中（侧边更适配游戏）。 */
    private void ensurePlaced(final View v, final FrameLayout.LayoutParams lp, final String kx, final String ky) {
        v.post(new Runnable() {
            @Override public void run() {
                if (destroyed || v.getVisibility() != View.VISIBLE || v.getWidth() <= 0 || root.getWidth() <= 0) return;
                boolean placed = (v == navBar) ? navPlaced : navShowPlaced;
                if (!placed) {
                    SharedPreferences sp = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
                    int sx = sp.getInt(kx, -1);
                    int sy = sp.getInt(ky, -1);
                    if (sx < 0 || sy < 0) {
                        sx = root.getWidth() - v.getWidth() - dp(4);
                        sy = (root.getHeight() - v.getHeight()) / 2;
                    }
                    applyPos(v, lp, sx, sy);
                    if (v == navBar) navPlaced = true; else navShowPlaced = true;
                } else {
                    applyPos(v, lp, lp.leftMargin, lp.topMargin);
                }
            }
        });
    }

    /** 只在 UI 线程调用。show=true 显示侧边按键条；show=false 隐藏成可拖动小标签；未连接时两者都隐藏。 */
    private void showNavBarOnUi(boolean show) {
        boolean on = connected && !destroyed;
        navBar.setVisibility(on && show ? View.VISIBLE : View.GONE);
        navShowBtn.setVisibility(on && !show ? View.VISIBLE : View.GONE);
        if (on && show) ensurePlaced(navBar, navLp, "navx", "navy");
        if (on && !show) ensurePlaced(navShowBtn, navShowLp, "btnx", "btny");
    }

    // ---------------- 局域网 ADB 扫描：同一 Wi-Fi 网段 5555 端口 ----------------

    /** 只挑 Wi-Fi 网卡的 IPv4（没有 wlan 网卡再退回其它非回环网卡），网段小于 /24 时按 /24 扫，最多 600 个地址。 */
    private List<String> collectScanTargets() {
        List<NetworkInterface> wifi = new ArrayList<NetworkInterface>();
        List<NetworkInterface> others = new ArrayList<NetworkInterface>();
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    String name = ni.getName();
                    if (name != null && (name.startsWith("wlan") || name.startsWith("swlan"))) wifi.add(ni);
                    else others.add(ni);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        List<NetworkInterface> use = wifi.isEmpty() ? others : wifi;
        Set<String> seen = new HashSet<String>();
        List<String> hosts = new ArrayList<String>();
        for (NetworkInterface ni : use) {
            try {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia == null) continue;
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                    byte[] ab = addr.getAddress();
                    int ip = ((ab[0] & 0xff) << 24) | ((ab[1] & 0xff) << 16) | ((ab[2] & 0xff) << 8) | (ab[3] & 0xff);
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix < 24 || prefix > 30) prefix = 24;
                    int mask = -1 << (32 - prefix);
                    long net = (ip & mask) & 0xffffffffL;
                    long bcast = (net | (~mask & 0xffffffffL)) & 0xffffffffL;
                    long self = ip & 0xffffffffL;
                    for (long x = net + 1; x < bcast && hosts.size() < 600; x++) {
                        if (x == self) continue;
                        String h = ipToString((int) x);
                        if (seen.add(h)) hosts.add(h);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return hosts;
    }

    private void startScan() {
        if (scanning || connecting) return;
        final List<String> hosts = collectScanTargets();
        scanResults.removeAllViews();
        if (hosts.isEmpty()) {
            scanStatus.setText("未找到局域网 IPv4，请先连接 Wi-Fi");
            return;
        }
        final int gen = ++scanGen;
        scanning = true;
        scanBtn.setEnabled(false);
        scanBtn.setText("扫描中…");
        scanStatus.setText("扫描 " + hosts.size() + " 个地址的 5555 端口…");
        new Thread(new Runnable() {
            @Override public void run() { doScan(hosts, gen); }
        }, "jkc-simple-scan").start();
    }

    private void doScan(final List<String> hosts, final int gen) {
        final List<String> found = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger remaining = new AtomicInteger(hosts.size());
        final ExecutorService pool = Executors.newFixedThreadPool(Math.min(48, Math.max(8, hosts.size())));
        for (final String host : hosts) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (scanGen != gen) return;
                        Socket s = new Socket();
                        try {
                            s.connect(new InetSocketAddress(host, DEFAULT_ADB_PORT), 180);
                            found.add(host + ":" + DEFAULT_ADB_PORT);
                        } catch (Throwable ignored) {
                        } finally {
                            try { s.close(); } catch (Throwable ignored) {}
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            pool.shutdown();
                            finishScan(found, gen, hosts.size());
                        }
                    }
                }
            });
        }
    }

    private void finishScan(List<String> found, final int gen, final int total) {
        final List<String> list;
        synchronized (found) { list = new ArrayList<String>(found); }
        Collections.sort(list, new Comparator<String>() {
            @Override public int compare(String a, String b) { return Long.compare(ipKey(a), ipKey(b)); }
        });
        ui.post(new Runnable() {
            @Override public void run() {
                if (destroyed || gen != scanGen) return;
                scanning = false;
                scanBtn.setEnabled(true);
                scanBtn.setText("扫描 ADB 设备");
                scanResults.removeAllViews();
                if (list.isEmpty()) {
                    scanStatus.setText("扫了 " + total + " 个地址，未发现 5555 端口设备");
                    return;
                }
                scanStatus.setText("发现 " + list.size() + " 个，点一下填入 IP 和端口");
                for (String ep : list) addScanResult(ep);
            }
        });
    }

    /** 列表项显示“IP:端口”，点一下把 IP 和端口分别填进上面两个输入框，再点“连接”即可。 */
    private void addScanResult(final String endpoint) {
        int colon = endpoint.lastIndexOf(':');
        final String host = endpoint.substring(0, colon);
        final String port = endpoint.substring(colon + 1);
        TextView t = new TextView(this);
        t.setText(endpoint);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(10), dp(9), dp(10), dp(9));
        t.setBackgroundColor(0x332196F3);
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ipEdit.setText(host);
                portEdit.setText(port);
                scanStatus.setText("已填入 " + endpoint + "，点“连接”");
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        scanResults.addView(t, lp);
    }

    private static String ipToString(int ip) {
        return ((ip >>> 24) & 0xff) + "." + ((ip >>> 16) & 0xff) + "." + ((ip >>> 8) & 0xff) + "." + (ip & 0xff);
    }

    private static long ipKey(String endpoint) {
        int colon = endpoint.indexOf(':');
        String host = colon > 0 ? endpoint.substring(0, colon) : endpoint;
        String[] p = host.split("\\.");
        if (p.length != 4) return 0;
        try {
            return ((long) Integer.parseInt(p[0]) << 24) | ((long) Integer.parseInt(p[1]) << 16)
                    | ((long) Integer.parseInt(p[2]) << 8) | Integer.parseInt(p[3]);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void startConnect() {
        if (connecting || connected) return;
        final String host = ipEdit.getText().toString().trim();
        if (host.length() == 0) {
            statusText.setText("请输入目标 IP");
            return;
        }
        int adbPort = DEFAULT_ADB_PORT;
        try { adbPort = Integer.parseInt(portEdit.getText().toString().trim()); } catch (Throwable ignored) {}
        if (adbPort <= 0 || adbPort > 65535) adbPort = DEFAULT_ADB_PORT;
        final int p = adbPort;
        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                .putString("ip", host).putString("port", String.valueOf(p)).apply();
        connecting = true;
        connectBtn.setEnabled(false);
        touchQueue.clear();
        lastServerLine = "";
        new Thread(new Runnable() {
            @Override public void run() { doConnect(host, p); }
        }, "jkc-simple-connect").start();
    }

    private void doConnect(String host, int adbPort) {
        SelfAdb a = null;
        try {
            postStatus("ADB 连接 " + host + ":" + adbPort + " ...");
            a = new SelfAdb(new SelfAdb.Listener() {
                @Override public void onStatus(String msg) { postStatus(msg); }
            });
            adb = a;
            a.connect(host, adbPort, 60000L);
            if (destroyed) return;
            postStatus("ADB 已连接：" + oneLine(a.getBanner()));

            try {
                a.shell("pkill -f com.jkc.remote.simple.Server 2>/dev/null; "
                        + "pkill -f jkc_simple.dex 2>/dev/null; pkill -f jkc_simple 2>/dev/null; true", 3000L);
            } catch (Throwable ignored) {}

            File dex = extractAsset(ASSET_DEX);
            a.push(dex, REMOTE_DEX, 30000L);
            postStatus("已推送服务端 dex（" + dex.length() + " 字节），启动服务端...");

            String cmd = "export CLASSPATH=" + REMOTE_DEX + "; "
                    + "/system/bin/app_process /system/bin --nice-name=jkc_simple "
                    + "com.jkc.remote.simple.Server " + VIDEO_PORT + " 2>&1";
            SelfAdb.Stream sh = a.shellStream(cmd, 10000L);
            serverLogStream = sh;
            startServerLogThread(sh);

            Socket vs = null;
            Throwable last = null;
            for (int i = 0; i < 60 && !destroyed; i++) {
                Socket s = null;
                try {
                    s = new Socket();
                    s.setTcpNoDelay(true);
                    s.connect(new InetSocketAddress(host, VIDEO_PORT), 600);
                    vs = s;
                    break;
                } catch (Throwable e) {
                    last = e;
                    if (s != null) try { s.close(); } catch (Throwable ignored) {}
                    try { Thread.sleep(150L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            if (vs == null) throw new IOException("连接视频端口失败: " + last);
            videoSocket = vs;
            Log.i(TAG, "video socket connected " + host + ":" + VIDEO_PORT);
            readVideoLoop(host, new DataInputStream(vs.getInputStream()));
        } catch (Throwable t) {
            Log.w(TAG, "connect failed", t);
            if (!destroyed) {
                String extra = lastServerLine.length() > 0 ? "｜服务端: " + lastServerLine : "";
                postStatus("失败：" + oneLine(String.valueOf(t.getMessage())) + extra);
                handleDisconnected();
            }
        } finally {
            connecting = false;
            if (!destroyed) {
                ui.post(new Runnable() {
                    @Override public void run() { connectBtn.setEnabled(!connected); }
                });
            }
        }
    }

    private void startServerLogThread(final SelfAdb.Stream stream) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(stream.getInputStream(), "UTF-8"));
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        if (ln.length() > 0) {
                            Log.i(TAG, "server> " + ln);
                            lastServerLine = oneLine(ln);
                            if (!connected && !destroyed) postStatus("服务端: " + lastServerLine);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, "jkc-simple-log");
        t.setDaemon(true);
        t.start();
    }

    /** 读极简协议：S_CONFIG(宽高+旋转) / S_VIDEO(pts+flags+H.264)，数据直接读进解码器输入缓冲。 */
    private void readVideoLoop(String host, DataInputStream in) {
        try {
            while (!destroyed && !Thread.currentThread().isInterrupted()) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > MAX_PACKET) throw new IOException("bad packet len " + len);
                if (type == S_CONFIG && len == 16) {
                    int magic = in.readInt();
                    int w = in.readInt();
                    int h = in.readInt();
                    int rot = in.readInt();
                    if (magic != MAGIC || w <= 0 || h <= 0) throw new IOException("bad config");
                    videoW = w;
                    videoH = h;
                    csd = null;
                    boolean first = !connected;
                    Log.i(TAG, "config " + w + "x" + h + " rot=" + rot + (first ? "" : " (rotation)"));
                    applyClientOrientationToVideo(w, h, rot);
                    if (first) {
                        connected = true;
                        postStatus("已连接 " + w + "x" + h);
                        startDecoderIfReady();
                        startTouchLoop(host);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                panel.setVisibility(View.GONE);
                                connectBtn.setEnabled(false);
                                showNavBarOnUi(true);
                            }
                        });
                    } else {
                        // 目标横竖屏切换：服务端已重建编码器并发来新宽高；客户端按新尺寸重建解码器并跟着转屏。
                        releaseDecoder();
                        startDecoderIfReady();
                    }
                } else if (type == S_VIDEO && len >= 12) {
                    long ptsUs = in.readLong();
                    int flags = in.readInt();
                    int dataLen = len - 12;
                    if (dataLen > 0) readFrameToDecoder(in, dataLen, ptsUs, flags);
                } else {
                    skipFully(in, len);
                }
            }
        } catch (Throwable t) {
            if (!destroyed) {
                Log.w(TAG, "video loop ended", t);
                String extra = lastServerLine.length() > 0 ? "｜服务端: " + lastServerLine : "";
                postStatus("连接断开：" + oneLine(String.valueOf(t.getMessage())) + extra);
                handleDisconnected();
            }
        }
    }

    /** 直接读进解码器输入 ByteBuffer：不分配整帧缓冲、不二次拷贝整帧（仅 4KB 复用中转）。 */
    private void readFrameToDecoder(DataInputStream in, int dataLen, long ptsUs, int flags) throws IOException {
        boolean configFlag = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        if (configFlag) {
            // SPS/PPS 很小：缓存一份（几十字节），解码器尚未就绪时也不丢，重建/晚就绪时可先喂。
            byte[] c = new byte[dataLen];
            in.readFully(c);
            csd = c;
            MediaCodec d = decoder;
            if (d != null) queueConfigFrame(d, c);
            return;
        }
        MediaCodec d = decoder;
        if (d == null) {
            skipFully(in, dataLen);
            return;
        }
        boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        int idx;
        try {
            idx = d.dequeueInputBuffer(key ? 50L * 1000L : 0L);
        } catch (Throwable t) {
            skipFully(in, dataLen);
            return;
        }
        if (idx < 0) {
            skipFully(in, dataLen);
            return;
        }
        ByteBuffer ib = null;
        try { ib = d.getInputBuffer(idx); } catch (Throwable ignored) {}
        if (ib == null || ib.capacity() < dataLen) {
            Log.w(TAG, "drop frame: input buffer " + (ib == null ? 0 : ib.capacity()) + " < " + dataLen);
            skipFully(in, dataLen);
            try { d.queueInputBuffer(idx, 0, 0, ptsUs, 0); } catch (Throwable ignored) {}
            return;
        }
        ib.clear();
        int left = dataLen;
        while (left > 0) {
            int n = Math.min(left, scratch.length);
            in.readFully(scratch, 0, n);
            ib.put(scratch, 0, n);
            left -= n;
        }
        try {
            d.queueInputBuffer(idx, 0, dataLen, ptsUs, flags);
        } catch (Throwable t) {
            Log.w(TAG, "queue frame failed: " + t);
        }
    }

    private void skipFully(DataInputStream in, int len) throws IOException {
        int left = len;
        while (left > 0) {
            int n = Math.min(left, scratch.length);
            in.readFully(scratch, 0, n);
            left -= n;
        }
    }

    private void queueConfigFrame(MediaCodec d, byte[] c) {
        try {
            int idx = d.dequeueInputBuffer(50L * 1000L);
            if (idx < 0) return;
            ByteBuffer ib = d.getInputBuffer(idx);
            if (ib == null || ib.capacity() < c.length) {
                d.queueInputBuffer(idx, 0, 0, 0L, 0);
                return;
            }
            ib.clear();
            ib.put(c);
            d.queueInputBuffer(idx, 0, c.length, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
        } catch (Throwable t) {
            Log.w(TAG, "queue config failed: " + t);
        }
    }

    // ---------------- 解码：不设附加参数、不做帧缓冲/VSYNC，直接输出到 Surface ----------------

    private synchronized void startDecoderIfReady() {
        if (destroyed || !connected || !surfaceReady || videoW <= 0 || videoH <= 0 || decoder != null) return;
        try {
            Surface sf = surfaceView.getHolder().getSurface();
            if (sf == null || !sf.isValid()) return;
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", videoW, videoH);
            MediaCodec d = MediaCodec.createDecoderByType("video/avc");
            d.configure(fmt, sf, null, 0);
            d.start();
            decoder = d;
            byte[] c = csd;
            if (c != null) queueConfigFrame(d, c);
            Log.i(TAG, "decoder started " + d.getName() + " " + videoW + "x" + videoH + " (minimal config)");
            final MediaCodec dd = d;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { drainLoop(dd); }
            }, "jkc-simple-drain");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            Log.e(TAG, "decoder start failed", t);
            postStatus("解码器启动失败：" + oneLine(String.valueOf(t.getMessage())));
            handleDisconnected();
        }
    }

    /** 解码输出直接 releaseOutputBuffer(index, true) 上屏：没有 pending 帧、没有 VSYNC 调度。 */
    private void drainLoop(MediaCodec d) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!destroyed && decoder == d) {
            try {
                int idx = d.dequeueOutputBuffer(info, 10000L);
                if (idx >= 0) {
                    d.releaseOutputBuffer(idx, true);
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "decoder output format " + d.getOutputFormat());
                }
            } catch (Throwable t) {
                if (decoder == d) Log.w(TAG, "drain ended: " + t);
                break;
            }
        }
    }

    private synchronized void releaseDecoder() {
        MediaCodec d = decoder;
        decoder = null;
        if (d != null) {
            try { d.stop(); } catch (Throwable ignored) {}
            try { d.release(); } catch (Throwable ignored) {}
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startDecoderIfReady();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // 跟随旋转后 SurfaceView 尺寸变化：若解码器尚未建立（Surface 刚重建）就补建。
        startDecoderIfReady();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        releaseDecoder();
    }

    /** 控制器 App 跟着目标转屏：横屏目标 → 横屏界面，0/2 旋转也对应正向/反向。内部 post 到 UI 线程。 */
    private void applyClientOrientationToVideo(final int w, final int h, final int rot) {
        final int desired;
        if (w > h) {
            desired = (rot == 3)
                    ? ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        } else if (rot == 2) {
            desired = ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
        } else {
            desired = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (lastRequestedOrientation == desired) return;
                lastRequestedOrientation = desired;
                try {
                    setRequestedOrientation(desired);
                    Log.i(TAG, "requested orientation " + desired + " for " + w + "x" + h + " rot=" + rot);
                } catch (Throwable t) {
                    Log.w(TAG, "setRequestedOrientation failed", t);
                }
            }
        });
    }

    // ---------------- 触控/按键：独立 TCP 5557 ----------------

    private void startTouchLoop(final String host) {
        touchQueue.clear();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { touchLoop(host); }
        }, "jkc-simple-touch");
        t.setDaemon(true);
        t.start();
    }

    private void touchLoop(String host) {
        while (connected && !destroyed) {
            Socket ts = null;
            OutputStream o = null;
            try {
                ts = new Socket();
                ts.setTcpNoDelay(true);
                ts.connect(new InetSocketAddress(host, TOUCH_PORT), 500);
                o = ts.getOutputStream();
                touchSocket = ts;
                Log.i(TAG, "touch socket connected " + host + ":" + TOUCH_PORT);
                while (connected && !destroyed) {
                    byte[] pkt;
                    try {
                        pkt = touchQueue.poll(200L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    if (pkt == null) continue;
                    o.write(pkt);
                }
            } catch (Throwable t) {
                if (connected && !destroyed) Log.w(TAG, "touch error: " + t);
            } finally {
                if (touchSocket == ts) touchSocket = null;
                if (ts != null) try { ts.close(); } catch (Throwable ignored) {}
                touchQueue.clear();
            }
            if (connected && !destroyed) {
                try { Thread.sleep(250L); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private void enqueueTouch(byte[] pkt) {
        while (touchQueue.size() >= TOUCH_QUEUE_MAX) touchQueue.poll();
        touchQueue.offer(pkt);
    }

    private void sendKey(int action, int keyCode) {
        if (!connected) return;
        byte[] pkt = new byte[13];
        pkt[0] = C_KEY;
        putIntBE(pkt, 1, 8);
        putIntBE(pkt, 5, action);
        putIntBE(pkt, 9, keyCode);
        enqueueTouch(pkt);
    }

    private boolean handleTouch(MotionEvent event) {
        if (!connected || videoW <= 0 || videoH <= 0) return false;
        int vw = surfaceView.getWidth();
        int vh = surfaceView.getHeight();
        if (vw <= 0 || vh <= 0) return true;
        int count = event.getPointerCount();
        if (count < 1) return true;
        if (count > 10) count = 10;
        int action = event.getAction();
        int payloadLen = 8 + count * 12;
        byte[] pkt = new byte[5 + payloadLen];
        pkt[0] = C_TOUCH;
        putIntBE(pkt, 1, payloadLen);
        ByteBuffer bb = ByteBuffer.wrap(pkt);
        bb.position(5);
        bb.putInt(action);
        bb.putInt(count);
        for (int i = 0; i < count; i++) {
            float fx = event.getX(i) * (float) videoW / vw;
            float fy = event.getY(i) * (float) videoH / vh;
            if (fx < 0f) fx = 0f;
            if (fy < 0f) fy = 0f;
            if (fx > videoW - 0.01f) fx = videoW - 0.01f;
            if (fy > videoH - 0.01f) fy = videoH - 0.01f;
            bb.putInt(event.getPointerId(i));
            bb.putFloat(fx);
            bb.putFloat(fy);
        }
        enqueueTouch(pkt);
        return true;
    }

    // ---------------- 连接收尾 ----------------

    private void handleDisconnected() {
        closeConnection();
        if (!destroyed) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (lastRequestedOrientation != -1) {
                        lastRequestedOrientation = -1;
                        try { setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED); } catch (Throwable ignored) {}
                    }
                    panel.setVisibility(View.VISIBLE);
                    connectBtn.setEnabled(true);
                    showNavBarOnUi(false);
                }
            });
        }
    }

    private void closeConnection() {
        connected = false;
        csd = null;
        touchQueue.clear();
        Socket vs = videoSocket;
        videoSocket = null;
        if (vs != null) try { vs.close(); } catch (Throwable ignored) {}
        Socket ts = touchSocket;
        touchSocket = null;
        if (ts != null) try { ts.close(); } catch (Throwable ignored) {}
        releaseDecoder();
        SelfAdb.Stream sh = serverLogStream;
        serverLogStream = null;
        if (sh != null) try { sh.close(); } catch (Throwable ignored) {}
    }

    private void postStatus(final String msg) {
        Log.i(TAG, msg);
        ui.post(new Runnable() {
            @Override public void run() {
                if (statusText != null) statusText.setText(msg);
            }
        });
    }

    private File extractAsset(String name) throws IOException {
        InputStream in = getAssets().open(name);
        File outFile = new File(getCacheDir(), name);
        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { fos.close(); } catch (Throwable ignored) {}
        }
        return outFile;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        if (s.length() > 200) s = s.substring(0, 200) + "…";
        return s;
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    @Override public void onBackPressed() {
        if (connected) {
            handleDisconnected();
            postStatus("已断开");
            return;
        }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        connecting = false;
        scanGen++;
        scanning = false;
        closeConnection();
        final SelfAdb a = adb;
        adb = null;
        if (a != null) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { a.shell("pkill -f jkc_simple 2>/dev/null; true", 1200L); } catch (Throwable ignored) {}
                    try { a.close(); } catch (Throwable ignored) {}
                }
            }, "jkc-simple-cleanup");
            t.setDaemon(true);
            t.start();
        }
        super.onDestroy();
    }
}