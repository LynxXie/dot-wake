package local.dotwake;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Base64;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

final class ScreenControl {
    private static final int MAX_EDGE = 1280;
    private static final int QUICK_EDGE = 896;
    private static final int MAX_BYTES = 270 * 1024;
    private static final long TAP_WINDOW_MS = 45000;
    private final BridgeService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Preview latest;

    private static final class Preview {
        final String token = UUID.randomUUID().toString().replace("-", "");
        final long timestamp = SystemClock.elapsedRealtime();
        final int window;
        final String owner;
        final int rotation;
        final int displayWidth;
        final int displayHeight;
        final int width;
        final int height;
        final long editorSession;
        final Map<Integer, Region> regions;

        Preview(int window, String owner, int rotation, int displayWidth, int displayHeight,
                int width, int height, Map<Integer, Region> regions, long editorSession) {
            this.window = window;
            this.owner = owner;
            this.rotation = rotation;
            this.displayWidth = displayWidth;
            this.displayHeight = displayHeight;
            this.width = width;
            this.height = height;
            this.regions = regions;
            this.editorSession = editorSession;
        }
    }

    ScreenControl(BridgeService service) {
        this.service = service;
    }

    void capture(String id, boolean quick, Consumer<JSONObject> complete) {
        latest = null;
        AccessibilityNodeInfo active = service.getRootInActiveWindow();
        if (!service.localControlReady() || active == null || active.getPackageName() == null) {
            complete.accept(ControlClient.error(id, "locked"));
            return;
        }
        int window = active.getWindowId();
        String owner = active.getPackageName().toString();
        Display display = defaultDisplay();
        if (display == null) {
            complete.accept(ControlClient.error(id, "unavailable"));
            return;
        }
        requestScreenshot(id, quick, window, owner, display.getRotation(), service.editorSession(), true, complete);
    }

    private void requestScreenshot(String id, boolean quick, int window, String owner, int rotation,
                                   long editorSession, boolean retry, Consumer<JSONObject> complete) {
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, service.getMainExecutor(),
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                            complete.accept(encode(id, quick, screenshot, window, owner, rotation, editorSession));
                        }

