package com.jkc.remote.simple;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;

/**
 * JKC 自研 ADB host 客户端（极简版）。
 *
 * - 传统明文 ADB（5555）：使用 App 私有目录持久密钥 jkc_adb_key_v2.bin，AUTH_SIGNATURE 采用
 *   标准 ADB 签名（token 直接当 SHA-1 摘要填 PKCS#1 v1.5 块，不再二次哈希）；目标机允许一次后免再弹。
 * - Android 11+ 无线调试（随机连接端口）：adbd 回 A_STLS 后自动改用已配对的持久密钥升级 TLS 1.3，
 *   再走标准 CNXN/AUTH；只需配对一次。
 * - CNXN / AUTH（标准 ADB RSA 签名 + Android RSAPublicKey 公钥块）
 * - OPEN / OKAY / WRTE / CLSE + 单连接多路复用
 * - shell（短命令 + 长连接日志流） / sync（推送 dex）
 */
public class SelfAdb {

    public interface Listener {
        void onStatus(String message);
    }

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_STLS = 0x534c5453;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int VERSION = 0x01000001;
    private static final int MAX_PAYLOAD = 64 * 1024;

    private final Listener listener;
    private final File tlsKeyFile;
    private final File plainKeyFile;
    private PrivateKey privateKey;
    private byte[] publicKeyPayload;
    private AdbCrypto.KeyMaterial tlsKey;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final Object writeLock = new Object();
    private final Object streamLock = new Object();
    private final Map<Integer, Stream> streams = new HashMap<Integer, Stream>();
    private int nextLocalId = 1;
    private volatile int deviceMaxData = MAX_PAYLOAD;
    private volatile boolean connected;
    private volatile boolean readerRunning;
    private volatile boolean tlsActive;
    private volatile String banner = "";
    private volatile boolean authPrompted;

    public SelfAdb(Listener listener, File tlsKeyFile) {
        this(listener, tlsKeyFile, null);
    }

    public SelfAdb(Listener listener, File tlsKeyFile, File plainKeyFile) {
        this.listener = listener;
        this.tlsKeyFile = tlsKeyFile;
        this.plainKeyFile = plainKeyFile;
    }

    public String getBanner() {
        return banner;
    }

    public boolean isTls() {
        return tlsActive;
    }

    /** 本次连接目标机是否要求重新授权（收到第二次 AUTH token，需要再发公钥）。 */
    public boolean wasAuthPrompted() {
        return authPrompted;
    }

    /** 当前 ADB 连接是否仍存活（用于复用已授权连接，避免重复认证）。 */
    public boolean isConnected() {
        Socket s = socket;
        return connected && s != null && s.isConnected() && !s.isClosed();
    }

    /** 当前连接所用 RSA 密钥指纹（与目标机授权弹窗显示一致），用于日志确认密钥没有变化。 */
    public String getKeyFingerprint() {
        return AdbCrypto.keyFingerprint(tlsKey);
    }

    private void post(String s) {
        if (listener != null && s != null) {
            try { listener.onStatus(s); } catch (Throwable ignored) {}
        }
    }

    // ---------------- 密钥 ----------------

    private void useKey(AdbCrypto.KeyMaterial km) {
        this.tlsKey = km;
        this.privateKey = km.privateKey;
        this.publicKeyPayload = km.authPayload;
    }

    /**
     * 传统明文 ADB：使用 App 私有目录的持久化密钥 jkc_adb_key_v2.bin（与无线调试配对密钥分开，
     * 避免未配对时误把临时生成的配对密钥当已配对密钥）。目标机首次弹窗勾选“一律允许”并点“允许”后
     * adbd 会记住公钥，后续连接直接 A_CNXN，不再重复授权。
     */
    private void loadOrCreatePlainKey() throws IOException {
        if (plainKeyFile != null) {
            useKey(AdbCrypto.loadOrCreateTlsKey(plainKeyFile));
        } else {
            useKey(AdbCrypto.generateEphemeral());
        }
    }

    /** Android 11+ 无线调试：只读取配对时保存的持久密钥；没配对过就明确报错。 */
    private void loadPairedTlsKey() throws IOException {
        AdbCrypto.KeyMaterial km = AdbCrypto.loadTlsKey(tlsKeyFile);
        if (km == null) {
            throw new IOException("目标机是 Android 11+ 无线调试（TLS 随机端口）：请先填目标 IP、配对端口和 6 位配对码点“配对”，再连接");
        }
        useKey(km);
    }

