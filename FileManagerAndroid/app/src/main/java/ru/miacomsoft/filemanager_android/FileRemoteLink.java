package ru.miacomsoft.filemanager_android;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import ru.miacomsoft.filemanager_android.remote.FsSupport;

/**
 * File-manager transport.
 *
 * <p>The server registers a device when the Android side opens the
 * {@code cv60-stream-v1} stream port.  This application has no camera, so it
 * sends a zero-sized handshake and keeps the socket open solely to keep the
 * device visible in ServerHuawei360.  All real work happens through the HTTP
 * command API: telemetry, command polling, FS operations and file transfer.</p>
 */
public final class FileRemoteLink {
    private static final String TAG = "FileManager-Remote";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final long RECONNECT_DELAY_MS = 2000;

    private static volatile String sStatusText = "Сервис остановлен";
    private static volatile boolean sOnline;

    private final Context context;
    private final AppSettings settings;
    private final String deviceName;

    private volatile boolean running;
    private volatile Socket videoSocket;
    private Thread videoThread;
    private Thread telemetryThread;
    private Thread commandThread;

    public FileRemoteLink(Context context, AppSettings settings) {
        this.context = context.getApplicationContext();
        this.settings = settings;
        this.deviceName = settings.deviceName;
    }

    public static String getStatusText() {
        return sStatusText;
    }

    public static boolean isOnline() {
        return sOnline;
    }

    private static void setStatus(String text, boolean online) {
        sStatusText = text == null ? "" : text;
        sOnline = online;
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        setStatus("Запуск...", false);
        videoThread = new Thread(this::videoLoop, "fm-remote-video");
        videoThread.setDaemon(true);
        videoThread.start();
        telemetryThread = new Thread(this::telemetryLoop, "fm-remote-telemetry");
        telemetryThread.setDaemon(true);
        telemetryThread.start();
        commandThread = new Thread(this::commandLoop, "fm-remote-command");
        commandThread.setDaemon(true);
        commandThread.start();
    }

    public void stop() {
        running = false;
        closeQuietly(videoSocket);
        videoSocket = null;
        Thread t = videoThread;
        if (t != null) {
            t.interrupt();
        }
        t = telemetryThread;
        if (t != null) {
            t.interrupt();
        }
        t = commandThread;
        if (t != null) {
            t.interrupt();
        }
        setStatus("Сервис остановлен", false);
    }

    // ------------------------------------------------------------------
    // Server presence socket (no camera: only handshake + keep-alive)
    // ------------------------------------------------------------------

