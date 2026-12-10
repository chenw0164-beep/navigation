package com.navhud.trafficpilot;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** User-driven settings; bridge controls precede secondary background details. */
public final class BackgroundSettingsActivity extends Activity {
    private TextView status;
    private TextView bridgeStatus;
    private TextView sharedStatus;
    private final Runnable updateFileStatus = new Runnable() {
        @Override public void run() {
            String current = SharedFileExport.describe();
            if (!current.contentEquals(sharedStatus.getText())) sharedStatus.setText(current);
            sharedStatus.postDelayed(this, 700L);
        }
    };

    private static final int CREATE_SHARED_FILE = 6126;
    private static final int PICK_ROUTE_FILE = 6127;

    private void chooseSharedFile() {
        try {
            Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            create.addCategory(Intent.CATEGORY_OPENABLE);
            create.setType("application/json");
            create.putExtra(Intent.EXTRA_TITLE, "Navigation-traffic.json");
            create.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(create, CREATE_SHARED_FILE);
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "当前环境未提供文件选择器，请检查卓易通共享文件支持", Toast.LENGTH_LONG).show();
        }
    }

    private void chooseRouteFile() {
        try {
            Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            open.addCategory(Intent.CATEGORY_OPENABLE);
            open.setType("application/json");
            open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(open, PICK_ROUTE_FILE);
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "当前环境未提供文件选择器，请使用“写入卓易通下载目录”自动创建", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri selected = data.getData();
        int grants = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { getContentResolver().takePersistableUriPermission(selected, grants); }
        catch (SecurityException unavailable) { /* The explicit session grant may still be usable. */ }
        if (requestCode == CREATE_SHARED_FILE) {
            SharedFileExport.start(this, selected);
            refresh();
        } else if (requestCode == PICK_ROUTE_FILE) {
            SharedFileExport.startRoute(this, selected);
            refresh();
        }
    }


    @Override public void onCreate(Bundle state) {
        setTheme(android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        SharedFileExport.initialize(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        body.setPadding(padding, padding, padding, padding);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        TextView title = new TextView(this);
        title.setText("红绿灯领航 · 鸿蒙桥接");
        title.setTextSize(22);
        body.addView(title);

        TextView sharedTitle = new TextView(this);
        sharedTitle.setText("共享文件桥接（跨运行环境）");
        sharedTitle.setTextSize(20);
        body.addView(sharedTitle);
        if (Build.VERSION.SDK_INT >= 29) {
            button(body, "写入卓易通下载目录", new View.OnClickListener() {
                @Override public void onClick(View view) { SharedFileExport.startDownload(BackgroundSettingsActivity.this); }
            });
        }
        button(body, "选择共享文件并开始", new View.OnClickListener() {
            @Override public void onClick(View view) { chooseSharedFile(); }
        });
        button(body, "选择高德路线同步文件（可选）", new View.OnClickListener() {
            @Override public void onClick(View view) { chooseRouteFile(); }
        });
        button(body, "停止共享文件输出", new View.OnClickListener() {
            @Override public void onClick(View view) { SharedFileExport.stop(); refresh(); }
        });
        sharedStatus = new TextView(this);
        sharedStatus.setTextSize(16);
        body.addView(sharedStatus, new LinearLayout.LayoutParams(-1, -2));
        TextView sharedHelp = new TextView(this);
        sharedHelp.setText("点击“写入卓易通下载目录”会自动创建 Download/Navigation/Navigation-traffic.json（灯态+路口坐标/多路口回传）与 Navigation-route.json（接收高德导航路线预判）。在鸿蒙 Navigation 中分别选择这两个文件即可启用全链路路线红绿灯预判。");
        sharedHelp.setTextSize(16);
        body.addView(sharedHelp, new LinearLayout.LayoutParams(-1, -2));

        bridgeStatus = new TextView(this);
        bridgeStatus.setTextSize(18);
        bridgeStatus.setTextIsSelectable(true);
        bridgeStatus.setHorizontallyScrolling(false);
        bridgeStatus.setPadding(0, padding, 0, padding);
        body.addView(bridgeStatus, new LinearLayout.LayoutParams(-1, -2));
        button(body, "开启或关闭鸿蒙本机桥接", new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!LoopbackExport.pairCode().isEmpty()) {
                    LoopbackExport.stop();
                } else if (!BackgroundSupport.isServiceRunning() || !LoopbackExport.start()) {
                    Toast.makeText(BackgroundSettingsActivity.this, "请先启动红绿灯领航，检查本机桥接状态", Toast.LENGTH_SHORT).show();
                }
                refresh();
            }
        });
        button(body, "复制鸿蒙配对码", new View.OnClickListener() {
            @Override public void onClick(View view) {
                String code = LoopbackExport.pairCode();
                if (code.isEmpty()) {
                    Toast.makeText(BackgroundSettingsActivity.this, "请先开启鸿蒙本机桥接", Toast.LENGTH_SHORT).show();
                    return;
                }
                ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Navigation 配对码", code));
                    Toast.makeText(BackgroundSettingsActivity.this, "配对码已复制", Toast.LENGTH_SHORT).show();
                }
            }
        });
        TextView help = new TextView(this);
        help.setText("先开启本机桥接，再把配对码粘贴到鸿蒙 Navigation。此码仅供本机配对。页面可上下滑动，下面是电池和定位设置。");
        help.setTextSize(16);
        help.setPadding(0, padding, 0, padding);
        body.addView(help);
        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, padding, 0, padding);
        body.addView(status);
        button(body, "申请不受电池优化限制", new View.OnClickListener() {
            @Override public void onClick(View view) { requestBatteryExemption(); }
        });
        button(body, "打开应用权限与后台设置", new View.OnClickListener() {
            @Override public void onClick(View view) { openAppSettings(); }
        });
        TextView note = new TextView(this);
        note.setText("屏幕可以熄灭。后台运行仍受系统、厂商省电策略和定位信号影响。鸿蒙设备还需在系统设置中将“卓易通”应用启动管理设为手动管理（允许后台活动），避免息屏后整个容器被系统冻结。按钮只打开系统页面，由你确认，不会自动更改权限。若需要息屏持续定位，可在系统支持时把位置权限设为“始终允许”。");
        note.setTextSize(16);
        note.setPadding(0, padding, 0, padding);
        body.addView(note);
        button(body, "刷新实际状态", new View.OnClickListener() {
            @Override public void onClick(View view) { refresh(); }
        });
        button(body, "返回", new View.OnClickListener() {
            @Override public void onClick(View view) { finish(); }
        });
        setContentView(scroll);
    }

    private void button(LinearLayout body, String title, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title);
        button.setTextSize(18);
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setMinHeight((int) (52 * getResources().getDisplayMetrics().density));
        button.setOnClickListener(listener);
        body.addView(button, new LinearLayout.LayoutParams(-1, -2));
    }

    @Override public void onResume() { super.onResume(); refresh(); sharedStatus.post(updateFileStatus); }

    @Override public void onPause() {
        sharedStatus.removeCallbacks(updateFileStatus);
        super.onPause();
    }

    private void refresh() {
        if (status == null) return;
        String code = LoopbackExport.pairCode();
        bridgeStatus.setText(code.isEmpty() ? "鸿蒙本机桥接：未开启" : "鸿蒙本机桥接：已开启\n配对码（可长按选择）：\n" + code);
        sharedStatus.setText(SharedFileExport.describe());
        status.setText("本地桥接版本：3.1.0-v8.0\n"
                + "路线同步状态：" + LocalBridge.describeRouteSync() + "\n"
                + "电池优化豁免：" + (BackgroundSupport.batteryExempt(this) ? "已允许" : "未允许") + "\n"
                + "精确定位：" + (BackgroundSupport.fineLocationGranted(this) ? "已允许" : "未允许") + "\n"
                + "后台位置：" + (BackgroundSupport.backgroundLocationGranted(this) ? "已允许" : "未允许") + "\n"
                + "本进程前台服务：" + (BackgroundSupport.isServiceRunning() ? "运行中" : "尚未启动或已停止") + "\n"
                + "仅 CPU 唤醒锁：" + (BackgroundSupport.isPartialWakeLockHeld() ? "持有中（不保持亮屏）" : "未持有"));
        BackgroundSupport.refreshNotification(this);
    }

    private void requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23 || BackgroundSupport.batteryExempt(this)) {
            Toast.makeText(this, "当前已不受电池优化限制", Toast.LENGTH_SHORT).show(); refresh(); return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException unavailable) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (RuntimeException missing) { openAppSettings(); }
        } catch (SecurityException denied) { openAppSettings(); }
    }

    private void openAppSettings() {
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))); }
        catch (RuntimeException missing) { Toast.makeText(this, "请在系统设置中打开本应用的权限页面", Toast.LENGTH_LONG).show(); }
    }
}
