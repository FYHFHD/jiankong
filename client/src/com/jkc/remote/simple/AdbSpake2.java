package com.jkc.remote.simple;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

import cafe.cryptography.curve25519.CompressedEdwardsY;
import cafe.cryptography.curve25519.Constants;
import cafe.cryptography.curve25519.EdwardsPoint;
import cafe.cryptography.curve25519.InvalidEncodingException;
import cafe.cryptography.curve25519.Scalar;

/**
 * 纯 Java 的 SPAKE2（Edwards25519）实现，协议/曲线/编码与 AOSP adbd 使用的 BoringSSL
 * spake25519 对齐，用于 Android 11+ 无线调试配对（配对码 + TLS exporter 作为口令）。
 *
 * 曲线点运算来自 MIT 许可的 curve25519-elisabeth；本文件按 BoringSSL 公开实现
 * （Apache-2.0）的协议细节独立编写，不含 GPL/LGPL 代码。
 */
public final class AdbSpake2 {
    public static final int ALICE = 0; // adb pair client
    public static final int BOB = 1;   // adb pair server

    private static final int MSG_SIZE = 32;

    // RFC 8032 子群阶 l = 2^252 + 27742317777372353535851937790883648493（小端字节）。
    private static final byte[] L_LE = hex(
            "edd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010");
    private static final BigInteger L = new BigInteger(1, reverse(L_LE));

    // BoringSSL kSpakeMSmallPrecomp / kSpakeNSmallPrecomp 的首个压缩点。
    private static final byte[] M_ENC = hex(
            "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e");
    private static final byte[] N_ENC = hex(
            "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778");

    private static final EdwardsPoint M = decompress(M_ENC);
    private static final EdwardsPoint N = decompress(N_ENC);

    private final int role;
    private final byte[] myName;
    private final byte[] theirName;

    private byte[] passwordHash;
    private Scalar privateScalar;
    private byte[] myMsg;
    private boolean passwordScalarHack = true; // 与 BoringSSL 默认一致
    private boolean generated;

    public AdbSpake2(int role, byte[] myName, byte[] theirName) {
        if (role != ALICE && role != BOB) throw new IllegalArgumentException("role");
        this.role = role;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    /** 仅供与 BoringSSL 测试向量比对用；生产路径保持默认 true。 */
    public void setPasswordScalarHack(boolean enabled) {
        if (generated) throw new IllegalStateException("already generated");
        this.passwordScalarHack = enabled;
    }

    /**
     * 生成我方 SPAKE2 消息（32 字节）。
     * @param password 口令字节（ADB 配对 = 6 位配对码 ASCII + 64 字节 TLS exporter）
     * @param random64 可注入 64 字节随机数（测试用）；生产传 null 用 SecureRandom
     */
    public byte[] generateMessage(byte[] password, byte[] random64) {
        if (generated) throw new IllegalStateException("already generated");
        if (password == null) throw new IllegalArgumentException("password");
        try {
            byte[] rnd = random64 == null ? new byte[64] : random64.clone();
            if (random64 == null) new SecureRandom().nextBytes(rnd);
            privateScalar = Scalar.fromBytesModOrderWide(rnd);

            // P = [8]s·B：私钥乘 8 以清除对端可能带入的小阶分量（与 BoringSSL left_shift_3 一致）。
            EdwardsPoint p = Constants.ED25519_BASEPOINT_TABLE.multiply(privateScalar)
                    .dbl().dbl().dbl();

            passwordHash = sha512(password);
            EdwardsPoint mask = maskPoint(role == ALICE ? M : N, passwordHash);
            EdwardsPoint pstar = p.add(mask);
            myMsg = pstar.compress().toByteArray();
            generated = true;
            return myMsg.clone();
        } catch (Exception e) {
            throw new IllegalStateException("SPAKE2 生成消息失败", e);
        }
    }

    /** 处理对端 32 字节消息，返回 64 字节共享密钥材料（SHA-512 转录哈希）。 */
    public byte[] processMessage(byte[] theirMsg) {
        if (!generated) throw new IllegalStateException("generate first");
        if (theirMsg == null || theirMsg.length != MSG_SIZE) {
            throw new IllegalArgumentException("SPAKE2 消息长度错误");
        }
        try {
            EdwardsPoint qstar;
            try {
                qstar = new CompressedEdwardsY(theirMsg.clone()).decompress();
            } catch (InvalidEncodingException e) {
                throw new IllegalArgumentException("对端 SPAKE2 点无效");
            }
            // Alice 的发掩码是 M、对端掩码是 N；Bob 相反。
            EdwardsPoint peerMask = maskPoint(role == ALICE ? N : M, passwordHash);
            EdwardsPoint qext = qstar.subtract(peerMask);
            EdwardsPoint dh = qext.multiply(privateScalar).dbl().dbl().dbl();
            byte[] dhEnc = dh.compress().toByteArray();

            MessageDigest md = MessageDigest.getInstance("SHA-512");
            if (role == ALICE) {
                field(md, myName);
                field(md, theirName);
                field(md, myMsg);
                field(md, theirMsg);
            } else {
                field(md, theirName);
                field(md, myName);
                field(md, theirMsg);
                field(md, myMsg);
            }
            field(md, dhEnc);
            field(md, passwordHash);
            return md.digest();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("SPAKE2 处理消息失败", e);
        }
    }

    // ---------------- 内部算法 ----------------

    /** mask = h(password) * P，按 BoringSSL 的 password scalar hack 补齐低 3 位（可被 8 整除）。 */
    private EdwardsPoint maskPoint(EdwardsPoint base, byte[] pHash) {
        Scalar w = Scalar.fromBytesModOrderWide(pHash);
        if (!passwordScalarHack) return base.multiply(w);
        BigInteger s = new BigInteger(1, reverse(w.toByteArray()));
        BigInteger order = L;
        if (s.testBit(0)) s = s.add(order);
        order = order.shiftLeft(1);
        if (s.testBit(1)) s = s.add(order);
        order = order.shiftLeft(1);
        if (s.testBit(2)) s = s.add(order);
        return mulRaw(base, s);
    }

    /** 任意非负 BigInteger 的 Edwards 点标量乘（仅用于 256 位掩码标量；配对频率极低）。 */
    private static EdwardsPoint mulRaw(EdwardsPoint base, BigInteger k) {
        EdwardsPoint acc = EdwardsPoint.IDENTITY;
        EdwardsPoint add = base;
        int bits = k.bitLength();
        for (int i = 0; i < bits; i++) {
            if (k.testBit(i)) acc = acc.add(add);
            add = add.dbl();
        }
        return acc;
    }

    private static void field(MessageDigest md, byte[] data) {
        long len = data.length;
        byte[] l = new byte[8];
        for (int i = 0; i < 8; i++) l[i] = (byte) (len >>> (8 * i));
        md.update(l);
        md.update(data);
    }

    private static byte[] sha512(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static EdwardsPoint decompress(byte[] enc) {
        try {
            return new CompressedEdwardsY(enc.clone()).decompress();
        } catch (InvalidEncodingException e) {
            throw new IllegalStateException("内置点无效", e);
        }
    }

    private static byte[] reverse(byte[] in) {
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) out[i] = in[in.length - 1 - i];
        return out;
    }

    static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