    private byte[] signToken(byte[] token) throws IOException {
        return AdbCrypto.signToken(privateKey, token);
    }

    // ---------------- 连接 + 认证 ----------------

    private static final int A_STLS_VERSION = 0x01000000;

    private static final class TlsRetryNeeded extends IOException {}

    /**
     * 连接目标机 adbd：
     * - 传统明文端口：首次用持久密钥回签名/公钥，目标机弹一次授权；授权后 adbd 记住公钥，后续免弹。
     * - Android 11+ 无线调试端口：收到 A_STLS 后改用已配对持久密钥重连并升级 TLS 1.3。
     */
    public void connect(String host, int port, long timeoutMs) throws IOException {
        close();
        try {
            connectAttempt(host, port, timeoutMs, false);
        } catch (TlsRetryNeeded retry) {
            close();
            connectAttempt(host, port, timeoutMs, true);
        }
    }

    private void connectAttempt(String host, int port, long timeoutMs, boolean tlsAttempt) throws IOException {
        tlsActive = false;
        authPrompted = false;
        banner = "";
        if (tlsAttempt) loadPairedTlsKey(); else loadOrCreatePlainKey();

        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            try { s.setReceiveBufferSize(512 * 1024); } catch (Throwable ignored) {}
            try { s.setSendBufferSize(64 * 1024); } catch (Throwable ignored) {}
            try { s.setTrafficClass(0xA0); } catch (Throwable ignored) {}
            s.connect(new InetSocketAddress(host, port), 4000);
            s.setSoTimeout(300);
            this.socket = s;
            this.in = s.getInputStream();
            this.out = s.getOutputStream();
            this.connected = false;
            this.readerRunning = false;
            synchronized (streamLock) { streams.clear(); }
            this.nextLocalId = 1;
            this.deviceMaxData = MAX_PAYLOAD;

            byte[] hello = "host::jkc-simple\0".getBytes("UTF-8");
            sendPacket(A_CNXN, VERSION, MAX_PAYLOAD, hello, 0, hello.length);

            long deadline = System.currentTimeMillis() + Math.max(5000L, timeoutMs);
            int tokens = 0;
            long lastPublicKeyAt = 0L;
            boolean gotCnxn = false;
            boolean tlsWaitPosted = false;
            while (System.currentTimeMillis() < deadline) {
                Message m = readMessage(this.in, deadline);
                if (m == null) break;
                if (m.cmd == A_CNXN) {
                    int max = m.arg1 == 0 ? MAX_PAYLOAD : m.arg1;
                    this.deviceMaxData = Math.max(1024, Math.min(MAX_PAYLOAD, max));
                    this.banner = printable(m.data);
                    this.connected = true;
                    gotCnxn = true;
                    break;
                } else if (m.cmd == A_AUTH) {
                    if (tlsActive) {
                        // TLS 连接由客户端证书鉴权；若还收到 AUTH 说明目标机未认可这把配对密钥。
                        if (!tlsWaitPosted) {
                            tlsWaitPosted = true;
                            post("TLS 已连接，等待目标机确认配对密钥…");
                        }
                        continue;
                    }
                    if (m.arg0 != AUTH_TOKEN) {
                        throw new IOException("ADB 要求未知认证类型 " + m.arg0);
                    }
                    tokens++;
                    if (tokens == 1) {
                        byte[] sig = signToken(m.data);
                        sendPacket(A_AUTH, AUTH_SIGNATURE, 0, sig, 0, sig.length);
                    } else {
                        long now = System.currentTimeMillis();
                        if (tokens == 2) {
                            authPrompted = true;
                            post("等待目标机授权：请勾选“一律允许/始终允许”再点“允许”（首次需要，之后免重复授权）");
                            sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload, 0, publicKeyPayload.length);
                            lastPublicKeyAt = now;
                        } else if (now - lastPublicKeyAt >= 2500L) {
                            sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload, 0, publicKeyPayload.length);
                            lastPublicKeyAt = now;
                        }
                    }
                } else if (m.cmd == A_STLS) {
                    if (!tlsAttempt) throw new TlsRetryNeeded();
                    if (tlsActive) throw new IOException("目标机重复请求 TLS 升级");
                    post("检测到 Android 11+ 无线调试 TLS 端口，升级 TLS 1.3…");
                    sendPacket(A_STLS, A_STLS_VERSION, 0, null, 0, 0);
                    try { s.setSoTimeout(8000); } catch (Throwable ignored) {}
                    SSLSocket ssl = AdbCrypto.upgradeToTls(s, host, port, tlsKey);
                    this.socket = ssl;
                    this.in = ssl.getInputStream();
                    this.out = ssl.getOutputStream();
                    s = ssl;
                    this.tlsActive = true;
                    try { ssl.setSoTimeout(300); } catch (Throwable ignored) {}
                    deadline = System.currentTimeMillis() + Math.max(5000L, timeoutMs);
                    post("TLS 1.3 已连接，等待 ADB 认证（已配对设备直接通过）…");
                } else if (m.cmd == A_CLSE) {
                    if (tlsActive) {
                        throw new IOException("目标机关闭了无线调试连接：配对密钥可能已失效，请重新配对");
                    }
                    throw new IOException("目标机关闭了 ADB 连接（可能拒绝了授权，或端口不是明文 ADB）");
                }
            }
            if (!gotCnxn) {
                if (tlsAttempt) {
                    throw new IOException("无线调试 TLS 连接未通过认证（" + (timeoutMs / 1000L)
                            + " 秒）。请确认已用目标机“使用配对码配对设备”完成配对，配对码/密钥未失效");
                }
                throw new IOException("ADB 连接超时/未授权（" + (timeoutMs / 1000L) + " 秒）。确认目标机已解锁并点了“允许”");
            }
            s.setSoTimeout(0);
            readerRunning = true;
            final InputStream readerIn = this.in;
            final Socket readerSocket = s;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { readerLoop(readerIn, readerSocket); }
            }, "jkc-adb-reader");
            t.setDaemon(true);
            t.start();
        } catch (TlsRetryNeeded retry) {
            closeFailedConnect(s);
            throw retry;
        } catch (IOException e) {
            closeFailedConnect(s);
            throw e;
        } catch (Throwable t) {
            closeFailedConnect(s);
            throw new IOException("ADB 连接失败: " + t, t);
        }
    }

    private void closeFailedConnect(Socket s) {
        try { s.close(); } catch (Throwable ignored) {}
        if (this.socket == s) {
            this.socket = null;
            this.in = null;
            this.out = null;
            this.connected = false;
        }
    }

    private static String printable(byte[] data) {
        if (data == null) return "";
        int n = data.length;
        while (n > 0 && data[n - 1] == 0) n--;
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            int c = data[i] & 0xff;
            if (c >= 32 && c < 127) sb.append((char) c);
            else if (c == '\n' || c == '\r' || c == '\t') sb.append(' ');
            else sb.append('.');
        }
        return sb.toString();
    }

    // ---------------- 收包/发包 ----------------

    private static final class Message {
        final int cmd, arg0, arg1;
        final byte[] data;
        Message(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd; this.arg0 = arg0; this.arg1 = arg1; this.data = data;
        }
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    /** 读一个完整 ADB 包；deadline>0 时用于认证阶段超时返回 null。 */
    private static Message readMessage(InputStream src, long deadline) throws IOException {
        byte[] h = new byte[24];
        int off = 0;
        while (off < 24) {
            if (deadline > 0 && System.currentTimeMillis() >= deadline) return null;
            int n;
            try {
                n = src.read(h, off, 24 - off);
            } catch (SocketTimeoutException te) {
                continue;
            }
            if (n < 0) throw new EOFException("ADB 连接已关闭");
            off += n;
        }
        int cmd = le32(h, 0), arg0 = le32(h, 4), arg1 = le32(h, 8);
        int len = le32(h, 12), magic = le32(h, 20);
        if ((cmd ^ 0xffffffff) != magic) throw new IOException("ADB 包头 magic 校验失败");
        if (len < 0 || len > MAX_PAYLOAD) throw new IOException("ADB 包长度异常 " + len);
        byte[] data = null;
        if (len > 0) {
            data = new byte[len];
            int p = 0;
            long pdeadline = deadline > 0 ? Math.max(deadline, System.currentTimeMillis() + 2000L) : 0L;
            while (p < len) {
                if (pdeadline > 0 && System.currentTimeMillis() >= pdeadline) {
                    throw new SocketTimeoutException("ADB payload timeout");
                }
                int n;
                try {
                    n = src.read(data, p, len - p);
                } catch (SocketTimeoutException te) {
                    continue;
                }
                if (n < 0) throw new EOFException("ADB 连接已关闭");
                p += n;
            }
        }
        return new Message(cmd, arg0, arg1, data);
    }

    void sendPacket(int cmd, int arg0, int arg1, byte[] data, int off, int len) throws IOException {
        byte[] hdr = new byte[24];
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(cmd);
        bb.putInt(arg0);
        bb.putInt(arg1);
        bb.putInt(len);
        int sum = 0;
        if (data != null) {
            for (int i = 0; i < len; i++) sum += (data[off + i] & 0xff);
        }
        bb.putInt(sum);
        bb.putInt(cmd ^ 0xffffffff);
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) throw new IOException("ADB 连接已断开");
            o.write(hdr);
            if (len > 0 && data != null) o.write(data, off, len);
            o.flush();
        }
    }

    // ---------------- 多路复用 ----------------

    private void readerLoop(InputStream readerIn, Socket readerSocket) {
        try {
            while (readerRunning) {
                Message m = readMessage(readerIn, 0L);
                if (m.cmd == A_WRTE) {
                    Stream st;
                    synchronized (streamLock) { st = streams.get(m.arg1); }
                    if (st != null && st.isOpen()) {
                        // 先回 OKAY 保持 ADB 流水线（否则吞吐会被 RTT 卡死）
                        try {
                            sendPacket(A_OKAY, st.localId, st.remoteId, null, 0, 0);
                        } catch (IOException ignored) {}
                        st.onData(m.data);
                    } else {
                        try { sendPacket(A_CLSE, m.arg1, m.arg0, null, 0, 0); } catch (IOException ignored) {}
                    }
                } else if (m.cmd == A_OKAY) {
                    Stream st;
                    synchronized (streamLock) { st = streams.get(m.arg1); }
                    if (st != null) st.onOkay(m.arg0);
                } else if (m.cmd == A_CLSE) {
                    Stream st;
                    synchronized (streamLock) { st = streams.get(m.arg1); }
                    if (st != null) st.onRemoteClose();
                }
            }
        } catch (Throwable t) {
            // 只有仍是当前连接时才清理；避免旧连接线程误杀重连后的新 socket
            if (readerRunning && socket == readerSocket) {
                failAll("ADB 连接断开: " + t.getClass().getSimpleName());
            }
        }
    }

    private void failAll(String reason) {
        connected = false;
        Socket s = socket;
        socket = null;
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
        in = null;
        out = null;
        closeStreams();
        if (reason != null) post(reason);
    }

    private void closeStreams() {
        List<Stream> copy;
        synchronized (streamLock) {
            copy = new ArrayList<Stream>(streams.values());
            streams.clear();
        }
        for (Stream st : copy) st.onRemoteClose();
    }

    private void removeStream(int localId) {
        synchronized (streamLock) { streams.remove(localId); }
    }

    private Stream openStream(String service, long timeoutMs) throws IOException {
        if (!connected) throw new IOException("ADB 尚未连接");
        final int id;
        final Stream st;
        synchronized (streamLock) {
            id = nextLocalId++;
            st = new Stream(this, id);
            streams.put(id, st);
        }
        try {
            byte[] sb = (service + "\0").getBytes("UTF-8");
            sendPacket(A_OPEN, id, 0, sb, 0, sb.length);
            st.awaitOpen(timeoutMs);
            return st;
        } catch (IOException e) {
            st.onRemoteClose();
            throw e;
        }
    }

    // ---------------- 对外：shell / push ----------------

    /** 执行一条短 shell 命令，等流关闭后返回 stdout+stderr 原始文本。 */
    public String shell(String command, long timeoutMs) throws IOException {
        Stream st = openStream("shell:" + command, timeoutMs);
        try {
            return new String(st.readAll(timeoutMs), "UTF-8");
        } finally {
            st.close();
        }
    }

    /** 打开长连接 shell（例如 app_process 服务端），返回可读流；close() 结束。 */
    public Stream shellStream(String command, long timeoutMs) throws IOException {
        return openStream("shell:" + command, timeoutMs);
    }

    /** 用自研 sync 协议推送文件到目标机（/data/local/tmp 等 shell 可写目录）。 */
    public void push(File local, String remotePath, long timeoutMs) throws IOException {
        if (local == null || !local.exists() || !local.isFile()) throw new IOException("本地文件不存在: " + local);
        if (remotePath == null || remotePath.length() == 0) throw new IOException("远端路径为空");
        FileInputStream fis = new FileInputStream(local);
        Stream st = null;
        try {
            st = openStream("sync:", timeoutMs);
            String spec = remotePath + ",33188";
            byte[] specB = spec.getBytes("UTF-8");
            ByteArrayOutputStream head = new ByteArrayOutputStream(8 + specB.length);
            writeSyncHeader(head, "SEND", specB.length);
            head.write(specB);
            byte[] hb = head.toByteArray();
            st.write(hb, 0, hb.length, timeoutMs);

            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = fis.read(buf)) > 0) {
                ByteArrayOutputStream pkt = new ByteArrayOutputStream(8 + n);
                writeSyncHeader(pkt, "DATA", n);
                pkt.write(buf, 0, n);
                byte[] pb = pkt.toByteArray();
                st.write(pb, 0, pb.length, timeoutMs);
            }
            int mtime = (int) ((System.currentTimeMillis() / 1000L) & 0xffffffffL);
            ByteArrayOutputStream done = new ByteArrayOutputStream(8);
            writeSyncHeader(done, "DONE", mtime);
            byte[] db = done.toByteArray();
            st.write(db, 0, db.length, timeoutMs);

            byte[] rh = st.readFully(8, timeoutMs);
            String id = new String(rh, 0, 4, "US-ASCII");
            int len = le32(rh, 4);
            if ("OKAY".equals(id)) return;
            if ("FAIL".equals(id)) {
                byte[] msg = len > 0 ? st.readFully(Math.min(len, 4096), timeoutMs) : new byte[0];
                throw new IOException("目标机 sync 失败: " + new String(msg, "UTF-8"));
            }
            throw new IOException("sync 未知响应: " + id + " len=" + len);
        } finally {
            try { fis.close(); } catch (Throwable ignored) {}
            if (st != null) st.close();
        }
    }

    private static void writeSyncHeader(ByteArrayOutputStream o, String id, int len) throws IOException {
        o.write(id.getBytes("US-ASCII"));
        o.write(len & 0xff);
        o.write((len >>> 8) & 0xff);
        o.write((len >>> 16) & 0xff);
        o.write((len >>> 24) & 0xff);
    }

    // ---------------- 关闭 ----------------

    public void close() {
        readerRunning = false;
        connected = false;
        tlsActive = false;
        tlsKey = null;
        Socket s = socket;
        socket = null;
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
        in = null;
        out = null;
        closeStreams();
    }

    // ---------------- 流对象 ----------------

    public static final class Stream {
        private final SelfAdb conn;
        final int localId;
        volatile int remoteId;
        private final Object lock = new Object();
        private volatile boolean opened;
        private volatile boolean closed;
        private boolean ackPending;
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>();
        private static final byte[] EOF = new byte[0];
        private byte[] current;
        private int currentPos;

        Stream(SelfAdb conn, int localId) {
            this.conn = conn;
            this.localId = localId;
        }

        boolean isOpen() {
            return opened && !closed;
        }

        void awaitOpen(long timeoutMs) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (lock) {
                while (!opened && !closed) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    try { lock.wait(remain); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("等待 ADB 流打开被中断");
                    }
                }
                if (closed) throw new IOException("ADB 流被目标机关闭");
                if (!opened) throw new IOException("打开 ADB 流超时");
            }
        }

        void onOkay(int remote) {
            synchronized (lock) {
                if (!opened && remote != 0) {
                    remoteId = remote;
                    opened = true;
                }
                ackPending = false;
                lock.notifyAll();
            }
        }

        void onData(byte[] data) {
            if (data == null || data.length == 0) return;
            synchronized (lock) {
                if (!closed) queue.offer(data);
            }
        }

        void onRemoteClose() {
            boolean wasClosed;
            synchronized (lock) {
                wasClosed = closed;
                closed = true;
                ackPending = false;
                lock.notifyAll();
            }
            // 不能清空队列：目标机可能 WRTE 后立刻 CLSE（如短 shell 命令），消费者还要读完已入队数据。
            if (!wasClosed) queue.offer(EOF);
            conn.removeStream(localId);
        }

        public void close() {
            boolean wasClosed;
            boolean sendClose;
            int r;
            synchronized (lock) {
                wasClosed = closed;
                closed = true;
                ackPending = false;
                sendClose = opened && remoteId != 0;
                r = remoteId;
                queue.clear();
                current = null;
                currentPos = 0;
                lock.notifyAll();
            }
            if (!wasClosed) queue.offer(EOF);
            conn.removeStream(localId);
            if (sendClose) {
                try { conn.sendPacket(A_CLSE, localId, r, null, 0, 0); } catch (Throwable ignored) {}
            }
        }

        /** 发送数据（按 ADB 流控：每个 WRTE 等目标机 OKAY）。 */
        void write(byte[] data, int off, int len, long timeoutMs) throws IOException {
            int max = Math.max(1024, conn.deviceMaxData);
            int pos = off;
            int end = off + len;
            while (pos < end) {
                int n = Math.min(max, end - pos);
                long deadline = System.currentTimeMillis() + timeoutMs;
                synchronized (lock) {
                    while (ackPending && !closed) {
                        long remain = deadline - System.currentTimeMillis();
                        if (remain <= 0) throw new IOException("ADB 写超时");
                        try { lock.wait(remain); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("ADB 写被中断");
                        }
                    }
                    if (closed) throw new IOException("ADB 流已关闭");
                    ackPending = true;
                }
                try {
                    conn.sendPacket(A_WRTE, localId, remoteId, data, pos, n);
                } catch (IOException e) {
                    synchronized (lock) { ackPending = false; lock.notifyAll(); }
                    throw e;
                }
                synchronized (lock) {
                    while (ackPending && !closed) {
                        long remain = deadline - System.currentTimeMillis();
                        if (remain <= 0) throw new IOException("ADB 写确认超时");
                        try { lock.wait(remain); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("ADB 写确认被中断");
                        }
                    }
                    if (closed && ackPending) throw new IOException("ADB 流已关闭");
                }
                pos += n;
            }
        }

        public InputStream getInputStream() {
            return new InputStream() {
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = Stream.this.read(one, 0, 1);
                    return n <= 0 ? -1 : (one[0] & 0xff);
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    return Stream.this.read(b, off, len);
                }
            };
        }

        int read(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return 0;
            while (true) {
                synchronized (lock) {
                    if (current != null) {
                        int n = Math.min(len, current.length - currentPos);
                        System.arraycopy(current, currentPos, b, off, n);
                        currentPos += n;
                        if (currentPos >= current.length) {
                            current = null;
                            currentPos = 0;
                        }
                        return n;
                    }
                }
                byte[] d;
                try {
                    d = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("读取 ADB 流被中断");
                }
                if (d == EOF) return -1;
                synchronized (lock) {
                    current = d;
                    currentPos = 0;
                }
            }
        }

        private byte[] pollChunk(long deadline, String timeoutMsg) throws IOException {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) throw new IOException(timeoutMsg);
            byte[] d;
            try {
                d = queue.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("读取 ADB 流被中断");
            }
            if (d == null) throw new IOException(timeoutMsg);
            return d;
        }

        /** 读取到流结束（短 shell 命令），带总超时。 */
        byte[] readAll(long timeoutMs) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                boolean need;
                synchronized (lock) { need = current == null; }
                if (need) {
                    byte[] d = pollChunk(deadline, "读取 shell 输出超时");
                    if (d == EOF) break;
                    synchronized (lock) {
                        current = d;
                        currentPos = 0;
                    }
                }
                int n = read(buf, 0, buf.length);
                if (n < 0) break;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }

        /** 精确读取 n 字节（用于 sync 响应），带总超时。 */
        byte[] readFully(int n, long timeoutMs) throws IOException {
            if (n < 0) throw new IOException("读取长度异常");
            byte[] out = new byte[n];
            int off = 0;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (off < n) {
                boolean need;
                synchronized (lock) { need = current == null; }
                if (need) {
                    byte[] d = pollChunk(deadline, "读取 ADB 流超时");
                    if (d == EOF) throw new EOFException("ADB 流已关闭");
                    synchronized (lock) {
                        current = d;
                        currentPos = 0;
                    }
                }
                synchronized (lock) {
                    int copy = Math.min(n - off, current.length - currentPos);
                    System.arraycopy(current, currentPos, out, off, copy);
                    currentPos += copy;
                    off += copy;
                    if (currentPos >= current.length) {
                        current = null;
                        currentPos = 0;
                    }
                }
            }
            return out;
        }
    }
}