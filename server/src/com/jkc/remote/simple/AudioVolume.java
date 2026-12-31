package com.jkc.remote.simple;

import android.os.IBinder;

import java.lang.reflect.Method;

/**
 * 目标机音量读写（v0.4.0）：
 * 通过 ServiceManager 拿 IAudioService，反射调用 getStreamVolume/getStreamMaxVolume/setStreamVolume，
 * 用于与控制端做 STREAM_MUSIC 双向音量同步。adb shell 进程无需额外运行时权限。
 */
final class AudioVolume {
    static final int STREAM_MUSIC = 3;
    private static boolean initTried;
    private static Object service;
    private static Method getVolume;
    private static Method getMaxVolume;
    private static Method setVolume;
    private static String error = "";

    private AudioVolume() {}

    private static synchronized boolean ensureInit() {
        if (initTried) return service != null;
        initTried = true;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getDeclaredMethod("getService", String.class);
            get.setAccessible(true);
            IBinder binder = (IBinder) get.invoke(null, "audio");
            if (binder == null) throw new IllegalStateException("audio service null");
            Class<?> stub = Class.forName("android.media.IAudioService$Stub");
            service = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            Class<?> iface = Class.forName("android.media.IAudioService");
            getVolume = iface.getMethod("getStreamVolume", int.class);
            getMaxVolume = iface.getMethod("getStreamMaxVolume", int.class);
            setVolume = iface.getMethod("setStreamVolume", int.class, int.class, int.class, String.class);
            return true;
        } catch (Throwable t) {
            error = describe(t);
            log("volume service unavailable: " + error);
            service = null;
            return false;
        }
    }

    static String lastError() { return error; }

    static int getVolume() {
        if (!ensureInit()) return -1;
        try {
            Object r = getVolume.invoke(service, STREAM_MUSIC);
            return r instanceof Integer ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    static int getMaxVolume() {
        if (!ensureInit()) return -1;
        try {
            Object r = getMaxVolume.invoke(service, STREAM_MUSIC);
            return r instanceof Integer ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    static boolean setVolume(int index) {
        if (!ensureInit()) return false;
        try {
            int max = getMaxVolume();
            if (max > 0) {
                if (index < 0) index = 0;
                if (index > max) index = max;
            }
            setVolume.invoke(service, STREAM_MUSIC, index, 0, "com.android.shell");
            return true;
        } catch (Throwable t) {
            log("set volume failed: " + describe(t));
            return false;
        }
    }

    private static String describe(Throwable t) {
        if (t == null) return "null";
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + m;
    }

    private static void log(String msg) {
        System.out.println("[JKC-SIMPLE-AUDIO] " + msg);
        System.out.flush();
    }
}
