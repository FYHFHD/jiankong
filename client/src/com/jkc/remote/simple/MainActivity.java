package com.jkc.remote.simple;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 简控客户端 v0.4.9：连接 + 显示 + 触控 + 麦克风传声（纯手动开关、持续采集、无内容检测）+ 双向音量同步
 * + 侧边悬浮操控台（2 列网格）+ 实时参数面板（默认关）+ 跟随目标横竖屏 + 局域网 ADB 扫描 + 首页连接面板二次改版
 * + 目标机麦克风助手只安装一次（以 `pm path` 是否已安装为准，已安装绝不 push/pm install；仅明确旧版时升级一次）
 * + Android 11+ 无线调试随机端口配对（TLS/SPAKE2）+ 智能全屏等比适配（不拉伸）+ 长按日志弹窗（约 3 秒）。
 *
 * 传统 5555：使用 App 私有目录持久化的 ADB 密钥 jkc_adb_key_v2.bin（标准 user@host 注释 + 手工 PKCS#1 SHA1 签名），
 * 目标机首次勾选“始终允许”并点“允许”后免重复授权；存活连接直接复用，不再重新认证。
 * Android 11+ 无线调试：填“使用配对码配对设备”的配对端口和 6 位配对码点“配对”，
 * 之后再填无线调试主页面的连接端口点“连接”；配对密钥保存在 App 私有目录，配对一次即可。
 * v0.3.2：FitFrameLayout 在每次测量/布局同步等比适配并避开挖孔安全区；mDNS 自动发现无线调试连接端口，配对一次后续直接连。
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "JkcSimple";
    private static final int DEFAULT_ADB_PORT = 5555;
    private static final int VIDEO_PORT = 5556;
    private static final int TOUCH_PORT = 5557;
    private static final byte S_CONFIG = 16;
    private static final byte S_VIDEO = 17;
    private static final byte S_VOLUME = 18;
    private static final byte S_AUDIO_CONFIG = 19;
    private static final byte S_AUDIO = 20;
    private static final int MAGIC = 0x4A4B5331;
    private static final int AUDIO_MAGIC = 0x4A4B4341; // "JKCA"
    private static final byte C_TOUCH = 2;
    private static final byte C_KEY = 3;
    private static final byte C_VOLUME = 4;
    private static final byte C_AUDIO_MIC = 5;
    private static final byte C_PING = 6;
    private static final byte S_PONG = 7;
    private static final int MAX_PACKET = 16 * 1024 * 1024;
    private static final int TOUCH_QUEUE_MAX = 48;
    private static final String REMOTE_DEX = "/data/local/tmp/jkc_simple_server.dex";
    private static final String ASSET_DEX = "jkc_simple_server.dex";
    private static final String REMOTE_MIC_HELPER = "/data/local/tmp/jkc_mic_helper.apk";
    private static final String ASSET_MIC_HELPER = "jkc_mic_helper.apk";
    private static final String MIC_HELPER_PKG = "com.jkc.mic";
    private static final int MIC_HELPER_VERSION_CODE = 2; // 助手 v1.1
    private static final int REQ_RECORD_AUDIO = 1001;
    private static final String UI_PREFS = "jkc_simple_ui";
    private static final String TLS_KEY_FILE = "jkc_tls_key.bin";
    private static final String PLAIN_KEY_FILE = "jkc_adb_key_v2.bin";
    private static final String LEGACY_PLAIN_KEY_FILE = "jkc_adb_key.bin";
    private static final int LOG_MAX = 60;

    private static final String APP_VERSION = "0.4.9";
    private static final int PANEL_PAD_DP = 18;
    private static final int UI_TEXT = 0xFFF1F5F9;
    private static final int UI_SUB = 0xFF9FB3C8;
    private static final int UI_MUTED = 0xFF7087A0;
    private static final int UI_ACCENT = 0xFF38BDF8;
    private final Object micHelperLock = new Object();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FitFrameLayout root;
    private SurfaceView surfaceView;
    private LinearLayout panel;
    private LinearLayout navBar;
    private LinearLayout statsPanel;
    private TextView statsBody;
    private TextView navShowBtn;
    private TextView statsNavBtn;
    private EditText ipEdit, portEdit, pairPortEdit, pairCodeEdit;
    private Button connectBtn, pairBtn;
    private Button scanBtn;
    private TextView scanStatus;
    private LinearLayout scanResults;
    private Switch micSwitch;
    private TextView micNavBtn;
    private volatile boolean micEnabled = false;
    private volatile boolean statsVisible = false;
    private volatile int activeTargetSdk = -1;
    private TextView statusText;
    private TextView statusDot;
    private TextView logPopup;
    private FrameLayout.LayoutParams navLp, navShowLp, statsLp;
    private final ArrayDeque<String> logLines = new ArrayDeque<String>();
    private final Runnable hideLogRunnable = new Runnable() {
        @Override public void run() { if (logPopup != null) logPopup.setVisibility(View.GONE); }
    };
    private final Runnable statsTickRunnable = new Runnable() {
        @Override public void run() {
            if (destroyed || !connected || !statsVisible) return;
            tickStats();
            ui.postDelayed(this, 500L);
        }
    };
    private boolean navPlaced, navShowPlaced, statsPlaced;
    private volatile boolean scanning;
    private volatile int scanGen;
    // mDNS：自动发现 Android 11+ 无线调试当前的随机连接端口（配对一次后免重复配对/免手填端口）
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener nsdListener;
    private boolean nsdResolving;
    private final ArrayDeque<MdnsPending> nsdResolveQueue = new ArrayDeque<MdnsPending>();
    private final List<String> mdnsFound = Collections.synchronizedList(new ArrayList<String>());
    private final Set<String> scanShown = new HashSet<String>();
    private static final String NSD_TLS_CONNECT = "_adb-tls-connect._tcp";
    private boolean autoConnectAfterPair;

    private static final class MdnsPending {
        final NsdServiceInfo info; final boolean auto; final String wantHost; final int gen;
        MdnsPending(NsdServiceInfo info, boolean auto, String wantHost, int gen) {
            this.info = info; this.auto = auto; this.wantHost = wantHost; this.gen = gen;
        }
    }

    private volatile boolean surfaceReady;
    private volatile boolean connected;
    private volatile boolean connecting;
    private volatile boolean pairing;
    private volatile boolean destroyed;
    private volatile int videoW, videoH;
    /** 触控坐标系（目标机原始分辨率）；服务端 720p 兜底编码时 videoW/H 会小于它。 */
    private volatile int touchW, touchH;

    private volatile SelfAdb adb;
    private volatile String activeAdbHost = "";
    private volatile int activeAdbPort = 0;
    private volatile SelfAdb.Stream serverLogStream;
    private volatile Socket videoSocket;
    private volatile Socket touchSocket;
    private volatile AudioTrack audioTrack;
    private volatile int audioSessionGen;
    private volatile int audioRate;
    private volatile int audioChannels;
    private final LinkedBlockingQueue<byte[]> audioPcmQueue = new LinkedBlockingQueue<>(16);
    private AudioManager audioManager;
    private volatile int lastLocalVol = -1;
    private volatile long suppressLocalVolSendUntil = 0L;
    private volatile boolean remoteVolInitialized;
    private volatile int remoteVolLevel = -1;
    private volatile int remoteVolMax = -1;
    private volatile MediaCodec decoder;
    private volatile byte[] csd;
    /** 解码器尚未就绪时先缓存的关键帧（首个 IDR），解码器启动后立即喂入，避免首帧被丢导致开场黑屏到下一个 I 帧（2 秒）。 */
    private volatile byte[] pendingKeyFrame;
    private volatile long pendingKeyPts;
    private volatile int pendingKeyFlags;
    private volatile String lastServerLine = "";
    private volatile int videoRotation = 0;

    // ---- v0.4.6 实时参数（只读统计，不参与传输/解码决策）----
    private volatile long statSessionStartMs = 0L;
    private volatile long statTotalBytes = 0L;
    private volatile long statVideoBytes = 0L;
    private volatile long statAudioBytes = 0L;
    private volatile long statVideoFrames = 0L;
    private volatile long statVideoDrops = 0L;
    private volatile long statAudioDrops = 0L;
    private volatile long statPingSeq = 0L;
    private volatile long statPingsLost = 0L;
    private volatile double statRttMs = -1.0;
    private volatile double statDecodeMs = -1.0;
    private volatile double statPeakMbps = 0.0;
    private volatile long pingWriteNs = 0L;
    private volatile long lastPingQueuedNs = 0L;
    private volatile boolean pingOutstanding = false;
    private boolean statsRatePrimed = false;
    private long statsPrevTickMs = 0L, statsPrevTotalBytes = 0L, statsPrevVideoBytes = 0L,
            statsPrevAudioBytes = 0L, statsPrevFrames = 0L;
    private final Object decodeStatLock = new Object();
    private final HashMap<Long, Long> decodeEnqueuedAt = new HashMap<Long, Long>();
    private int lastRequestedOrientation = -1;

    private final LinkedBlockingQueue<byte[]> touchQueue = new LinkedBlockingQueue<byte[]>();
    // 4KB 复用读缓冲：替代原来的 256KB 整帧缓冲，视频数据直接读进 MediaCodec 输入 ByteBuffer。
    private final byte[] scratch = new byte[4096];

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveFullscreen();
        // v0.4.3/v0.4.6：麦克风传音开关默认关闭，记住上次选择；开启后只受用户手动关闭。
        micEnabled = getSharedPreferences(UI_PREFS, MODE_PRIVATE).getBoolean("mic_on", false);
        statsVisible = getSharedPreferences(UI_PREFS, MODE_PRIVATE).getBoolean("stats_on", false);
        buildUi();
        updateMicUi();
        updateStatsButton();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        try { if (audioManager != null) lastLocalVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
        // 上次连过的 IP/端口直接回填，下次不用重新输入。
        SharedPreferences sp = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        String lastIp = sp.getString("ip", "");
        String lastPort = sp.getString("port", "");
        String lastPairPort = sp.getString("pairport", "");
        if (lastIp.length() > 0) ipEdit.setText(lastIp);
        if (lastPort.length() > 0) portEdit.setText(lastPort);
        if (lastPairPort.length() > 0) pairPortEdit.setText(lastPairPort);
        logEvent("简控 v" + APP_VERSION + " 启动：控制端 Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）");
        File legacyPlainKey = new File(getFilesDir(), LEGACY_PLAIN_KEY_FILE);
        if (legacyPlainKey.exists() && legacyPlainKey.delete()) {
            logEvent("已清理旧版 5555 密钥文件（v2 起统一用标准 ADB 签名）");
        }
        File plainKey = new File(getFilesDir(), PLAIN_KEY_FILE);
        if (plainKey.exists() && plainKey.length() > 0) {
            logEvent("已保存 5555 授权密钥 v2（" + plainKey.length() + " 字节）：复用同一密钥并把目标机授权有效期设为不过期");
        } else {
            logEvent("5555 将生成新的标准格式授权密钥 v2：首次连接弹窗时勾选“始终允许”并点确定，只需这一次");
        }
        File tlsKey = new File(getFilesDir(), TLS_KEY_FILE);
        if (tlsKey.exists() && tlsKey.length() > 0) logEvent("已保存无线调试配对密钥（" + tlsKey.length() + " 字节）：无需重新配对，直接填连接端口点连接");
        else logEvent("无线调试（随机端口）尚未配对：仅用 5555 端口时无需配对，直接点连接即可");
        setContentView(root);
        applyImmersiveFullscreen();
        requestMicPermissionIfNeeded();
        // 横竖屏切换后把悬浮按键条/小标签拉回屏幕内，避免跑出边界。
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l == or - ol && b - t == ob - ot) return;
                if (navPlaced && navBar.getVisibility() == View.VISIBLE) applyPos(navBar, navLp, navLp.leftMargin, navLp.topMargin);
                if (navShowPlaced && navShowBtn.getVisibility() == View.VISIBLE) applyPos(navShowBtn, navShowLp, navShowLp.leftMargin, navShowLp.topMargin);
            }
        });
        // v0.3.2：画面适配完全由 FitFrameLayout 在每次 onMeasure/onLayout 里同步计算，不再依赖全局布局回调时序。
        // 启动后自动用 mDNS 找一次上次设备的无线调试连接端口（端口随机变化也能自动回填，无需重新配对）。
        if (lastIp.length() > 0 && !"5555".equals(lastPort)) {
            final String autoHost = lastIp;
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!destroyed && scanGen == 0 && autoHost.equals(ipEdit.getText().toString().trim())) {
                        startMdnsDiscovery(true, autoHost, scanGen);
                    }
                }
            }, 350);
        }
    }

    /** 沉浸式全屏：隐藏控制端自己的状态栏/导航栏，让画面铺满整块屏幕（从边缘滑动可临时唤出系统栏）。 */
    private void applyImmersiveFullscreen() {
        try {
            Window w = getWindow();
            if (w == null) return;
            View decor = w.getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    w.setAttributes(lp);
                }
            }
        } catch (Throwable t) { Log.w(TAG, "immersive fullscreen failed", t); }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 转屏后 root 尺寸会异步变化：立刻排一次，并在 80/220/500ms 再补算，避免用旧尺寸算出小画面。
        applyImmersiveFullscreen();
        scheduleSurfaceLayout();
        ui.postDelayed(new Runnable() { @Override public void run() { applyImmersiveFullscreen(); } }, 400);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        root = new FitFrameLayout(this);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                return handleTouch(event);
            }
        });

        // v0.4.8：初始连接页二次改版——以“连接目标”为主视觉卡片，减少碎说明文字、统一 18dp 圆角与间距；
        // 顶部/底部自适应留白：高屏整组垂直居中，小屏自动收缩并可滚动，360×800dp 一屏放完不拥挤。
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable pageBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF050C17, 0xFF091A2F, 0xFF0E2745});
        pageBg.setDither(true);
        panel.setBackground(pageBg);
        panel.setPadding(dp(PANEL_PAD_DP), dp(PANEL_PAD_DP), dp(PANEL_PAD_DP), dp(PANEL_PAD_DP));
        panel.setClickable(true);
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶部/底部自适应留白：高屏时整组内容垂直居中，小屏时压缩为最小间距并可滚动。
        Space topSpace = new Space(this);
        content.addView(topSpace, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6), 1f));

        // 品牌区：紧凑、留出呼吸感
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        TextView logo = makeUiText("简", 22, Color.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(gradientBg(0xFF22D3EE, 0xFF2563EB, 15, 0x40FFFFFF));
        logo.setElevation(dp(4));
        brand.addView(logo, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        brandCol.addView(makeUiText("简控", 24, UI_TEXT, true));
        TextView brandSub = makeUiText("无客户端 · ADB 内网直连", 11.5f, UI_SUB, false);
        brandSub.setLetterSpacing(0.04f);
        LinearLayout.LayoutParams bsubLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bsubLp.topMargin = dp(3);
        brandCol.addView(brandSub, bsubLp);
        LinearLayout.LayoutParams bcolLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bcolLp.leftMargin = dp(12);
        brand.addView(brandCol, bcolLp);
        TextView verChip = makeUiText("v" + APP_VERSION, 10.5f, 0xFF7DD3FC, true);
        verChip.setGravity(Gravity.CENTER);
        verChip.setPadding(dp(10), dp(5), dp(10), dp(5));
        verChip.setBackground(roundedBg(0x1A38BDF8, 0x3838BDF8, 99));
        brand.addView(verChip);
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brandLp.bottomMargin = dp(16);
        content.addView(brand, brandLp);

        // 主卡片：连接状态 + 目标 IP/端口 + 主按钮
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setBackground(heroCardBg());
        heroCard.setPadding(dp(17), dp(15), dp(17), dp(16));
        heroCard.setElevation(dp(4));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = makeUiText("●", 9, UI_ACCENT, false);
        statusDot.setIncludeFontPadding(false);
        statusRow.addView(statusDot);
        statusText = makeUiText("未连接 · 填入目标 IP 后点击连接", 12, 0xFFD6E6F7, false);
        statusText.setMaxLines(2);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setLineSpacing(dp(2), 1f);
        statusText.setLongClickable(true);
        statusText.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                showLogPopup();
                return true;
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stLp.leftMargin = dp(7);
        statusRow.addView(statusText, stLp);
        TextView logChip = makeUiText("日志", 10.5f, 0xFF7DD3FC, true);
        logChip.setGravity(Gravity.CENTER);
        logChip.setPadding(dp(11), dp(5), dp(11), dp(5));
        logChip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4438BDF8),
                roundedBg(0x1438BDF8, 0x3338BDF8, 99), null));
        logChip.setClickable(true);
        logChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showLogPopup(); }
        });
        LinearLayout.LayoutParams logChipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logChipLp.leftMargin = dp(8);
        statusRow.addView(logChip, logChipLp);
        heroCard.addView(statusRow);

        LinearLayout targetHead = new LinearLayout(this);
        targetHead.setOrientation(LinearLayout.HORIZONTAL);
        targetHead.setGravity(Gravity.CENTER_VERTICAL);
        targetHead.addView(makeUiText("连接目标", 14, UI_TEXT, true));
        TextView targetHint = makeUiText("局域网 IP · ADB 端口", 10.5f, UI_MUTED, false);
        LinearLayout.LayoutParams thLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        thLp.leftMargin = dp(8);
        targetHint.setGravity(Gravity.END);
        targetHead.addView(targetHint, thLp);
        LinearLayout.LayoutParams targetHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        targetHeadLp.topMargin = dp(14);
        heroCard.addView(targetHead, targetHeadLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ipEdit = new EditText(this);
        styleUiInput(ipEdit, "目标 IP 地址", InputType.TYPE_CLASS_TEXT);
        ipEdit.setText("192.168.1.15");
        row.addView(ipEdit, new LinearLayout.LayoutParams(0, dp(50), 1.6f));
        portEdit = new EditText(this);
        styleUiInput(portEdit, "端口", InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(String.valueOf(DEFAULT_ADB_PORT));
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(0, dp(50), 0.72f);
        portLp.leftMargin = dp(9);
        row.addView(portEdit, portLp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(9);
        heroCard.addView(row, rowLp);

        connectBtn = new Button(this);
        styleUiButton(connectBtn, true, 15.5f);
        connectBtn.setText("连接目标设备");
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startConnect(); }
        });
        LinearLayout.LayoutParams connectLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        connectLp.topMargin = dp(11);
        heroCard.addView(connectBtn, connectLp);
        content.addView(heroCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 主卡片与辅助卡片之间的固定呼吸间距
        Space gap1 = new Space(this);
        content.addView(gap1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        // 辅助卡片：无线调试配对 + 扫描附近设备合并到一张卡片，减少碎片化
        LinearLayout auxCard = makeUiCard();
        auxCard.setPadding(dp(15), dp(13), dp(15), dp(14));
        auxCard.setElevation(dp(2));
        LinearLayout auxHead = new LinearLayout(this);
        auxHead.setOrientation(LinearLayout.HORIZONTAL);
        auxHead.setGravity(Gravity.CENTER_VERTICAL);
        auxHead.addView(makeUiText("无线调试与附近设备", 13.5f, UI_TEXT, true));
        TextView auxHint = makeUiText("配对一次即可", 10.5f, UI_MUTED, false);
        LinearLayout.LayoutParams ahLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ahLp.leftMargin = dp(8);
        auxHint.setGravity(Gravity.END);
        auxHead.addView(auxHint, ahLp);
        auxCard.addView(auxHead);

        LinearLayout pairRow = new LinearLayout(this);
        pairRow.setOrientation(LinearLayout.HORIZONTAL);
        pairRow.setGravity(Gravity.CENTER_VERTICAL);
        pairPortEdit = new EditText(this);
        styleUiInput(pairPortEdit, "配对端口", InputType.TYPE_CLASS_NUMBER);
        pairPortEdit.setTextSize(13.5f);
        pairRow.addView(pairPortEdit, new LinearLayout.LayoutParams(0, dp(46), 1f));
        pairCodeEdit = new EditText(this);
        styleUiInput(pairCodeEdit, "6 位配对码", InputType.TYPE_CLASS_NUMBER);
        pairCodeEdit.setTextSize(13.5f);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, dp(46), 0.95f);
        codeLp.leftMargin = dp(8);
        pairRow.addView(pairCodeEdit, codeLp);
        pairBtn = new Button(this);
        styleUiButton(pairBtn, false, 13.5f);
        pairBtn.setText("配对");
        pairBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startPair(); }
        });
        LinearLayout.LayoutParams pairBtnLp = new LinearLayout.LayoutParams(dp(74), dp(46));
        pairBtnLp.leftMargin = dp(8);
        pairRow.addView(pairBtn, pairBtnLp);
        LinearLayout.LayoutParams pairRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pairRowLp.topMargin = dp(10);
        auxCard.addView(pairRow, pairRowLp);

        TextView pairNote = makeUiText("配对端口在目标机“使用配对码配对设备”弹窗内，仅首次需要。",
                10.5f, UI_MUTED, false);
        pairNote.setMaxLines(2);
        pairNote.setEllipsize(TextUtils.TruncateAt.END);
        pairNote.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(8);
        auxCard.addView(pairNote, noteLp);

        View divider = new View(this);
        divider.setBackgroundColor(0x244A6B8F);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        divLp.topMargin = dp(12);
        divLp.bottomMargin = dp(11);
        auxCard.addView(divider, divLp);

        LinearLayout scanRow = new LinearLayout(this);
        scanRow.setOrientation(LinearLayout.HORIZONTAL);
        scanRow.setGravity(Gravity.CENTER_VERTICAL);
        scanBtn = new Button(this);
        styleUiButton(scanBtn, false, 13.5f);
        scanBtn.setText("扫描附近设备");
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startScan(); }
        });
        scanRow.addView(scanBtn, new LinearLayout.LayoutParams(dp(124), dp(43)));
        scanStatus = makeUiText("同一 Wi-Fi 自动扫描 5555 与无线调试服务", 11, UI_SUB, false);
        scanStatus.setLineSpacing(dp(2), 1f);
        scanStatus.setMaxLines(3);
        scanStatus.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams scanStatusLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        scanStatusLp.leftMargin = dp(11);
        scanRow.addView(scanStatus, scanStatusLp);
        auxCard.addView(scanRow);
        scanResults = new LinearLayout(this);
        scanResults.setOrientation(LinearLayout.VERTICAL);
        auxCard.addView(scanResults, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(auxCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Space gap2 = new Space(this);
        content.addView(gap2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        // 使用提示：三条短句替代原来大段说明，既补充信息也填满屏幕留白
        LinearLayout tipsCard = makeUiCard();
        tipsCard.setPadding(dp(15), dp(12), dp(15), dp(13));
        tipsCard.setElevation(dp(1));
        tipsCard.addView(makeTipRow("连接成功自动进入远程画面，本页自动隐藏"));
        tipsCard.addView(makeTipRow("传声开启后只由你手动关闭，不会自动停"));
        tipsCard.addView(makeTipRow("点“日志”查看完整连接记录"));
        content.addView(tipsCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams micTopLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        micTopLp.topMargin = dp(10);
        // 麦克风传声：紧凑单行卡片
        LinearLayout micCard = new LinearLayout(this);
        micCard.setOrientation(LinearLayout.HORIZONTAL);
        micCard.setGravity(Gravity.CENTER_VERTICAL);
        micCard.setBackground(roundedBg(0xE6101E33, 0x334A6B8F, 18));
        micCard.setPadding(dp(13), dp(11), dp(13), dp(11));
        micCard.setElevation(dp(1));
        TextView micBadge = makeUiText("声", 13, 0xFF7DD3FC, true);
        micBadge.setGravity(Gravity.CENTER);
        micBadge.setBackground(roundedBg(0x1F38BDF8, 0x4038BDF8, 12));
        micCard.addView(micBadge, new LinearLayout.LayoutParams(dp(36), dp(36)));
        LinearLayout micCol = new LinearLayout(this);
        micCol.setOrientation(LinearLayout.VERTICAL);
        micCol.addView(makeUiText("麦克风传声", 14, UI_TEXT, true));
        TextView micDesc = makeUiText("开启后持续采集，只由你手动关闭", 11, UI_MUTED, false);
        LinearLayout.LayoutParams micDescLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        micDescLp.topMargin = dp(3);
        micCol.addView(micDesc, micDescLp);
        LinearLayout.LayoutParams micColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        micColLp.leftMargin = dp(11);
        micCard.addView(micCol, micColLp);
        micSwitch = new Switch(this);
        micSwitch.setShowText(false);
        micSwitch.setTextOn("");
        micSwitch.setTextOff("");
        micSwitch.setChecked(micEnabled);
        micSwitch.setContentDescription("麦克风传声开关");
        micSwitch.setThumbTintList(new ColorStateList(
                new int[][]{ {android.R.attr.state_checked}, {} },
                new int[]{0xFFFFFFFF, 0xFFB6C2D1}));
        micSwitch.setTrackTintList(new ColorStateList(
                new int[][]{ {android.R.attr.state_checked}, {} },
                new int[]{0xFF0EA5E9, 0xFF334155}));
        micSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                setMicEnabled(isChecked, true);
            }
        });
        micCard.addView(micSwitch, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(micCard, micTopLp);

        TextView footer = makeUiText("无客户端 · ADB 内网直连 · 画面 / 触控 / 传声", 10, 0xFF5B7692, false);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(11);
        content.addView(footer, footerLp);

        Space bottomSpace = new Space(this);
        content.addView(bottomSpace, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6), 1f));

        // v0.4.6：侧边悬浮操控台。旧版 6 个 56dp 单列文字按钮又高又挤；改为圆角深色卡片 + 两列网格：
        // 顶部窄条放拖动/隐藏，下面 返回|主页、多任务|传声、参数（整行），宽度固定 126dp，高度约 166dp。
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.VERTICAL);
        navBar.setBackground(roundedBg(0xCC0B1220, 0x33FFFFFF, 16));
        navBar.setPadding(dp(6), dp(5), dp(6), dp(6));
        navBar.setClickable(true);
        navBar.setElevation(dp(4));
        navBar.setVisibility(View.GONE);
        navLp = new FrameLayout.LayoutParams(dp(126), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        root.addView(navBar, navLp);

        LinearLayout deckHead = new LinearLayout(this);
        deckHead.setOrientation(LinearLayout.HORIZONTAL);
        deckHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView dragHandle = new TextView(this);
        dragHandle.setText("拖动");
        dragHandle.setTextColor(0xCCFFFFFF);
        dragHandle.setTextSize(11);
        dragHandle.setGravity(Gravity.CENTER);
        dragHandle.setIncludeFontPadding(false);
        dragHandle.setBackground(deckBg(0x1AFFFFFF, 0));
        bindDrag(dragHandle, navBar, navLp, null, "navx", "navy", new Runnable() {
            @Override public void run() { showLogPopup(); }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, dp(26), 1f);
        dlp.setMargins(dp(2), 0, dp(2), 0);
        deckHead.addView(dragHandle, dlp);

        TextView hideKey = new TextView(this);
        hideKey.setText("隐藏");
        hideKey.setTextColor(0xCCFFFFFF);
        hideKey.setTextSize(11);
        hideKey.setGravity(Gravity.CENTER);
        hideKey.setIncludeFontPadding(false);
        hideKey.setClickable(true);
        hideKey.setBackground(deckBg(0x1AFFFFFF, 0));
        hideKey.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showNavBarOnUi(false); }
        });
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(42), dp(26));
        hlp.setMargins(dp(2), 0, dp(2), 0);
        deckHead.addView(hideKey, hlp);
        navBar.addView(deckHead, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout keyRow1 = new LinearLayout(this);
        keyRow1.setOrientation(LinearLayout.HORIZONTAL);
        TextView backKey = makeDeckButton("返回");
        bindNavKey(backKey, KeyEvent.KEYCODE_BACK);
        keyRow1.addView(backKey, deckCellLp());
        TextView homeKey = makeDeckButton("主页");
        bindNavKey(homeKey, KeyEvent.KEYCODE_HOME);
        keyRow1.addView(homeKey, deckCellLp());
        navBar.addView(keyRow1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout keyRow2 = new LinearLayout(this);
        keyRow2.setOrientation(LinearLayout.HORIZONTAL);
        TextView recentKey = makeDeckButton("多任务");
        bindNavKey(recentKey, KeyEvent.KEYCODE_APP_SWITCH);
        keyRow2.addView(recentKey, deckCellLp());
        micNavBtn = makeDeckButton("传声关");
        micNavBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMicEnabled(!micEnabled, true); }
        });
        keyRow2.addView(micNavBtn, deckCellLp());
        navBar.addView(keyRow2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout keyRow3 = new LinearLayout(this);
        keyRow3.setOrientation(LinearLayout.HORIZONTAL);
        statsNavBtn = makeDeckButton("参数关");
        statsNavBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setStatsVisible(!statsVisible); }
        });
        keyRow3.addView(statsNavBtn, deckCellLp());
        navBar.addView(keyRow3, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        navShowBtn = new TextView(this);
        navShowBtn.setText("按键");
        navShowBtn.setTextColor(Color.WHITE);
        navShowBtn.setTextSize(13);
        navShowBtn.setGravity(Gravity.CENTER);
        navShowBtn.setIncludeFontPadding(false);
        navShowBtn.setBackground(deckBg(0xCC0B1220, 0x55FFFFFF));
        navShowBtn.setPadding(dp(13), dp(9), dp(13), dp(9));
        navShowBtn.setElevation(dp(4));
        navShowBtn.setVisibility(View.GONE);
        navShowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        root.addView(navShowBtn, navShowLp);
        bindDrag(navShowBtn, navShowBtn, navShowLp, new Runnable() {
            @Override public void run() { showNavBarOnUi(true); }
        }, "btnx", "btny", new Runnable() {
            @Override public void run() { showLogPopup(); }
        });

        // v0.4.6：实时参数浮窗（默认关闭，由侧边操控台「参数」按钮开关；整张卡片可按住拖动并记住位置）。
        statsPanel = new LinearLayout(this);
        statsPanel.setOrientation(LinearLayout.VERTICAL);
        statsPanel.setBackground(roundedBg(0xD90B1220, 0x5545C7EA, 14));
        statsPanel.setPadding(dp(10), dp(8), dp(10), dp(9));
        statsPanel.setElevation(dp(5));
        statsPanel.setClickable(true);
        statsPanel.setVisibility(View.GONE);
        statsLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        root.addView(statsPanel, statsLp);
        TextView statsTitle = new TextView(this);
        statsTitle.setText("实时参数 · 按住拖动");
        statsTitle.setTextColor(0xFF7DD3FC);
        statsTitle.setTextSize(11);
        statsTitle.setTypeface(Typeface.DEFAULT_BOLD);
        statsTitle.setIncludeFontPadding(false);
        statsPanel.addView(statsTitle);
        statsBody = new TextView(this);
        statsBody.setTextColor(0xFFE5EAF2);
        statsBody.setTextSize(11);
        statsBody.setTypeface(Typeface.MONOSPACE);
        statsBody.setLineSpacing(dp(2), 1f);
        statsBody.setIncludeFontPadding(false);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.setMargins(0, dp(5), 0, 0);
        statsPanel.addView(statsBody, sbLp);
        bindDrag(statsPanel, statsPanel, statsLp, null, "statsx", "statsy", null);

        // 长按日志弹窗：顶部状态区/连接后的“按键”“拖动”处均可触发，显示约 3 秒自动消失。
        logPopup = new TextView(this);
        logPopup.setTextColor(Color.WHITE);
        logPopup.setTextSize(11);
        logPopup.setPadding(dp(10), dp(8), dp(10), dp(8));
        logPopup.setBackgroundColor(0xEE000000);
        logPopup.setVisibility(View.GONE);
        logPopup.setClickable(false);
        logPopup.setFocusable(false);
        logPopup.setMaxLines(20);
        FrameLayout.LayoutParams logLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        logLp.setMargins(dp(10), dp(10), dp(10), dp(10));
        root.addView(logPopup, logLp);
    }

    private TextView makeUiText(String text, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setIncludeFontPadding(false);
        return t;
    }

    private GradientDrawable gradientBg(int start, int end, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{start, end});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    private LinearLayout makeUiCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBg(0xE6101E33, 0x334A6B8F, 18));
        card.setPadding(dp(15), dp(14), dp(15), dp(14));
        card.setElevation(dp(2));
        return card;
    }

    /** v0.4.8 主连接卡片：深蓝渐变 + 细亮描边，形成整页视觉重心。 */
    private GradientDrawable heroCardBg() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF162E4D, 0xFF0C1B30});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(20));
        g.setStroke(Math.max(1, dp(1)), 0x4D5AA7D6);
        return g;
    }

    private LinearLayout makeTipRow(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = makeUiText("•", 14, UI_ACCENT, true);
        dot.setGravity(Gravity.CENTER);
        row.addView(dot, new LinearLayout.LayoutParams(dp(14), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView tv = makeUiText(text, 11.2f, UI_SUB, false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tvLp.leftMargin = dp(2);
        row.addView(tv, tvLp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        row.setLayoutParams(lp);
        return row;
    }

    private void addSectionHeader(LinearLayout card, String title, String subtitle) {
        card.addView(makeUiText(title, 15, UI_TEXT, true));
        TextView sub = makeUiText(subtitle, 11, UI_MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        card.addView(sub, lp);
    }

    private Drawable inputBg() {
        StateListDrawable d = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setShape(GradientDrawable.RECTANGLE);
        focused.setColor(0xFF12273F);
        focused.setCornerRadius(dp(14));
        focused.setStroke(Math.max(1, dp(2)), 0xFF38BDF8);
        GradientDrawable normal = new GradientDrawable();
        normal.setShape(GradientDrawable.RECTANGLE);
        normal.setColor(0xFF0A1729);
        normal.setCornerRadius(dp(14));
        normal.setStroke(Math.max(1, dp(1)), 0xFF29415F);
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    private void styleUiInput(EditText e, String hint, int inputType) {
        e.setHint(hint);
        e.setTextColor(UI_TEXT);
        e.setHintTextColor(0xFF6F86A0);
        e.setTextSize(14);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setPadding(dp(14), 0, dp(14), 0);
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setBackground(inputBg());
        e.setHighlightColor(0x5538BDF8);
        e.setSelectAllOnFocus(false);
    }

    private void styleUiButton(Button b, boolean primary, float sp) {
        b.setAllCaps(false);
        b.setTextSize(sp);
        b.setTextColor(primary ? Color.WHITE : UI_ACCENT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        b.setElevation(0f);
        b.setLetterSpacing(0.03f);
        if (primary) {
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x55FFFFFF),
                    gradientBg(0xFF0EA5E9, 0xFF2563EB, 15, 0x3340D8FF), null));
        } else {
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4438BDF8),
                    roundedBg(0x1638BDF8, 0x5538BDF8, 13), null));
        }
    }

    /** v0.4.6：圆角卡片背景（可带描边）与按压水波纹，替代旧版一块纯色矩形。 */
    private GradientDrawable roundedBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fillColor);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    private RippleDrawable deckBg(int fillColor, int strokeColor) {
        return new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
                roundedBg(fillColor, strokeColor, 11), null);
    }

    private void setDeckBtnColor(TextView v, int fillColor, int strokeColor) {
        if (v == null) return;
        v.setBackground(deckBg(fillColor, strokeColor));
    }

    private TextView makeDeckButton(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setMinWidth(0);
        t.setMinHeight(0);
        t.setClickable(true);
        setDeckBtnColor(t, 0x24FFFFFF, 0x20FFFFFF);
        return t;
    }

    private LinearLayout.LayoutParams deckCellLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp.setMargins(dp(3), dp(3), dp(3), 0);
        return lp;
    }

    private void bindNavKey(TextView v, final int keyCode) {
        v.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                sendKey(KeyEvent.ACTION_DOWN, keyCode);
                sendKey(KeyEvent.ACTION_UP, keyCode);
            }
        });
    }

    /** 把悬浮条或小标签拖到任意位置：拖动移动并记住位置，轻点（仅小标签）触发 onClick，长按触发日志弹窗。 */
    private void bindDrag(final View touchView, final View moveView, final FrameLayout.LayoutParams moveLp,
                          final Runnable onClick, final String kx, final String ky, final Runnable onLongPress) {
        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        touchView.setClickable(true);
        touchView.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startX, startY;
            boolean moved, longFired;
            Runnable pendingLong;

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = moveLp.leftMargin;
                        startY = moveLp.topMargin;
                        moved = false;
                        longFired = false;
                        if (pendingLong != null) v.removeCallbacks(pendingLong);
                        if (onLongPress != null) {
                            final View vv = v;
                            pendingLong = new Runnable() {
                                @Override public void run() {
                                    if (!moved) {
                                        longFired = true;
                                        onLongPress.run();
                                    }
                                }
                            };
                            vv.postDelayed(pendingLong, 550L);
                        }
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - downRawX);
                        int dy = (int) (e.getRawY() - downRawY);
                        if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                            moved = true;
                            if (pendingLong != null) v.removeCallbacks(pendingLong);
                        }
                        if (moved) applyPos(moveView, moveLp, startX + dx, startY + dy);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (pendingLong != null) v.removeCallbacks(pendingLong);
                        if (longFired) return true;
                        if (moved) {
                            getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                                    .putInt(kx, moveLp.leftMargin).putInt(ky, moveLp.topMargin).apply();
                        } else if (onClick != null) {
                            onClick.run();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (pendingLong != null) v.removeCallbacks(pendingLong);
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

    /** 请求重新测量/布局；FitFrameLayout 会在每次 onMeasure/onLayout 用当前真实尺寸同步重算，不再依赖延迟回调抢时序。 */
    private void scheduleSurfaceLayout() {
        if (!destroyed && root != null) root.requestLayout();
    }

    /** 第一次显示时恢复上次拖动位置：操控台/小标签默认在屏幕右侧居中，参数面板默认在左上角；均可拖动并记住位置。 */
    private void ensurePlaced(final View v, final FrameLayout.LayoutParams lp, final String kx, final String ky) {
        v.post(new Runnable() {
            int tries = 0;
            @Override public void run() {
                if (destroyed || v.getVisibility() != View.VISIBLE) return;
                // 刚从 GONE 改为 VISIBLE 时宽高仍为 0：等一次布局完成后再定位，避免侧边操控台停在左上角。
                if ((v.getWidth() <= 0 || root.getWidth() <= 0) && tries++ < 40) {
                    v.postDelayed(this, 50L);
                    return;
                }
                if (v.getWidth() <= 0 || root.getWidth() <= 0) return;
                boolean isStats = (v == statsPanel);
                boolean placed = isStats ? statsPlaced : ((v == navBar) ? navPlaced : navShowPlaced);
                if (!placed) {
                    SharedPreferences sp = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
                    int sx = sp.getInt(kx, -1);
                    int sy = sp.getInt(ky, -1);
                    if (sx < 0 || sy < 0) {
                        if (isStats) {
                            sx = dp(8);
                            sy = dp(64);
                        } else {
                            sx = root.getWidth() - v.getWidth() - dp(4);
                            sy = (root.getHeight() - v.getHeight()) / 2;
                        }
                    }
                    applyPos(v, lp, sx, sy);
                    if (isStats) statsPlaced = true;
                    else if (v == navBar) navPlaced = true;
                    else navShowPlaced = true;
                } else {
                    applyPos(v, lp, lp.leftMargin, lp.topMargin);
                }
            }
        });
    }

    /** 只在 UI 线程调用。show=true 显示侧边操控台；show=false 隐藏成可拖动小标签；未连接时全部隐藏。参数面板由自己的开关独立控制。 */
    private void showNavBarOnUi(boolean show) {
        boolean on = connected && !destroyed;
        navBar.setVisibility(on && show ? View.VISIBLE : View.GONE);
        navShowBtn.setVisibility(on && !show ? View.VISIBLE : View.GONE);
        if (on && show) ensurePlaced(navBar, navLp, "navx", "navy");
        if (on && !show) ensurePlaced(navShowBtn, navShowLp, "btnx", "btny");
        updateStatsPanelVisibility();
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
        final int gen = ++scanGen;
        stopMdnsDiscovery();
        synchronized (mdnsFound) { mdnsFound.clear(); }
        scanShown.clear();
        scanResults.removeAllViews();
        // 并行启动 mDNS：无线调试（Android 11+）的随机连接端口只能靠 _adb-tls-connect._tcp. 发现
        startMdnsDiscovery(false, null, gen);
        if (hosts.isEmpty()) {
            scanStatus.setText("未找到局域网 IPv4，正在通过 mDNS 查找无线调试…");
            return;
        }
        scanning = true;
        scanBtn.setEnabled(false);
        scanBtn.setText("扫描中…");
        scanStatus.setText("扫描 " + hosts.size() + " 个地址的 5555 端口，并查找无线调试 mDNS…");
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
                scanShown.clear();
                List<String> all = new ArrayList<String>(list);
                List<String> mdns = snapshotMdnsFound();
                for (String ep : mdns) if (!all.contains(ep)) all.add(ep);
                if (all.isEmpty()) {
                    scanStatus.setText("扫了 " + total + " 个地址，未发现 5555 端口；mDNS 仍在查找无线调试…");
                    return;
                }
                scanStatus.setText("发现 " + all.size() + " 个，点一下填入 IP 和端口" + (mdns.isEmpty() ? "" : "（含无线调试）"));
                for (String ep : all) addScanResult(ep, mdns.contains(ep));
            }
        });
    }

    /** 列表项显示“IP:端口”，点一下把 IP 和端口分别填进上面两个输入框，再点“连接”即可。 */
    private void addScanResult(final String endpoint, boolean wireless) {
        if (endpoint == null || endpoint.lastIndexOf(':') <= 0) return;
        if (!scanShown.add(endpoint)) return;
        int colon = endpoint.lastIndexOf(':');
        final String host = endpoint.substring(0, colon);
        final String port = endpoint.substring(colon + 1);
        TextView t = makeUiText(wireless ? (endpoint + "  ·  无线调试 TLS") : endpoint,
                13, UI_TEXT, true);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(12), dp(11), dp(12), dp(11));
        t.setBackground(deckBg(0x1A38BDF8, 0x3338BDF8));
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ipEdit.setText(host);
                portEdit.setText(port);
                getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                        .putString("ip", host).putString("port", port).apply();
                scanStatus.setText("已填入 " + endpoint + (wireless ? "（无线调试）" : "") + "，点“连接”");
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        scanResults.addView(t, lp);
    }

    // ---------------- mDNS 自动发现无线调试连接端口（_adb-tls-connect._tcp.） ----------------

    private List<String> snapshotMdnsFound() {
        synchronized (mdnsFound) { return new ArrayList<String>(mdnsFound); }
    }

    /**
     * 启动 mDNS 查找 Android 11+ 无线调试的连接服务。auto=true 表示静默自动回填（启动/配对成功后）：
     * 只匹配 wantHost 或当前 IP 框里的设备；auto=false 表示用户点了“扫描”，全部列到结果里。
     */
    private void startMdnsDiscovery(final boolean auto, final String wantHost, final int gen) {
        if (destroyed) return;
        stopMdnsDiscovery();
        try {
            if (nsdManager == null) nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) {
                logEvent("本机 NsdManager 不可用，无法自动发现无线调试端口，请手动填连接端口");
                return;
            }
            final NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String serviceType) {
                    logEvent("mDNS 开始查找无线调试端口 " + serviceType);
                }
                @Override public void onServiceFound(NsdServiceInfo info) {
                    enqueueMdnsResolve(info, auto, wantHost, gen);
                }
                @Override public void onServiceLost(NsdServiceInfo info) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    Log.w(TAG, "mDNS start failed: " + errorCode);
                    logEvent("mDNS 启动失败（" + errorCode + "）");
                    if (!auto) ui.post(new Runnable() { @Override public void run() {
                        if (scanStatus != null) scanStatus.setText("mDNS 自动发现不可用（" + errorCode + "），请手动填端口");
                    }});
                }
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            };
            nsdListener = dl;
            // 先停掉旧发现后等一小会儿再启动，避免 NsdManager 报“已有发现在进行中”
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (nsdListener != dl || destroyed || nsdManager == null) return;
                    try {
                        nsdManager.discoverServices(NSD_TLS_CONNECT, NsdManager.PROTOCOL_DNS_SD, dl);
                    } catch (Throwable t) {
                        Log.w(TAG, "mDNS discover exception", t);
                        logEvent("mDNS 不可用：" + oneLine(String.valueOf(t.getMessage())));
                    }
                }
            }, 120L);
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (nsdListener != dl) return;
                    stopMdnsDiscovery();
                    if (auto) autoConnectAfterPair = false;
                    if (auto && !destroyed && statusText != null && !connected && !connecting && !pairing) {
                        String cur = statusText.getText() == null ? "" : statusText.getText().toString();
                        if (cur.contains("正在") || cur.contains("查找")) {
                            applyStatusUi("已保存配对密钥；若未自动发现端口，请填目标机“无线调试”主页面的连接端口再点“连接”（无需重新配对）");
                        }
                    } else if (!auto && !destroyed && scanStatus != null && !scanning) {
                        String cur = scanStatus.getText() == null ? "" : scanStatus.getText().toString();
                        if (cur.contains("仍在查找")) scanStatus.setText("未发现无线调试设备；可手动填目标 IP 和端口");
                    }
                }
            }, auto ? 6000L : 9000L);
        } catch (Throwable t) {
            Log.w(TAG, "mDNS start failed", t);
            logEvent("mDNS 不可用：" + oneLine(String.valueOf(t.getMessage())));
            if (!auto) ui.post(new Runnable() { @Override public void run() {
                if (scanStatus != null) scanStatus.setText("mDNS 自动发现不可用，请手动填无线调试连接端口");
            }});
        }
    }

    private void stopMdnsDiscovery() {
        final NsdManager.DiscoveryListener dl = nsdListener;
        nsdListener = null;
        if (dl != null && nsdManager != null) {
            try { nsdManager.stopServiceDiscovery(dl); } catch (Throwable ignored) {}
        }
        synchronized (nsdResolveQueue) {
            nsdResolveQueue.clear();
            nsdResolving = false;
        }
    }

    private void enqueueMdnsResolve(NsdServiceInfo info, boolean auto, String wantHost, int gen) {
        if (info == null) return;
        boolean start = false;
        synchronized (nsdResolveQueue) {
            if (nsdResolveQueue.size() >= 12) return;
            nsdResolveQueue.add(new MdnsPending(info, auto, wantHost, gen));
            if (!nsdResolving) { nsdResolving = true; start = true; }
        }
        if (start) ui.post(new Runnable() { @Override public void run() { resolveNextMdns(); } });
    }

    private void resolveNextMdns() {
        final MdnsPending p;
        synchronized (nsdResolveQueue) {
            p = nsdResolveQueue.poll();
            if (p == null) { nsdResolving = false; return; }
        }
        if (nsdManager == null || destroyed) {
            synchronized (nsdResolveQueue) { nsdResolving = false; }
            return;
        }
        try {
            nsdManager.resolveService(p.info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(TAG, "mDNS resolve failed: " + errorCode);
                    ui.post(new Runnable() { @Override public void run() { resolveNextMdns(); } });
                }
                @Override public void onServiceResolved(final NsdServiceInfo serviceInfo) {
                    ui.post(new Runnable() { @Override public void run() {
                        handleMdnsResolved(serviceInfo, p.auto, p.wantHost, p.gen);
                        resolveNextMdns();
                    }});
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "mDNS resolve exception", t);
            ui.post(new Runnable() { @Override public void run() { resolveNextMdns(); } });
        }
    }

    /** 只在 UI 线程调用。过滤 IPv6/回环，只取 IPv4 地址。 */
    private void handleMdnsResolved(NsdServiceInfo info, boolean auto, String wantHost, int gen) {
        if (destroyed || info == null) return;
        int port = info.getPort();
        if (port <= 0 || port > 65535) return;
        String host = null;
        try {
            InetAddress addr = info.getHost();
            if (addr instanceof Inet4Address) {
                host = addr.getHostAddress();
            } else if (addr != null) {
                byte[] ab = addr.getAddress();
                if (ab != null && ab.length == 4) host = InetAddress.getByAddress(ab).getHostAddress();
            }
        } catch (Throwable ignored) {}
        String serviceName = info.getServiceName() == null ? "" : info.getServiceName();
        reportMdnsEndpoint(host, port, serviceName, auto, wantHost, gen);
    }

    /** 只在 UI 线程调用：NsdManager 与原始 mDNS 两条路发现的无线调试端点都汇总到这里。 */
    private void reportMdnsEndpoint(String host, int port, String serviceName,
                                    boolean auto, String wantHost, int gen) {
        if (destroyed) return;
        if (port <= 0 || port > 65535) return;
        if (host == null || host.length() == 0 || host.startsWith("127.")) return;
        final String endpoint = host + ":" + port;

        if (auto) {
            if (wantHost != null && wantHost.length() > 0 && !wantHost.equals(host)) return;
            String currentIp = ipEdit == null ? "" : ipEdit.getText().toString().trim();
            if (currentIp.length() > 0 && !currentIp.equals(host)) return;
            String oldPort = portEdit == null ? "" : portEdit.getText().toString().trim();
            String newPort = String.valueOf(port);
            // 未配对、且用户存的是传统 5555 入口时不要自动改成需要配对的 TLS 端口
            if ("5555".equals(oldPort) && new File(getFilesDir(), TLS_KEY_FILE).length() <= 0) return;
            if (portEdit != null && !oldPort.equals(newPort)) {
                portEdit.setText(newPort);
                if (ipEdit != null && ipEdit.getText().toString().trim().length() == 0) ipEdit.setText(host);
                getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                        .putString("ip", host).putString("port", newPort).apply();
                logEvent("自动发现无线调试连接端口 " + endpoint + "（已保存配对密钥，无需重新配对）");
            } else if (!endpoint.equals(lastMdnsLogged)) {
                logEvent("mDNS 已确认无线调试连接端口 " + endpoint);
            }
            lastMdnsLogged = endpoint;
            if (statusText != null && !connected && !connecting && !pairing) {
                applyStatusUi("已自动发现无线调试连接端口 " + host + ":" + port
                        + "（已保存密钥，直接点连接）");
            }
            if (autoConnectAfterPair && !connected && !connecting && !pairing) {
                autoConnectAfterPair = false;
                logEvent("配对后自动连接已发现的无线调试端口 " + endpoint);
                startConnect();
            }
            return;
        }

        if (gen != scanGen) return;
        boolean isNew = false;
        synchronized (mdnsFound) {
            if (!mdnsFound.contains(endpoint)) { mdnsFound.add(endpoint); isNew = true; }
        }
        if (!isNew) return;
        logEvent("mDNS 发现无线调试 " + endpoint + (serviceName.length() > 0 ? " (" + serviceName + ")" : ""));
        // TCP 扫描已结束时直接追加到列表；还在扫则等 finishScan 统一渲染
        if (!scanning) addScanResult(endpoint, true);
        if (scanStatus != null) {
            scanStatus.setText("发现无线调试 " + endpoint + "（点一下填入，已配对可直接连接）");
        }
    }

    private String lastMdnsLogged = "";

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
        if (connecting || connected || pairing) return;
        final String host = ipEdit.getText().toString().trim();
        if (host.length() == 0) {
            postStatus("请输入目标 IP");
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
        pairBtn.setEnabled(false);
        touchQueue.clear();
        lastServerLine = "";
        logEvent("开始连接 " + host + ":" + p);
        new Thread(new Runnable() {
            @Override public void run() { doConnect(host, p); }
        }, "jkc-simple-connect").start();
    }

    /** Android 11+ 无线调试配对：目标机“使用配对码配对设备”的随机端口 + 6 位配对码。 */
    private void startPair() {
        if (pairing || connecting || connected) return;
        final String host = ipEdit.getText().toString().trim();
        if (host.length() == 0) {
            postStatus("请输入目标 IP（配对弹窗和无线调试主页面显示的 IP）");
            return;
        }
        int pp = -1;
        try { pp = Integer.parseInt(pairPortEdit.getText().toString().trim()); } catch (Throwable ignored) {}
        if (pp <= 0 || pp > 65535) {
            postStatus("请输入目标机“使用配对码配对设备”弹窗里的配对端口");
            return;
        }
        final String code = pairCodeEdit.getText().toString().trim();
        if (!code.matches("\\d{6}")) {
            postStatus("请输入 6 位数字配对码");
            return;
        }
        final int pairPort = pp;
        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                .putString("ip", host).putString("pairport", String.valueOf(pairPort)).apply();
        pairing = true;
        autoConnectAfterPair = false;
        pairBtn.setEnabled(false);
        connectBtn.setEnabled(false);
        logEvent("开始无线调试配对 " + host + ":" + pairPort);
        new Thread(new Runnable() {
            @Override public void run() { doPair(host, pairPort, code); }
        }, "jkc-simple-pair").start();
    }

    private void doPair(String host, int pairPort, String code) {
        try {
            AdbPairing.pair(host, pairPort, code, new File(getFilesDir(), TLS_KEY_FILE),
                    new AdbPairing.Listener() {
                        @Override public void onStatus(String msg) { postStatus(msg); }
                    });
            if (!destroyed) {
                logEvent("配对成功并已保存配对密钥；正在通过 mDNS 自动查找无线调试连接端口（无需重新配对）");
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (portEdit != null) portEdit.setText("");
                        autoConnectAfterPair = true;
                        applyStatusUi("配对成功！已保存密钥，正在自动查找无线调试连接端口…");
                        if (!destroyed) startMdnsDiscovery(true, host, scanGen);
                    }
                });
            }
        } catch (Throwable t) {
            Log.w(TAG, "pair failed", t);
            if (!destroyed) postStatus("配对失败：" + oneLine(String.valueOf(t.getMessage())));
        } finally {
            pairing = false;
            if (!destroyed) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        pairBtn.setEnabled(true);
                        connectBtn.setEnabled(!connected && !connecting);
                    }
                });
            }
        }
    }

    private void doConnect(String host, int adbPort) {
        SelfAdb a = null;
        try {
            SelfAdb existing = adb;
            boolean reused = existing != null && existing.isConnected()
                    && host.equals(activeAdbHost) && adbPort == activeAdbPort;
            if (reused) {
                a = existing;
                logEvent("复用已授权的 ADB 连接 " + host + ":" + adbPort + "，不再重新认证");
                postStatus("ADB 已连接（复用已授权连接，无需重新弹授权）");
            } else {
                postStatus("ADB 连接 " + host + ":" + adbPort + " ...");
                if (existing != null) {
                    try { existing.close(); } catch (Throwable ignored) {}
                }
                a = new SelfAdb(new SelfAdb.Listener() {
                    @Override public void onStatus(String msg) { postStatus(msg); }
                }, new File(getFilesDir(), TLS_KEY_FILE), new File(getFilesDir(), PLAIN_KEY_FILE));
                adb = a;
                activeAdbHost = host;
                activeAdbPort = adbPort;
                a.connect(host, adbPort, 60000L);
                if (destroyed) return;
                String keyInfo = " 密钥指纹 " + a.getKeyFingerprint()
                        + (a.wasAuthPrompted() ? "｜本次目标机弹了授权" : "｜目标机已认可保存密钥（未弹授权）");
                logEvent("ADB 已连接" + (a.isTls() ? "（TLS 无线调试）" : "（传统明文 5555，复用已保存密钥）") + keyInfo);
                postStatus("ADB 已连接" + (a.isTls() ? "（TLS 无线调试）" : "（传统明文）") + "：" + oneLine(a.getBanner()));
                // 目标机 Android 10 默认 7 天后让“始终允许”的密钥过期；通过 shell 把授权有效期设为 0（永不过期）。
                try {
                    String out = a.shell("settings put global adb_allowed_connection_time 0 2>/dev/null; "
                            + "settings get global adb_allowed_connection_time 2>/dev/null", 2500L);
                    logEvent("目标机 ADB 授权有效期：adb_allowed_connection_time=" + oneLine(out) + "（0=永不过期）");
                } catch (Throwable t) {
                    logEvent("设置目标机 ADB 授权有效期失败（忽略）：" + oneLine(String.valueOf(t.getMessage())));
                }
            }

            try {
                a.shell("pkill -f com.jkc.remote.simple.Server 2>/dev/null; "
                        + "pkill -f jkc_simple.dex 2>/dev/null; pkill -f jkc_simple 2>/dev/null; true", 3000L);
            } catch (Throwable ignored) {}

            int targetSdk = queryTargetSdk(a);
            activeTargetSdk = targetSdk;

            File dex = extractAsset(ASSET_DEX);
            a.push(dex, REMOTE_DEX, 30000L);
            postStatus("已推送服务端 dex（" + dex.length() + " 字节），启动服务端...");

            String cmd = "export CLASSPATH=" + REMOTE_DEX + "; "
                    + "/system/bin/app_process /system/bin --nice-name=jkc_simple "
                    + "com.jkc.remote.simple.Server " + VIDEO_PORT + " 2>&1";
            SelfAdb.Stream sh = a.shellStream(cmd, 10000L);
            serverLogStream = sh;
            startServerLogThread(sh);
            if (micEnabled) {
                prepareTargetMicHelper(a, targetSdk);
            } else {
                logEvent("麦克风传音开关：关（跳过目标机麦克风助手安装/启动，不采集环境声）");
            }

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
                    @Override public void run() {
                        connectBtn.setEnabled(!connected);
                        pairBtn.setEnabled(!pairing && !connected);
                    }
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
                            lastServerLine = oneLine(ln);
                            logEvent("服务端: " + lastServerLine);
                            if (!connected && !destroyed) {
                                final String text = "服务端: " + lastServerLine;
                                ui.post(new Runnable() {
                                    @Override public void run() {
                                        applyStatusUi(text);
                                    }
                                });
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, "jkc-simple-log");
        t.setDaemon(true);
        t.start();
    }

    /** 读极简协议：S_CONFIG(编码宽高+旋转+触控宽高) / S_VIDEO(pts+flags+H.264)，数据直接读进解码器输入缓冲。 */
    private void readVideoLoop(String host, DataInputStream in) {
        try {
            while (!destroyed && !Thread.currentThread().isInterrupted()) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > MAX_PACKET) throw new IOException("bad packet len " + len);
                // v0.4.6 实时参数：只读累计字节数，不影响后续读取/解码。
                statTotalBytes += 5L + len;
                if (type == S_VIDEO) statVideoBytes += 5L + len;
                else if (type == S_AUDIO) statAudioBytes += 5L + len;
                if (type == S_CONFIG && (len == 16 || len == 24)) {
                    int magic = in.readInt();
                    int w = in.readInt();
                    int h = in.readInt();
                    int rot = in.readInt();
                    int tw = w, th = h;
                    if (len == 24) {
                        tw = in.readInt();
                        th = in.readInt();
                    }
                    if (magic != MAGIC || w <= 0 || h <= 0 || tw <= 0 || th <= 0) throw new IOException("bad config");
                    videoW = w;
                    videoH = h;
                    touchW = tw;
                    touchH = th;
                    videoRotation = rot;
                    csd = null;
                    pendingKeyFrame = null;
                    synchronized (decodeStatLock) { decodeEnqueuedAt.clear(); }
                    boolean first = !connected;
                    String sizeText = w + "x" + h + ((tw != w || th != h) ? "（触控 " + tw + "x" + th + "）" : "");
                    Log.i(TAG, "config " + sizeText + " rot=" + rot + (first ? "" : " (rotation)"));
                    logEvent("目标画面 " + sizeText + " rotation=" + rot);
                    applyClientOrientationToVideo(w, h, rot);
                    ui.post(new Runnable() {
                        @Override public void run() { scheduleSurfaceLayout(); }
                    });
                    if (first) {
                        resetStatsForNewSession();
                        connected = true;
                        remoteVolInitialized = false;
                        remoteVolLevel = -1;
                        remoteVolMax = -1;
                        postStatus("已连接 " + sizeText);
                        startDecoderIfReady();
                        startTouchLoop(host);
                        startVolumeSyncLoop();
                        ui.post(new Runnable() {
                            @Override public void run() {
                                panel.setVisibility(View.GONE);
                                connectBtn.setEnabled(false);
                                showNavBarOnUi(true);
                            }
                        });
                    } else {
                        // 目标横竖屏切换或服务端切换编码兜底：按新宽高重建解码器并刷新布局。
                        releaseDecoder();
                        startDecoderIfReady();
                    }
                } else if (type == S_VOLUME && len == 8) {
                    int cur = in.readInt();
                    int max = in.readInt();
                    applyRemoteVolume(cur, max);
                } else if (type == S_AUDIO_CONFIG && len >= 16) {
                    int amagic = in.readInt();
                    int arate = in.readInt();
                    int ach = in.readInt();
                    int abits = in.readInt();
                    if (len > 16) skipFully(in, len - 16);
                    configureRemoteAudio(amagic, arate, ach, abits);
                } else if (type == S_AUDIO && len > 0) {
                    if (audioTrack == null || len > 65536) {
                        statAudioDrops++;
                        skipFully(in, len);
                    } else {
                        byte[] chunk = new byte[len];
                        in.readFully(chunk);
                        while (!audioPcmQueue.offer(chunk)) {
                            audioPcmQueue.poll();
                            statAudioDrops++;
                        }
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
        boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        statVideoFrames++;
        MediaCodec d = decoder;
        if (d == null) {
            // 解码器还没建好：保留首个关键帧，等 startDecoderIfReady 后立刻喂入，避免开场黑屏等到 2 秒后的下一个 I 帧。
            if (key && dataLen > 0 && dataLen <= 8 * 1024 * 1024) {
                byte[] k = new byte[dataLen];
                in.readFully(k);
                pendingKeyFrame = k;
                pendingKeyPts = ptsUs;
                pendingKeyFlags = flags;
            } else {
                statVideoDrops++;
                skipFully(in, dataLen);
            }
            return;
        }
        int idx;
        try {
            idx = d.dequeueInputBuffer(key ? 50L * 1000L : 0L);
        } catch (Throwable t) {
            statVideoDrops++;
            skipFully(in, dataLen);
            return;
        }
        if (idx < 0) {
            statVideoDrops++;
            skipFully(in, dataLen);
            return;
        }
        ByteBuffer ib = null;
        try { ib = d.getInputBuffer(idx); } catch (Throwable ignored) {}
        if (ib == null || ib.capacity() < dataLen) {
            statVideoDrops++;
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
            synchronized (decodeStatLock) {
                if (decodeEnqueuedAt.size() > 96) decodeEnqueuedAt.clear();
                decodeEnqueuedAt.put(Long.valueOf(ptsUs), Long.valueOf(System.nanoTime()));
            }
        } catch (Throwable t) {
            statVideoDrops++;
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

    private void queueArrayFrame(MediaCodec d, byte[] data, long ptsUs, int flags) {
        try {
            int idx = d.dequeueInputBuffer(50L * 1000L);
            if (idx < 0) return;
            ByteBuffer ib = d.getInputBuffer(idx);
            if (ib == null || ib.capacity() < data.length) {
                d.queueInputBuffer(idx, 0, 0, ptsUs, 0);
                return;
            }
            ib.clear();
            ib.put(data);
            d.queueInputBuffer(idx, 0, data.length, ptsUs, flags);
            synchronized (decodeStatLock) {
                decodeEnqueuedAt.put(Long.valueOf(ptsUs), Long.valueOf(System.nanoTime()));
            }
        } catch (Throwable t) {
            Log.w(TAG, "queue cached keyframe failed: " + t);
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
            byte[] k = pendingKeyFrame;
            if (k != null) {
                pendingKeyFrame = null;
                queueArrayFrame(d, k, pendingKeyPts, pendingKeyFlags);
            }
            Log.i(TAG, "decoder started " + d.getName() + " " + videoW + "x" + videoH
                    + (k != null ? " (queued first keyframe " + k.length + "B)" : " (minimal config)"));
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
                    Long enq = null;
                    synchronized (decodeStatLock) {
                        enq = decodeEnqueuedAt.remove(Long.valueOf(info.presentationTimeUs));
                    }
                    if (enq != null && info.size > 0) {
                        double ms = (System.nanoTime() - enq.longValue()) / 1e6;
                        double old = statDecodeMs;
                        statDecodeMs = old < 0 ? ms : old * 0.85 + ms * 0.15;
                    }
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
        synchronized (decodeStatLock) { decodeEnqueuedAt.clear(); }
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
        // 尺寸由 FitFrameLayout 同步算好，surfaceChanged 只需在 Surface 刚重建时补建解码器。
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
                scheduleSurfaceLayout();
            }
        });
    }

    // ---------------- 麦克风传声与双向音量同步（v0.4.1） ----------------

    /** 目标机 STREAM_MUSIC 音量变化：按比例同步到控制端媒体音量（静默不弹音量条，不回声）。 */
    private void applyRemoteVolume(int level, int max) {
        if (audioManager == null || max <= 0) return;
        try {
            int localMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (localMax <= 0) return;
            int target = (int) Math.round(level * (double) localMax / max);
            if (target < 0) target = 0;
            if (target > localMax) target = localMax;
            // 首次只记录目标机当前音量，不强行改控制端音量：避免目标机原本静音/低音量时控制端一连接就被压到 0 听不到声音。
            // 之后任一端按音量键产生变化时，再按比例双向同步。
            if (!remoteVolInitialized) {
                remoteVolInitialized = true;
                remoteVolLevel = level;
                remoteVolMax = max;
                return;
            }
            if (level == remoteVolLevel && max == remoteVolMax) return;
            remoteVolLevel = level;
            remoteVolMax = max;
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            lastLocalVol = target;
            if (target != cur) {
                suppressLocalVolSendUntil = SystemClock.uptimeMillis() + 900L;
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            }
        } catch (Throwable t) {
            Log.w(TAG, "apply remote volume failed", t);
        }
    }

    /** 轮询控制端本地音量：用户按手机音量键/音量面板变化后，把比例发给目标机同步。 */
    private void startVolumeSyncLoop() {
        if (audioManager == null) return;
        try { lastLocalVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (connected && !destroyed) {
                    try { Thread.sleep(250L); } catch (InterruptedException ie) { return; }
                    if (!connected || destroyed || audioManager == null) continue;
                    try {
                        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                        if (max <= 0) continue;
                        if (cur != lastLocalVol) {
                            lastLocalVol = cur;
                            if (SystemClock.uptimeMillis() >= suppressLocalVolSendUntil) {
                                sendVolumeToRemote(cur, max);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }, "jkc-simple-vol");
        t.setDaemon(true);
        t.start();
    }

    private void sendVolumeToRemote(int level, int max) {
        if (!connected || max <= 0) return;
        byte[] pkt = new byte[13];
        pkt[0] = C_VOLUME;
        putIntBE(pkt, 1, 8);
        putIntBE(pkt, 5, level);
        putIntBE(pkt, 9, max);
        enqueueTouch(pkt);
    }

    /** 服务端通过现有视频连接发来 S_AUDIO_CONFIG + S_AUDIO（麦克风 PCM）；这里按头信息建 AudioTrack 并后台播放。 */
    private AudioTrack createRemoteAudioTrack(int rate, int ch) {
        int chMask = ch == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int min = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(min > 0 ? min * 2 : 8192, rate * ch * 2 / 25);
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(chMask)
                        .build())
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        t.play();
        return t;
    }

    private void configureRemoteAudio(int magic, int rate, int ch, int bits) {
        if (magic != AUDIO_MAGIC) return;
        if (rate <= 0) {
            // 服务端只有在用户关闭传音时才发 rate=0；不会因为检测到人声/杂音/静音而发。
            releaseAudioTrack();
            if (!micEnabled) logEvent("麦克风传音开关：关（目标机未采集/未播放声音）");
            return;
        }
        if (ch < 1 || ch > 2 || bits != 16) {
            releaseAudioTrack();
            logEvent("目标机麦克风音频参数无效：" + rate + "Hz " + ch + "ch " + bits + "bit");
            return;
        }
        if (audioTrack != null && rate == audioRate && ch == audioChannels) return;
        releaseAudioTrack();
        try {
            final int playRate = rate;
            final int playCh = ch;
            final int gen = audioSessionGen;
            AudioTrack t = createRemoteAudioTrack(playRate, playCh);
            audioRate = playRate;
            audioChannels = playCh;
            audioTrack = t;
            logEvent("声音已开启（麦克风）：" + playRate + "Hz " + (playCh == 2 ? "立体声" : "单声道"));
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    while (connected && !destroyed && gen == audioSessionGen) {
                        byte[] chunk;
                        try {
                            chunk = audioPcmQueue.poll(100L, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ie) {
                            return;
                        }
                        if (chunk == null) continue;
                        if (gen != audioSessionGen) return;
                        AudioTrack tr = audioTrack;
                        if (tr == null) {
                            // 播放器被系统回收/重建失败：保持传音开关不变，重建后继续播放。
                            try {
                                AudioTrack fresh = createRemoteAudioTrack(playRate, playCh);
                                if (gen == audioSessionGen) {
                                    audioTrack = fresh;
                                    logEvent("声音播放已恢复");
                                } else {
                                    try { fresh.release(); } catch (Throwable ignored) {}
                                }
                            } catch (Throwable t) {
                                Log.w(TAG, "audio playback rebuild failed", t);
                            }
                            continue;
                        }
                        boolean rebuild = false;
                        try {
                            int off = 0;
                            while (off < chunk.length) {
                                int w = tr.write(chunk, off, chunk.length - off);
                                if (w <= 0) { rebuild = true; break; }
                                off += w;
                            }
                        } catch (Throwable t) {
                            rebuild = true;
                        }
                        if (rebuild && gen == audioSessionGen) {
                            // AudioTrack.write 返回错误（如 ERROR_DEAD_OBJECT）：释放旧轨并重建，不关闭传音。
                            try { tr.stop(); } catch (Throwable ignored) {}
                            try { tr.release(); } catch (Throwable ignored) {}
                            if (audioTrack == tr) audioTrack = null;
                            try {
                                AudioTrack fresh = createRemoteAudioTrack(playRate, playCh);
                                if (gen == audioSessionGen) {
                                    audioTrack = fresh;
                                    logEvent("声音播放已自动恢复");
                                } else {
                                    try { fresh.release(); } catch (Throwable ignored) {}
                                }
                            } catch (Throwable t) {
                                Log.w(TAG, "audio playback rebuild failed", t);
                            }
                        }
                    }
                }
            }, "jkc-audio-play");
            th.setDaemon(true);
            th.start();
        } catch (Throwable t) {
            Log.w(TAG, "audio playback init failed", t);
            logEvent("声音播放初始化失败：" + oneLine(String.valueOf(t.getMessage())));
        }
    }

    private void releaseAudioTrack() {
        audioSessionGen++;
        AudioTrack t = audioTrack;
        audioTrack = null;
        audioRate = 0;
        audioChannels = 0;
        audioPcmQueue.clear();
        if (t != null) {
            try { t.stop(); } catch (Throwable ignored) {}
            try { t.release(); } catch (Throwable ignored) {}
        }
    }

    // ---------------- 麦克风传音开关（v0.4.3） ----------------

    /** UI 开关/侧边按钮统一入口；on=是否开启目标机麦克风采集与远程播放。 */
    private void setMicEnabled(boolean on, boolean userAction) {
        // v0.4.4：关闭传音只允许用户手动操作；任何程序内部/异常回调的非用户关闭请求一律忽略。
        if (!on && !userAction) {
            Log.w(TAG, "ignore non-user mic disable request");
            return;
        }
        if (micEnabled == on) {
            updateMicUi();
            return;
        }
        micEnabled = on;
        try {
            getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit().putBoolean("mic_on", on).apply();
        } catch (Throwable ignored) {}
        updateMicUi();
        logEvent(on ? "麦克风传音开关：开（持续采集，只由用户手动关闭）"
                : "麦克风传音开关：关（用户手动关闭，停止采集和播放）");
        if (userAction && !destroyed) {
            try {
                Toast.makeText(this, on ? "麦克风传音已开启（持续采集，需手动关闭）" : "麦克风传音已关闭",
                        Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        }
        if (!connected) return;
        if (!on) {
            // 先本地停播，再通知目标机停止采集；不重建视频/触控。
            releaseAudioTrack();
            sendMicSwitchToRemote(false);
            stopTargetMicHelperAsync();
            return;
        }
        // 开启：Android 9/10 需要确保目标机麦克风助手已安装并启动，再通知服务端开始采集；
        // Android 11+ 只需通知服务端直接 AudioRecord(MIC)。
        final SelfAdb a = adb;
        final int sdk = activeTargetSdk;
        final String host = activeAdbHost;
        releaseAudioTrack();
        logEvent("正在开启麦克风传音，等待目标机声音…");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                if (host.length() == 0 || !connected || !micEnabled) return;
                if (sdk < 30 && a != null) {
                    prepareTargetMicHelper(a, sdk);
                }
                if (connected && micEnabled) {
                    sendMicSwitchToRemote(true);
                } else if (!micEnabled) {
                    stopTargetMicHelperAsync();
                }
            }
        }, "jkc-mic-toggle-on");
        t.setDaemon(true);
        t.start();
    }

    private void updateMicUi() {
        final boolean on = micEnabled;
        Runnable r = new Runnable() {
            @Override public void run() {
                if (micSwitch != null && micSwitch.isChecked() != on) micSwitch.setChecked(on);
                if (micNavBtn != null) {
                    micNavBtn.setText(on ? "传声开" : "传声关");
                    setDeckBtnColor(micNavBtn, on ? 0xFF1B7F4D : 0x24FFFFFF, on ? 0xAA7CFFB2 : 0x20FFFFFF);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else ui.post(r);
    }

    // ---------------- v0.4.6 实时参数面板（默认关闭） ----------------

    /** 参数面板开关按钮状态。只改界面/偏好，不影响音视频传输。 */
    private void updateStatsButton() {
        Runnable r = new Runnable() {
            @Override public void run() {
                if (statsNavBtn == null) return;
                boolean on = statsVisible;
                statsNavBtn.setText(on ? "参数开" : "参数关");
                setDeckBtnColor(statsNavBtn, on ? 0xFF1E5F8A : 0x24FFFFFF, on ? 0xAA7DD3FC : 0x20FFFFFF);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else ui.post(r);
    }

    /** 侧边「参数」按钮：默认关闭，点一下开启实时参数浮窗，再点关闭；状态记住。 */
    private void setStatsVisible(final boolean on) {
        if (statsVisible == on) { updateStatsButton(); return; }
        statsVisible = on;
        try {
            getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit().putBoolean("stats_on", on).apply();
        } catch (Throwable ignored) {}
        updateStatsButton();
        logEvent(on ? "实时参数面板：开（每 0.5 秒刷新）" : "实时参数面板：关");
        updateStatsPanelVisibility();
    }

    /** 只在 UI 线程调用；连接中且开关为开时显示浮窗并启动 0.5 秒刷新，否则隐藏并停止刷新。 */
    private void updateStatsPanelVisibility() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post(new Runnable() {
                @Override public void run() { updateStatsPanelVisibility(); }
            });
            return;
        }
        if (statsPanel == null) return;
        boolean show = connected && !destroyed && statsVisible;
        statsPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        ui.removeCallbacks(statsTickRunnable);
        if (show) {
            ensurePlaced(statsPanel, statsLp, "statsx", "statsy");
            statsRatePrimed = false;
            ui.post(statsTickRunnable);
        } else {
            pingOutstanding = false;
            pingWriteNs = 0L;
        }
    }

    private void resetStatsForNewSession() {
        statTotalBytes = 0L;
        statVideoBytes = 0L;
        statAudioBytes = 0L;
        statVideoFrames = 0L;
        statVideoDrops = 0L;
        statAudioDrops = 0L;
        statPingSeq = 0L;
        statPingsLost = 0L;
        statRttMs = -1.0;
        statDecodeMs = -1.0;
        statPeakMbps = 0.0;
        pingWriteNs = 0L;
        lastPingQueuedNs = 0L;
        pingOutstanding = false;
        statsRatePrimed = false;
        statsPrevTickMs = 0L;
        statsPrevTotalBytes = 0L;
        statsPrevVideoBytes = 0L;
        statsPrevAudioBytes = 0L;
        statsPrevFrames = 0L;
        statSessionStartMs = SystemClock.elapsedRealtime();
        synchronized (decodeStatLock) { decodeEnqueuedAt.clear(); }
    }

    private byte[] buildPingPacket(long seq) {
        byte[] pkt = new byte[13];
        pkt[0] = C_PING;
        putIntBE(pkt, 1, 8);
        putIntBE(pkt, 5, (int) (seq >>> 32));
        putIntBE(pkt, 9, (int) seq);
        return pkt;
    }

    private static String fmtDuration(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%02d:%02d:%02d", sec / 3600L, (sec / 60L) % 60L, sec % 60L);
    }

    /** 每 0.5 秒刷新一次；延迟 = RTT/2 + 客户端解码耗时（估算，不含屏幕扫描/显示合成）。 */
    private void tickStats() {
        if (statsPanel == null || statsBody == null || !statsVisible) return;
        long nowMs = SystemClock.elapsedRealtime();
        long nowNs = System.nanoTime();
        // 触摸通道每 1 秒发一次 PING，服务端原样回显；同一时间只允许一个未完成 PING。
        if (pingOutstanding && pingWriteNs > 0 && nowNs - pingWriteNs > 2_500_000_000L) {
            pingOutstanding = false;
            pingWriteNs = 0L;
            statPingsLost++;
        }
        if (touchSocket != null && !pingOutstanding && nowNs - lastPingQueuedNs >= 1_000_000_000L) {
            lastPingQueuedNs = nowNs;
            pingOutstanding = true;
            pingWriteNs = 0L;
            statPingSeq++;
            enqueueTouch(buildPingPacket(statPingSeq));
        }
        long total = statTotalBytes, vb = statVideoBytes, ab = statAudioBytes, frames = statVideoFrames;
        double fps = 0.0, mbps = 0.0, vmbps = 0.0, ambps = 0.0;
        if (statsRatePrimed && nowMs > statsPrevTickMs) {
            double dt = (nowMs - statsPrevTickMs) / 1000.0;
            fps = (frames - statsPrevFrames) / dt;
            mbps = ((total - statsPrevTotalBytes) * 8.0 / 1e6) / dt;
            vmbps = ((vb - statsPrevVideoBytes) * 8.0 / 1e6) / dt;
            ambps = ((ab - statsPrevAudioBytes) * 8.0 / 1e6) / dt;
            if (mbps > statPeakMbps) statPeakMbps = mbps;
        }
        statsRatePrimed = true;
        statsPrevTickMs = nowMs;
        statsPrevTotalBytes = total;
        statsPrevVideoBytes = vb;
        statsPrevAudioBytes = ab;
        statsPrevFrames = frames;
        long elapsedMs = statSessionStartMs > 0 ? Math.max(1000L, nowMs - statSessionStartMs) : 1000L;
        double avgMbps = total * 8.0 / 1e6 / (elapsedMs / 1000.0);
        double rtt = statRttMs, dec = statDecodeMs;
        String latStr;
        if (rtt < 0 && dec < 0) latStr = "测量中…";
        else latStr = String.format(Locale.US, "%.0f ms (估)", (rtt >= 0 ? rtt / 2.0 : 0.0) + (dec >= 0 ? dec : 0.0));
        String rttStr = rtt < 0 ? "…" : String.format(Locale.US, "%.0f", rtt);
        String decStr = dec < 0 ? "…" : String.format(Locale.US, "%.0f", dec);
        StringBuilder sb = new StringBuilder(420);
        sb.append("延迟   ").append(latStr).append('\n');
        sb.append("  RTT ").append(rttStr).append("ms ÷2 + 解码 ").append(decStr).append("ms\n");
        sb.append(String.format(Locale.US, "码率   %.2f Mbps\n", mbps));
        sb.append(String.format(Locale.US, "  视频 %.2f · 音频 %.2f Mbps\n", vmbps, ambps));
        sb.append(String.format(Locale.US, "峰值   %.2f Mbps\n", statPeakMbps));
        sb.append(String.format(Locale.US, "平均   %.2f Mbps\n", avgMbps));
        sb.append(String.format(Locale.US, "数据   %.2f MB\n", total / 1048576.0));
        sb.append(String.format(Locale.US, "  视频 %.2f · 音频 %.2f MB\n", vb / 1048576.0, ab / 1048576.0));
        sb.append(String.format(Locale.US, "帧率   %.1f fps · 丢帧 %d\n", fps, statVideoDrops));
        sb.append("画面   ").append(videoW).append('x').append(videoH)
                .append(videoW > videoH ? " 横屏" : " 竖屏").append(" · 旋转 ").append(videoRotation * 90).append("°\n");
        sb.append("触控   ").append(touchW > 0 ? touchW : videoW).append('x').append(touchH > 0 ? touchH : videoH).append('\n');
        sb.append("音频   ").append(audioRate > 0 ? audioRate : 0).append("Hz ")
                .append(audioChannels > 0 ? audioChannels : 0).append("ch · 丢块 ").append(statAudioDrops).append('\n');
        sb.append("丢包   0 (TCP) · PING丢 ").append(statPingsLost).append('\n');
        sb.append("连接   ").append(fmtDuration(elapsedMs)).append(" · 音队列 ").append(audioPcmQueue.size());
        statsBody.setText(sb.toString());
    }

    private byte[] buildMicSwitchPacket(boolean on) {
        byte[] pkt = new byte[9];
        pkt[0] = C_AUDIO_MIC;
        putIntBE(pkt, 1, 4);
        putIntBE(pkt, 5, on ? 1 : 0);
        return pkt;
    }

    private void sendMicSwitchToRemote(boolean on) {
        if (!connected) return;
        enqueueTouch(buildMicSwitchPacket(on));
    }

    private void stopTargetMicHelperAsync() {
        stopTargetMicHelperAsync(adb, activeTargetSdk, false);
    }

    /** 关闭传音（force=false，若用户又立刻开启则跳过）或断开连接（force=true）时停止目标机助手。 */
    private void stopTargetMicHelperAsync(final SelfAdb a, final int sdk, final boolean force) {
        if (a == null || sdk < 0 || sdk >= 30) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                synchronized (micHelperLock) {
                    // 与开启线程串行：若用户在关掉后立刻又开启，这里不再把新启动的助手停掉。
                    if (!force && micEnabled) return;
                    try {
                        a.shell("am stopservice -n " + MIC_HELPER_PKG + "/.MicService 2>/dev/null", 3000L);
                    } catch (Throwable ignored) {}
                }
            }
        }, "jkc-mic-helper-stop");
        t.setDaemon(true);
        t.start();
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
                // v0.4.6：触控通道改为双向：后台读服务端回显的 PONG（只用于参数面板测 RTT），不影响触控写入。
                try {
                    final DataInputStream tin = new DataInputStream(new BufferedInputStream(ts.getInputStream(), 128));
                    Thread pongThread = new Thread(new Runnable() {
                        @Override public void run() { readPongLoop(tin); }
                    }, "jkc-simple-pong");
                    pongThread.setDaemon(true);
                    pongThread.start();
                } catch (Throwable ignored) {}
                // v0.4.3：触控通道连上后立即把当前「麦克风传音」开关状态同步给服务端（服务端默认关）。
                try { o.write(buildMicSwitchPacket(micEnabled)); } catch (Throwable ignored) {}
                while (connected && !destroyed) {
                    byte[] pkt;
                    try {
                        pkt = touchQueue.poll(200L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    if (pkt == null) continue;
                    if (pkt.length > 0 && pkt[0] == C_PING) pingWriteNs = System.nanoTime();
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

    /** 读触控通道上的 PONG：用「实际写出 PING 的时刻 → 收到回显」计算 RTT，再按 0.35 权重平滑。 */
    private void readPongLoop(DataInputStream in) {
        try {
            while (connected && !destroyed) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > 1024) return;
                if (type == S_PONG && len == 8) {
                    in.readLong();
                    if (pingOutstanding) {
                        long sent = pingWriteNs;
                        if (sent > 0) {
                            double rtt = (System.nanoTime() - sent) / 1e6;
                            double old = statRttMs;
                            statRttMs = old < 0 ? rtt : old * 0.65 + rtt * 0.35;
                        }
                        pingOutstanding = false;
                        pingWriteNs = 0L;
                    }
                } else {
                    byte[] tmp = new byte[Math.min(len, 512)];
                    int left = len;
                    while (left > 0) {
                        int n = in.read(tmp, 0, Math.min(left, tmp.length));
                        if (n < 0) return;
                        left -= n;
                    }
                }
            }
        } catch (Throwable ignored) {}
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
        int tw = touchW > 0 ? touchW : videoW;
        int th = touchH > 0 ? touchH : videoH;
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
            float fx = event.getX(i) * (float) tw / vw;
            float fy = event.getY(i) * (float) th / vh;
            if (fx < 0f) fx = 0f;
            if (fy < 0f) fy = 0f;
            if (fx > tw - 0.01f) fx = tw - 0.01f;
            if (fy > th - 0.01f) fy = th - 0.01f;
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
                    scheduleSurfaceLayout();
                    panel.setVisibility(View.VISIBLE);
                    connectBtn.setEnabled(true);
                    pairBtn.setEnabled(!pairing && !connecting);
                    showNavBarOnUi(false);
                }
            });
        }
    }

    private void closeConnection() {
        final SelfAdb stopAdb = adb;
        final int stopSdk = activeTargetSdk;
        connected = false;
        activeTargetSdk = -1;
        videoW = 0;
        videoH = 0;
        touchW = 0;
        touchH = 0;
        csd = null;
        pendingKeyFrame = null;
        touchQueue.clear();
        ui.post(new Runnable() {
            @Override public void run() { scheduleSurfaceLayout(); }
        });
        Socket vs = videoSocket;
        videoSocket = null;
        if (vs != null) try { vs.close(); } catch (Throwable ignored) {}
        Socket ts = touchSocket;
        touchSocket = null;
        if (ts != null) try { ts.close(); } catch (Throwable ignored) {}
        releaseAudioTrack();
        releaseDecoder();
        SelfAdb.Stream sh = serverLogStream;
        serverLogStream = null;
        if (sh != null) try { sh.close(); } catch (Throwable ignored) {}
        // 断开连接后目标机服务端已结束，同步停掉 Android 9/10 的麦克风助手，避免继续占用麦克风。
        stopTargetMicHelperAsync(stopAdb, stopSdk, true);
    }

    /** 记录一条日志（内存环形缓冲，最多 60 行），并输出到 logcat；长按日志弹窗从这里读取。 */
    private void logEvent(String msg) {
        if (msg == null) return;
        String line;
        synchronized (logLines) {
            String ts = DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString();
            line = ts + " " + oneLine(msg);
            while (logLines.size() >= LOG_MAX) logLines.removeFirst();
            logLines.addLast(line);
        }
        Log.i(TAG, msg);
    }

    /** 长按顶部说明文字、或连接后长按“按键”/“拖动”显示日志，约 3 秒后自动消失。 */
    private void showLogPopup() {
        if (destroyed || logPopup == null) return;
        StringBuilder sb = new StringBuilder();
        synchronized (logLines) {
            int total = logLines.size();
            int skip = Math.max(0, total - 18);
            int i = 0;
            for (String l : logLines) {
                if (i++ < skip) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(l);
            }
        }
        logPopup.setText(sb.length() == 0 ? "暂无日志" : sb.toString());
        logPopup.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideLogRunnable);
        ui.postDelayed(hideLogRunnable, 3000L);
    }

    /** 只在 UI 线程调用：更新连接状态文字与状态圆点颜色。 */
    private void applyStatusUi(String msg) {
        if (statusText == null) return;
        statusText.setText(msg == null ? "" : msg);
        if (statusDot != null) {
            int color = 0xFF38BDF8;
            if (msg != null) {
                if (msg.startsWith("已连接")) color = 0xFF34D399;
                else if (msg.startsWith("失败") || msg.startsWith("连接断开")
                        || msg.startsWith("配对失败") || msg.startsWith("解码器")
                        || msg.startsWith("请输入") || msg.startsWith("已断开")) color = 0xFFFB7185;
                else if (msg.startsWith("ADB 已连接") || msg.startsWith("已推送")
                        || msg.startsWith("配对成功") || msg.startsWith("开始连接")) color = 0xFF38BDF8;
            }
            statusDot.setTextColor(color);
        }
    }

    private void setStatusUi(final String msg) {
        if (destroyed) return;
        ui.post(new Runnable() {
            @Override public void run() { applyStatusUi(msg); }
        });
    }

    private void postStatus(final String msg) {
        logEvent(msg);
        setStatusUi(msg);
    }

    /** v0.4.2：控制端打开时按用户要求弹出麦克风/录音权限授权（不影响目标机采集权限）。 */
    private void requestMicPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                logEvent("本机麦克风权限：已允许");
                return;
            }
            logEvent("正在申请本机麦克风权限（声音授权弹窗）...");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        } catch (Throwable t) {
            logEvent("申请本机麦克风权限失败：" + oneLine(String.valueOf(t.getMessage())));
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            logEvent("本机麦克风权限：" + (granted ? "已允许" : "未允许（可到系统设置给简控开麦克风权限）"));
        }
    }

    private int queryTargetSdk(SelfAdb a) {
        try {
            String out = oneLine(a.shell("getprop ro.build.version.sdk", 2500L));
            for (int i = 0; i < out.length(); i++) {
                char c = out.charAt(i);
                if (c >= '0' && c <= '9') {
                    int j = i;
                    while (j < out.length() && out.charAt(j) >= '0' && out.charAt(j) <= '9') j++;
                    return Integer.parseInt(out.substring(i, j));
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    /**
     * v0.4.2：目标机 Android 9/10 的 ADB Shell 没有 RECORD_AUDIO，直接开麦克风会被系统拒绝。
     * 这里通过 ADB 免 root 自动安装（pm install -r -g 自动授予 RECORD_AUDIO）并启动一个极小的
     * 「简控麦克风助手」（com.jkc.mic），由它用系统原生 AudioRecord(MIC) 采集，再经目标机内部
     * 127.0.0.1:5560 回环交给服务端；音频仍走现有视频 TCP 连接（S_AUDIO 包），不新增局域网音频端口。
     * Android 11+（SDK >= 30）Shell 自带录音权限，跳过助手直接用服务端 AudioRecord(MIC)。
     */
    private void prepareTargetMicHelper(SelfAdb a, int targetSdk) {
        if (targetSdk >= 30) {
            logEvent("目标机 Android API " + targetSdk + "：ADB Shell 自带录音权限，直接麦克风采集");
            return;
        }
        synchronized (micHelperLock) {
            try {
                logEvent("目标机 Android API " + (targetSdk < 0 ? "未知" : String.valueOf(targetSdk))
                        + "：检查免 root 麦克风助手（v1.1，versionCode=" + MIC_HELPER_VERSION_CODE + "）...");
                // v0.4.9：只安装一次的权威判断改为 `pm path`（v0.4.6 已验证在目标机可靠；v0.4.8 用
                // dumpsys 解析 versionCode 在部分机型上可能无输出/超时，导致每次都误判为未安装而重复 pm install）。
                // 只要目标机已存在 com.jkc.mic，就绝不 push、绝不 pm install；版本读取仅用于“旧版一次性升级”，读不到按已安装处理。
                String path = a.shell("pm path " + MIC_HELPER_PKG + " 2>/dev/null", 3000L);
                boolean installed = path != null && path.contains("package:");
                String dump = installed ? dumpTargetMicHelper(a) : "";
                int installedCode = dump.contains(MIC_HELPER_PKG) ? parseHelperVersionCode(dump) : -1;
                if (installed) {
                    logEvent("目标机麦克风助手已安装（pm path 命中，versionCode=" + installedCode
                            + "），跳过重复安装：不 push、不 pm install");
                    boolean upgraded = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
                            .getBoolean("mic_helper_v11_upgraded", false);
                    if (installedCode > 0 && installedCode < MIC_HELPER_VERSION_CODE && !upgraded) {
                        logEvent("目标机麦克风助手为旧版（versionCode=" + installedCode + "），执行唯一一次升级到 v1.1");
                        installTargetMicHelperOnce(a);
                        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                                .putBoolean("mic_helper_v11_upgraded", true).apply();
                    }
                } else {
                    // pm path 失败（返回空/异常）也可能只是 shell 临时超时：先再确认一次，仍无 package: 才首次安装。
                    if (path == null || path.trim().length() == 0) {
                        try { Thread.sleep(150L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        String path2 = a.shell("pm path " + MIC_HELPER_PKG + " 2>&1", 5000L);
                        installed = path2 != null && path2.contains("package:");
                        if (installed) {
                            logEvent("目标机麦克风助手已安装（二次 pm path 命中），跳过重复安装");
                        }
                    }
                    if (!installed) {
                        logEvent("目标机确认未安装麦克风助手，首次安装 v1.1（仅安装一次）");
                        boolean ok = installTargetMicHelperOnce(a);
                        if (!ok) return;
                        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                                .putBoolean("mic_helper_v11_upgraded", true).apply();
                    }
                }
                ensureTargetMicHelperPermission(a, dump);
                if (isTargetMicServiceRunning(a)) {
                    logEvent("目标机麦克风助手服务已在运行，跳过重复启动");
                    return;
                }
                String start = a.shell("am start-foreground-service -n " + MIC_HELPER_PKG + "/.MicService"
                        + " --es host 127.0.0.1 --ei port 5560 2>&1 || am startservice -n "
                        + MIC_HELPER_PKG + "/.MicService --es host 127.0.0.1 --ei port 5560 2>&1", 5000L);
                logEvent("目标机麦克风助手启动：" + oneLine(start));
            } catch (Throwable t) {
                logEvent("目标机麦克风助手准备失败（不影响画面/触控，也不会循环安装）：" + oneLine(String.valueOf(t.getMessage())));
            }
        }
    }

    /**
     * 唯一允许执行 push/pm install 的入口。成功安装后不再主动调用；若目标机已存在包，调用方不会进入这里。
     * 失败最多在当前这次连接内卸载重装一次（仅 INSTALL_FAILED_UPDATE_INCOMPATIBLE），不会循环。
     */
    private boolean installTargetMicHelperOnce(SelfAdb a) {
        try {
            File helper = extractAsset(ASSET_MIC_HELPER);
            a.push(helper, REMOTE_MIC_HELPER, 30000L);
            String ins = a.shell("pm install -r -g " + REMOTE_MIC_HELPER + " 2>&1", 30000L);
            logEvent("目标机麦克风助手安装：" + oneLine(ins));
            if (ins != null && ins.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) {
                logEvent("目标机旧助手签名不一致：卸载一次后重装 v1.1");
                a.shell("pm uninstall " + MIC_HELPER_PKG + " 2>&1", 10000L);
                ins = a.shell("pm install -r -g " + REMOTE_MIC_HELPER + " 2>&1", 30000L);
                logEvent("目标机麦克风助手安装（重试）：" + oneLine(ins));
            }
            String checkPath = a.shell("pm path " + MIC_HELPER_PKG + " 2>/dev/null", 3000L);
            if (checkPath == null || !checkPath.contains("package:")) {
                logEvent("目标机麦克风助手安装未完成（pm path 无结果），本次跳过启动；下次连接会先检查，不会重复安装已装好的助手");
                return false;
            }
            logEvent("目标机麦克风助手 v1.1 安装完成（仅此一次，之后不再重复安装）");
            return true;
        } catch (Throwable t) {
            logEvent("目标机麦克风助手安装异常（不会循环安装）：" + oneLine(String.valueOf(t.getMessage())));
            return false;
        }
    }

    /** 读取目标机助手包的 versionCode 与录音权限状态（包不存在时输出为空）。 */
    private String dumpTargetMicHelper(SelfAdb a) {
        try {
            String out = a.shell("dumpsys package " + MIC_HELPER_PKG
                    + " 2>/dev/null | grep -E 'versionCode=|RECORD_AUDIO' | head -n 8", 6000L);
            return out == null ? "" : out;
        } catch (Throwable t) {
            return "";
        }
    }

    private static int parseHelperVersionCode(String dump) {
        if (dump == null) return -1;
        int idx = dump.indexOf("versionCode=");
        while (idx >= 0) {
            int i = idx + "versionCode=".length();
            int start = i;
            while (i < dump.length() && dump.charAt(i) >= '0' && dump.charAt(i) <= '9') i++;
            if (i > start) {
                try { return Integer.parseInt(dump.substring(start, i)); } catch (Throwable ignored) {}
            }
            idx = dump.indexOf("versionCode=", idx + 1);
        }
        return -1;
    }

    private void ensureTargetMicHelperPermission(SelfAdb a, String dump) {
        try {
            if (dump != null && dump.contains("RECORD_AUDIO: granted=true")) return;
            // 版本/权限 dump 读不到时也直接补授：pm grant 是幂等的，不会弹安装界面，也不会重装助手。
            String grant = a.shell("pm grant " + MIC_HELPER_PKG + " android.permission.RECORD_AUDIO 2>&1", 4000L);
            logEvent("目标机麦克风助手录音权限确认：" + oneLine(grant));
        } catch (Throwable ignored) {}
    }

    private boolean isTargetMicServiceRunning(SelfAdb a) {
        try {
            String out = a.shell("dumpsys activity services " + MIC_HELPER_PKG
                    + " 2>/dev/null | grep -c 'MicService'", 3000L);
            if (out == null) return false;
            for (int i = 0; i < out.length(); i++) {
                char c = out.charAt(i);
                if (c >= '0' && c <= '9') return c != '0';
            }
        } catch (Throwable ignored) {}
        return false;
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
        stopMdnsDiscovery();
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
    /**
     * v0.3.3 根容器：每次 onMeasure/onLayout 都用自身真实宽高同步计算 SurfaceView 的矩形，
     * 彻底摆脱转屏/退出游戏时 root 尺寸异步变化导致的“小画面”；
     * 画面全屏铺满整块屏幕直到挖孔边缘（不留顶部黑边），DisplayCutout 仅用于面板文字避让。
     */
    private final class FitFrameLayout extends FrameLayout {
        private int cutL, cutT, cutR, cutB;
        private String lastLogged = "";

        FitFrameLayout(Context c) {
            super(c);
            setBackgroundColor(Color.BLACK);
        }

        private int[] rectFor(int W, int H) {
            if (W <= 0 || H <= 0) return new int[]{0, 0, 0, 0};
            int vw = videoW, vh = videoH;
            if (vw <= 0 || vh <= 0) return new int[]{0, 0, W, H};
            // v0.3.3：画面全屏铺满到挖孔/屏幕边缘（不留顶部黑边）；挖孔安全区只用于面板文字避让
            return ViewportFit.fullPlace(W, H, vw, vh);
        }

        private boolean updateCutout(int l, int t, int r, int b) {
            l = Math.max(0, l); t = Math.max(0, t); r = Math.max(0, r); b = Math.max(0, b);
            if (l == cutL && t == cutT && r == cutR && b == cutB) return false;
            cutL = l; cutT = t; cutR = r; cutB = b;
            if (panel != null) {
                panel.setPadding(dp(PANEL_PAD_DP) + cutL, dp(PANEL_PAD_DP) + cutT,
                        dp(PANEL_PAD_DP) + cutR, dp(PANEL_PAD_DP) + cutB);
            }
            return true;
        }

        /** 读取当前 WindowInsets 的挖孔安全区；返回是否有变化。 */
        private boolean refreshCutoutFromRoot() {
            if (Build.VERSION.SDK_INT < 28) return false;
            try {
                WindowInsets wi = getRootWindowInsets();
                if (wi == null) return false;
                DisplayCutout dc = wi.getDisplayCutout();
                if (dc == null) return updateCutout(0, 0, 0, 0);
                return updateCutout(dc.getSafeInsetLeft(), dc.getSafeInsetTop(),
                        dc.getSafeInsetRight(), dc.getSafeInsetBottom());
            } catch (Throwable t) {
                return false;
            }
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            WindowInsets out = super.onApplyWindowInsets(insets);
            if (Build.VERSION.SDK_INT >= 28 && insets != null) {
                DisplayCutout dc = insets.getDisplayCutout();
                boolean changed = dc == null
                        ? updateCutout(0, 0, 0, 0)
                        : updateCutout(dc.getSafeInsetLeft(), dc.getSafeInsetTop(),
                        dc.getSafeInsetRight(), dc.getSafeInsetBottom());
                if (changed) requestLayout();
            }
            return out;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (refreshCutoutFromRoot()) requestLayout();
            post(new Runnable() { @Override public void run() {
                if (refreshCutoutFromRoot()) requestLayout();
            }});
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int W = MeasureSpec.getSize(widthSpec);
            int H = MeasureSpec.getSize(heightSpec);
            refreshCutoutFromRoot();
            int[] rect = rectFor(W, H);
            if (surfaceView != null && rect[2] > 0 && rect[3] > 0) {
                ViewGroup.LayoutParams glp = surfaceView.getLayoutParams();
                if (glp instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) glp;
                    if (lp.width != rect[2] || lp.height != rect[3]) {
                        lp.width = rect[2];
                        lp.height = rect[3];
                    }
                    int g = Gravity.TOP | Gravity.START;
                    if (lp.gravity != g) lp.gravity = g;
                }
            }
            super.onMeasure(widthSpec, heightSpec);
            // 兜底：确保 SurfaceView 的测量尺寸就是适配后的尺寸（不拉伸、不超安全区）
            if (surfaceView != null && rect[2] > 0 && rect[3] > 0
                    && (surfaceView.getMeasuredWidth() != rect[2] || surfaceView.getMeasuredHeight() != rect[3])) {
                surfaceView.measure(MeasureSpec.makeMeasureSpec(rect[2], MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(rect[3], MeasureSpec.EXACTLY));
            }
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (surfaceView == null) return;
            int W = r - l, H = b - t;
            refreshCutoutFromRoot();
            int[] rect = rectFor(W, H);
            if (rect[2] <= 0 || rect[3] <= 0) return;
            if (surfaceView.getLeft() != rect[0] || surfaceView.getTop() != rect[1]
                    || surfaceView.getRight() != rect[0] + rect[2]
                    || surfaceView.getBottom() != rect[1] + rect[3]) {
                surfaceView.layout(rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3]);
            }
            String key = rect[0] + "," + rect[1] + "," + rect[2] + "," + rect[3]
                    + " root=" + W + "x" + H + " cut=" + cutL + "/" + cutT + "/" + cutR + "/" + cutB
                    + " video=" + videoW + "x" + videoH;
            if (!key.equals(lastLogged)) {
                lastLogged = key;
                Log.i(TAG, "FitFrameLayout rect=" + key);
            }
        }
    }

}