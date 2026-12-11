// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

/** Controls on the Android side of the panel. */
final class PanelControls {
    private static final int INK = 0xfff1f3f5, MUTED = 0xffb2bfca, ACCENT = 0xff99e4d1,
            RED = 0xffffada8, SHEET = 0xff1a212a, TILE = 0xff27313c;

    private static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }
    private static GradientDrawable shape(Context c, int color, int radius) {
        GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(c, radius)); return g;
    }
    private static RippleDrawable press(Context c, int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x28788799), shape(c, color, radius), null);
    }
    private static TextView text(Context c, int label, int sp, int color) {
        TextView v = new TextView(c); v.setText(label); v.setTextSize(sp); v.setTextColor(color);
        v.setGravity(Gravity.CENTER); v.setIncludeFontPadding(false); return v;
    }
    private static void medium(TextView v) { v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL)); }
    private static ImageView icon(Context c, int res, int tint) {
        ImageView icon = new ImageView(c); icon.setImageResource(res); icon.setColorFilter(tint);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); return icon;
    }
    private static void pad(View v, int l, int t, int r, int b) {
        Context c=v.getContext(); v.setPadding(dp(c,l),dp(c,t),dp(c,r),dp(c,b));
    }

    interface Action { void run(int id); }
    static void menu(Activity c, View anchor, boolean navigate, Action handler) {
        View root = c.findViewById(android.R.id.content);
        Rect visible = new Rect(); root.getWindowVisibleDisplayFrame(visible);
        int margin = dp(c,12), w = Math.min(dp(c,292), visible.width()-2*margin);
        if (w <= 0 || visible.height() <= 2*margin) return;
        ScrollView sheet = new ScrollView(c); sheet.setBackground(shape(c,SHEET,24)); sheet.setClipToOutline(true);
        LinearLayout body = new LinearLayout(c); body.setOrientation(LinearLayout.VERTICAL); pad(body,12,14,12,12); sheet.addView(body);
        TextView title = text(c,R.string.quick_actions,15,INK); medium(title); title.setGravity(Gravity.START);
        pad(title,6,0,6,10); body.addView(title);
        PopupWindow window = new PopupWindow(sheet,w,-2,true);
        window.setBackgroundDrawable(shape(c,SHEET,24)); window.setElevation(dp(c,10)); window.setOutsideTouchable(true);
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        int[] ids = {R.id.guest_back,R.id.guest_home,R.id.guest_switcher,R.id.pick_ipa,R.id.panel_settings,R.id.power_off};
        int[] labels = {R.string.guest_back,R.string.guest_home,R.string.guest_switcher,R.string.pick_ipa,R.string.panel_settings,R.string.power_off};
        int[] icons = {R.drawable.action_back,R.drawable.action_home,R.drawable.action_switcher,R.drawable.action_install,R.drawable.action_settings,R.drawable.action_power};
        for (int i=0; i<ids.length; ) {
            LinearLayout row = new LinearLayout(c); row.setBaselineAligned(false);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1,-2);
            if (i>0) rowLp.topMargin = dp(c,6); body.addView(row,rowLp);
            for (int col=0; col<2; col++,i++) {
                final int id=ids[i]; boolean enabled=i>=3 || navigate;
                LinearLayout tile = new LinearLayout(c) {
                    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(info); info.setClassName(Button.class.getName());
                    }
                };
                tile.setId(id); tile.setGravity(Gravity.CENTER); tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(press(c,TILE,14)); tile.setMinimumHeight(dp(c,64)); pad(tile,4,8,4,8);
                tile.addView(icon(c,icons[i],i<3?ACCENT:i==5?RED:MUTED),dp(c,21),dp(c,21));
                TextView label=text(c,labels[i],13,i==5?RED:INK); label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                pad(label,0,4,0,0); tile.addView(label); tile.setContentDescription(c.getString(labels[i]));
                tile.setOnClickListener(v -> { window.dismiss(); handler.run(id); }); tile.setFocusable(enabled);
                tile.setEnabled(enabled); tile.setAlpha(enabled?1f:.4f);
                LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(0,-1,1); if(col!=0) cell.leftMargin=dp(c,6); row.addView(tile,cell);
            }
        }
        sheet.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.UNSPECIFIED);
        int h=Math.min(sheet.getMeasuredHeight(),visible.height()-2*margin); window.setHeight(h);
        int[] pos=new int[2]; anchor.getLocationOnScreen(pos);
        int x=Math.max(visible.left+margin,Math.min(pos[0]+anchor.getWidth()/2-w/2,visible.right-margin-w));
        int gap=dp(c,8), below=pos[1]+anchor.getHeight()+gap;
        int y=below+h<=visible.bottom-margin?below:pos[1]-gap-h;
        y=Math.max(visible.top+margin,Math.min(y,visible.bottom-margin-h));
        window.showAtLocation(root,Gravity.TOP|Gravity.LEFT,x,y);
    }

    static View powerPage(Context c, int state, Runnable action) {
        LinearLayout page=new LinearLayout(c); page.setOrientation(LinearLayout.VERTICAL); page.setGravity(Gravity.CENTER);
        page.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xff18232c,0xff10161d,0xff0e141a})); pad(page,24,24,24,24);
        ImageView badge=icon(c,R.drawable.action_power,ACCENT); badge.setBackground(shape(c,0xff253e40,28)); pad(badge,17,17,17,17);
        page.addView(badge,dp(c,66),dp(c,66));
        TextView title=text(c,state==GuestPower.OFF?R.string.guest_off:state==GuestPower.STOPPING?R.string.powering_off:R.string.power_off_failed,24,INK);
        medium(title); pad(title,0,20,0,6); page.addView(title);
        if(state==GuestPower.OFF) page.addView(text(c,R.string.power_on_hint,15,MUTED));
        if(state!=GuestPower.STOPPING) {
            Button button=new Button(c); button.setText(state==GuestPower.OFF?R.string.power_on:R.string.retry_shutdown);
            button.setAllCaps(false); button.setTextSize(16); medium(button); button.setTextColor(0xff122522);
            button.setBackground(press(c,ACCENT,28)); pad(button,32,12,32,12); button.setMinWidth(dp(c,146)); button.setMinHeight(dp(c,50));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.topMargin=dp(c,24);page.addView(button,lp); button.setOnClickListener(v->action.run());
        }
        return page;
    }

    private PanelControls() { }
}
