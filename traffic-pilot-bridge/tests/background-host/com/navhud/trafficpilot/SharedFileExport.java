package com.navhud.trafficpilot;
import android.content.Context;
/** Explicit mock: existing broadcast/service suites do not test the optional file transport. */
public final class SharedFileExport {
    public static int starts, suspends;
    private SharedFileExport() {}
    public static void serviceStarted(Context context) { starts++; }
    public static void serviceStopped() { suspends++; }
    public static void initialize(Context context) {}
    public static void observe(String cross, int status, long stamp, long mono, long wall) {}
    public static void sdkStopped() {}
    public static void stop() {}
}
