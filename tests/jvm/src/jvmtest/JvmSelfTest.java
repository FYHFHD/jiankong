package jvmtest;

import com.jkc.remote.simple.*;

import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import javax.net.ssl.*;
import org.conscrypt.Conscrypt;

public class JvmSelfTest {
    static final String TMP = new File(System.getProperty("java.io.tmpdir"), "jkc-jvmtest").getAbsolutePath();
    static final int A_CNXN = 0x4e584e43, A_AUTH = 0x48545541, A_STLS = 0x534c5453;
    static final int VERSION = 0x01000001;
    static int passed = 0, failed = 0;

    static void check(boolean ok, String name) {
        if (ok) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static void checkEq(Object a, Object b, String name) {
        check(a == null ? b == null : a.equals(b), name + (a == null || a.equals(b) ? "" : " got=" + a + " want=" + b));
    }

    public static void main(String[] args) throws Exception {
        new File(TMP).mkdirs();
        Security.insertProviderAt(Conscrypt.newProvider(), 1);
        testCrypto();
        testViewportFit();
        testPairAndTlsAdb();
        testWrongCode();
        testPlainAdb();
        testPlainPersistentKey();
        System.out.println("SUMMARY passed=" + passed + " failed=" + failed);
        if (failed != 0) System.exit(1);
    }

    // ---------- crypto primitives ----------
    static void testCrypto() throws Exception {
        // RFC 5869 Test Case 1
        byte[] ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = hex("000102030405060708090a0b0c");
        byte[] info = hex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = AdbCrypto.hkdfSha256(ikm, salt, info, 32);
        checkEq(hexStr(okm), "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", "HKDF-SHA256 RFC5869 TC1");

        // AES-GCM roundtrip + tamper
        byte[] key = new byte[16]; for (int i = 0; i < 16; i++) key[i] = (byte) (i * 7 + 3);
        byte[] pt = new byte[8192]; new SecureRandom().nextBytes(pt);
        byte[] ct = AdbCrypto.aesGcm(key, 0L, pt, true);
        byte[] back = AdbCrypto.aesGcm(key, 0L, ct, false);
        check(Arrays.equals(pt, back) && ct.length == pt.length + 16, "AES-128-GCM roundtrip 8192B");
        byte[] bad = ct.clone(); bad[bad.length - 1] ^= 1;
        boolean threw = false; try { AdbCrypto.aesGcm(key, 0L, bad, false); } catch (IOException e) { threw = true; }
        check(threw, "AES-128-GCM tamper rejected");

        // Key persistence + certificate
        File f = new File(TMP + "/key-" + System.nanoTime() + ".bin");
        AdbCrypto.KeyMaterial km = AdbCrypto.loadOrCreateTlsKey(f);
        check(f.exists() && f.length() > 1000 && f.length() < 3000, "TLS key persisted (" + f.length() + "B)");
        X509Certificate cert = km.certificate;
        cert.checkValidity();
        cert.verify(km.publicKey);
        checkEq(cert.getSigAlgName(), "SHA256withRSA", "self-signed cert alg");
        checkEq(certRsaPub(cert).getModulus(), km.publicKey.getModulus(), "cert public key matches");
        checkEq(cert.getSubjectX500Principal().getName(), cert.getIssuerX500Principal().getName(), "cert self-issued CN=" + cert.getSubjectX500Principal().getName());
        AdbCrypto.KeyMaterial km2 = AdbCrypto.loadOrCreateTlsKey(f);
        checkEq(km2.publicKey.getModulus(), km.publicKey.getModulus(), "second load reuses same key");
        String authLine = new String(km.authPayload, StandardCharsets.US_ASCII);
        checkEq(authLine.length(), 718, "auth payload 700 b64 + space + jiankong@android + NUL");
        check(authLine.endsWith(" jiankong@android\u0000"), "auth payload has standard user@host adb key comment before NUL");
        byte[] probe = "01234567890123456789".getBytes(StandardCharsets.US_ASCII);
        byte[] manualSig = AdbCrypto.signToken(km.privateKey, probe);
        check(manualSig.length == 256 && adbdVerifies(km.authPayload, probe, manualSig),
                "AUTH_SIGNATURE matches adbd (AOSP android_pubkey_decode + RSA_verify(raw 20B token as SHA1 digest))");
        java.security.Signature doubleHashVerifier = java.security.Signature.getInstance("SHA1withRSA");
        doubleHashVerifier.initVerify(km.publicKey); doubleHashVerifier.update(probe);
        check(!doubleHashVerifier.verify(manualSig), "signature is NOT double-hashed SHA1(token) (v0.3.5 bug fixed)");
        byte[] wrongToken = probe.clone(); wrongToken[0] ^= 1;
        check(!adbdVerifies(km.authPayload, wrongToken, manualSig), "adbd-style verification rejects a different token");
        check(AdbCrypto.verifyKeyPair(km), "key pair self-check passes");
        checkEq(AdbCrypto.keyFingerprint(km).length(), 47, "key fingerprint formatted like Android dialog (16 bytes MD5)");
        checkEq(AdbCrypto.keyFingerprint(km), AdbCrypto.keyFingerprint(km2), "key fingerprint stable across reloads");
        String pair = new String(km.pairPayload, StandardCharsets.US_ASCII);
        check(pair.endsWith(" jiankong@android\0") && pair.length() == 718, "pair payload name suffix len=" + pair.length());
        byte[] raw = java.util.Base64.getDecoder().decode(pair.substring(0, pair.indexOf(' ')));
        checkEq(raw.length, 524, "Android RSAPublicKey encoded 524B");
        f.delete();
    }

    static void testViewportFit() {
        int[] a = ViewportFit.fit(1080, 2400, 1080, 2336);
        check(Arrays.equals(a, new int[]{1080, 2336}), "fit portrait 1080x2336 in 1080x2400 => 1080x2336");
        int[] b = ViewportFit.fit(2400, 1080, 2336, 1080);
        check(Arrays.equals(b, new int[]{2336, 1080}), "fit landscape 2336x1080 in 2400x1080 => 2336x1080");
        int[] c = ViewportFit.fit(2340, 1080, 1920, 1080);
        check(Arrays.equals(c, new int[]{1920, 1080}), "fit 1920x1080 in 2340x1080 keeps 16:9, no stretch");
        int[] d = ViewportFit.fit(1080, 2400, 64, 64);
        check(Arrays.equals(d, new int[]{1080, 1080}), "fit square upscales to 1080x1080 centered");
        double ratio = 886.0 / 498.0;
        int[] e = ViewportFit.fit(1080, 2340, 1920, 1080);
        check(Math.abs(((double) e[0] / e[1]) - (16.0 / 9.0)) < 0.005, "rotation transient preserves aspect " + e[0] + "x" + e[1]);
        int[] z = ViewportFit.fit(1080, 2400, 0, 0);
        check(Arrays.equals(z, new int[]{1080, 2400}), "not connected fills container");
        // 全屏铺满（覆盖挖孔区、不留黑边；比例接近时等比 cover，差距大时 fitCenter）
        int[] fp = ViewportFit.fullPlace(1080, 2400, 1080, 2336);
        check(fp[0] < 0 && fp[1] == 0 && fp[2] >= 1080 && fp[3] >= 2400
                && Math.abs((double) fp[2] / fp[3] - 1080.0 / 2336.0) < 0.002,
                "fullPlace portrait covers 1080x2400 edge-to-edge incl cutout: " + Arrays.toString(fp));
        int[] fl = ViewportFit.fullPlace(2400, 1080, 2336, 1080);
        check(fl[0] == 0 && fl[1] < 0 && fl[2] >= 2400 && fl[3] >= 1080
                && Math.abs((double) fl[2] / fl[3] - 2336.0 / 1080.0) < 0.002,
                "fullPlace landscape covers 2400x1080 edge-to-edge: " + Arrays.toString(fl));
        check(Arrays.equals(ViewportFit.fullPlace(2400, 1080, 1920, 1080),
                new int[]{240, 0, 1920, 1080}), "fullPlace 16:9 stays fitCenter, no heavy crop");
        check(Arrays.equals(ViewportFit.fullPlace(2400, 1080, 1280, 720),
                new int[]{240, 0, 1920, 1080}), "fullPlace 720p fallback keeps same 16:9 rect (no jump)");
        check(Arrays.equals(ViewportFit.fullPlace(1600, 1000, 1920, 1080),
                new int[]{0, 50, 1600, 900}), "fullPlace TV 16:9 on 16:10 tablet fitCenter, no stretch");
        check(Arrays.equals(ViewportFit.fullPlace(1080, 2400, 1080, 1920),
                new int[]{0, 240, 1080, 1920}), "fullPlace 16:9 portrait stays fitCenter");
        check(Arrays.equals(ViewportFit.fullPlace(1080, 2400, 0, 0),
                new int[]{0, 0, 1080, 2400}), "fullPlace not connected fills screen");
    }

    // ---------- helpers ----------
    static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return o;
    }
    static String hexStr(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }

