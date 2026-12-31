package com.jkc.remote.simple;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * ADB 密钥 / 自签证书 / TLS 1.3 与配对加密工具（纯 Java，无 Android 依赖）。
 *
 * - 传统 5555：使用 App 私有目录持久化的同一把 RSA 密钥（jkc_adb_key_v2.bin），
 *   公钥载荷采用标准 adb 格式 base64 + " user@host" + NUL；AUTH_SIGNATURE 采用标准 ADB
 *   的 PKCS#1 v1.5 签名（与 AOSP adb_auth_host.cpp 的 RSA_sign(NID_sha1, token, 20) 以及
 *   通用库 AdbLib / dadb 一致：adbd 发来的 20 字节 token 直接作为 SHA-1 摘要填充，不再哈希），
 *   目标机允许一次后后续连接直接用 AUTH_SIGNATURE 通过，不再重复弹 USB 调试授权。
 * - Android 11+ 无线调试：配对与 TLS 连接共用同一把持久的 RSA 密钥
 *   （保存在 App 私有目录 jkc_tls_key.bin），配对一次后重连无需再配对。
 */
public final class AdbCrypto {
    // 标准 adb 公钥行的注释采用 user@host 形式（EMUI 等 ROM 的 adbd 解析更稳妥）。
    private static final String KEY_COMMENT = "jiankong@android";
    private static final String EXPORT_LABEL = "adb-label\u0000";
    // ADB AUTH token 固定 20 字节（AOSP TOKEN_SIZE）。
    private static final int ADB_TOKEN_SIZE = 20;
    // ADB RSA 密钥固定 2048 位 = 256 字节。
    private static final int ADB_KEY_BYTES = 256;
    // SHA-1 DigestInfo ASN.1 前缀：30 21 30 09 06 05 2b 0e 03 02 1a 05 00 04 14。
    private static final byte[] SHA1_DIGEST_INFO = new byte[]{
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14
    };
    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private AdbCrypto() {}

    public static final class KeyMaterial {
        public final RSAPrivateKey privateKey;
        public final RSAPublicKey publicKey;
        public final X509Certificate certificate; // 仅 TLS 密钥需要
        public final byte[] authPayload;          // AUTH_RSAPUBLICKEY: base64 + NUL
        public final byte[] pairPayload;          // Pairing PeerInfo: base64 + " jiankong@android" + NUL

        KeyMaterial(RSAPrivateKey priv, RSAPublicKey pub, X509Certificate cert) throws IOException {
            this.privateKey = priv;
            this.publicKey = pub;
            this.certificate = cert;
            byte[] raw = encodeAndroidPublicKey(pub.getModulus(), pub.getPublicExponent());
            String b64 = base64Encode(raw);
            // 标准 adb 公钥行格式：base64 + 空格 + 注释（user@host）+ NUL。
            String line = b64 + " " + KEY_COMMENT;
            this.authPayload = (line + "\u0000").getBytes();
            this.pairPayload = (line + "\u0000").getBytes();
        }
    }

    // ---------------- 密钥 ----------------

    /** 测试/无持久化文件时的兜底：新建临时 2048 位 RSA（不落盘）。 */
    public static KeyMaterial generateEphemeral() throws IOException {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            return new KeyMaterial((RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic(), null);
        } catch (Throwable t) {
            throw new IOException("生成 ADB 临时密钥失败: " + t, t);
        }
    }

    /** 只读取已保存的无线调试密钥；未配对过返回 null。 */
    public static KeyMaterial loadTlsKey(File file) throws IOException {
        if (file == null || !file.exists() || file.length() <= 0 || file.length() > 16384) return null;
        try {
            byte[] pkcs8 = readFile(file);
            if (pkcs8 == null) return null;
            // 不同 Android 版本/Provider 的 RSA 私钥实现不一定实现 RSAPrivateCrtKey，
            // 因此直接从 PKCS#8 的 RSAPrivateKey 结构里读取 modulus / publicExponent。
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PrivateKey pk = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            if (!(pk instanceof RSAPrivateKey)) throw new IOException("不是 RSA 私钥");
            // 优先从私钥 CRT 参数直接取 n/e，保证公钥与私钥严格匹配；
            // 不支持 RSAPrivateCrtKey 的实现才回退到解析 PKCS#8。
            BigInteger n, e;
            if (pk instanceof RSAPrivateCrtKey) {
                n = ((RSAPrivateCrtKey) pk).getModulus();
                e = ((RSAPrivateCrtKey) pk).getPublicExponent();
            } else {
                BigInteger[] ne = rsaPublicFromPkcs8(pkcs8);
                n = ne[0];
                e = ne[1];
            }
            RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(new RSAPublicKeySpec(n, e));
            X509Certificate cert = makeSelfSignedCert(pk, pub);
            KeyMaterial km = new KeyMaterial((RSAPrivateKey) pk, pub, cert);
            // 自检：私钥签名必须能被同一把公钥验证，失败则让调用方重新生成，避免“指纹不变但签名永远不过”。
            if (!verifyKeyPair(km)) throw new IOException("RSA 密钥自检失败：签名与公钥不匹配");
            return km;
        } catch (Throwable t) {
            throw new IOException("读取无线调试密钥失败: " + t, t);
        }
    }

