package com.navhud.trafficpilot;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import java.lang.ref.WeakReference;

/** Observes the existing vendor foreground service; never starts a second service or lock. */
public final class BackgroundSupport {
    private static WeakReference<Service> currentService = new WeakReference<Service>(null);
    private static WeakReference<PowerManager.WakeLock> vendorLock = new WeakReference<PowerManager.WakeLock>(null);
    private static boolean serviceRunning;
    private static final String CHANNEL = "keep_alive_channel";
    private static final int NOTIFICATION_ID = 1001;

    private BackgroundSupport() {}

    public static synchronized void onServiceStarted(Service service) {
        try {
            currentService = new WeakReference<Service>(service);
            serviceRunning = true;
            SharedFileExport.serviceStarted(service);
            refreshNotification(service);
        } catch (Throwable ignored) { /* Original foreground notification is the fallback. */ }
    }

    public static synchronized void onWakeLockAcquired(Service service, PowerManager.WakeLock lock) {
        currentService = new WeakReference<Service>(service);
        vendorLock = new WeakReference<PowerManager.WakeLock>(lock);
    }

    public static synchronized void onServiceDestroyed(Service service) {
        if (currentService.get() == service) {
            LoopbackExport.stop();
            SharedFileExport.serviceStopped();
            serviceRunning = false;
            currentService.clear();
            vendorLock.clear();
        }
    }

    public static synchronized boolean isServiceRunning() {
        return serviceRunning && currentService.get() != null;
    }

    public static synchronized boolean isPartialWakeLockHeld() {
        try {
            PowerManager.WakeLock lock = vendorLock.get();
            return isServiceRunning() && lock != null && lock.isHeld();
        } catch (Throwable ignored) { return false; }
    }

    public static boolean batteryExempt(Context context) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return power != null && power.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable ignored) { return false; }
    }

    public static boolean fineLocationGranted(Context context) {
        return Build.VERSION.SDK_INT < 23 || context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean backgroundLocationGranted(Context context) {
        return Build.VERSION.SDK_INT < 29 ? fineLocationGranted(context)
                : context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static void refreshNotification(Context context) {
        try {
            if (!isServiceRunning()) return;
            Intent settings = new Intent(context, BackgroundSettingsActivity.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent openSettings = PendingIntent.getActivity(context, 3091, settings, flags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
            Notification notification = builder.setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("红绿灯领航运行中")
                    .setContentText(batteryExempt(context) ? "后台服务运行中 · 已允许不受电池优化限制"
                            : "后台服务运行中 · 点击检查电池与定位设置")
                    .setContentIntent(openSettings).setOngoing(true).setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_SERVICE).setPriority(Notification.PRIORITY_LOW)
                    .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_preferences,
                            "后台设置", openSettings).build()).build();
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(NOTIFICATION_ID, notification);
        } catch (Throwable ignored) { /* Existing vendor notification remains if replacement is unavailable. */ }
    }
}
