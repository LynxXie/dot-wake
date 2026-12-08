package local.dotwake;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;

public final class BridgeService extends AccessibilityService {
    private static final String TAG = "DotWakeNative";
    private static final String CHATGPT = "com.openai.chatgpt";
    private static final String LENS = "com.zui.ai.lens";
    private static final String LENOVO_ASSISTANT = "com.lenovo.menu_assistant.hd";
    private static final String LENS_ACTIVITY = LENS + ".AILensActivity";
    private static final String LENOVO_WAKE_ACTIVITY = "com.lenovo.menu_assistant.companion.CompanionActivity";
    private static final long DEBOUNCE_MS = 8_000;
    private static final long UNLOCK_TIMEOUT_MS = 15_000;
    private static final long CALL_TIMEOUT_MS = 12_000;
    private static final long POLL_MS = 125;

    private enum Stage { IDLE, WAIT_UNLOCK, OPEN_DOT, WAIT_CALL }

    private static volatile BridgeService live;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::advance;
    private SharedPreferences status;
    private KeyguardManager keyguard;
    private PowerManager power;
    private volatile Stage stage = Stage.IDLE;
    private long begunAt;
    private long latestStart;
    private long deadline;
    private int lensWindow = -1;
    private int lensBackAttempts;
    private long lastLensBack;
    private boolean relaunched;
    private boolean selectedDot;
    private String lastControlState = "";
    private String lastWindowOwner = "";
    private boolean visualPending;
    private boolean visualTabSelected;
    private long nextVisualAt;
    private ControlClient control;
    private long editorSession;

    @Override public InputMethod onCreateInputMethod() {
        return new InputMethod(this) {
            @Override public void onStartInput(EditorInfo attribute, boolean restarting) {
                editorSession++;
            }

            @Override public void onFinishInput() {
                editorSession++;
            }
        };
    }

    long editorSession() {
        return editorSession;
    }

    public static boolean isConnected() {
        return live != null;
    }

    private boolean manualRun;

