package local.dotwake;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int FOREGROUND = 0xffeef0f8;
    private static final int MUTED = 0xffadb5ca;
    private static final int ACCENT = 0xffc6d1ff;
    private SharedPreferences state;
    private TextView status;
    private TextView detail;
    private Switch routing;
    private Button test;
    private final SharedPreferences.OnSharedPreferenceChangeListener stateListener =
            (preferences, key) -> runOnUiThread(this::refresh);

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        state = getSharedPreferences("bridge_status", MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        LinearLayout center = new LinearLayout(this);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(center, new ScrollView.LayoutParams(-1, -2));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int width = Math.min(dp(580), getResources().getDisplayMetrics().widthPixels - dp(40));
        center.addView(panel, new LinearLayout.LayoutParams(width, -2));

        TextView title = text("Dot 语音唤醒", 30, FOREGROUND);
        title.setTypeface(null, Typeface.BOLD);
        add(panel, title, 0);
        add(panel, text("说「嘿，小天」，解锁后进入你的 Dot 通话。", 16, MUTED), 9);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setBackground(shape(0xff1a2031, 16));
        add(panel, card, 22);
        status = text("", 19, FOREGROUND);
        status.setTypeface(null, Typeface.BOLD);
        add(card, status, 0);
        detail = text("", 14, MUTED);
        add(card, detail, 8);

        routing = new Switch(this);
        routing.setText("自动转接 Dot 通话");
        routing.setTextColor(FOREGROUND);
        routing.setTextSize(16);
        routing.setMinimumHeight(dp(48));
        routing.setChecked(state.getBoolean("armed", true));
        routing.setOnCheckedChangeListener((view, enabled) -> state.edit().putBoolean("armed", enabled).apply());
        add(card, routing, 10);

        Button accessibility = button("打开无障碍设置", true);
        accessibility.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        add(panel, accessibility, 20);

        test = button("测试打开 Dot 通话", false);
        test.setOnClickListener(view -> {
            if (!BridgeService.requestTest()) {
                detail.setText("请在无障碍设置启用服务后再测试。");
            }
        });
        add(panel, test, 8);

        Button control = button("Dot 控制平板设置", false);
        control.setOnClickListener(view -> startActivity(new Intent(this, ControlSettingsActivity.class)));
        add(panel, control, 18);
        add(panel, text("唤醒使用联想已有的「嘿，小天」。局域网控制可以单独配对，关闭 USB 调试仍可使用。", 14, MUTED), 14);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        state.registerOnSharedPreferenceChangeListener(stateListener);
        refresh();
    }

    @Override
    protected void onPause() {
        state.unregisterOnSharedPreferenceChangeListener(stateListener);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && status != null) refresh();
    }

    private void refresh() {
        boolean enabled = BridgeService.isConnected() || serviceEnabled();
        boolean armed = state.getBoolean("armed", true);
        test.setEnabled(enabled);
        test.setAlpha(enabled ? 1f : 0.55f);
        status.setText(!enabled ? "无障碍服务未启用" : armed ? "正在等待唤醒" : "自动转接已暂停");
        if (!enabled) {
            detail.setText("在已下载的服务中选择「Dot 语音唤醒」。");
            return;
        }
        String lastStatus = state.getString("status", "就绪");
        long tapMs = state.getLong("last_tap_ms", -1);
        long callMs = state.getLong("last_call_ms", -1);
        if (tapMs >= 0) lastStatus += "\n点到通话 " + seconds(tapMs) + " 秒";
        if (callMs >= 0) lastStatus += "\n显示通话界面 " + seconds(callMs) + " 秒";
        detail.setText(lastStatus);
    }

    private String seconds(long ms) {
        return String.format(Locale.ROOT, "%.1f", ms / 1000d);
    }

    private boolean serviceEnabled() {
        AccessibilityManager manager = getSystemService(AccessibilityManager.class);
        ComponentName expected = new ComponentName(this, BridgeService.class);
        for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            android.content.pm.ServiceInfo service = info.getResolveInfo().serviceInfo;
            if (expected.equals(new ComponentName(service.packageName, service.name))) return true;
        }
        return false;
    }

    private void add(LinearLayout parent, View view, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2);
        params.topMargin = dp(marginTop);
        parent.addView(view, params);
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(16);
        button.setTextColor(primary ? 0xff16234b : ACCENT);
        button.setAllCaps(false);
        button.setMinimumHeight(dp(54));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x326578c4), shape(primary ? ACCENT : 0xff242d43, 12), null));
        return button;
    }

    private TextView text(String label, int size, int color) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private GradientDrawable shape(int fill, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