    /** 读取已保存的无线调试密钥；没有就生成并持久化（App 私有目录）。 */
    public static KeyMaterial loadOrCreateTlsKey(File file) throws IOException {
        KeyMaterial km = null;
        try { km = loadTlsKey(file); } catch (IOException ignored) {}
        if (km != null) return km;
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            RSAPrivateKey priv = (RSAPrivateKey) kp.getPrivate();
            RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
            X509Certificate cert = makeSelfSignedCert(priv, pub);
            km = new KeyMaterial(priv, pub, cert);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(parent, file.getName() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(priv.getEncoded());
                fos.flush();
                try { fos.getFD().sync(); } catch (Throwable ignored) {}
            } finally {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(file)) {
                // 极少数文件系统 rename 失败：直接覆盖写。
                FileOutputStream fo = new FileOutputStream(file);
                try { fo.write(priv.getEncoded()); } finally { try { fo.close(); } catch (Throwable ignored) {} }
                tmp.delete();
            }
            return km;
        } catch (Throwable t) {
            throw new IOException("生成无线调试密钥失败: " + t, t);
        }
    }

    /**
     * 构造标准 ADB AUTH_SIGNATURE 使用的 PKCS#1 v1.5 块（256 字节）：
     *   00 01 FF…FF 00 || SHA-1 DigestInfo || token(20 字节)
     *
     * 与通用 ADB 实现完全一致：
     * - AOSP adb_auth_host.cpp：RSA_sign(NID_sha1, token, TOKEN_SIZE=20, ...)——
     *   OpenSSL 的 RSA_sign 接收的是“摘要”本身，不会再对 token 做一次 SHA-1；
     * - AdbLib AdbCrypto.signAdbTokenPayload / dadb AdbKeyPair.signPayload：
     *   都是 SIGNATURE_PADDING + token 直接做 RSA/ECB/NoPadding 私钥运算。
     *
     * v0.3.5 及以前把 token 又做了一次 SHA-1（相当于 DigestInfo || SHA1(token)），
     * 导致目标机 adbd 的 RSA_verify(NID_sha1, token, ...) 每次验签失败，
     * 只能退回 AUTH_RSAPUBLICKEY 重新弹 USB 调试授权窗口，勾选“始终允许”也记不住。
     */
    private static byte[] adbSignatureBlock(byte[] token) throws IOException {
        if (token == null || token.length != ADB_TOKEN_SIZE) {
            throw new IOException("ADB 认证 token 必须是 " + ADB_TOKEN_SIZE + " 字节，实际 "
                    + (token == null ? 0 : token.length));
        }
        int sep = ADB_KEY_BYTES - 1 - SHA1_DIGEST_INFO.length - token.length;
        byte[] block = new byte[ADB_KEY_BYTES];
        block[0] = 0x00;
        block[1] = 0x01;
        for (int i = 2; i < sep; i++) block[i] = (byte) 0xff;
        block[sep] = 0x00;
        System.arraycopy(SHA1_DIGEST_INFO, 0, block, sep + 1, SHA1_DIGEST_INFO.length);
        System.arraycopy(token, 0, block, sep + 1 + SHA1_DIGEST_INFO.length, token.length);
        return block;
    }

    /** 标准 ADB AUTH_SIGNATURE：padding + DigestInfo + token 直接做原始 RSA 私钥运算（不再 SHA-1）。 */
    public static byte[] signToken(PrivateKey key, byte[] token) throws IOException {
        try {
            if (!(key instanceof RSAPrivateKey)
                    || ((RSAPrivateKey) key).getModulus().bitLength() != 2048) {
                throw new IOException("ADB 只支持 2048 位 RSA 私钥");
            }
            byte[] block = adbSignatureBlock(token);
            Cipher c = Cipher.getInstance("RSA/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key);
            byte[] out = c.doFinal(block);
            if (out.length == ADB_KEY_BYTES) return out;
            if (out.length > ADB_KEY_BYTES) throw new IOException("RSA 签名长度异常 " + out.length);
            byte[] fixed = new byte[ADB_KEY_BYTES];
            System.arraycopy(out, 0, fixed, ADB_KEY_BYTES - out.length, out.length);
            return fixed;
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("ADB 签名失败: " + t, t);
        }
    }

    /**
     * 按目标机 adbd（AOSP adb_auth_verify：android_pubkey_decode + RSA_verify(NID_sha1, token, 20)）的规则验签：
     * 公钥解密签名后应等于 00 01 FF…00 || DigestInfo || token，末尾 20 字节就是 token 本身（不是 SHA1(token)）。
     */
    public static boolean verifyAdbSignature(KeyMaterial km, byte[] token, byte[] signature) {
        if (km == null || km.publicKey == null || token == null || signature == null
                || signature.length == 0 || signature.length > ADB_KEY_BYTES) return false;
        try {
            byte[] expected = adbSignatureBlock(token);
            byte[] actual = toFixedBE(new BigInteger(1, signature).modPow(
                    km.publicKey.getPublicExponent(), km.publicKey.getModulus()), ADB_KEY_BYTES);
            int diff = 0;
            for (int i = 0; i < ADB_KEY_BYTES; i++) diff |= expected[i] ^ actual[i];
            return diff == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 私钥签名 -> 按 adbd 规则用公钥验签自检：密钥文件损坏或公私钥不匹配时返回 false。 */
    public static boolean verifyKeyPair(KeyMaterial km) {
        if (km == null || km.privateKey == null || km.publicKey == null) return false;
        try {
            byte[] probe = new byte[ADB_TOKEN_SIZE];
            for (int i = 0; i < probe.length; i++) probe[i] = (byte) (i * 7 + 3);
            byte[] sig = signToken(km.privateKey, probe);
            return verifyAdbSignature(km, probe, sig);
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] toFixedBE(BigInteger v, int len) {
        byte[] out = new byte[len];
        byte[] be = v.toByteArray();
        if (be.length > len) {
            System.arraycopy(be, be.length - len, out, 0, len);
        } else {
            System.arraycopy(be, 0, out, len - be.length, be.length);
        }
        return out;
    }

    /** 目标机 USB 调试授权弹窗显示的同款指纹：Android 524 字节公钥的 MD5（大写冒号分隔）。 */
    public static String keyFingerprint(KeyMaterial km) {
        if (km == null || km.publicKey == null) return "";
        try {
            byte[] raw = encodeAndroidPublicKey(km.publicKey.getModulus(), km.publicKey.getPublicExponent());
            byte[] d = MessageDigest.getInstance("MD5").digest(raw);
            char[] hex = "0123456789ABCDEF".toCharArray();
            StringBuilder sb = new StringBuilder(d.length * 3);
            for (int i = 0; i < d.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(hex[(d[i] >> 4) & 0xf]).append(hex[d[i] & 0xf]);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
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

    /** Android 自定义 RSAPublicKey 结构（524 字节，小端）。 */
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

    static String base64Encode(byte[] data) {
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

    // ---------------- 最小自签 X.509 证书（JSSE 客户端证书需要，adbd 只取公钥） ----------------

    private static X509Certificate makeSelfSignedCert(PrivateKey priv, RSAPublicKey pub) throws Exception {
        byte[] name = derSeq(derSet(derSeq(concat(derOid(new int[]{2, 5, 4, 3}),
                derUtf8("jiankong")))));
        byte[] algSha256Rsa = derSeq(concat(derOid(new int[]{1, 2, 840, 113549, 1, 1, 11}), new byte[]{0x05, 0x00}));
        byte[] algRsa = derSeq(concat(derOid(new int[]{1, 2, 840, 113549, 1, 1, 1}), new byte[]{0x05, 0x00}));
        byte[] validity = derSeq(concat(derUtc("200101000000Z"), derUtc("491231235959Z")));
        // SubjectPublicKeyInfo 的 subjectPublicKey BIT STRING 内必须是 PKCS#1 RSAPublicKey
        // （SEQUENCE { modulus, exponent }），不能把完整 SPKI 再包一层。
        byte[] pkcs1 = derSeq(concat(derInteger(pub.getModulus()), derInteger(pub.getPublicExponent())));
        byte[] spki = derSeq(concat(algRsa, derBitString(pkcs1, 0)));
        byte[] version = derTlv(0xA0, new byte[]{0x02, 0x01, 0x02}); // v3
        byte[] tbs = derSeq(concat(version, new byte[]{0x02, 0x01, 0x01}, algSha256Rsa,
                name, validity, name, spki));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(priv);
        signer.update(tbs);
        byte[] sig = signer.sign();
        byte[] cert = derSeq(concat(tbs, algSha256Rsa, derBitString(sig, 0)));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(cert));
    }

    private static byte[] derInteger(BigInteger v) { return derTlv(0x02, v.toByteArray()); }
    private static byte[] derSeq(byte[] body) { return derTlv(0x30, body); }
    private static byte[] derSet(byte[] body) { return derTlv(0x31, body); }
    private static byte[] derTlv(int tag, byte[] body) {
        byte[] len = derLen(body.length);
        byte[] out = new byte[1 + len.length + body.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(body, 0, out, 1 + len.length, body.length);
        return out;
    }
    private static byte[] derLen(int n) {
        if (n < 0x80) return new byte[]{(byte) n};
        if (n <= 0xff) return new byte[]{(byte) 0x81, (byte) n};
        return new byte[]{(byte) 0x82, (byte) (n >>> 8), (byte) n};
    }
    private static byte[] derOid(int[] ids) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(ids[0] * 40 + ids[1]);
        for (int i = 2; i < ids.length; i++) {
            int v = ids[i];
            if (v < 128) { o.write(v); continue; }
            byte[] tmp = new byte[5];
            int p = 5;
            tmp[--p] = (byte) (v & 0x7f);
            v >>>= 7;
            while (v > 0) { tmp[--p] = (byte) ((v & 0x7f) | 0x80); v >>>= 7; }
            o.write(tmp, p, 5 - p);
        }
        return derTlv(0x06, o.toByteArray());
    }
    private static byte[] derUtf8(String s) throws IOException { return derTlv(0x0C, s.getBytes("UTF-8")); }
    private static byte[] derUtc(String s) {
        byte[] b = s.getBytes();
        return derTlv(0x17, b);
    }
    private static byte[] derBitString(byte[] data, int unusedBits) {
        byte[] body = new byte[1 + data.length];
        body[0] = (byte) unusedBits;
        System.arraycopy(data, 0, body, 1, data.length);
        return derTlv(0x03, body);
    }
    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    // ---------------- TLS 1.3 ----------------

    /** 把已连通的 Socket（已发送 A_STLS）升级为 TLS 1.3 客户端，使用指定密钥/证书。 */
    public static SSLSocket upgradeToTls(Socket raw, String host, int port, KeyMaterial km) throws IOException {
        if (km == null || km.certificate == null) throw new IOException("缺少 TLS 无线调试密钥");
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{keyManager(km)}, new TrustManager[]{TRUST_ALL}, new SecureRandom());
            SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
            ssl.setUseClientMode(true);
            try {
                ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
            } catch (Throwable t) {
                throw new IOException("当前系统不支持 TLS 1.3（无线调试需要控制端 Android 10 及以上）", t);
            }
            ssl.startHandshake();
            return ssl;
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("TLS 握手失败: " + t, t);
        }
    }

    private static X509ExtendedKeyManager keyManager(final KeyMaterial km) {
        return new X509ExtendedKeyManager() {
            private static final String ALIAS = "key";

            @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                return isRsa(keyType) ? new String[]{ALIAS} : null;
            }
            @Override public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
                if (keyTypes != null) {
                    for (String kt : keyTypes) if (isRsa(kt)) return ALIAS;
                }
                return ALIAS;
            }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return null; }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return ALIAS.equals(alias) ? new X509Certificate[]{km.certificate} : null;
            }
            @Override public PrivateKey getPrivateKey(String alias) {
                return ALIAS.equals(alias) ? km.privateKey : null;
            }
            private boolean isRsa(String keyType) {
                if (keyType == null) return false;
                String u = keyType.toUpperCase();
                return u.equals("RSA") || u.startsWith("RSASSA");
            }
        };
    }

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    /** Conscrypt/Android 公共 API TLS exporter（API 29+；JVM 测试环境由同名桩类提供）。 */
    public static byte[] exportKeyingMaterial(SSLSocket ssl, int length) throws IOException {
        try {
            Class<?> c = Class.forName("android.net.ssl.SSLSockets");
            java.lang.reflect.Method m = c.getMethod("exportKeyingMaterial",
                    SSLSocket.class, String.class, byte[].class, int.class);
            return (byte[]) m.invoke(null, ssl, EXPORT_LABEL, null, length);
        } catch (ClassNotFoundException e) {
            throw new IOException("无线调试配对需要控制端 Android 10 及以上（API 29+）");
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable t = e.getCause();
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("TLS exporter 失败: " + t, t);
        } catch (Throwable t) {
            throw new IOException("TLS exporter 不可用: " + t, t);
        }
    }

    // ---------------- HKDF-SHA256 / AES-128-GCM ----------------

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] realSalt = (salt == null || salt.length == 0) ? new byte[32] : salt;
            mac.init(new SecretKeySpec(realSalt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info == null ? new byte[0] : info);
            mac.update((byte) 1);
            byte[] okm = mac.doFinal();
            return Arrays.copyOf(okm, Math.min(length, okm.length));
        } catch (Throwable t) {
            throw new IOException("HKDF 失败: " + t, t);
        }
    }

    public static byte[] aesGcm(byte[] key, long counter, byte[] input, boolean encrypt) throws IOException {
        try {
            byte[] iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(counter).array();
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            return c.doFinal(input);
        } catch (Throwable t) {
            throw new IOException((encrypt ? "加密" : "解密") + "失败: " + t, t);
        }
    }

    /** 从 PKCS#8 PrivateKeyInfo 中取出 PKCS#1 RSAPrivateKey 的 modulus 与 publicExponent。 */
    private static BigInteger[] rsaPublicFromPkcs8(byte[] pkcs8) throws IOException {
        Der outer = new Der(pkcs8, 0, pkcs8.length);
        Der info = outer.sub(0x30);
        info.integer();              // version
        info.sub(0x30);              // privateKeyAlgorithm
        return pkcs1Fields(info.octets());
    }

    private static BigInteger[] pkcs1Fields(byte[] pkcs1) throws IOException {
        Der r = new Der(pkcs1, 0, pkcs1.length).sub(0x30);
        r.integer();                 // version
        BigInteger n = r.integer();
        BigInteger e = r.integer();
        if (n.signum() <= 0 || e.signum() <= 0) throw new IOException("RSA 公钥参数无效");
        return new BigInteger[]{n, e};
    }

    /** 极简 DER 读取器（只处理 PKCS#8 / PKCS#1 定长结构）。 */
    private static final class Der {
        final byte[] b; int p, end;
        Der(byte[] b, int p, int end) { this.b = b; this.p = p; this.end = end; }
        int tag() throws IOException {
            if (p >= end) throw new IOException("DER 截断");
            return b[p++] & 0xff;
        }
        int len() throws IOException {
            int x = tag();
            if (x < 0x80) return x;
            int n = x & 0x7f;
            if (n < 1 || n > 4) throw new IOException("DER 长度无效");
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 8) | tag();
            if (v < 0) throw new IOException("DER 长度溢出");
            return v;
        }
        Der sub(int expectedTag) throws IOException {
            if (tag() != expectedTag) throw new IOException("DER tag 不符");
            int n = len();
            if (n < 0 || p + n > end) throw new IOException("DER 子结构越界");
            Der d = new Der(b, p, p + n);
            p += n;
            return d;
        }
        BigInteger integer() throws IOException {
            if (tag() != 0x02) throw new IOException("DER 非 INTEGER");
            int n = len();
            if (n <= 0 || p + n > end) throw new IOException("DER INTEGER 长度异常");
            BigInteger v = new BigInteger(Arrays.copyOfRange(b, p, p + n));
            p += n;
            return v;
        }
        byte[] octets() throws IOException {
            if (tag() != 0x04) throw new IOException("DER 非 OCTET STRING");
            int n = len();
            if (n < 0 || p + n > end) throw new IOException("DER OCTET STRING 越界");
            byte[] out = Arrays.copyOfRange(b, p, p + n);
            p += n;
            return out;
        }
    }

    private static byte[] readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            long len = f.length();
            if (len <= 0 || len > 16384) throw new IOException("密钥文件大小异常");
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return off == buf.length ? buf : Arrays.copyOf(buf, off);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }
}