    public static boolean requestTest() {
        BridgeService service = live;
        if (service == null) return false;
        service.main.post(() -> service.begin(-1, true));
        return true;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        keyguard = getSystemService(KeyguardManager.class);
        power = getSystemService(PowerManager.class);
        status = getSharedPreferences("bridge_status", MODE_PRIVATE);
        live = this;
        if (control != null) control.close();
        control = new ControlClient(this);
        Log.i(TAG, "Accessibility service connected");
        status.edit().putLong("connection_session", SystemClock.elapsedRealtime()).apply();
        setStatus("已连接无障碍");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (status == null) return;
        CharSequence packageName = event.getPackageName();
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && (LENS.contentEquals(nonNull(packageName))
                || LENOVO_ASSISTANT.contentEquals(nonNull(packageName)))) {
            String windowClass = nonNull(event.getClassName()).toString();
            if (windowClass.matches("[A-Za-z0-9_.$]{1,140}")) {
                Log.d(TAG, "Lenovo window " + packageName + "/" + windowClass);
            }
            boolean isWakeWindow = isLensClass(windowClass)
                    || (LENOVO_ASSISTANT.contentEquals(nonNull(packageName)) && LENOVO_WAKE_ACTIVITY.equals(windowClass));
            if (isWakeWindow && status.getBoolean("armed", true)) {
                begin(event.getWindowId(), false);
            }
        }
        if (stage == Stage.IDLE && type == AccessibilityEvent.TYPE_WINDOWS_CHANGED && status.getBoolean("armed", true)) {
            for (AccessibilityWindowInfo window : getWindows()) {
                if (!window.isActive() && !window.isFocused()) continue;
                CharSequence title = window.getTitle();
                if (LENS_ACTIVITY.contentEquals(nonNull(title)) || (LENS + "/" + LENS_ACTIVITY).contentEquals(nonNull(title))) {
                    AccessibilityNodeInfo root = window.getRoot();
                    if (hasPackage(root, LENS)) begin(window.getId(), false);
                }
            }
        }
        if (stage != Stage.IDLE && (
                type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && CHATGPT.contentEquals(nonNull(packageName))))) {
            schedule(0);
        }
    }

    @Override public void onInterrupt() {
        finish("系统中断了本次转接");
    }

    @Override public void onDestroy() {
        if (live == this) live = null;
        if (control != null) control.close();
        finish("无障碍已停止");
        super.onDestroy();
    }

    private void begin(int detectedWindow, boolean manual) {
        long now = SystemClock.elapsedRealtime();
        if (stage != Stage.IDLE || (!manual && latestStart != 0 && now - latestStart < DEBOUNCE_MS)) return;
        latestStart = now;
        begunAt = now;
        lensWindow = detectedWindow;
        lensBackAttempts = 0;
        lastLensBack = -1;
        relaunched = false;
        selectedDot = false;
        lastControlState = "";
        lastWindowOwner = "";
        visualPending = false;
        visualTabSelected = false;
        nextVisualAt = now;
        manualRun = manual;
        stage = Stage.WAIT_UNLOCK;
        deadline = now + UNLOCK_TIMEOUT_MS;
        status.edit().putString("status", "已收到唤醒，正在进入 Dot")
                .putLong("last_event_ms", System.currentTimeMillis())
                .remove("last_tap_ms").remove("last_call_ms").apply();
        Log.i(TAG, manual ? "manual test" : "Lenovo wake accepted");
        schedule(0);
    }

    private void schedule(long delay) {
        main.removeCallbacks(tick);
        main.postDelayed(tick, delay);
    }

    private boolean deviceReady() {
        return power != null && power.isInteractive() && keyguard != null
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    boolean localControlReady() {
        return deviceReady();
    }

    boolean navigateForController(String key) {
        if (!deviceReady()) return false;
        switch (key) {
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            default: return false;
        }
    }

    private void advance() {
        if (stage == Stage.IDLE) return;
        if (!manualRun && stage != Stage.WAIT_CALL && !status.getBoolean("armed", true)) {
            finish("自动转接已暂停");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now >= deadline) {
            if (stage == Stage.WAIT_UNLOCK) finish("等待解锁超时");
            else if (stage == Stage.WAIT_CALL) finish("已点通话，未确认接通");
            else finish("没有找到 Dot 通话按钮");
            return;
        }
        if (!deviceReady()) {
            if (stage != Stage.WAIT_UNLOCK) {
                finish("平板已锁屏，转接停止");
                return;
            }
            setStatus("请解锁平板以继续");
            schedule(POLL_MS);
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        String owner = hasPackage(root, CHATGPT) ? "ChatGPT" : hasPackage(root, LENS) ? "Lens"
                : hasPackage(root, LENOVO_ASSISTANT) ? "Lenovo" : root == null ? "unavailable" : "other";
        if (!owner.equals(lastWindowOwner)) {
            Log.d(TAG, "active window: " + owner);
            lastWindowOwner = owner;
        }
        if (stage == Stage.WAIT_UNLOCK) {
            if (lensWindow >= 0 && !hasPackage(root, LENS) && now - begunAt < 180) {
                schedule(60);
                return;
            }
            stage = Stage.OPEN_DOT;
            deadline = now + CALL_TIMEOUT_MS;
            dismissLens(root);
            if (!hasPackage(root, CHATGPT)) {
                setStatus("正在打开 ChatGPT");
                if (!openChatGpt()) return;
                schedule(POLL_MS);
                return;
            }
        }
        if (!hasPackage(root, CHATGPT)) {
            if (stage == Stage.OPEN_DOT && dismissLens(root) && !relaunched) {
                relaunched = true;
                if (!openChatGpt()) return;
            }
            schedule(POLL_MS);
            return;
        }

        Controls controls = new Controls();
        scan(root, controls, 0);
        String controlState = "controls dot=" + controls.dotCount + " call=" + controls.callCount
                + " end=" + controls.end + " minimize=" + controls.minimize + " nodes=" + controls.visited;
        if (!controlState.equals(lastControlState)) {
            lastControlState = controlState;
            Log.d(TAG, controlState);
        }
        if (controls.end && controls.minimize) {
            long elapsed = now - begunAt;
            status.edit().putLong("last_call_ms", elapsed).apply();
            Log.i(TAG, "Call screen confirmed after " + elapsed + "ms");
            finish(stage == Stage.WAIT_CALL ? "已确认进入 Dot 通话" : "Dot 通话已在进行");
            return;
        }
        if (stage == Stage.WAIT_CALL) {
            schedule(POLL_MS);
            return;
        }
        if (controls.dotCount == 1 && controls.callCount == 1 && click(controls.call, root.getWindowId())) {
            markCallTapped();
        } else if (stage == Stage.OPEN_DOT) {
            inspectDotIcons(root.getWindowId(), controls.dotCount == 1 && controls.callCount == 0 ? controls.dot : null);
        }
        schedule(POLL_MS);
    }

    private void markCallTapped() {
        long now = SystemClock.elapsedRealtime();
        long elapsed = now - begunAt;
        stage = Stage.WAIT_CALL;
        deadline = now + CALL_TIMEOUT_MS;
        status.edit().putString("status", "已点 Dot 通话，等待接通").putLong("last_tap_ms", elapsed).apply();
        Log.i(TAG, "Call clicked after " + elapsed + "ms");
    }

    private void inspectDotIcons(int windowId, AccessibilityNodeInfo dotNode) {
        long now = SystemClock.elapsedRealtime();
        if (visualPending || now < nextVisualAt) return;
        visualPending = true;
        nextVisualAt = now + 400;
        long session = begunAt;
        DotIcons.read(this, windowId, result -> {
            if (session != begunAt) return;
            visualPending = false;
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (stage != Stage.OPEN_DOT || !deviceReady() || !hasPackage(active, CHATGPT)
                    || active.getWindowId() != windowId) return;
            if (result != null) {
                if (result.call && gesture(result.x, result.y, active)) {
                    markCallTapped();
                    schedule(POLL_MS);
                } else if (!result.call && !visualTabSelected && gesture(result.x, result.y, active)) {
                    visualTabSelected = true;
                    selectedDot = true;
                    setStatus("正在进入 Dot 页面");
                }
            } else if (!selectedDot && dotNode != null && click(dotNode, windowId)) {
                selectedDot = true;
                setStatus("正在进入 Dot 页面");
            }
        });
    }

    private boolean dismissLens(AccessibilityNodeInfo root) {
        long now = SystemClock.elapsedRealtime();
        if (lensWindow < 0 || lensBackAttempts >= 2 || !deviceReady()
                || (lastLensBack >= 0 && now - lastLensBack < 275)) return false;
        // The verified companion activity and its floating panel can have different window IDs.
        boolean nativeWindow = hasPackage(root, LENS) || hasPackage(root, LENOVO_ASSISTANT);
        if (!nativeWindow) {
            for (AccessibilityWindowInfo window : getWindows()) {
                if (!window.isFocused() && !window.isActive()) continue;
                AccessibilityNodeInfo foreground = window.getRoot();
                if (hasPackage(foreground, LENS) || hasPackage(foreground, LENOVO_ASSISTANT)) {
                    nativeWindow = true;
                    break;
                }
            }
        }
        if (!nativeWindow) return false;
        lensBackAttempts++;
        lastLensBack = now;
        boolean sent = performGlobalAction(GLOBAL_ACTION_BACK);
        Log.d(TAG, "Lenovo overlay dismissal dispatched=" + sent);
        return sent;
    }

    private boolean openChatGpt() {
        if (!deviceReady()) {
            finish("平板已锁屏，转接停止");
            return false;
        }
        Intent intent = new Intent(Intent.ACTION_MAIN)
                .setComponent(new ComponentName(CHATGPT, CHATGPT + ".MainActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(intent);
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "ChatGPT launch failed: " + error.getClass().getSimpleName());
            finish("无法打开 ChatGPT");
            return false;
        }
    }

    private static final class Controls {
        AccessibilityNodeInfo dot;
        AccessibilityNodeInfo call;
        int dotCount;
        int callCount;
        boolean end;
        boolean minimize;
        int visited;
    }

    private static void scan(AccessibilityNodeInfo node, Controls controls, int depth) {
        if (!hasPackage(node, CHATGPT) || depth > 30 || ++controls.visited > 1_600) return;
        if (node.isVisibleToUser() && node.isEnabled()) {
            if (controlMatches(node, "dot", "Dot")) {
                controls.dot = node;
                controls.dotCount++;
            } else if (controlMatches(node, "通话", "Call")) {
                controls.call = node;
                controls.callCount++;
            } else if (controlMatches(node, "结束", "End", "End call")) controls.end = true;
            else if (controlMatches(node, "最小化通话", "Minimize call")) controls.minimize = true;
        }
        for (int i = 0; i < node.getChildCount() && controls.visited < 1_600; i++) {
            scan(node.getChild(i), controls, depth + 1);
        }
    }

    private static boolean controlMatches(AccessibilityNodeInfo node, String... labels) {
        CharSequence description = node.getContentDescription();
        if (description == null) return false;
        for (String label : labels) if (label.contentEquals(description)) return true;
        return false;
    }

    private boolean click(AccessibilityNodeInfo node, int expectedWindow) {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (!deviceReady() || !hasPackage(active, CHATGPT) || active.getWindowId() != expectedWindow
                || node.getWindowId() != expectedWindow || !node.refresh() || !node.isVisibleToUser() || !node.isEnabled()) {
            return false;
        }
        Rect target = new Rect();
        node.getBoundsInScreen(target);
        if (target.isEmpty()) return false;
        AccessibilityNodeInfo candidate = node;
        for (int depth = 0; depth < 4 && hasPackage(candidate, CHATGPT); depth++, candidate = candidate.getParent()) {
            Rect bounds = new Rect();
            candidate.getBoundsInScreen(bounds);
            if (bounds.width() > target.width() * 4 || bounds.height() > target.height() * 4) break;
            if (candidate.isVisibleToUser() && candidate.isEnabled() && candidate.isClickable()
                    && candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return gesture(target.centerX(), target.centerY(), active);
    }

    private boolean gesture(int x, int y, AccessibilityNodeInfo active) {
        Rect windowBounds = new Rect();
        active.getBoundsInScreen(windowBounds);
        if (!windowBounds.contains(x, y)) return false;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 40))
                .build();
        return dispatchGesture(gesture, null, null);
    }

    private static boolean hasPackage(AccessibilityNodeInfo node, String packageName) {
        return node != null && packageName.contentEquals(nonNull(node.getPackageName()));
    }

    private static boolean isLensClass(String windowClass) {
        return LENS_ACTIVITY.equals(windowClass) || "AILensActivity".equals(windowClass)
                || ".AILensActivity".equals(windowClass) || (LENS + "/" + LENS_ACTIVITY).equals(windowClass);
    }

    private static CharSequence nonNull(CharSequence value) {
        return value == null ? "" : value;
    }

    private void setStatus(String value) {
        if (status != null && !value.equals(status.getString("status", ""))) {
            status.edit().putString("status", value).apply();
        }
    }

    private void finish(String message) {
        stage = Stage.IDLE;
        main.removeCallbacks(tick);
        setStatus(message);
        Log.i(TAG, message);
    }
}
