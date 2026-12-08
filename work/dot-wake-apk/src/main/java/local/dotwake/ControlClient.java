package local.dotwake;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BatteryManager;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class ControlClient implements AutoCloseable {
    static final String SETTINGS = "dot_control";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern APP = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+");
    private final BridgeService service;
    private final ScreenControl screen;
    private final SharedPreferences settings;
    private volatile boolean running = true;
    private volatile HttpsURLConnection connection;
    private final Thread worker;

    ControlClient(BridgeService service) {
        this.service = service;
        screen = new ScreenControl(service);
        settings = service.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
        worker = new Thread(this::run, "DotControl");
        worker.setDaemon(true);
        worker.start();
    }

    static final class Pairing {
        final URI endpoint;
        final String pin;
        final String token;
        private Pairing(URI endpoint, String pin, String token) {
            this.endpoint = endpoint;
            this.pin = pin;
            this.token = token;
        }

        static Pairing parse(String text) throws Exception {
            if (text.length() > 2048) throw new IllegalArgumentException();
            if (!text.startsWith("{") && text.matches("[A-Za-z0-9_-]+")) {
                text = new String(Base64.decode(text, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8);
            }
            JSONObject data = new JSONObject(text);
            URI endpoint = new URI(data.getString("endpoint"));
            String pin = data.getString("pin");
            String token = data.getString("token");
            if (!"https".equals(endpoint.getScheme()) || endpoint.getRawUserInfo() != null
                    || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || !"/v1/poll".equals(endpoint.getRawPath()) || endpoint.getPort() < 1024
                    || endpoint.getPort() > 65535 || !privateAddress(endpoint.getHost())
                    || !KEY.matcher(pin).matches() || !KEY.matcher(token).matches()) {
                throw new IllegalArgumentException();
            }
            return new Pairing(endpoint, pin, token);
        }

        private static boolean privateAddress(String host) {
            if (host == null || !host.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")) return false;
            String[] parts = host.split("\\.");
            int[] ip = new int[4];
            for (int i = 0; i < 4; i++) {
                ip[i] = Integer.parseInt(parts[i]);
                if (ip[i] > 255 || !parts[i].equals(Integer.toString(ip[i]))) return false;
            }
            return ip[0] == 10 || (ip[0] == 192 && ip[1] == 168)
                    || (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31);
        }

        SSLSocketFactory tls() throws Exception {
            byte[] expected = Base64.decode(pin, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (expected.length != 32) throw new CertificateException();
            X509TrustManager trust = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException();
                }
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    if (chain == null || chain.length == 0) throw new CertificateException();
                    chain[0].checkValidity();
                    try {
                        byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                        if (!MessageDigest.isEqual(expected, actual)) throw new CertificateException();
                    } catch (CertificateException failure) {
                        throw failure;
                    } catch (Exception failure) {
                        throw new CertificateException(failure);
                    }
                }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trust}, null);
            return context.getSocketFactory();
        }
    }

    private void run() {
        String pairedText = "";
        Pairing pairing = null;
        SSLSocketFactory tls = null;
        JSONObject ack = null;
        String lastCommandId = "";
        while (running) {
            String configuration = settings.getString("pairing", "");
            if (!settings.getBoolean("enabled", false) || configuration.isEmpty()) {
                status("未连接");
                pause(700);
                continue;
            }
            try {
                if (!configuration.equals(pairedText) || pairing == null) {
                    pairing = Pairing.parse(configuration);
                    tls = pairing.tls();
                    pairedText = configuration;
                    ack = null;
                    lastCommandId = "";
                    service.getMainExecutor().execute(screen::clear);
                }
                JSONObject request = new JSONObject();
                if (ack != null) request.put("ack", ack);
                JSONObject result = poll(pairing, tls, request);
                ack = null; // The server has received the previous result.
                status("已连接电脑");
                JSONObject command = result.optJSONObject("command");
                if (command == null || !isCurrent(configuration)) continue;
                String id = command.optString("id", "");
                if (!ID.matcher(id).matches() || id.equals(lastCommandId)) continue;
                lastCommandId = id;

                String selectedConfiguration = configuration;
                String action = command.optString("action", "");
                if ("screen".equals(action)) {
                    ack = prepareScreen(selectedConfiguration, id, command.optBoolean("quick"));
                    continue;
                }
                if ("swipe".equals(action) || "longpress".equals(action)) {
                    ack = performGesture(selectedConfiguration, command, id, "swipe".equals(action));
                    continue;
                }
                FutureTask<JSONObject> task = new FutureTask<>(() -> {
                    if (!isCurrent(selectedConfiguration)) return error(id, "disabled");
                    return execute(command, id);
                });
                service.getMainExecutor().execute(task);
                try {
                    ack = task.get(4, TimeUnit.SECONDS);
                } catch (Exception taskError) {
                    task.cancel(false);
                    ack = error(id, "busy");
                }
            } catch (Exception failure) {
                if (isCurrent(configuration)) status("暂时连不上电脑");
                pause(2000);
            }
        }
    }

    private boolean isCurrent(String configuration) {
        return running && settings.getBoolean("enabled", false)
                && configuration.equals(settings.getString("pairing", ""));
    }

    private JSONObject prepareScreen(String configuration, String id, boolean quick) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        service.getMainExecutor().execute(() -> {
            if (!isCurrent(configuration) || !settings.getBoolean("screen_touch", false)) {
                result.complete(error(id, "disabled"));
            } else {
                screen.capture(id, quick, image -> result.complete(isCurrent(configuration)
                        && settings.getBoolean("screen_touch", false) ? image : error(id, "disabled")));
            }
        });
        try {
            return result.get(7, TimeUnit.SECONDS);
        } catch (Exception timeout) {
            return error(id, "busy");
        }
    }

    private JSONObject performGesture(String configuration, JSONObject command, String id, boolean swipe) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        service.getMainExecutor().execute(() -> {
            if (result.isDone()) return;
            if (!isCurrent(configuration) || !settings.getBoolean("screen_touch", false)) {
                result.complete(error(id, "disabled"));
            } else if (!service.localControlReady()) {
                result.complete(error(id, "locked"));
            } else {
                try {
                    screen.gesture(command, swipe, failure -> {
                        if (failure != null) {
                            result.complete(error(id, failure));
                        } else {
                            try {
                                result.complete(new JSONObject().put("id", id).put("ok", true));
                            } catch (org.json.JSONException impossible) {
                                result.complete(error(id, "unavailable"));
                            }
                        }
                    });
                } catch (RuntimeException failed) {
                    result.complete(error(id, "unavailable"));
                }
            }
        });
        try {
            return result.get(4, TimeUnit.SECONDS);
        } catch (Exception timeout) {
            result.cancel(false);
            return error(id, "gesture_unconfirmed");
        }
    }

    private JSONObject poll(Pairing pairing, SSLSocketFactory tls, JSONObject request) throws Exception {
        HttpsURLConnection peer = (HttpsURLConnection) pairing.endpoint.toURL().openConnection(java.net.Proxy.NO_PROXY);
        connection = peer;
        try {
            peer.setSSLSocketFactory(tls);
            peer.setInstanceFollowRedirects(false);
            peer.setConnectTimeout(4500);
            peer.setReadTimeout(27000);
            peer.setRequestMethod("POST");
            peer.setDoOutput(true);
            peer.setRequestProperty("Authorization", "Bearer " + pairing.token);
            peer.setRequestProperty("Content-Type", "application/json");
            byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
            peer.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = peer.getOutputStream()) { output.write(body); }
            if (peer.getResponseCode() != 200) throw new IOException();
            try (InputStream input = peer.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[1024];
                int count;
                while ((count = input.read(chunk)) != -1) {
                    if (buffer.size() + count > 12288) throw new IOException();
                    buffer.write(chunk, 0, count);
                }
                return new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection = null;
            peer.disconnect();
        }
    }

    private JSONObject execute(JSONObject command, String id) throws Exception {
        JSONObject result = new JSONObject().put("id", id).put("ok", true);
        switch (command.optString("action", "")) {
            case "battery":
                BatteryManager manager = service.getSystemService(BatteryManager.class);
                if (manager == null) return error(id, "unavailable");
                int percent = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (percent < 0 || percent > 100) return error(id, "unavailable");
                return result.put("battery", percent);
            case "status":
                Intent battery = service.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (battery == null) return error(id, "unavailable");
                int state = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level < 0 || scale < 1) return error(id, "unavailable");
                return result.put("battery", Math.min(100, Math.round(100f * level / scale)))
                        .put("charging", state == BatteryManager.BATTERY_STATUS_CHARGING || state == BatteryManager.BATTERY_STATUS_FULL);
            case "apps":
                if (!settings.getBoolean("share_apps", false)) return error(id, "disabled");
                return result.put("apps", apps());
            case "open":
                if (!service.localControlReady()) return error(id, "locked");
                Intent launch = launchIntent(command.optString("app", ""));
                if (launch == null) return error(id, "not_found");
                try {
                    service.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return result;
                } catch (RuntimeException failure) {
                    return error(id, "unavailable");
                }
            case "navigate":
                if (!settings.getBoolean("navigation", false)) return error(id, "disabled");
                if (!service.localControlReady()) return error(id, "locked");
                return service.navigateForController(command.optString("key", "")) ? result : error(id, "unavailable");
            case "tap":
                if (!settings.getBoolean("screen_touch", false)) return error(id, "disabled");
                if (!service.localControlReady()) return error(id, "locked");
                return screen.tap(command.optString("screen_id", ""), command.optInt("x", -1), command.optInt("y", -1))
                        ? result : error(id, "unavailable");
            case "input":
                if (!settings.getBoolean("screen_touch", false) || !settings.getBoolean("text_input", false)) {
                    return error(id, "disabled");
                }
                if (!service.localControlReady()) return error(id, "locked");
                String text = command.optString("text", "");
                if (text.isEmpty() || text.getBytes(StandardCharsets.UTF_8).length > 4096) {
                    return error(id, "invalid_command");
                }
                String inputError = screen.input(command.optString("screen_id", ""), text);
                return inputError == null ? result : error(id, inputError);
            default:
                return error(id, "invalid_command");
        }
    }

    private Intent launchIntent(String app) {
        switch (app) {
            case "chatgpt": app = "com.openai.chatgpt"; break;
            case "deepseek": app = "com.deepseek.chat"; break;
            case "settings": return new Intent(Settings.ACTION_SETTINGS).setPackage("com.android.settings");
            case "bluetooth": return new Intent(Settings.ACTION_BLUETOOTH_SETTINGS).setPackage("com.android.settings");
            default: break;
        }
        if (app.length() > 180 || !APP.matcher(app).matches()) return null;
        return service.getPackageManager().getLaunchIntentForPackage(app);
    }

    private JSONArray apps() throws Exception {
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager manager = service.getPackageManager();
        Map<String, String> labels = new TreeMap<>(Comparator.naturalOrder());
        for (ResolveInfo info : manager.queryIntentActivities(main, 0)) {
            ActivityInfo activity = info.activityInfo;
            if (activity == null || !APP.matcher(activity.packageName).matches() || activity.packageName.length() > 180) continue;
            String label = info.loadLabel(manager).toString().replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
            if (label.length() > 90) label = label.substring(0, 90);
            labels.putIfAbsent(activity.packageName, label.isEmpty() ? activity.packageName : label);
        }
        JSONArray output = new JSONArray();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            if (output.length() >= 120) break;
            output.put(new JSONObject().put("package", entry.getKey()).put("label", entry.getValue()));
        }
        return output;
    }

    static JSONObject error(String id, String code) {
        try { return new JSONObject().put("id", id).put("ok", false).put("error", code); }
        catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private void status(String value) {
        if (running && !value.equals(settings.getString("status", ""))) settings.edit().putString("status", value).apply();
    }

    private void pause(long milliseconds) {
        try { Thread.sleep(milliseconds); } catch (InterruptedException ignored) { }
    }

    @Override public void close() {
        running = false;
        HttpsURLConnection peer = connection;
        if (peer != null) peer.disconnect();
        worker.interrupt();
    }
}
