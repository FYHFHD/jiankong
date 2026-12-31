package com.jkc.remote.simple;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

import javax.net.ssl.SSLSocket;

/**
 * Android 11+ 无线调试配对（“使用配对码配对设备”的随机端口）：
 *   TLS 1.3 客户端证书握手 -> TLS exporter(64B) + 6 位配对码作为 SPAKE2 口令
 *   -> 交换 32 字节 SPAKE2 消息 -> HKDF-SHA256 得 AES-128-GCM key
 *   -> 交换 8192 字节加密 PeerInfo（含我方 ADB RSA 公钥）。
 * 配对成功后，同一把持久 RSA 密钥即可用于连接无线调试的随机连接端口。
 */
public final class AdbPairing {
    public interface Listener {
        void onStatus(String message);
    }

    private static final String CLIENT_NAME = "adb pair client\u0000";
    private static final String SERVER_NAME = "adb pair server\u0000";
    private static final byte[] HKDF_INFO = "adb pairing_auth aes-128-gcm key".getBytes();
    private static final byte HEADER_VERSION = 1;
    private static final byte TYPE_SPAKE2 = 0;
    private static final byte TYPE_PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;
    private static final int GCM_TAG_SIZE = 16;
    private static final int MAX_PAYLOAD = 16384;

    private AdbPairing() {}

    public static void pair(String host, int port, String code, File tlsKeyFile, Listener listener)
            throws IOException {
        if (host == null || host.length() == 0) throw new IOException("目标 IP 为空");
        if (port <= 0 || port > 65535) throw new IOException("配对端口无效");
        if (code == null) code = "";
        code = code.trim();
        if (code.length() != 6) throw new IOException("配对码应为 6 位数字");

        AdbCrypto.KeyMaterial km = AdbCrypto.loadOrCreateTlsKey(tlsKeyFile);
        post(listener, "读取配对密钥，连接 " + host + ":" + port + " ...");

        Socket raw = new Socket();
        SSLSocket ssl = null;
        try {
            raw.setTcpNoDelay(true);
            raw.connect(new InetSocketAddress(host, port), 6000);
            raw.setSoTimeout(15000);
            post(listener, "TLS 1.3 握手 ...");
            ssl = AdbCrypto.upgradeToTls(raw, host, port, km);
            byte[] exported = AdbCrypto.exportKeyingMaterial(ssl, 64);
            if (exported == null || exported.length != 64) {
                throw new IOException("TLS exporter 长度异常");
            }

            byte[] codeBytes = code.getBytes("UTF-8");
            byte[] password = new byte[codeBytes.length + exported.length];
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
            System.arraycopy(exported, 0, password, codeBytes.length, exported.length);

            AdbSpake2 spake = new AdbSpake2(AdbSpake2.ALICE,
                    CLIENT_NAME.getBytes("UTF-8"), SERVER_NAME.getBytes("UTF-8"));
            byte[] ourMsg = spake.generateMessage(password, null);

            DataOutputStream out = new DataOutputStream(ssl.getOutputStream());
            DataInputStream in = new DataInputStream(ssl.getInputStream());
            post(listener, "SPAKE2 密钥交换 ...");
            writePacket(out, TYPE_SPAKE2, ourMsg);

            Header h = readHeader(in);
            if (h.version != HEADER_VERSION || h.type != TYPE_SPAKE2 || h.length <= 0 || h.length > 128) {
                throw new IOException("配对响应异常（type=" + h.type + " len=" + h.length + "）");
            }
            byte[] theirMsg = new byte[h.length];
            in.readFully(theirMsg);
            byte[] keyMaterial;
            try {
                keyMaterial = spake.processMessage(theirMsg);
            } catch (IllegalArgumentException e) {
                throw new IOException("SPAKE2 校验失败: " + e.getMessage(), e);
            }
            byte[] aesKey = AdbCrypto.hkdfSha256(keyMaterial, null, HKDF_INFO, 16);

            // PeerInfo：1 字节类型 + 我方 ADB 公钥文本 + 补零到 8192 字节。
            byte[] peer = new byte[PEER_INFO_SIZE];
            peer[0] = 0; // ADB_RSA_PUB_KEY
            byte[] pk = km.pairPayload;
            System.arraycopy(pk, 0, peer, 1, Math.min(pk.length, PEER_INFO_SIZE - 1));
            byte[] enc = AdbCrypto.aesGcm(aesKey, 0L, peer, true);

            post(listener, "交换配对公钥 ...");
            writePacket(out, TYPE_PEER_INFO, enc);

            Header ph = readHeader(in);
            if (ph.version != HEADER_VERSION || ph.type != TYPE_PEER_INFO
                    || ph.length <= GCM_TAG_SIZE || ph.length > MAX_PAYLOAD) {
                throw new IOException("配对公钥包异常（type=" + ph.type + " len=" + ph.length + "）");
            }
            byte[] theirEnc = new byte[ph.length];
            in.readFully(theirEnc);
            byte[] dec;
            try {
                dec = AdbCrypto.aesGcm(aesKey, 0L, theirEnc, false);
            } catch (IOException e) {
                throw new IOException("配对码错误或配对会话已失效", e);
            }
            if (dec == null || dec.length != PEER_INFO_SIZE) {
                throw new IOException("对端配对信息长度异常");
            }
            post(listener, "配对成功");
        } catch (SocketTimeoutException e) {
            throw new IOException("配对超时：确认目标机“使用配对码配对设备”弹窗仍打开、IP/配对端口正确", e);
        } catch (EOFException e) {
            throw new IOException("目标机关闭了配对连接：可能配对码错误或弹窗已关闭", e);
        } finally {
            if (ssl != null) try { ssl.close(); } catch (Throwable ignored) {}
            try { raw.close(); } catch (Throwable ignored) {}
        }
    }

    private static void writePacket(DataOutputStream out, byte type, byte[] payload) throws IOException {
        out.writeByte(HEADER_VERSION);
        out.writeByte(type);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    private static final class Header {
        byte version, type;
        int length;
    }

    private static Header readHeader(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        int type = in.readUnsignedByte();
        int length = in.readInt();
        if (length < 0 || length > MAX_PAYLOAD) throw new IOException("配对包长度异常 " + length);
        Header h = new Header();
        h.version = (byte) version;
        h.type = (byte) type;
        h.length = length;
        return h;
    }

    private static void post(Listener l, String msg) {
        if (l != null) {
            try { l.onStatus(msg); } catch (Throwable ignored) {}
        }
    }
}
