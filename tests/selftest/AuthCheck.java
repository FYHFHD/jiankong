package com.jkc.remote.simple;

public class AuthCheck {
    public static void main(String[] args) throws Exception {
        SelfAdb adb = new SelfAdb(new SelfAdb.Listener() {
            @Override public void onStatus(String m) { System.out.println("[status] " + m); }
        });
        adb.connect(args[0], Integer.parseInt(args[1]), 10000);
        System.out.println("RESULT banner=" + adb.getBanner());
        adb.close();
    }
}
