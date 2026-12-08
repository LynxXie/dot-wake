package local.dotwake;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public final class ControlSettingsActivity extends Activity {
    private static final int IMPORT_PAIRING = 55;
    private SharedPreferences settings;
    private EditText input;
    private TextView state;
    private TextView notice;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if ("status".equals(key)) runOnUiThread(this::showStatus);
    };

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = getSharedPreferences(ControlClient.SETTINGS, MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        LinearLayout outer = new LinearLayout(this);
        outer.setGravity(Gravity.CENTER);
        outer.setPadding(dp(20), dp(18), dp(20), dp(18));
        scroll.addView(outer, new ScrollView.LayoutParams(-1, -2));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setFocusableInTouchMode(true);
        outer.addView(panel, new LinearLayout.LayoutParams(Math.min(dp(580), getResources().getDisplayMetrics().widthPixels - dp(40)), -2));

        TextView title = new TextView(this);
        title.setText("Dot 控制平板");
        title.setTextSize(28);
        add(panel, title);
        state = new TextView(this);
        state.setTextSize(17);
        add(panel, state);
        notice = new TextView(this);
        notice.setText("配对后平板通过局域网接收这台电脑的指令。打开应用和导航需要平板已解锁。配对码请勿分享。");
        add(panel, notice);

        input = new EditText(this);
        input.setHint("粘贴电脑生成的配对码");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSingleLine(true);
        add(panel, input);

        Button save = new Button(this);
        save.setText("配对并连接");
        save.setOnClickListener(view -> savePairing(input.getText().toString().trim()));
        add(panel, save);

        Button importFile = new Button(this);
        importFile.setText("导入配对文件");
        importFile.setOnClickListener(view -> startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_PAIRING));
        add(panel, importFile);

        addToggle(panel, "允许电脑查看可启动的应用", "share_apps");
        addToggle(panel, "允许电脑执行返回、主页、最近任务", "navigation");
        addToggle(panel, "允许配对电脑查看屏幕、点按、滑动和长按", "screen_touch");
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            addToggle(panel, "允许配对电脑向当前空白输入框输入文字", "text_input");
        }

        Button disconnect = new Button(this);
        disconnect.setText("断开并清除配对");
        disconnect.setOnClickListener(view -> {
            settings.edit().remove("pairing").putBoolean("enabled", false).putString("status", "未连接").apply();
            input.setText("");
            notice.setText("已清除配对。");
            showStatus();
        });
        add(panel, disconnect);
        Button done = new Button(this);
        done.setText("返回");
        done.setOnClickListener(view -> finish());
        add(panel, done);

        setContentView(scroll);
        panel.requestFocus();
        showStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        settings.registerOnSharedPreferenceChangeListener(listener);
        showStatus();
    }

    @Override protected void onPause() {
        settings.unregisterOnSharedPreferenceChangeListener(listener);
        super.onPause();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT_PAIRING || result != RESULT_OK || data == null || data.getData() == null) return;
        try (InputStream stream = getContentResolver().openInputStream(data.getData());
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            if (stream == null) throw new IllegalArgumentException();
            byte[] chunk = new byte[512];
            int count;
            while ((count = stream.read(chunk)) != -1) {
                if (bytes.size() + count > 2048) throw new IllegalArgumentException();
                bytes.write(chunk, 0, count);
            }
            savePairing(new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim());
        } catch (Exception error) {
            notice.setText("无法读取选中的配对文件。");
        }
    }

    private void savePairing(String text) {
        try {
            ControlClient.Pairing.parse(text);
            settings.edit().putString("pairing", text).putBoolean("enabled", true).putString("status", "正在连接电脑").apply();
            input.setText("");
            notice.setText("已保存配对。离开此页面后仍可在局域网接收指令。");
        } catch (Exception invalid) {
            notice.setText("配对码格式无效，请使用电脑生成的完整 JSON。");
        }
        showStatus();
    }

    private void showStatus() {
        state.setText(settings.getBoolean("enabled", false) ? settings.getString("status", "正在连接电脑") : "未连接");
    }

    private void addToggle(LinearLayout container, String label, String key) {
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setChecked(settings.getBoolean(key, false));
        toggle.setOnCheckedChangeListener((view, checked) -> settings.edit().putBoolean(key, checked).apply());
        add(container, toggle);
    }

    private void add(LinearLayout container, android.view.View child) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(9);
        container.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