    static byte[] readPacket(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int ver = d.readUnsignedByte();
        int type = d.readUnsignedByte();
        int len = d.readInt();
        if (ver != 1) throw new IOException("bad ver " + ver);
        byte[] p = new byte[len];
        d.readFully(p);
        byte[] out = new byte[1 + 1 + 4 + len];
        out[0] = (byte) ver; out[1] = (byte) type; ByteBuffer.wrap(out, 2, 4).putInt(len);
        System.arraycopy(p, 0, out, 6, len);
        return out;
    }
    static void writePacket(OutputStream o, int type, byte[] payload) throws IOException {
        DataOutputStream d = new DataOutputStream(o);
        d.writeByte(1); d.writeByte(type); d.writeInt(payload.length); d.write(payload); d.flush();
    }

    static void adbSend(OutputStream o, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        byte[] hdr = new byte[24];
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(cmd); bb.putInt(arg0); bb.putInt(arg1); bb.putInt(len); bb.putInt(0); bb.putInt(cmd ^ 0xffffffff);
        o.write(hdr); if (len > 0) o.write(data); o.flush();
    }
    static final class AdbPkt { int cmd, arg0, arg1; byte[] data; }
    static AdbPkt adbRead(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] h = new byte[24]; d.readFully(h);
        ByteBuffer bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        AdbPkt p = new AdbPkt(); p.cmd = bb.getInt(); p.arg0 = bb.getInt(); p.arg1 = bb.getInt();
        int len = bb.getInt(); bb.getInt(); int magic = bb.getInt();
        if ((p.cmd ^ 0xffffffff) != magic) throw new IOException("bad adb magic");
        if (len > 0) { p.data = new byte[len]; d.readFully(p.data); }
        return p;
    }

    static SSLContext serverContext(final AdbCrypto.KeyMaterial km) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{new X509ExtendedKeyManager() {
            public String[] getClientAliases(String kt, Principal[] i) { return null; }
            public String chooseClientAlias(String[] kt, Principal[] i, Socket s) { return null; }
            public String[] getServerAliases(String kt, Principal[] i) { return new String[]{"s"}; }
            public String chooseServerAlias(String kt, Principal[] i, Socket s) { return "s"; }
            public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{km.certificate}; }
            public PrivateKey getPrivateKey(String a) { return km.privateKey; }
        }}, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, new SecureRandom());
        return ctx;
    }

    static SSLSocket acceptTls(ServerSocket ss, SSLContext ctx) throws Exception {
        Socket raw = ss.accept();
        raw.setSoTimeout(15000);
        SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(raw, null, raw.getPort(), true);
        ssl.setUseClientMode(false);
        ssl.setWantClientAuth(true);
        ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
        ssl.startHandshake();
        return ssl;
    }

    // ---------- pair + TLS ADB end-to-end ----------
    static volatile Throwable serverErr;
    static volatile String clientPeerPubMod;
    static volatile String serverPairedPayload;

    static void testPairAndTlsAdb() throws Exception {
        final File keyFile = new File(TMP + "/pairkey-" + System.nanoTime() + ".bin");
        final String code = "123456";
        final String serverCode = code;
        final AdbCrypto.KeyMaterial serverKm = AdbCrypto.loadOrCreateTlsKey(new File(TMP + "/serverkey-" + System.nanoTime() + ".bin"));
        final SSLContext sctx = serverContext(serverKm);
        final ServerSocket pss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        serverErr = null;
        Thread pairServer = new Thread(new Runnable() { public void run() {
            try {
                SSLSocket ssl = acceptTls(pss, sctx);
                byte[] exp = Conscrypt.exportKeyingMaterial(ssl, "adb-label\0", null, 64);
                byte[] password = concat(serverCode.getBytes("UTF-8"), exp);
                AdbSpake2 spake = new AdbSpake2(AdbSpake2.BOB, "adb pair server\0".getBytes("UTF-8"), "adb pair client\0".getBytes("UTF-8"));
                byte[] srvMsg = spake.generateMessage(password, null);
                InputStream in = ssl.getInputStream(); OutputStream out = ssl.getOutputStream();
                byte[] cli = readPacket(in);
                writePacket(out, 0, srvMsg);
                byte[] kmat = spake.processMessage(Arrays.copyOfRange(cli, 6, cli.length));
                byte[] aes = AdbCrypto.hkdfSha256(kmat, null, "adb pairing_auth aes-128-gcm key".getBytes("UTF-8"), 16);
                byte[] enc = readPacket(in);
                byte[] peer = AdbCrypto.aesGcm(aes, 0L, Arrays.copyOfRange(enc, 6, enc.length), false);
                if (peer.length != 8192 || peer[0] != 0) throw new IOException("bad peer info");
                int z = 1; while (z < peer.length && peer[z] != 0) z++;
                serverPairedPayload = new String(peer, 1, z - 1, StandardCharsets.US_ASCII);
                byte[] reply = new byte[8192]; reply[0] = 0;
                byte[] sp = serverKm.pairPayload; System.arraycopy(sp, 0, reply, 1, sp.length);
                writePacket(out, 1, AdbCrypto.aesGcm(aes, 0L, reply, true));
                // keep open briefly then close
                Thread.sleep(100);
                ssl.close();
            } catch (Throwable t) { serverErr = t; if (System.getenv("DEBUG") != null) t.printStackTrace(System.out); }
        }});
        pairServer.start();
        final StringBuilder statuses = new StringBuilder();
        try {
            AdbPairing.pair("127.0.0.1", pss.getLocalPort(), code, keyFile, new AdbPairing.Listener() {
                public void onStatus(String m) { statuses.append(m).append(" | "); }
            });
        } catch (Throwable te) {
            pairServer.join(3000);
            System.out.println("  CLIENT PAIR EX: " + te);
            System.out.println("  SERVER ERR: " + serverErr);
            if (serverErr != null) serverErr.printStackTrace(System.out);
            te.printStackTrace(System.out);
        }
        pairServer.join(5000);
        pss.close();
        check(serverErr == null, "mock pair server no error" + (serverErr == null ? "" : " err=" + serverErr));
        check(keyFile.exists(), "pair created persistent key file");
        check(serverPairedPayload != null && serverPairedPayload.endsWith(" jiankong@android"), "server received client pairPayload");
        AdbCrypto.KeyMaterial paired = AdbCrypto.loadTlsKey(keyFile);
        byte[] raw = java.util.Base64.getDecoder().decode(serverPairedPayload.substring(0, serverPairedPayload.indexOf(' ')));
        check(raw.length == 524 && Arrays.equals(Arrays.copyOfRange(raw, 8, 264), toFixedLE(paired.publicKey.getModulus(), 256)), "server received correct client public key");
        System.out.println("  pair statuses: " + statuses);

        // ---- mock ADB TLS server (2 connections: plaintext probe then TLS) ----
        final ServerSocket ass = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        serverErr = null; clientPeerPubMod = null;
        Thread adbServer = new Thread(new Runnable() { public void run() {
            try {
                // conn 1: plaintext CNXN -> A_STLS
                Socket c1 = ass.accept(); c1.setSoTimeout(8000);
                AdbPkt hello = adbRead(c1.getInputStream());
                if (hello.cmd != A_CNXN) throw new IOException("expected CNXN#1, got " + Integer.toHexString(hello.cmd));
                adbSend(c1.getOutputStream(), A_STLS, 0x01000000, 0, null);
                c1.close();

                // conn 2: CNXN -> A_STLS -> client A_STLS -> TLS -> CNXN
                Socket c2 = ass.accept(); c2.setSoTimeout(8000);
                AdbPkt h2 = adbRead(c2.getInputStream());
                if (h2.cmd != A_CNXN) throw new IOException("expected CNXN#2, got " + Integer.toHexString(h2.cmd));
                adbSend(c2.getOutputStream(), A_STLS, 0x01000000, 0, null);
                AdbPkt stls = adbRead(c2.getInputStream());
                if (stls.cmd != A_STLS || stls.arg0 != 0x01000000) throw new IOException("bad A_STLS reply " + Integer.toHexString(stls.cmd) + " " + Integer.toHexString(stls.arg0));
                SSLSocket ssl = (SSLSocket) sctx.getSocketFactory().createSocket(c2, null, c2.getPort(), true);
                ssl.setUseClientMode(false); ssl.setWantClientAuth(true); ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
                ssl.startHandshake();
                X509Certificate peerCert = (X509Certificate) ssl.getSession().getPeerCertificates()[0];
                clientPeerPubMod = certRsaPub(peerCert).getModulus().toString(16);
                // 与 adbd 一致：TLS 握手完成后直接回 A_CNXN（CNXN 是升级前明文发的那一个）
                adbSend(ssl.getOutputStream(), A_CNXN, VERSION, 64 * 1024, "device::mock\0".getBytes(StandardCharsets.UTF_8));
                Thread.sleep(300);
                ssl.close();
            } catch (Throwable t) { serverErr = t; }
        }});
        adbServer.start();
        final StringBuilder adbStatus = new StringBuilder();
        SelfAdb adb = new SelfAdb(new SelfAdb.Listener() { public void onStatus(String m) { adbStatus.append(m).append(" | "); } }, keyFile);
        adb.connect("127.0.0.1", ass.getLocalPort(), 8000);
        check(adb.isTls(), "SelfAdb connected via TLS 1.3");
        checkEq(adb.getBanner(), "device::mock", "TLS ADB banner");
        checkEq(clientPeerPubMod, paired.publicKey.getModulus().toString(16), "ADB TLS client cert uses paired key");
        adbServer.join(5000);
        ass.close();
        check(serverErr == null, "mock ADB TLS server no error" + (serverErr == null ? "" : " err=" + serverErr));
        System.out.println("  adb statuses: " + adbStatus);
        adb.close();
        keyFile.delete();
    }

    static void testWrongCode() throws Exception {
        final File keyFile = new File(TMP + "/badkey-" + System.nanoTime() + ".bin");
        final AdbCrypto.KeyMaterial serverKm = AdbCrypto.loadOrCreateTlsKey(new File(TMP + "/serverkey2-" + System.nanoTime() + ".bin"));
        final SSLContext sctx = serverContext(serverKm);
        final ServerSocket pss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        serverErr = null;
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                SSLSocket ssl = acceptTls(pss, sctx);
                byte[] exp = Conscrypt.exportKeyingMaterial(ssl, "adb-label\0", null, 64);
                // 服务器用正确配对码，客户端故意输入错误配对码
                byte[] password = concat("123456".getBytes("UTF-8"), exp);
                AdbSpake2 spake = new AdbSpake2(AdbSpake2.BOB, "adb pair server\0".getBytes("UTF-8"), "adb pair client\0".getBytes("UTF-8"));
                byte[] srvMsg = spake.generateMessage(password, null);
                byte[] cli = readPacket(ssl.getInputStream());
                writePacket(ssl.getOutputStream(), 0, srvMsg);
                byte[] kmat = spake.processMessage(Arrays.copyOfRange(cli, 6, cli.length));
                byte[] aes = AdbCrypto.hkdfSha256(kmat, null, "adb pairing_auth aes-128-gcm key".getBytes("UTF-8"), 16);
                readPacket(ssl.getInputStream());
                byte[] reply = new byte[8192]; reply[0] = 0;
                byte[] sp = serverKm.pairPayload; System.arraycopy(sp, 0, reply, 1, sp.length);
                writePacket(ssl.getOutputStream(), 1, AdbCrypto.aesGcm(aes, 0L, reply, true));
                Thread.sleep(100); ssl.close();
            } catch (Throwable e) { /* 客户端提前断开是预期 */ }
        }});
        t.start();
        boolean failedAsExpected = false; String err = "";
        try {
            AdbPairing.pair("127.0.0.1", pss.getLocalPort(), "000000", keyFile, null);
        } catch (IOException e) { failedAsExpected = true; err = e.getMessage(); }
        t.join(5000); pss.close();
        check(failedAsExpected && err.contains("配对码错误"), "wrong 6-digit code rejected: " + err);
        keyFile.delete();
    }

    static void testPlainAdb() throws Exception {
        final ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        serverErr = null;
        final byte[][] seen = new byte[1][];
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                Socket c = ss.accept(); c.setSoTimeout(8000);
                AdbPkt p = adbRead(c.getInputStream());
                if (p.cmd != A_CNXN) throw new IOException("cnxn");
                byte[] token = new byte[20];
                for (int i = 0; i < token.length; i++) token[i] = (byte) (i * 3 + 1);
                adbSend(c.getOutputStream(), A_AUTH, 1, 0, token);
                AdbPkt sig = adbRead(c.getInputStream());
                if (sig.cmd != A_AUTH || sig.arg0 != 2 || sig.data == null || sig.data.length != 256) throw new IOException("bad sig pkt");
                adbSend(c.getOutputStream(), A_AUTH, 1, 0, token);
                AdbPkt pub = adbRead(c.getInputStream());
                if (pub.cmd != A_AUTH || pub.arg0 != 3 || pub.data == null) throw new IOException("bad pubkey pkt");
                if (!adbdVerifies(pub.data, token, sig.data)) throw new IOException("first-connect AUTH_SIGNATURE rejected by adbd rule");
                seen[0] = pub.data;
                adbSend(c.getOutputStream(), A_CNXN, VERSION, 64 * 1024, "device::plain\0".getBytes(StandardCharsets.UTF_8));
                Thread.sleep(200); c.close();
            } catch (Throwable e) { serverErr = e; }
        }});
        t.start();
        File absent = new File(TMP + "/absent-key-" + System.nanoTime() + ".bin");
        SelfAdb adb = new SelfAdb(null, null, absent);
        adb.connect("127.0.0.1", ss.getLocalPort(), 6000);
        check(absent.exists() && absent.length() > 1000, "plain ADB 5555 creates persistent key file on first connect");
        check(!adb.isTls() && adb.getBanner().equals("device::plain"), "plain ADB 5555 first-connect path works (persisted key, AUTH_SIGNATURE then AUTH_RSAPUBLICKEY)");
        check(adb.wasAuthPrompted(), "first-connect reports target asked for authorization");
        String seenStr = seen[0] == null ? "" : new String(seen[0], StandardCharsets.US_ASCII);
        check(seenStr.endsWith(" jiankong@android\0") && seen[0].length == 718, "AUTH_RSAPUBLICKEY payload format (base64 + user@host + NUL, same as adb host)");
        t.join(5000); ss.close();
        check(serverErr == null, "mock plain ADB server no error" + (serverErr == null ? "" : " err=" + serverErr));
        adb.close();
        absent.delete();
    }

    static void testPlainPersistentKey() throws Exception {
        final File keyFile = new File(TMP + "/plain-persist-" + System.nanoTime() + ".bin");
        final AdbCrypto.KeyMaterial km0 = AdbCrypto.loadOrCreateTlsKey(keyFile);
        final ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        serverErr = null;
        final byte[][] seenSig = new byte[1][];
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                Socket c = ss.accept(); c.setSoTimeout(8000);
                AdbPkt p = adbRead(c.getInputStream());
                if (p.cmd != A_CNXN) throw new IOException("cnxn");
                byte[] token = new byte[20];
                for (int i = 0; i < token.length; i++) token[i] = (byte) (0xA0 - i * 5);
                adbSend(c.getOutputStream(), A_AUTH, 1, 0, token);
                AdbPkt sig = adbRead(c.getInputStream());
                if (sig.cmd != A_AUTH || sig.arg0 != 2 || sig.data == null || sig.data.length != 256) throw new IOException("bad sig pkt");
                seenSig[0] = sig.data;
                if (!adbdVerifies(km0.authPayload, token, sig.data)) throw new IOException("bad adb signature (adbd raw-token rule)");
                // 已授权密钥：adbd 验证签名后直接 CNXN，不再发第二个 token / 不再弹授权
                adbSend(c.getOutputStream(), A_CNXN, VERSION, 64 * 1024, "device::plain\0".getBytes(StandardCharsets.UTF_8));
                Thread.sleep(200); c.close();
            } catch (Throwable e) { serverErr = e; }
        }});
        t.start();
        SelfAdb adb = new SelfAdb(null, null, keyFile);
        adb.connect("127.0.0.1", ss.getLocalPort(), 6000);
        t.join(5000); ss.close();
        check(seenSig[0] != null && seenSig[0].length == 256, "plain ADB persistent key sends AUTH_SIGNATURE first");
        check(!adb.isTls() && adb.getBanner().equals("device::plain"), "plain ADB 5555 persistent key accepted in one signature round (no repeated auth)");
        check(!adb.wasAuthPrompted(), "persistent-key connect reports no authorization prompt");
        AdbCrypto.KeyMaterial km1 = AdbCrypto.loadTlsKey(keyFile);
        check(km1 != null && km1.publicKey.getModulus().equals(km0.publicKey.getModulus()), "plain ADB key file reused, not regenerated");
        check(serverErr == null, "mock plain persistent server no error" + (serverErr == null ? "" : " err=" + serverErr));
        adb.close();
        keyFile.delete();
    }

    /**
     * 在 JVM 里按目标机 adbd（AOSP Android 10 adbd_auth_verify）的规则验签：
     * 从 AUTH_RSAPUBLICKEY 载荷（base64 + 注释 + NUL）解出 524 字节 Android RSAPublicKey，
     * 校验 modulus_size_words / n0inv / rr / exponent，再用 n,e 做原始 RSA 公钥运算，
     * 比对 PKCS#1 v1.5 块：00 01 FF…00 || SHA1 DigestInfo || token(20B) —— token 直接作为摘要，不再哈希。
     */
    static boolean adbdVerifies(byte[] authPayload, byte[] token, byte[] signature) throws Exception {
        if (authPayload == null || token == null || signature == null || token.length != 20 || signature.length != 256) return false;
        String line = new String(authPayload, StandardCharsets.US_ASCII);
        if (line.indexOf('\0') < 0) return false;
        int sp = line.indexOf(' ');
        if (sp <= 0) return false;
        byte[] raw = java.util.Base64.getDecoder().decode(line.substring(0, sp));
        if (raw.length != 524) return false;
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int words = bb.getInt();
        long n0inv = bb.getInt() & 0xffffffffL;
        byte[] modLE = new byte[256]; bb.get(modLE);
        byte[] rrLE = new byte[256]; bb.get(rrLE);
        int e = bb.getInt();
        if (words != 64 || e != 65537) return false;
        byte[] modBE = new byte[256];
        for (int i = 0; i < 256; i++) modBE[i] = modLE[255 - i];
        BigInteger n = new BigInteger(1, modBE);
        if (n.bitLength() != 2048) return false;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        long calcN0 = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32).longValue();
        if (calcN0 != n0inv) return false;
        byte[] rrBE = new byte[256];
        for (int i = 0; i < 256; i++) rrBE[i] = rrLE[255 - i];
        if (!new BigInteger(1, rrBE).equals(BigInteger.ONE.shiftLeft(4096).mod(n))) return false;
        byte[] expected = new byte[256];
        expected[0] = 0x00; expected[1] = 0x01;
        int sep = 256 - 1 - 15 - 20;
        for (int i = 2; i < sep; i++) expected[i] = (byte) 0xff;
        expected[sep] = 0x00;
        byte[] di = new byte[]{0x30,0x21,0x30,0x09,0x06,0x05,0x2b,0x0e,0x03,0x02,0x1a,0x05,0x00,0x04,0x14};
        System.arraycopy(di, 0, expected, sep + 1, di.length);
        System.arraycopy(token, 0, expected, sep + 1 + di.length, token.length);
        byte[] dec = new BigInteger(1, signature).modPow(BigInteger.valueOf(e), n).toByteArray();
        if (dec.length > 256) return false;
        byte[] actual = new byte[256];
        System.arraycopy(dec, 0, actual, 256 - dec.length, dec.length);
        return Arrays.equals(expected, actual);
    }

    static RSAPublicKey certRsaPub(X509Certificate c) throws Exception {
        java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509", "SUN");
        X509Certificate x = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(c.getEncoded()));
        return (RSAPublicKey) x.getPublicKey();
    }
    static byte[] concat(byte[] a, byte[] b) {
        byte[] o = new byte[a.length + b.length]; System.arraycopy(a, 0, o, 0, a.length); System.arraycopy(b, 0, o, a.length, b.length); return o;
    }
    static byte[] toFixedLE(BigInteger v, int len) {
        byte[] out = new byte[len]; byte[] be = v.toByteArray();
        for (int i = 0; i < len; i++) { int idx = be.length - 1 - i; out[i] = idx >= 0 ? be[idx] : 0; }
        return out;
    }
}
