package com.jkc.remote.simple;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

public class FullCheck {
    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String remotePath = args[2];
        File local = new File(args[3]);
        SelfAdb adb = new SelfAdb(new SelfAdb.Listener() {
            @Override public void onStatus(String m) { System.out.println("[status] " + m); }
        });
        adb.connect(host, port, 10000);
        System.out.println("banner=" + adb.getBanner());
        System.out.println("shell1=" + show(adb.shell("echo JKC_AUTH_OK", 5000)));
        adb.push(local, remotePath, 10000);
        System.out.println("pushed=" + local.length());
        System.out.println("probe=" + show(adb.shell("echo JKC_PROBE; cat " + remotePath + " | wc -c", 5000)));
        SelfAdb.Stream stream = adb.shellStream("server-log", 5000);
        BufferedReader br = new BufferedReader(new InputStreamReader(stream.getInputStream(), "UTF-8"));
        System.out.println("stream1=" + br.readLine());
        System.out.println("stream2=" + br.readLine());
        System.out.println("cat=" + show(adb.shell("cat /data/local/tmp/jkc_remote.log", 5000)));
        stream.close();
        adb.close();
        System.out.println("FULL_OK");
    }
    private static String show(String s) {
        return s == null ? "null" : s.replace("\r", "\\r").replace("\n", "\\n");
    }
}
