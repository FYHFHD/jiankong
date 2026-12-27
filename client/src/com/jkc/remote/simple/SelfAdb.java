package com.jkc.remote.simple;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * JKC 自研 ADB host 客户端（极简版）。
 *
 * 每次连接现场生成一把临时 2048 位 RSA 密钥，不落盘、不保存历史密钥：
 *   - 目标机每次都会弹一次“允许 USB 调试”授权，安全性更高，也彻底没有密钥持久化/迁移代码。
 *   - CNXN / AUTH（RSA SHA1 签名 + Android RSAPublicKey 公钥块）
 *   - OPEN / OKAY / WRTE / CLSE + 单连接多路复用
 *   - shell（短命令 + 长连接日志流） / sync（推送 dex）
 *
 * 仅支持传统 ADB TCP（5555 / adb tcpip 5555）；Android 11+ 无线调试 TLS 不在范围内。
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
    private PrivateKey privateKey;
    private byte[] publicKeyPayload;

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
    private volatile String banner = "";

    public SelfAdb(Listener listener) {
        this.listener = listener;
    }

    public String getBanner() {
        return banner;
    }

    private void post(String s) {
        if (listener != null && s != null) {
            try { listener.onStatus(s); } catch (Throwable ignored) {}
        }
    }

    // ---------------- 临时密钥（不落盘） ----------------

    private void generateKey() throws IOException {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            privateKey = kp.getPrivate();
            RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
            byte[] raw = encodeAndroidPublicKey(pub.getModulus(), pub.getPublicExponent());
            byte[] b = base64Encode(raw).getBytes("US-ASCII");
            byte[] payload = new byte[b.length + 1];
            System.arraycopy(b, 0, payload, 0, b.length);
            payload[b.length] = 0; // AUTH_RSAPUBLICKEY 以 NUL 结尾
            publicKeyPayload = payload;
        } catch (Throwable t) {
            throw new IOException("生成 ADB 临时密钥失败: " + t, t);
        }
    }

    private byte[] signToken(byte[] token) throws IOException {
        try {
            Signature sig = Signature.getInstance("SHA1withRSA");
            sig.initSign(privateKey);
            sig.update(token == null ? new byte[0] : token);
            return sig.sign();
        } catch (Throwable t) {
            throw new IOException("ADB 签名失败: " + t, t);
        }
    }

    private static byte[] toFixedLE(BigInteger v, int len) {
        byte[] out = new byte[len];
        byte[] be = v.toByteArray();
        for (int i = 0; i < len; i++) {
            int idx = be.length - 1 - i;
            out[i] = idx >= 0 ? be[idx] : 0;
        }
        return out;
    }

    /**
     * Android 自定义 RSAPublicKey 结构（524 字节，小端）：
     *   uint32 words=64, uint32 n0inv=-1/n[0] mod 2^32, uint8 n[256], uint8 rr[256], uint32 e
     */
    private static byte[] encodeAndroidPublicKey(BigInteger n, BigInteger e) throws IOException {
        if (n.bitLength() != 2048) throw new IOException("ADB 只支持 2048 位 RSA");
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = n.mod(r32);
        BigInteger n0inv = r32.subtract(n0.modInverse(r32)).mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        ByteBuffer bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(64);
        bb.putInt(n0inv.intValue());
        bb.put(toFixedLE(n, 256));
        bb.put(toFixedLE(rr, 256));
        bb.putInt(e.intValue());
        return bb.array();
    }

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String base64Encode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        while (i + 2 < data.length) {
            int v = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
            sb.append(B64[(v >>> 18) & 63]).append(B64[(v >>> 12) & 63])
                    .append(B64[(v >>> 6) & 63]).append(B64[v & 63]);
            i += 3;
        }
        int rem = data.length - i;
        if (rem == 1) {
            int v = (data[i] & 0xff) << 16;
            sb.append(B64[(v >>> 18) & 63]).append(B64[(v >>> 12) & 63]).append("==");
        } else if (rem == 2) {
            int v = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
            sb.append(B64[(v >>> 18) & 63]).append(B64[(v >>> 12) & 63])
                    .append(B64[(v >>> 6) & 63]).append('=');
        }
        return sb.toString();
    }

    // ---------------- 连接 + 认证 ----------------

    /** 连接目标机 adbd：第一次回签名（新临时 key 必被拒），第二次回公钥触发目标机授权。 */
    public void connect(String host, int port, long timeoutMs) throws IOException {
        close();
        generateKey();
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
                            post("等待目标机授权：请在目标机弹窗点“允许”（每次连接都会重新弹一次）");
                            sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload, 0, publicKeyPayload.length);
                            lastPublicKeyAt = now;
                        } else if (now - lastPublicKeyAt >= 2500L) {
                            sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload, 0, publicKeyPayload.length);
                            lastPublicKeyAt = now;
                        }
                    }
                } else if (m.cmd == A_STLS) {
                    throw new IOException("目标机要求 TLS 无线调试（Android 11+）；极简版只支持传统 TCP 5555");
                } else if (m.cmd == A_CLSE) {
                    throw new IOException("目标机关闭了 ADB 连接（可能拒绝了授权，或端口不是明文 ADB）");
                }
            }
            if (!gotCnxn) {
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