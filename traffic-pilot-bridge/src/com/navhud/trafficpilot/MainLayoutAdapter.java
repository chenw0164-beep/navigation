package com.navhud.trafficpilot;

import android.app.Activity;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Reuses actual vendor menu/content/status views; no duplicate navigation logic. */
public final class MainLayoutAdapter {
    private static final String MARKER = "navhud.vendor.bottom.layout.v6";
    // Pinned 3.1.0 resource IDs with resource-name fallback.
    private static final int CONTENT = 0x7f0800b3;
    private static final int STATUS = 0x7f0801ba;
    private static final int[] MENUS = {0x7f080134, 0x7f080141, 0x7f080136, 0x7f0800b7};
    private static final String[] MENU_NAMES = {"ll_broadcast_settings", "ll_manual", "ll_check_update", "fl_user_info"};
    private static volatile float cachedNativeDensity = -1.0f;
    private MainLayoutAdapter() {}

    /**
     * Preserves native Android/container density on portrait or high-DPI phones where
     * v3.1.0's car head-unit formula (max(w, h) / 1200f) would shrink dp icons and dp fonts.
     */
    public static float resolveDisplayDensity(DisplayMetrics appDm, float carDensity) {
        try {
            if (appDm == null) return carDensity;
            float nativeDensity = cachedNativeDensity;
            if (nativeDensity <= 0.0f) {
                if (appDm.density > 0.0f) {
                    nativeDensity = appDm.density;
                } else {
                    DisplayMetrics sys = Resources.getSystem().getDisplayMetrics();
                    if (sys != null && sys.density > 0.0f) nativeDensity = sys.density;
                }
                if (nativeDensity > 0.0f) cachedNativeDensity = nativeDensity;
            }
            if (nativeDensity <= 0.0f) return carDensity;
            if (appDm.widthPixels < appDm.heightPixels || nativeDensity > carDensity) {
                return Math.max(nativeDensity, carDensity);
            }
            return carDensity;
        } catch (Throwable ignored) {
            return carDensity;
        }
    }

    private static View findView(Activity activity, int id, String name) {
        View view = activity.findViewById(id);
        if (view != null) return view;
        int resolved = activity.getResources().getIdentifier(name, "id", activity.getPackageName());
        return resolved != 0 ? activity.findViewById(resolved) : null;
    }

