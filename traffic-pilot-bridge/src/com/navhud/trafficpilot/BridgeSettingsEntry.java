package com.navhud.trafficpilot;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

/** Adds a user-clicked entry to the vendor's existing scrollable settings page. */
public final class BridgeSettingsEntry {
    private static final String TAG = "navhud.background.settings.entry.v5";
    private BridgeSettingsEntry() {}

    public static void attach(View root) {
        try {
            if (!(root instanceof ScrollView)) return;
            ScrollView scroll = (ScrollView) root;
            if (scroll.getChildCount() != 1) return;
            View first = scroll.getChildAt(0);
            if (!(first instanceof LinearLayout)) return;
            LinearLayout body = (LinearLayout) first;
            if (body.getOrientation() != LinearLayout.VERTICAL || body.findViewWithTag(TAG) != null) return;
            final Context context = body.getContext();
            int padding = (int) (12 * context.getResources().getDisplayMetrics().density);
            Button entry = new Button(context);
            entry.setTag(TAG);
            entry.setText("鸿蒙本机桥接 / 后台设置");
            entry.setTextSize(18);
            entry.setAllCaps(false);
            entry.setSingleLine(false);
            entry.setMinHeight((int) (52 * context.getResources().getDisplayMetrics().density));
            entry.setPadding(padding, padding, padding, padding);
            entry.setContentDescription("打开鸿蒙本机桥接和后台运行设置");
            entry.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    try {
                        Intent intent = new Intent(context, BackgroundSettingsActivity.class);
                        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        context.startActivity(intent);
                    } catch (RuntimeException unavailable) {
                        Toast.makeText(context, "无法打开本机桥接设置，请检查桥接版安装", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            body.addView(entry, 0, new LinearLayout.LayoutParams(-1, -2));
        } catch (RuntimeException unavailable) {
            // An unexpected vendor layout must keep its original settings usable.
        }
    }
}
