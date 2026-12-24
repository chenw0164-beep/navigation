package com.navhud.trafficpilot;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import com.xlsyn.light.LightHandler;
import com.xlsyn.light.bean.LightInfoResult;
import java.nio.charset.StandardCharsets;

/** Same-process reader & route bridge of the original SDK. No login, network client, GPS subscription or UI polling. */
public final class LocalBridge {
    public static final String ACTION = "com.example.myapplication.action.TRAFFIC_PILOT_DATA";
    public static final String RECEIVER_PACKAGE = "com.example.myapplication";
    public static final String ROUNDCAST_PACKAGE = "com.roundmap.link175";
    public static final String PERMISSION = "com.example.myapplication.permission.TRAFFIC_PILOT_BRIDGE";
    private static final Object LOCK = new Object();
    private static Context context;
    private static HandlerThread thread;
    private static Handler handler;
    private static boolean running;
    private static long generation;
    private static RouteSyncPayload pendingRoute;
    private static long appliedRouteRev = -1L;
    private static int appliedRoutePts;
    private static boolean appliedRouteOk;
    private static boolean routeSeen;

    private LocalBridge() {}

    /** Called on the original caller's successful/failed return; never changes that return value. */
    public static void onSdkInit(Boolean success, Context suppliedContext) {
        try {
            synchronized (LOCK) {
                if (suppliedContext != null) {
                    Context app = suppliedContext.getApplicationContext();
                    context = app == null ? suppliedContext : app;
                    SharedFileExport.initialize(context);
                }
                stopLocked(3);
                if (!Boolean.TRUE.equals(success) || context == null) return;
                thread = new HandlerThread("NavigationLampBridge");
                thread.start();
                handler = new Handler(thread.getLooper());
                running = true;
                final long token = ++generation;
                handler.post(new Runnable() {
                    @Override public void run() { tick(token, this); }
                });
            }
        } catch (Throwable ignored) {
            // A bridge failure must not alter the vendor initialization result or crash its UI.
            stop();
        }
    }

    /** Hooked before nativeDestroy. The lifecycle lock drains any in-flight native read first. */
    public static void stop() {
        try {
            synchronized (LOCK) { stopLocked(2); }
        } catch (Throwable ignored) {}
    }

    /** Queues the latest route-sync payload read off-thread by SharedFileExport for nativeSetRoute on the bridge thread. */
    public static void submitRouteSync(RouteSyncPayload payload) {
        if (payload == null) return;
        synchronized (LOCK) {
            routeSeen = true;
            if (pendingRoute == null || payload.rev != pendingRoute.rev
                    || payload.active != pendingRoute.active
                    || payload.updatedWallMs != pendingRoute.updatedWallMs) {
                pendingRoute = payload;
            }
        }
    }

    /** Compact numeric-only telemetry written into Navigation-traffic.json so HarmonyOS can verify route injection. */
    public static String routeSyncJson() {
        synchronized (LOCK) {
            if (!routeSeen || appliedRouteRev < 0L) return null;
            return "{\"rev\":" + appliedRouteRev + ",\"pts\":" + appliedRoutePts
                    + ",\"ok\":" + (appliedRouteOk ? 1 : 0) + '}';
        }
    }

    public static String describeRouteSync() {
        synchronized (LOCK) {
            if (!routeSeen || appliedRouteRev < 0L) return "等待高德路线";
            if (appliedRoutePts > 0 && appliedRouteOk) {
                return "已注入路线 " + appliedRoutePts + " 点 (rev " + appliedRouteRev + ")";
            }
            if (appliedRoutePts == 0 && appliedRouteOk) {
                return "无活动导航路线 (rev " + appliedRouteRev + ")";
            }
            return "路线注入未生效 (rev " + appliedRouteRev + ")";
        }
    }

    private static void stopLocked(int status) {
        running = false;
        appliedRouteRev = -1L;
        appliedRoutePts = 0;
        appliedRouteOk = false;
        LoopbackExport.sdkStopped();
        SharedFileExport.sdkStopped();
        generation++;
        Handler oldHandler = handler;
        HandlerThread oldThread = thread;
        handler = null;
        thread = null;
        if (oldHandler != null) oldHandler.removeCallbacksAndMessages(null);
        if (oldThread != null) oldThread.quitSafely();
        if (context != null) emitLocked(BridgePayload.invalid(status, 0L,
                SystemClock.elapsedRealtime(), System.currentTimeMillis()));
    }

    private static void applyPendingRouteLocked(long wall) {
        RouteSyncPayload route = pendingRoute;
        if (route == null || route.rev == appliedRouteRev) return;
        if (!route.active || route.points.length < RouteSyncPayload.MIN_POINTS) {
            appliedRouteRev = route.rev;
            appliedRoutePts = 0;
            appliedRouteOk = true;
            return;
        }
        boolean fresh = route.updatedWallMs > 0L
                && Math.abs(wall - route.updatedWallMs) <= RouteSyncPayload.MAX_ROUTE_AGE_MS;
        if (!fresh) {
            appliedRouteRev = route.rev;
            appliedRoutePts = 0;
            appliedRouteOk = false;
            return;
        }
        boolean ok = false;
        try {
            ok = LightHandler.getInstance().nativeSetRoute(route.points, route.coordType);
        } catch (Throwable ignored) {
            ok = false;
        }
        appliedRouteRev = route.rev;
        appliedRoutePts = ok ? route.points.length : 0;
        appliedRouteOk = ok;
    }

    private static void tick(long token, Runnable again) {
        synchronized (LOCK) {
            if (!running || token != generation || handler == null) return;
            try {
                long wallBefore = System.currentTimeMillis();
                applyPendingRouteLocked(wallBefore);
                LightInfoResult result = LightHandler.getInstance().nativeGetLightInfo();
                long now = SystemClock.elapsedRealtime();
                long wall = System.currentTimeMillis();
                String payload = BridgePayload.encode(result, now, wall);
                SharedFileExport.observe(SharedFilePayload.cross(result), result == null ? -1 : result.status,
                        result == null ? 0L : result.lastReqTime, now, wall);
                LoopbackExport.observe(payload, result == null ? -1 : result.status,
                        result == null ? 0 : result.lastReqTime, now);
                emitLocked(payload);
            } catch (Throwable ignored) {
                SharedFileExport.observe(null, -1, 0L, SystemClock.elapsedRealtime(), System.currentTimeMillis());
                LoopbackExport.observe(null, -1, 0, SystemClock.elapsedRealtime());
                emitLocked(BridgePayload.invalid(1, 0L,
                        SystemClock.elapsedRealtime(), System.currentTimeMillis()));
            } finally {
                if (running && token == generation && handler != null) {
                    handler.postDelayed(again, 1000L);
                }
            }
        }
    }

    private static void emitToPackage(String pkg, String payload) {
        try {
            Intent intent = new Intent(ACTION).setPackage(pkg);
            intent.putExtra("payload", payload);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            // Explicit package plus receiver permission prevents unrestricted broadcast delivery.
            // Receivers also require this same signature permission from the sender.
            context.sendBroadcast(intent, PERMISSION);
        } catch (Throwable ignored) {
            // Receiver absent, permission mismatch or stopped app: preserve original SDK behavior.
        }
    }

    private static void emitLocked(String payload) {
        if (context == null || payload == null
                || payload.getBytes(StandardCharsets.UTF_8).length > BridgePayload.MAX_PAYLOAD_BYTES) return;
        emitToPackage(RECEIVER_PACKAGE, payload);
        emitToPackage(ROUNDCAST_PACKAGE, payload);
    }
}