    public static void apply(Activity activity) {
        try {
            View fragment = findView(activity, CONTENT, "fl_content_container");
            if (!(fragment instanceof FrameLayout) || !(fragment.getParent() instanceof LinearLayout)) return;
            LinearLayout content = (LinearLayout) fragment.getParent();
            if (!(content.getParent() instanceof LinearLayout)) return;
            LinearLayout main = (LinearLayout) content.getParent();
            if (MARKER.equals(main.getTag())) return;
            if (main.getOrientation() != LinearLayout.HORIZONTAL || main.getChildCount() != 2 ||
                    !(main.getParent() instanceof FrameLayout)) return;
            FrameLayout root = (FrameLayout) main.getParent();
            View sidebar = main.getChildAt(0) == content ? main.getChildAt(1) : main.getChildAt(0);
            if (!(sidebar instanceof ViewGroup)) return;
            View[] menus = new View[MENUS.length];
            for (int i = 0; i < MENUS.length; i++) {
                menus[i] = findView(activity, MENUS[i], MENU_NAMES[i]);
                if (menus[i] == null || !(menus[i].getParent() instanceof ViewGroup) ||
                        !descendsFrom(menus[i], sidebar)) return;
            }
            // Original network/GPS/home/quit group is a separate FrameLayout child.
            // Move that exact group into the header rather than recreating its state.
            View status = findView(activity, STATUS, "sl_status_bar");
            View header = status == null ? null : childUnder(status, root);
            if (header == null || header == main || !(header instanceof LinearLayout)) return;

            Context context = activity;
            HorizontalScrollView bottom = new HorizontalScrollView(context);
            bottom.setFillViewport(true);
            bottom.setHorizontalScrollBarEnabled(true);
            bottom.setBackgroundColor(Color.rgb(245,245,245));
            bottom.setContentDescription("底部主菜单：功能设置、使用手册、检查更新、我的；窄屏可左右滑动");
            LinearLayout menuRow = new LinearLayout(context);
            menuRow.setOrientation(LinearLayout.HORIZONTAL);
            menuRow.setGravity(Gravity.CENTER_VERTICAL);
            menuRow.setMinimumWidth(dp(context, 320));
            menuRow.setPadding(dp(context,4),dp(context,2),dp(context,4),dp(context,2));
            bottom.addView(menuRow,new HorizontalScrollView.LayoutParams(-1,-2));
            HorizontalScrollView top = new HorizontalScrollView(context);
            top.setFillViewport(true);
            top.setHorizontalScrollBarEnabled(true);
            top.setContentDescription("原应用网络、GPS 和关闭控件");

            // Validation above is complete before detaching any original view.
            for (View menu : menus) ((ViewGroup) menu.getParent()).removeView(menu);
            root.removeView(header);
            main.removeView(sidebar);
            main.removeView(content);
            main.setOrientation(LinearLayout.VERTICAL);
            main.setTag(MARKER);
            main.setPadding(0,0,0,0);
            root.setFitsSystemWindows(true);
            top.addView(header,new HorizontalScrollView.LayoutParams(-1,-2));
            ((LinearLayout) header).setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            content.setPadding(dp(context,8),dp(context,4),dp(context,8),dp(context,4));
            fragment.setLayoutParams(new LinearLayout.LayoutParams(-1,-1));
            main.addView(top,new LinearLayout.LayoutParams(-1,-2));
            main.addView(content,new LinearLayout.LayoutParams(-1,0,1f));
            main.addView(bottom,new LinearLayout.LayoutParams(-1,-2));
            for (View menu : menus) {
                menu.setPadding(dp(context,4),dp(context,4),dp(context,4),dp(context,4));
                menu.setMinimumWidth(dp(context,76));
                compactMenuPresentation(menu, context);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0,-2,1f);
                params.gravity = Gravity.CENTER;
                menuRow.addView(menu,params);
            }
            main.requestLayout();
            root.requestApplyInsets();
        } catch (RuntimeException unexpectedLayout) {
            Log.w("BridgeLayout", "Vendor bottom menu could not be applied: " + unexpectedLayout.getClass().getSimpleName());
        }
    }

    private static void compactMenuPresentation(View view, Context context) {
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP,14);
            text.setSingleLine(false);
            text.setMaxLines(2);
            text.setGravity(Gravity.CENTER);
            ViewGroup.LayoutParams params=text.getLayoutParams();
            if(params instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams)params).topMargin=dp(context,3);
                ((ViewGroup.MarginLayoutParams)params).bottomMargin=0;
            }
        }
        if (view instanceof ImageView) {
            ViewGroup.LayoutParams params=view.getLayoutParams();
            if(params!=null && params.width>dp(context,24) && params.height>dp(context,24)) {
                params.width=dp(context,24); params.height=dp(context,24);view.setLayoutParams(params);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            // Keep the hierarchy and sibling order used by original b1/Y0 menu
            // selection. Only presentation sizes/padding change.
            if(view instanceof FrameLayout && view.getPaddingTop()>dp(context,4))
                view.setPadding(dp(context,4),dp(context,4),dp(context,4),dp(context,4));
            for(int i=0;i<group.getChildCount();i++)compactMenuPresentation(group.getChildAt(i),context);
        }
    }

    private static boolean descendsFrom(View view, View ancestor) {
        View current=view;
        while(current!=null) {
            if(current==ancestor)return true;
            ViewParent parent=current.getParent();
            current=parent instanceof View?(View)parent:null;
        }
        return false;
    }

    private static View childUnder(View view, ViewGroup ancestor) {
        View current=view;
        while(current!=null) {
            ViewParent parent=current.getParent();
            if(parent==ancestor)return current;
            current=parent instanceof View?(View)parent:null;
        }
        return null;
    }

    private static int dp(Context context,int value) {
        return Math.round(value*context.getResources().getDisplayMetrics().density);
    }
}
