package local.dotwake;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.HardwareBuffer;
import android.os.Build;

import java.util.function.Consumer;

/** Last resort for an official ChatGPT window whose Compose nodes are unavailable. */
final class DotIcons {
    private static final int WIDTH = 3840;
    private static final int HEIGHT = 2560;
    private static final int DOT_X = 1890;
    private static final int DOT_Y = 2415;
    private static final int PHONE_X = 2600;
    private static final int PHONE_Y = 154;
    private static final int GLYPH_SIZE = 60;
    private static final byte[] PHONE = hex(
            "00000000007000800700cc00c018008c01c01800c800800d00980100330760fe00cc18800103703000fe01000f0000000000");
    private static final byte[] ACTIVE_DOT = hex(
            "0000003000c03f00fe0ff0ff81ff1ffcffc37f381eb6e3e03ffcffc7ff7ffcffc3ff3ff8ff81ff0ff07f00fc03001c000000");
    private static final byte[] INACTIVE_DOT = hex(
            "0000003000c01f00860f20808103100c00418033e60d6316200400c600600c0082003008c0810104f06100f803000c000000");

    static final class Result {
        final int x;
        final int y;
        final boolean call;

        private Result(int left, int top, boolean call) {
            this.x = left + GLYPH_SIZE / 2;
            this.y = top + GLYPH_SIZE / 2;
            this.call = call;
        }
    }

    private DotIcons() {}

    /** Caller verifies that this window ID belongs to the official app and is unlocked. */
    static void read(AccessibilityService service, int windowId, Consumer<Result> callback) {
        if (Build.VERSION.SDK_INT < 34 || windowId < 0) {
            callback.accept(null);
            return;
        }
        try {
            service.takeScreenshotOfWindow(windowId, service.getMainExecutor(),
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                            callback.accept(matchScreenshot(screenshot));
                        }

                        @Override public void onFailure(int errorCode) {
                            callback.accept(null);
                        }
                    });
        } catch (RuntimeException failure) {
            callback.accept(null);
        }
    }

    private static Result matchScreenshot(AccessibilityService.ScreenshotResult screenshot) {
        Bitmap hardware = null;
        Bitmap pixels = null;
        try (HardwareBuffer buffer = screenshot.getHardwareBuffer()) {
            if (buffer.getWidth() != WIDTH || buffer.getHeight() != HEIGHT) return null;
            hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
            if (hardware == null) return null;
            pixels = hardware.copy(Bitmap.Config.ARGB_8888, false);
            if (pixels == null) return null;
            // Read only the two fixed glyph areas. The screenshot never leaves memory.
            if (matches(pixels, DOT_X, DOT_Y, ACTIVE_DOT) && matches(pixels, PHONE_X, PHONE_Y, PHONE)) {
                return new Result(PHONE_X, PHONE_Y, true);
            }
            if (matches(pixels, DOT_X, DOT_Y, INACTIVE_DOT)) return new Result(DOT_X, DOT_Y, false);
            return null;
        } catch (RuntimeException failure) {
            return null;
        } finally {
            if (pixels != null) pixels.recycle();
            if (hardware != null) hardware.recycle();
        }
    }

    private static boolean matches(Bitmap bitmap, int left, int top, byte[] mask) {
        int index = 0;
        int differences = 0;
        for (int y = 1; y < GLYPH_SIZE; y += 3) {
            for (int x = 1; x < GLYPH_SIZE; x += 3) {
                int pixel = bitmap.getPixel(left + x, top + y);
                boolean isWhite = Color.red(pixel) >= 185 && Color.green(pixel) >= 185 && Color.blue(pixel) >= 185;
                boolean expected = ((mask[index >>> 3] >>> (index & 7)) & 1) != 0;
                if (isWhite != expected && ++differences > 8) return false;
                index++;
            }
        }
        return true;
    }

    private static byte[] hex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