    private void videoLoop() {
        String host = settings.serverHost == null ? "" : settings.serverHost.trim();
        if (host.isEmpty() || settings.videoPort <= 0) {
            setStatus("Укажите сервер и порт регистрации", false);
            return;
        }
        while (running) {
            Socket socket = new Socket();
            try {
                videoSocket = socket;
                setStatus("Подключение к " + host + ":" + settings.videoPort + "...", false);
                socket.connect(new InetSocketAddress(host, settings.videoPort),
                        CONNECT_TIMEOUT_MS);
                socket.setTcpNoDelay(true);
                writeHandshake(socket.getOutputStream());
                setStatus("Онлайн: " + host + ":" + settings.controlPort, true);
                InputStream input = socket.getInputStream();
                byte[] drain = new byte[256];
                while (running) {
                    int read = input.read(drain);
                    if (read < 0) {
                        break;
                    }
                }
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "Presence link lost: " + e.getMessage());
                    setStatus("Нет связи с сервером: " + shortMessage(e), false);
                }
            } finally {
                closeQuietly(socket);
                if (videoSocket == socket) {
                    videoSocket = null;
                }
            }
            if (running) {
                sleep(RECONNECT_DELAY_MS);
            }
        }
    }

    private void writeHandshake(OutputStream output) throws IOException, JSONException {
        JSONObject handshake = new JSONObject();
        handshake.put("protocol", "cv60-stream-v1");
        handshake.put("device", deviceName);
        handshake.put("token", settings.deviceToken);
        handshake.put("video", "h264");
        handshake.put("audio", "none");
        handshake.put("audioCodec", "none");
        handshake.put("width", 0);
        handshake.put("height", 0);
        handshake.put("fps", 0);
        handshake.put("timestamp", System.currentTimeMillis());
        output.write((handshake.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    // ------------------------------------------------------------------
    // Telemetry and command polling
    // ------------------------------------------------------------------

    private void telemetryLoop() {
        String base = baseCommandBase();
        if (base.isEmpty()) {
            return;
        }
        String url;
        try {
            url = joinUrl(base, "/api/v1/devices/" + encodePath(deviceName)
                    + "/telemetry");
        } catch (Exception e) {
            Log.w(TAG, "Telemetry URL error: " + e.getMessage());
            return;
        }
        while (running) {
            try {
                postJson(url, telemetryJson());
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "Telemetry POST failed: " + e.getMessage());
                }
            }
            if (running) {
                sleep(1000);
            }
        }
    }

    private JSONObject telemetryJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("protocol", "cv60-telemetry-v1");
        root.put("device", deviceName);
        root.put("timestamp", System.currentTimeMillis());
        root.put("cameraRunning", false);
        root.put("live", false);
        root.put("recording", false);
        root.put("tourActive", false);
        root.put("width", 0);
        root.put("height", 0);
        root.put("localServerPort", 0);
        root.put("fileManager", true);
        root.put("scrcpyEnabled", settings.scrcpyEnabled);
        return root;
    }

    private void commandLoop() {
        String base = baseCommandBase();
        if (base.isEmpty()) {
            return;
        }
        while (running) {
            try {
                JSONObject command = fetchCommand(base);
                if (command == null) {
                    sleep(1500);
                } else {
                    handleCommand(base, command);
                }
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "Command loop error: " + e.getMessage());
                }
                sleep(3000);
            }
        }
    }

    private JSONObject fetchCommand(String base) throws IOException, JSONException {
        String url = joinUrl(base, "/api/v1/devices/"
                + encodePath(deviceName) + "/commands/next");
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("X-CV60-Token", settings.deviceToken);
        try {
            int code = connection.getResponseCode();
            if (code == 204 || code < 200 || code >= 300) {
                return null;
            }
            String body = readFully(connection.getInputStream());
            if (body.trim().isEmpty()) {
                return null;
            }
            JSONObject root = new JSONObject(body);
            JSONObject nested = root.optJSONObject("command");
            if (nested != null) {
                return nested;
            }
            if (root.has("type") && root.has("id")) {
                return root;
            }
            return null;
        } finally {
            connection.disconnect();
        }
    }

    private void handleCommand(String base, JSONObject command) {
        String id = command.optString("id", "");
        String type = command.optString("type", "");
        JSONObject params = command.optJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }
        postStatus(base, id, "read", null);
        postStatus(base, id, "started", null);
        boolean ok = false;
        String error = null;
        JSONObject result = new JSONObject();
        try {
            result = performCommand(type, params);
            ok = true;
        } catch (Exception e) {
            error = e.getMessage();
            if (error == null || error.isEmpty()) {
                error = e.getClass().getSimpleName();
            }
            Log.w(TAG, "Command " + type + " failed: " + error);
        }
        try {
            JSONObject finished = new JSONObject();
            finished.put("ok", ok);
            if (!ok) {
                finished.put("error", error);
            }
            postStatus(base, id, "finished", finished);
            JSONObject resultBody = new JSONObject();
            resultBody.put("ok", ok);
            if (ok) {
                resultBody.put("result", result);
            } else {
                resultBody.put("error", error);
            }
            postStatus(base, id, "result", resultBody);
        } catch (JSONException e) {
            Log.w(TAG, "Command result encoding failed", e);
        }
    }

    private void postStatus(String base, String commandId, String status,
                            JSONObject extra) {
        if (commandId == null || commandId.isEmpty()) {
            return;
        }
        try {
            String url = joinUrl(base, "/api/v1/devices/"
                    + encodePath(deviceName) + "/commands/"
                    + encodePath(commandId) + "/status");
            JSONObject body = new JSONObject();
            body.put("status", status);
            body.put("timestamp", System.currentTimeMillis());
            if (extra != null) {
                Iterator<String> keys = extra.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    body.put(key, extra.get(key));
                }
            }
            postJson(url, body);
        } catch (Exception e) {
            Log.w(TAG, "Status " + status + " failed: " + e.getMessage());
        }
    }

    private JSONObject performCommand(String type, JSONObject params) throws Exception {
        String normalized = type == null ? "" : type.trim().toLowerCase(Locale.US);
        if (normalized.equals("status") || normalized.equals("ping")) {
            JSONObject result = new JSONObject();
            result.put("cameraRunning", false);
            result.put("live", false);
            result.put("recording", false);
            result.put("tourActive", false);
            result.put("serverPort", -1);
            result.put("fileManager", true);
            result.put("fileService", true);
            result.put("scrcpyEnabled", settings.scrcpyEnabled);
            return result;
        }
        if (normalized.equals("verify_password") || normalized.equals("auth")) {
            JSONObject result = new JSONObject();
            String expected = AppSettings.sha256Hex(settings.devicePassword);
            String attempt = params.optString("passwordHash",
                    params.optString("password", ""));
            result.put("match", expected.equalsIgnoreCase(attempt));
            result.put("networkControl", settings.scrcpyEnabled);
            result.put("fileManager", true);
            return result;
        }
        if (normalized.startsWith("fs_")) {
            return performFsCommand(normalized, params);
        }
        throw new IOException("Неизвестная команда: " + type);
    }

    private JSONObject performFsCommand(String type, JSONObject params) throws Exception {
        switch (type) {
            case "fs_roots":
                return FsSupport.roots(context);
            case "fs_list":
                return FsSupport.list(params.optString("path", ""));
            case "fs_delete":
                return FsSupport.delete(params.optJSONArray("paths"));
            case "fs_mkdir":
                return FsSupport.mkdir(params.optString("path", ""));
            case "fs_rename":
                return FsSupport.rename(params.optString("from", ""),
                        params.optString("to", ""));
            case "fs_copy":
                return FsSupport.copy(params.optJSONArray("paths"),
                        params.optString("dst", ""), false);
            case "fs_move":
                return FsSupport.copy(params.optJSONArray("paths"),
                        params.optString("dst", ""), true);
            case "fs_find_apks":
                return FsSupport.findApks(context);
            case "fs_request_permission":
                return FsSupport.requestPermission(context);
            case "fs_permission_status":
                return FsSupport.permissionStatus(context);
            case "fs_fetch":
                return fetchFs(params);
            case "fs_put":
                return putFs(params);
            default:
                throw new IOException("Неизвестная команда: " + type);
        }
    }

    private JSONObject fetchFs(JSONObject params) throws Exception {
        JSONArray paths = params.optJSONArray("paths");
        if (paths == null || paths.length() == 0) {
            throw new IOException("Не указаны файлы");
        }
        List<File> files = new ArrayList<>();
        for (int i = 0; i < paths.length(); i++) {
            String path = paths.optString(i, "");
            if (path.isEmpty()) {
                continue;
            }
            File file = new File(path);
            if (!file.exists()) {
                throw new IOException("Не найдено: " + path);
            }
            files.add(file);
        }
        if (files.isEmpty()) {
            throw new IOException("Не указаны файлы");
        }
        String base = baseCommandBase();
        JSONObject result = new JSONObject();
        if (files.size() == 1 && files.get(0).isFile()) {
            File file = files.get(0);
            String uploadName = "fs_" + UUID.randomUUID().toString().replace("-", "") + ".bin";
            uploadFile(base, "fs", uploadName, file, 300000);
            result.put("name", uploadName);
            result.put("fileName", file.getName());
            result.put("zip", false);
            result.put("size", file.length());
            return result;
        }
        String uploadName = "fs_" + UUID.randomUUID().toString().replace("-", "") + ".zip";
        File zipFile = new File(context.getCacheDir(), uploadName);
        try {
            FsSupport.zipFiles(files, zipFile);
            uploadFile(base, "fs", uploadName, zipFile, 300000);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            zipFile.delete();
        }
        result.put("name", uploadName);
        result.put("zip", true);
        return result;
    }

    private JSONObject putFs(JSONObject params) throws Exception {
        String name = params.optString("name", "");
        String path = params.optString("path", "");
        boolean zip = params.optBoolean("zip", false);
        if (name.isEmpty() || path.isEmpty()) {
            throw new IOException("Не указаны параметры");
        }
        String base = baseCommandBase();
        if (zip) {
            File dir = new File(path);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("Не удалось создать каталог: " + path);
            }
            File temp = new File(context.getCacheDir(),
                    "fs_put_" + System.nanoTime() + ".zip");
            try {
                downloadFsFile(base, name, temp);
                FsSupport.unzip(temp, dir);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        } else {
            File target = new File(path);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            if (target.exists()) {
                JSONArray arr = new JSONArray();
                arr.put(path);
                JSONObject deleted = FsSupport.delete(arr);
                JSONArray failed = deleted.optJSONArray("failed");
                if (failed != null && failed.length() > 0) {
                    throw new IOException("Не удалось заменить: " + failed);
                }
            }
            File temp = new File(context.getCacheDir(),
                    "fs_put_" + System.nanoTime() + ".part");
            try {
                downloadFsFile(base, name, temp);
                if (!temp.renameTo(target)) {
                    FsSupport.copyFile(temp, target);
                    //noinspection ResultOfMethodCallIgnored
                    temp.delete();
                }
            } finally {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
        JSONObject result = new JSONObject();
        result.put("path", path);
        return result;
    }

    private String baseCommandBase() {
        return settings.commandBaseUrl == null ? "" : settings.commandBaseUrl.trim();
    }

    private void uploadFile(String base, String kind, String name, File file,
                            int readTimeoutMs) throws IOException {
        String url = joinUrl(base, "/api/v1/devices/" + encodePath(deviceName)
                + "/upload?kind=" + encodeQuery(kind)
                + "&name=" + encodeQuery(name));
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(readTimeoutMs);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/octet-stream");
        connection.setRequestProperty("X-CV60-Token", settings.deviceToken);
        connection.setRequestProperty("Content-Length", String.valueOf(file.length()));
        connection.setFixedLengthStreamingMode(file.length());
        try {
            try (OutputStream output = connection.getOutputStream();
                 InputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) {
                        output.write(buffer, 0, read);
                    }
                }
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("Upload HTTP " + code);
            }
        } finally {
            connection.disconnect();
        }
    }

    private void downloadFsFile(String base, String name, File target) throws IOException {
        String url = joinUrl(base, "/api/v1/devices/" + encodePath(deviceName)
                + "/fs/download?name=" + encodeQuery(name));
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(300000);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("X-CV60-Token", settings.deviceToken);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("Download HTTP " + code);
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) {
                        output.write(buffer, 0, read);
                    }
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private void postJson(String url, JSONObject body) throws IOException {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("X-CV60-Token", settings.deviceToken);
        connection.setFixedLengthStreamingMode(data.length);
        try {
            try (OutputStream output = connection.getOutputStream()) {
                output.write(data);
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String readFully(InputStream input) throws IOException {
        try (InputStream stream = input;
             java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream()) {
            byte[] chunk = new byte[8 * 1024];
            int read;
            while ((read = stream.read(chunk)) >= 0) {
                if (read > 0) {
                    buffer.write(chunk, 0, read);
                }
            }
            return buffer.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String joinUrl(String base, String path) {
        String left = base;
        while (left.endsWith("/")) {
            left = left.substring(0, left.length() - 1);
        }
        return left + path;
    }

    private static String encodePath(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name())
                    .replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    private static String encodeQuery(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
        }
    }

    private static String shortMessage(Exception e) {
        String text = e.getMessage();
        if (text == null || text.isEmpty()) {
            text = e.getClass().getSimpleName();
        }
        return text;
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