                        @Override public void onFailure(int errorCode) {
                            if (retry && errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                                main.postDelayed(() -> {
                                    if (isCurrentWindow(window, owner, rotation)) {
                                        requestScreenshot(id, quick, window, owner, rotation, editorSession, false, complete);
                                    } else {
                                        complete.accept(ControlClient.error(id, "screen_changed"));
                                    }
                                }, 400);
                                return;
                            }
                            complete.accept(ControlClient.error(id, "unavailable"));
                        }
                    });
        } catch (RuntimeException error) {
            complete.accept(ControlClient.error(id, "unavailable"));
        }
    }

    private JSONObject encode(String id, boolean quick, AccessibilityService.ScreenshotResult screenshot,
                              int window, String owner, int rotation, long editorSession) {
        Bitmap hardware = null;
        Bitmap software = null;
        Bitmap scaled = null;
        try (HardwareBuffer pixels = screenshot.getHardwareBuffer()) {
            if (!isCurrentWindow(window, owner, rotation)) return ControlClient.error(id, "unavailable");
            Map<Integer, Region> regions = new LinkedHashMap<>();
            for (AccessibilityWindowInfo visible : service.getWindows()) {
                Region region = new Region();
                visible.getRegionInScreen(region);
                regions.put(visible.getId(), region);
            }
            int width = pixels.getWidth();
            int height = pixels.getHeight();
            if (width < 1 || height < 1) return ControlClient.error(id, "unavailable");
            hardware = Bitmap.wrapHardwareBuffer(pixels, screenshot.getColorSpace());
            if (hardware == null) return ControlClient.error(id, "unavailable");
            software = hardware.copy(Bitmap.Config.ARGB_8888, false);
            if (software == null) return ControlClient.error(id, "unavailable");
            float scale = Math.min(1f, (quick ? QUICK_EDGE : MAX_EDGE) / (float) Math.max(width, height));
            scaled = Bitmap.createScaledBitmap(software, Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)), true);
            byte[] jpg;
            try (ByteArrayOutputStream stream = new ByteArrayOutputStream()) {
                int[] qualities = quick ? new int[]{62, 48, 34} : new int[]{77, 62, 48, 34};
                for (int quality : qualities) {
                    stream.reset();
                    if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, stream) && stream.size() <= MAX_BYTES) break;
                }
                if (stream.size() == 0 || stream.size() > MAX_BYTES) return ControlClient.error(id, "unavailable");
                jpg = stream.toByteArray();
            }
            latest = new Preview(window, owner, rotation, width, height, scaled.getWidth(), scaled.getHeight(),
                    regions, editorSession);
            return new JSONObject().put("id", id).put("ok", true).put("screen_id", latest.token)
                    .put("width", latest.width).put("height", latest.height)
                    .put("jpeg", Base64.encodeToString(jpg, Base64.NO_WRAP));
        } catch (Exception failed) {
            latest = null;
            return ControlClient.error(id, "unavailable");
        } finally {
            if (scaled != null && scaled != software) scaled.recycle();
            if (software != null) software.recycle();
            if (hardware != null) hardware.recycle();
        }
    }

    boolean tap(String token, int x, int y) {
        Preview preview = takePreview(token);
        if (preview == null || x < 0 || y < 0 || x >= preview.width || y >= preview.height) return false;
        Display display = defaultDisplay();
        if (display == null) return false;
        Point size = new Point();
        display.getRealSize(size);
        if (size.x != preview.displayWidth || size.y != preview.displayHeight) return false;
        int screenX = (int) ((x + 0.5) * preview.displayWidth / preview.width);
        int screenY = (int) ((y + 0.5) * preview.displayHeight / preview.height);
        Integer capturedTarget = null;
        for (Map.Entry<Integer, Region> entry : preview.regions.entrySet()) {
            if (entry.getValue().contains(screenX, screenY)) {
                capturedTarget = entry.getKey();
                break;
            }
        }
        if (capturedTarget == null || !isSameAppTarget(capturedTarget, preview.owner, screenX, screenY)) return false;
        Path point = new Path();
        point.moveTo(screenX, screenY);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(point, 0, 45)).build();
        return service.dispatchGesture(gesture, null, null);
    }

    void gesture(JSONObject command, boolean swipe, Consumer<String> complete) {
        int x = command.optInt("x", -1);
        int y = command.optInt("y", -1);
        int x2 = swipe ? command.optInt("x2", -1) : x;
        int y2 = swipe ? command.optInt("y2", -1) : y;
        int duration = command.optInt("duration_ms", -1);
        if (duration < (swipe ? 150 : 500) || duration > 1200 || (swipe && x == x2 && y == y2)) {
            complete.accept("invalid_command");
            return;
        }
        Preview preview = takePreview(command.optString("screen_id", ""));
        if (preview == null) {
            complete.accept("screen_changed");
            return;
        }
        Point start = displayPoint(preview, x, y);
        Point end = displayPoint(preview, x2, y2);
        Display display = defaultDisplay();
        Point size = new Point();
        if (display != null) display.getRealSize(size);
        if (start == null || end == null || size.x != preview.displayWidth || size.y != preview.displayHeight) {
            complete.accept("screen_changed");
            return;
        }

        Map<Integer, Region> current = new LinkedHashMap<>();
        for (AccessibilityWindowInfo visible : service.getWindows()) {
            Region region = new Region();
            visible.getRegionInScreen(region);
            if (visible.getId() == preview.window && visible.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                complete.accept("gesture_outside_window");
                return;
            }
            current.put(visible.getId(), region);
        }
        Region target = visibleRegion(preview.regions, preview.window);
        target.op(visibleRegion(current, preview.window), Region.Op.INTERSECT);
        if (!containsPath(target, start, end)) {
            complete.accept("gesture_outside_window");
            return;
        }

        Path path = new Path();
        path.moveTo(start.x, start.y);
        if (swipe) path.lineTo(end.x, end.y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
        boolean dispatched = service.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription finished) {
                complete.accept(null);
            }

            @Override public void onCancelled(GestureDescription cancelled) {
                complete.accept("gesture_cancelled");
            }
        }, main);
        if (!dispatched) complete.accept("unavailable");
    }

    private static Point displayPoint(Preview preview, int x, int y) {
        if (x < 0 || y < 0 || x >= preview.width || y >= preview.height) return null;
        return new Point((int) ((x + 0.5) * preview.displayWidth / preview.width),
                (int) ((y + 0.5) * preview.displayHeight / preview.height));
    }

    private static Region visibleRegion(Map<Integer, Region> windows, int target) {
        Region covering = new Region();
        for (Map.Entry<Integer, Region> window : windows.entrySet()) {
            if (window.getKey() == target) {
                Region visible = new Region(window.getValue());
                visible.op(covering, Region.Op.DIFFERENCE);
                return visible;
            }
            covering.op(window.getValue(), Region.Op.UNION);
        }
        return new Region();
    }

    private static boolean containsPath(Region target, Point start, Point end) {
        int dx = end.x - start.x;
        int dy = end.y - start.y;
        int steps = Math.max(Math.abs(dx), Math.abs(dy));
        if (steps == 0) return target.contains(start.x, start.y);
        for (int step = 0; step <= steps; step++) {
            if (!target.contains(start.x + Math.round(dx * (step / (float) steps)),
                    start.y + Math.round(dy * (step / (float) steps)))) return false;
        }
        return true;
    }

    String input(String token, String text) {
        if (Build.VERSION.SDK_INT < 33) return "input_unavailable";
        Preview preview = takePreview(token);
        if (preview == null || preview.editorSession != service.editorSession()) return "screen_changed";
        InputMethod input = service.getInputMethod();
        if (input == null || !input.getCurrentInputStarted()) return "no_editor";
        EditorInfo editor = input.getCurrentInputEditorInfo();
        if (editor == null || !preview.owner.equals(editor.packageName)) return "no_editor";
        int variation = editor.inputType & InputType.TYPE_MASK_VARIATION;
        if ((editor.inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT
                || variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return "protected_editor";
        InputMethod.AccessibilityInputConnection connection = input.getCurrentInputConnection();
        if (connection == null) return "no_editor";

        boolean attempted = false;
        try {
            SurroundingText before = connection.getSurroundingText(1, 1, 0);
            if (before == null || before.getText() == null) return "editor_unreadable";
            if (before.getText().length() != 0 || before.getSelectionStart() != 0
                    || before.getSelectionEnd() != 0 || before.getOffset() > 0) return "editor_not_empty";
            if (!isCurrentWindow(preview.window, preview.owner, preview.rotation)
                    || preview.editorSession != service.editorSession()) return "screen_changed";
            attempted = true;
            connection.commitText(text, 1, null);
            SurroundingText after = connection.getSurroundingText(text.length(), 1, 0);
            if (after == null || after.getText() == null || !text.contentEquals(after.getText())
                    || after.getSelectionStart() != text.length() || after.getSelectionEnd() != text.length()) {
                return "input_unconfirmed";
            }
            return null;
        } catch (RuntimeException failed) {
            return attempted ? "input_unconfirmed" : "editor_unreadable";
        }
    }

    private Preview takePreview(String token) {
        Preview preview = latest;
        latest = null;
        if (preview == null || !preview.token.equals(token)
                || SystemClock.elapsedRealtime() - preview.timestamp > TAP_WINDOW_MS
                || !isCurrentWindow(preview.window, preview.owner, preview.rotation)) return null;
        return preview;
    }

    private boolean isSameAppTarget(int expectedWindow, String owner, int x, int y) {
        Region region = new Region();
        for (AccessibilityWindowInfo visible : service.getWindows()) {
            visible.getRegionInScreen(region);
            if (!region.contains(x, y)) continue;
            if (visible.getId() != expectedWindow || visible.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                return false;
            }
            AccessibilityNodeInfo target = visible.getRoot();
            return target != null && target.getPackageName() != null && owner.contentEquals(target.getPackageName());
        }
        return false;
    }

    void clear() { latest = null; }

    private boolean isCurrentWindow(int window, String owner, int rotation) {
        if (!service.localControlReady()) return false;
        AccessibilityNodeInfo active = service.getRootInActiveWindow();
        Display display = defaultDisplay();
        return active != null && active.getWindowId() == window && active.getPackageName() != null
                && owner.contentEquals(active.getPackageName())
                && display != null && display.getRotation() == rotation;
    }

    private Display defaultDisplay() {
        WindowManager manager = service.getSystemService(WindowManager.class);
        return manager == null ? null : manager.getDefaultDisplay();
    }
}
