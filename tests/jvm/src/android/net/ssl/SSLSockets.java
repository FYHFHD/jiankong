package android.net.ssl;

import java.io.IOException;
import javax.net.ssl.SSLSocket;

/** JVM 测试桩：仅用于本机模拟 Android 10+ 的公开 API；不进 APK。 */
public final class SSLSockets {
    public static byte[] exportKeyingMaterial(SSLSocket socket, String label, byte[] context, int length) throws IOException {
        return org.conscrypt.Conscrypt.exportKeyingMaterial(socket, label, context, length);
    }
}
