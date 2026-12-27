package ru.miacomsoft.parorama.files;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Файловая система Android через приложение камеры (без ADB): команды
 * передаются сервером приложению, а файлы — через сервер.
 */
public class AppFileBackend implements FileBackend {

    private final Supplier<String> serverUrl;
    private final Supplier<String> deviceName;
    private final Supplier<String> token;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    public AppFileBackend(Supplier<String> serverUrl,
                          Supplier<String> deviceName,
                          Supplier<String> token) {
        this.serverUrl = serverUrl;
        this.deviceName = deviceName;
        this.token = token;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public String label() {
        return "Android (приложение)";
    }

    @Override
    public String defaultDir() {
        return "/sdcard";
    }

    // =====================================================================
    // Служебное
    // =====================================================================

    private static String require(String value, String message) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException(message);
        }
        return value;
    }

    private String base() throws IOException {
        String value = require(serverUrl == null ? null : serverUrl.get(),
                "Сервер не задан");
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private String device() throws IOException {
        return require(deviceName == null ? null : deviceName.get(),
                "Камера не подключена");
    }

    private String authToken() throws IOException {
        return require(token == null ? null : token.get(), "Нет авторизации");
    }

    private static String encodePath(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                    .replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    private static String encodeQuery(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static long commandTimeoutMs(String type) {
        if ("fs_fetch".equals(type) || "fs_put".equals(type)
                || "fs_find_apks".equals(type)) {
            return 330000L;
        }
        return 130000L;
    }

    private JSONObject sendCommand(String type, JSONObject params) throws IOException {
        String url = base() + "/api/client/devices/" + encodePath(device())
                + "/command?token=" + encodeQuery(authToken());
        JSONObject body = new JSONObject();
        body.put("type", type);
        body.put("params", params == null ? new JSONObject() : params);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(commandTimeoutMs(type)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                        StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Команда " + type + " прервана", e);
        } catch (Exception e) {
            throw new IOException("Команда " + type + ": " + e.getMessage(), e);
        }
        JSONObject root;
        try {
            root = new JSONObject(response.body());
        } catch (Exception e) {
            throw new IOException("Команда " + type + ": неверный ответ сервера");
        }
        if (response.statusCode() != 200 || !root.optBoolean("ok", false)) {
            String error = root.optString("error", "HTTP " + response.statusCode());
            throw new IOException("Команда " + type + ": " + error);
        }
        JSONObject result = root.optJSONObject("result");
        return result == null ? new JSONObject() : result;
    }

    private static List<FileEntry> parseEntries(JSONArray array) {
        List<FileEntry> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        for (int i = 0; i < array.length(); i++) {
            JSONObject o = array.optJSONObject(i);
            if (o == null) {
                continue;
            }
            out.add(new FileEntry(o.optString("name"), o.optString("path"),
                    o.optBoolean("dir"), o.optLong("size"), o.optLong("modified")));
        }
        return out;
    }

    private static String normalize(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String p = path.replace('\\', '/').trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p;
    }

    // =====================================================================
    // FileBackend
    // =====================================================================

    @Override
    public List<FileEntry> list(String dirPath) throws IOException {
        JSONObject params = new JSONObject();
        params.put("path", dirPath == null || dirPath.isEmpty() ? "/sdcard" : dirPath);
        JSONObject result = sendCommand("fs_list", params);
        return parseEntries(result.optJSONArray("entries"));
    }

    @Override
    public void delete(String path) throws IOException {
        JSONObject params = new JSONObject();
        JSONArray paths = new JSONArray();
        paths.put(path);
        params.put("paths", paths);
        JSONObject result = sendCommand("fs_delete", params);
        JSONArray failed = result.optJSONArray("failed");
        if (failed != null && failed.length() > 0) {
            throw new IOException("Не удалось удалить: " + failed);
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        JSONObject params = new JSONObject();
        params.put("path", path);
        sendCommand("fs_mkdir", params);
    }

    @Override
    public void rename(String fromPath, String toPath) throws IOException {
        JSONObject params = new JSONObject();
        params.put("from", fromPath);
        params.put("to", toPath);
        sendCommand("fs_rename", params);
    }

    @Override
    public void copyWithin(List<String> srcPaths, String dstDir, boolean move)
            throws IOException {
        JSONObject params = new JSONObject();
        JSONArray paths = new JSONArray();
        if (srcPaths != null) {
            for (String p : srcPaths) {
                paths.put(p);
            }
        }
        params.put("paths", paths);
        params.put("dst", dstDir);
        JSONObject result = sendCommand(move ? "fs_move" : "fs_copy", params);
        JSONArray failed = result.optJSONArray("failed");
        if (failed != null && failed.length() > 0) {
            throw new IOException("Не удалось скопировать: " + failed);
        }
    }

    @Override
    public String parent(String path) {
        String p = normalize(path);
        if (p.equals("/")) {
            return null;
        }
        int i = p.lastIndexOf('/');
        if (i <= 0) {
            return "/";
        }
        return p.substring(0, i);
    }

    @Override
    public String join(String dir, String name) {
        String d = normalize(dir);
        if (d.equals("/")) {
            return "/" + name;
        }
        return d + "/" + name;
    }

    @Override
    public List<FileEntry> roots() throws IOException {
        JSONObject result = sendCommand("fs_roots", null);
        JSONArray roots = result.optJSONArray("roots");
        List<FileEntry> out = new ArrayList<>();
        if (roots != null) {
            for (int i = 0; i < roots.length(); i++) {
                JSONObject o = roots.optJSONObject(i);
                if (o != null) {
                    out.add(new FileEntry(o.optString("name"), o.optString("path"),
                            true, 0, 0));
                }
            }
        }
        return out;
    }

    @Override
    public List<FileEntry> findApks() throws IOException {
        JSONObject result = sendCommand("fs_find_apks", null);
        return parseEntries(result.optJSONArray("files"));
    }

    @Override
    public void upload(List<String> localPaths, String remoteDir) throws IOException {
        if (localPaths == null || localPaths.isEmpty()) {
            return;
        }
        String server = base();
        String dev = device();
        String tok = authToken();
        File single = localPaths.size() == 1 ? new File(localPaths.get(0)) : null;
        if (single != null && single.isFile()) {
            String uploadName = "up_" + UUID.randomUUID().toString().replace("-", "") + ".bin";
            postFile(server, dev, tok, uploadName, single.toPath());
            try {
                JSONObject params = new JSONObject();
                params.put("name", uploadName);
                params.put("path", join(remoteDir, single.getName()));
                params.put("zip", false);
                sendCommand("fs_put", params);
            } finally {
                cleanupUpload(server, dev, tok, uploadName, "fs_up");
            }
            return;
        }
        File tempZip = null;
        try {
            tempZip = Files.createTempFile("huawei_up_", ".zip").toFile();
            ZipUtil.zipPaths(localPaths, tempZip);
            String uploadName = "up_" + UUID.randomUUID().toString().replace("-", "") + ".zip";
            postFile(server, dev, tok, uploadName, tempZip.toPath());
            try {
                JSONObject params = new JSONObject();
                params.put("name", uploadName);
                params.put("path", remoteDir);
                params.put("zip", true);
                sendCommand("fs_put", params);
            } finally {
                cleanupUpload(server, dev, tok, uploadName, "fs_up");
            }
        } finally {
            if (tempZip != null) {
                try {
                    Files.deleteIfExists(tempZip.toPath());
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public void download(List<String> remotePaths, String localDir) throws IOException {
        if (remotePaths == null || remotePaths.isEmpty()) {
            return;
        }
        String server = base();
        String dev = device();
        String tok = authToken();
        JSONObject params = new JSONObject();
        JSONArray arr = new JSONArray();
        for (String p : remotePaths) {
            arr.put(p);
        }
        params.put("paths", arr);
        JSONObject result = sendCommand("fs_fetch", params);
        String name = result.optString("name", "");
        boolean zip = result.optBoolean("zip", false);
        String fileName = result.optString("fileName", "");
        if (name.isEmpty()) {
            throw new IOException("Приложение не вернуло имя файла");
        }
        File dir = new File(localDir);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + localDir);
        }
        try {
            if (zip) {
                Path temp = Files.createTempFile("huawei_down_", ".zip");
                try {
                    downloadTo(server, dev, tok, name, temp);
                    ZipUtil.unzip(temp.toFile(), dir);
                } finally {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException ignored) {
                    }
                }
            } else {
                if (fileName == null || fileName.isEmpty()) {
                    fileName = "file_" + System.currentTimeMillis();
                }
                Path baseDir = dir.toPath().toAbsolutePath().normalize();
                Path target = baseDir.resolve(fileName).normalize();
                if (!target.startsWith(baseDir) || target.equals(baseDir)) {
                    throw new IOException("Некорректное имя файла: " + fileName);
                }
                downloadTo(server, dev, tok, name, target);
            }
        } finally {
            cleanupUpload(server, dev, tok, name, "fs");
        }
    }

    public JSONObject requestPermission() throws IOException {
        return sendCommand("fs_request_permission", null);
    }

    public JSONObject permissionStatus() throws IOException {
        return sendCommand("fs_permission_status", null);
    }

    // =====================================================================
    // HTTP-передача файлов через сервер
    // =====================================================================

    private void postFile(String server, String dev, String tok, String name, Path file)
            throws IOException {
        String url = server + "/api/client/devices/" + encodePath(dev)
                + "/fs/upload?token=" + encodeQuery(tok)
                + "&name=" + encodeQuery(name);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(330))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofFile(file))
                .build();
        try {
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IOException("Загрузка на сервер: HTTP "
                        + response.statusCode() + " " + response.body());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Загрузка на сервер прервана", e);
        }
    }

    private void downloadTo(String server, String dev, String tok,
                            String name, Path target) throws IOException {
        String url = server + "/api/client/devices/" + encodePath(dev)
                + "/fs/download?token=" + encodeQuery(tok)
                + "&name=" + encodeQuery(name);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(330)).GET().build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Скачивание прервано", e);
        }
        if (response.statusCode() != 200) {
            String error;
            try (InputStream in = response.body()) {
                error = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                error = "";
            }
            throw new IOException("Скачивание: HTTP " + response.statusCode() + " " + error);
        }
        try (InputStream in = response.body()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void cleanupUpload(String server, String dev, String tok,
                               String name, String kind) {
        try {
            String url = server + "/api/client/devices/" + encodePath(dev)
                    + "/fs/delete?token=" + encodeQuery(tok)
                    + "&name=" + encodeQuery(name)
                    + "&kind=" + encodeQuery(kind);
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
        }
    }
}
