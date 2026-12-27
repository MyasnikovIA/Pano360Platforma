package ru.miacomsoft.cv60.streaming;

import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import ru.miacomsoft.cv60.h264.H264NalUtils;
import ru.miacomsoft.cv60.sensors.JpegXmp;
import ru.miacomsoft.cv60.sensors.MetadataStore;
import ru.miacomsoft.cv60.util.NetworkUtils;

/**
 * Local HTTP server.
 *
 * <ul>
 *   <li>{@code /} - WebPano360 start page (files and panorama tours)</li>
 *   <li>{@code /api/library} - recursive photo/video metadata and tour list</li>
 *   <li>{@code /files/<path>} - saved JPEG/MP4/JSON and HTTP Range, including tour folders</li>
 *   <li>{@code PUT /files/<path>.json} - save a sidecar/project JSON from the web editor</li>
 *   <li>{@code /live.h264} - raw H.264 stream for VLC</li>
 *   <li>{@code /live.m3u} - VLC playlist</li>
 * </ul>
 */
public final class HttpH264Server implements AutoCloseable {
    private static final String TAG = "CV60-HTTP";
    private static final int START_PORT = 8080;
    private static final int PORT_TRIES = 10;
    private static final int STREAM_QUEUE_DEPTH = 60;
    private static final int MAX_JSON_BODY = 2 * 1024 * 1024;
    private static final int MAX_MEDIA_DEPTH = 8;

    private final File mediaDirectory;
    private final String canonicalMediaDirectory;
    private final AssetManager assetManager;
    private final List<StreamClient> clients = new CopyOnWriteArrayList<>();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile byte[] cachedSpsWithStartCode;
    private volatile byte[] cachedPpsWithStartCode;

    public HttpH264Server(File mediaDirectory, AssetManager assetManager) throws IOException {
        this.mediaDirectory = mediaDirectory;
        this.canonicalMediaDirectory = mediaDirectory.getCanonicalPath() + File.separator;
        this.assetManager = assetManager;
    }

    public void start() throws IOException {
        if (serverSocket != null) {
            return;
        }
        IOException lastError = null;
        for (int attempt = 0; attempt < PORT_TRIES; attempt++) {
            ServerSocket candidate = null;
            try {
                candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress(START_PORT + attempt));
                serverSocket = candidate;
                break;
            } catch (IOException e) {
                lastError = e;
                if (candidate != null) {
                    try {
                        candidate.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if (serverSocket == null) {
            throw new IOException("Не удалось занять TCP-порт для HTTP-сервера", lastError);
        }
        running = true;
        acceptThread = new Thread(this::acceptLoop, "cv60-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "HTTP server started on port " + serverSocket.getLocalPort());
    }

    public int getPort() {
        return serverSocket == null ? -1 : serverSocket.getLocalPort();
    }

    public void publishFrame(byte[] frame, boolean keyFrame) {
        if (frame == null || frame.length == 0) {
            return;
        }
        H264NalUtils.Info info = H264NalUtils.inspect(frame);
        if (info.sps != null) {
            cachedSpsWithStartCode = H264NalUtils.withStartCode(info.sps);
        }
        if (info.pps != null) {
            cachedPpsWithStartCode = H264NalUtils.withStartCode(info.pps);
        }
        boolean isKeyFrame = keyFrame || info.idr;
        byte[] sps = cachedSpsWithStartCode;
        byte[] pps = cachedPpsWithStartCode;
        for (StreamClient client : clients) {
            client.offerFrame(frame, isKeyFrame, sps, pps);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                Thread handler = new Thread(() -> handleClient(socket), "cv60-http-request");
                handler.setDaemon(true);
                handler.start();
            } catch (SocketException e) {
                if (running) {
                    Log.w(TAG, "accept() failed", e);
                }
                break;
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept() failed", e);
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        boolean streamStarted = false;
        try {
            socket.setSoTimeout(5000);
            InputStream input = socket.getInputStream();
            String requestHead = readHttpHead(input);
            if (requestHead == null) {
                return;
            }
            String[] lines = requestHead.split("\\r?\\n");
            if (lines.length == 0) {
                return;
            }
            String[] parts = lines[0].split(" ");
            if (parts.length < 2) {
                sendSimpleResponse(socket, 400, "Bad Request", "text/plain; charset=utf-8",
                        "Bad request".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            String method = parts[0];
            String target = parts[1];
            String path = target;
            int queryIndex = path.indexOf('?');
            if (queryIndex >= 0) {
                path = path.substring(0, queryIndex);
            }
            boolean head = "HEAD".equalsIgnoreCase(method);
            String host = null;
            String rangeHeader = null;
            long contentLength = -1L;
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String value = line.substring(colon + 1).trim();
                if ("host".equals(name)) {
                    host = value;
                } else if ("range".equals(name)) {
                    rangeHeader = value;
                } else if ("content-length".equals(name)) {
                    try {
                        contentLength = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendCorsPreflight(socket);
                return;
            }
            if ("PUT".equalsIgnoreCase(method)) {
                handlePut(socket, path, input, contentLength);
                return;
            }

            if ("/live.h264".equals(path) || "/live".equals(path)
                    || "/stream".equals(path)) {
                if (head) {
                    writeStreamHeaders(socket.getOutputStream());
                    return;
                }
                OutputStream output = socket.getOutputStream();
                writeStreamHeaders(output);
                socket.setSoTimeout(0);
                StreamClient client = new StreamClient(socket, output);
                clients.add(client);
                streamStarted = true;
                Log.i(TAG, "Stream client connected, clients=" + clients.size());
                return;
            }
            if ("/live.m3u".equals(path)) {
                String base = host != null ? "http://" + host
                        : "http://" + NetworkUtils.getPrimaryIpv4Address() + ":" + getPort();
                String playlist = "#EXTM3U\n"
                        + "#EXTINF:-1,Huawei CV60 Live\n"
                        + base + "/live.h264\n";
                sendSimpleResponse(socket, 200, "OK", "audio/x-mpegurl",
                        playlist.getBytes(StandardCharsets.UTF_8), head);
                return;
            }
            if ("/api/library".equals(path)) {
                byte[] body = buildLibraryJson().getBytes(StandardCharsets.UTF_8);
                sendSimpleResponse(socket, 200, "OK", "application/json; charset=utf-8",
                        body, head);
                return;
            }
            if ("/files".equals(path) || "/files/".equals(path)) {
                byte[] html = buildFileListPage().getBytes(StandardCharsets.UTF_8);
                sendSimpleResponse(socket, 200, "OK", "text/html; charset=utf-8", html, head);
                return;
            }
            if (path.startsWith("/files/")) {
                String encodedPath = path.substring("/files/".length());
                String relativePath;
                try {
                    relativePath = URLDecoder.decode(encodedPath, "UTF-8");
                } catch (Exception e) {
                    sendSimpleResponse(socket, 400, "Bad Request", "text/plain; charset=utf-8",
                            "Bad file name".getBytes(StandardCharsets.UTF_8), head);
                    return;
                }
                File file = resolveMediaFile(relativePath);
                if (file == null) {
                    sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                            "Not found".getBytes(StandardCharsets.UTF_8), head);
                    return;
                }
                if (!file.isFile()) {
                    sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                            "Not found".getBytes(StandardCharsets.UTF_8), head);
                    return;
                }
                sendFile(socket, file, head, rangeHeader);
                return;
            }
            if ("/".equals(path) || "/index.html".equals(path)
                    || "/tour.html".equals(path)) {
                serveAsset(socket, "web360/index.html", head);
                return;
            }
            if ("/viewer.html".equals(path) || "/edit.html".equals(path)
                    || "/viewer_preview.html".equals(path)) {
                serveAsset(socket, "web360" + path, head);
                return;
            }
            if (path.startsWith("/lib/")) {
                serveAsset(socket, "web360" + path, head);
                return;
            }
            if (path.startsWith("/web360/")) {
                serveAsset(socket, "web360/" + path.substring("/web360/".length()), head);
                return;
            }
            if (path.startsWith("/web/")) {
                serveAsset(socket, "web/" + path.substring("/web/".length()), head);
                return;
            }
            if (path.startsWith("/pannellum/")) {
                serveAsset(socket, "pannellum/" + path.substring("/pannellum/".length()), head);
                return;
            }
            if ("/favicon.ico".equals(path)) {
                sendSimpleResponse(socket, 204, "No Content", "image/x-icon",
                        new byte[0], head);
                return;
            }
            sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not found".getBytes(StandardCharsets.UTF_8), head);
        } catch (Exception e) {
            Log.w(TAG, "HTTP client error", e);
        } finally {
            if (!streamStarted) {
                closeQuietly(socket);
            }
        }
    }

    private String readHttpHead(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean terminated = false;
        while (true) {
            int b = input.read();
            if (b < 0) {
                break;
            }
            out.write(b);
            if (out.size() > 64 * 1024) {
                throw new IOException("HTTP headers too large");
            }
            if (b == '\n') {
                byte[] data = out.toByteArray();
                int n = data.length;
                if (n >= 2 && data[n - 2] == '\n') {
                    terminated = true;
                    break;
                }
                if (n >= 4 && data[n - 2] == '\r'
                        && data[n - 3] == '\n' && data[n - 4] == '\r') {
                    terminated = true;
                    break;
                }
            }
        }
        if (!terminated) {
            return null;
        }
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private void handlePut(Socket socket, String path, InputStream input, long contentLength)
            throws IOException, JSONException {
        if (!path.startsWith("/files/") || !path.endsWith(".json")) {
            sendSimpleResponse(socket, 405, "Method Not Allowed", "text/plain; charset=utf-8",
                    "Only JSON sidecars under /files/ can be updated".getBytes(
                            StandardCharsets.UTF_8), false);
            return;
        }
        String relativeName;
        try {
            relativeName = URLDecoder.decode(path.substring("/files/".length()), "UTF-8");
        } catch (Exception e) {
            sendSimpleResponse(socket, 400, "Bad Request", "text/plain; charset=utf-8",
                    "Bad file name".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        if (relativeName.isEmpty() || !relativeName.endsWith(".json")) {
            sendSimpleResponse(socket, 400, "Bad Request", "text/plain; charset=utf-8",
                    "Bad file name".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        if (contentLength < 0) {
            sendSimpleResponse(socket, 411, "Length Required", "text/plain; charset=utf-8",
                    "Content-Length required".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        if (contentLength > MAX_JSON_BODY) {
            sendSimpleResponse(socket, 413, "Payload Too Large", "text/plain; charset=utf-8",
                    "JSON body too large".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        byte[] body = readBody(input, (int) contentLength);
        String text = new String(body, StandardCharsets.UTF_8);
        try {
            new JSONObject(text);
        } catch (JSONException e) {
            sendSimpleResponse(socket, 400, "Bad Request", "text/plain; charset=utf-8",
                    "Invalid JSON".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        File file = resolveMediaFile(relativeName);
        File parent = file == null ? null : file.getParentFile();
        if (file == null || parent == null || !parent.isDirectory() || file.isDirectory()) {
            sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not found".getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        MetadataStore.writeText(file, text);
        boolean xmpUpdated = false;
        String base = file.getName().substring(0, file.getName().length() - ".json".length());
        File jpeg = new File(parent, base + ".jpg");
        if (!jpeg.isFile()) {
            jpeg = new File(parent, base + ".jpeg");
        }
        if (jpeg.isFile()) {
            try {
                JpegXmp.embed(jpeg, text);
                xmpUpdated = true;
            } catch (Exception e) {
                Log.w(TAG, "XMP update failed for " + jpeg.getName(), e);
            }
        }
        JSONObject responseObject = new JSONObject();
        responseObject.put("ok", true);
        responseObject.put("xmp", xmpUpdated);
        byte[] response = responseObject.toString().getBytes(StandardCharsets.UTF_8);
        sendSimpleResponse(socket, 200, "OK", "application/json; charset=utf-8", response, false);
    }

    private byte[] readBody(InputStream input, int length) throws IOException {
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = input.read(body, offset, length - offset);
            if (read < 0) {
                throw new IOException("Unexpected end of request body");
            }
            offset += read;
        }
        return body;
    }

    private String buildLibraryJson() throws JSONException {
        List<JSONObject> photos = new ArrayList<>();
        List<JSONObject> videos = new ArrayList<>();
        Map<String, JSONObject> tourMap = new LinkedHashMap<>();
        scanMediaDirectory(mediaDirectory, "", 0, photos, videos, tourMap);
        sortByMtimeDesc(photos);
        sortByMtimeDesc(videos);
        List<JSONObject> tours = new ArrayList<>(tourMap.values());
        Collections.sort(tours, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject left, JSONObject right) {
                long lm = left.optLong("projectMtime", 0L);
                long rm = right.optLong("projectMtime", 0L);
                if (lm != rm) {
                    return Long.compare(rm, lm);
                }
                return left.optString("name", "")
                        .compareToIgnoreCase(right.optString("name", ""));
            }
        });

        JSONArray photoArray = new JSONArray();
        for (JSONObject photo : photos) {
            photoArray.put(photo);
        }
        JSONArray videoArray = new JSONArray();
        for (JSONObject video : videos) {
            videoArray.put(video);
        }
        JSONArray tourArray = new JSONArray();
        for (JSONObject tour : tours) {
            tourArray.put(tour);
        }
        JSONObject root = new JSONObject();
        root.put("generatedAt", System.currentTimeMillis());
        root.put("port", getPort());
        root.put("mediaBase", "/files/");
        root.put("photos", photoArray);
        root.put("videos", videoArray);
        root.put("tours", tourArray);
        return root.toString();
    }

    private void scanMediaDirectory(File directory, String relDir, int depth,
                                    List<JSONObject> photos, List<JSONObject> videos,
                                    Map<String, JSONObject> tours)
            throws JSONException {
        if (depth > MAX_MEDIA_DEPTH) {
            return;
        }
        File[] children = directory.listFiles();
        if (children == null) {
            return;
        }
        for (File file : children) {
            String name = file.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (file.isDirectory()) {
                String rel = relDir.isEmpty() ? name : relDir + "/" + name;
                scanMediaDirectory(file, rel, depth + 1, photos, videos, tours);
                continue;
            }
            if (!file.isFile()) {
                continue;
            }
            String lower = name.toLowerCase(Locale.US);
            String rel = relDir.isEmpty() ? name : relDir + "/" + name;
            if ("tour.json".equals(lower) || "project.json".equals(lower)) {
                addTourManifest(file, relDir, rel, tours, false);
                continue;
            }
            if (relDir.isEmpty() && lower.startsWith("tour_") && lower.endsWith(".json")) {
                addTourManifest(file, "", name, tours, true);
                continue;
            }
            boolean photo = lower.endsWith(".jpg") || lower.endsWith(".jpeg");
            boolean video = lower.endsWith(".mp4") || lower.endsWith(".h264");
            if (!photo && !video) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("name", name);
            item.put("path", rel);
            item.put("dir", relDir);
            item.put("url", "/files/" + encodePath(rel));
            item.put("size", file.length());
            item.put("mtime", file.lastModified());
            File json = MetadataStore.jsonFileFor(file);
            if (json.isFile()) {
                try {
                    item.put("metadata", MetadataStore.readJson(json));
                    String jsonName = withJsonExtension(name);
                    String jsonRel = relDir.isEmpty() ? jsonName : relDir + "/" + jsonName;
                    item.put("json", jsonName);
                    item.put("jsonPath", jsonRel);
                    item.put("jsonUrl", "/files/" + encodePath(jsonRel));
                } catch (Exception e) {
                    item.put("metadataError", e.getMessage());
                }
            }
            if (photo) {
                photos.add(item);
            } else {
                videos.add(item);
            }
        }
    }

    private void addTourManifest(File file, String relDir, String relPath,
                                 Map<String, JSONObject> tours, boolean legacy)
            throws JSONException {
        JSONObject manifest;
        try {
            manifest = MetadataStore.readJson(file);
        } catch (Exception e) {
            return;
        }
        String key = legacy ? "legacy:" + relPath : relDir;
        JSONObject existing = tours.get(key);
        if (existing != null) {
            // В одном каталоге предпочитаем tour.json файлу project.json.
            boolean newIsCanonical = relPath.endsWith("tour.json");
            boolean oldIsCanonical = existing.optString("project", "").endsWith("tour.json");
            if (!newIsCanonical || oldIsCanonical) {
                return;
            }
        }
        if (manifest.optString("name", "").isEmpty()) {
            String fallback = manifest.optString("id", "");
            if (fallback.isEmpty()) {
                fallback = relDir.isEmpty() ? "Тур" : new File(relDir).getName();
            }
            manifest.put("name", fallback);
        }
        if (manifest.optString("title", "").isEmpty()) {
            manifest.put("title", manifest.optString("name", ""));
        }
        manifest.put("dir", relDir);
        manifest.put("project", relPath);
        manifest.put("projectUrl", "/files/" + encodePath(relPath));
        manifest.put("projectMtime", file.lastModified());
        tours.put(key, manifest);
    }

    private static void sortByMtimeDesc(List<JSONObject> items) {
        Collections.sort(items, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject left, JSONObject right) {
                return Long.compare(right.optLong("mtime", 0L),
                        left.optLong("mtime", 0L));
            }
        });
    }

    private static String withJsonExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        return base + ".json";
    }

    private static String encodePath(String path) {
        String[] segments = path.split("/");
        StringBuilder result = new StringBuilder();
        for (String segment : segments) {
            if (result.length() > 0) {
                result.append('/');
            }
            result.append(encodeName(segment));
        }
        return result.toString();
    }

    private void serveAsset(Socket socket, String assetPath, boolean head) throws IOException {
        if (assetManager == null || assetPath.contains("..")) {
            sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not found".getBytes(StandardCharsets.UTF_8), head);
            return;
        }
        try (InputStream input = assetManager.open(assetPath)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                }
            }
            byte[] body = out.toByteArray();
            sendSimpleResponse(socket, 200, "OK", guessContentType(assetPath), body, head);
        } catch (IOException e) {
            sendSimpleResponse(socket, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not found".getBytes(StandardCharsets.UTF_8), head);
        }
    }

    private void writeStreamHeaders(OutputStream output) throws IOException {
        String headers = "HTTP/1.0 200 OK\r\n"
                + "Content-Type: video/h264\r\n"
                + "Cache-Control: no-cache, no-store\r\n"
                + "Pragma: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private void sendCorsPreflight(Socket socket) throws IOException {
        OutputStream output = socket.getOutputStream();
        String headers = "HTTP/1.1 204 No Content\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, HEAD, PUT, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private void sendSimpleResponse(Socket socket, int status, String reason,
                                    String contentType, byte[] body, boolean head) throws IOException {
        OutputStream output = socket.getOutputStream();
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (!head) {
            output.write(body);
        }
        output.flush();
    }

    private void sendFile(Socket socket, File file, boolean head, String rangeHeader)
            throws IOException {
        long fileLength = file.length();
        long start = 0;
        long end = fileLength - 1;
        boolean partial = false;
        boolean rangeRequested = rangeHeader != null && rangeHeader.startsWith("bytes=");
        if (rangeRequested && fileLength > 0) {
            boolean valid = false;
            String value = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
            int dash = value.indexOf('-');
            if (dash >= 0) {
                try {
                    String startText = value.substring(0, dash).trim();
                    String endText = value.substring(dash + 1).trim();
                    if (startText.isEmpty()) {
                        long suffix = Long.parseLong(endText);
                        if (suffix > 0) {
                            start = Math.max(0, fileLength - suffix);
                            end = fileLength - 1;
                            valid = true;
                        }
                    } else {
                        start = Long.parseLong(startText);
                        if (!endText.isEmpty()) {
                            end = Long.parseLong(endText);
                        }
                        if (end >= fileLength) {
                            end = fileLength - 1;
                        }
                        valid = start >= 0 && start < fileLength && end >= start;
                    }
                } catch (NumberFormatException ignored) {
                    valid = false;
                }
            }
            if (!valid) {
                sendRangeNotSatisfiable(socket, fileLength, head);
                return;
            }
            partial = true;
        }
        if (partial && !(start >= 0 && end >= start && end < fileLength)) {
            sendRangeNotSatisfiable(socket, fileLength, head);
            return;
        }
        long contentLength = fileLength == 0 ? 0 : (end - start + 1);
        String contentType = guessContentType(file.getName());
        OutputStream output = socket.getOutputStream();
        StringBuilder headers = new StringBuilder();
        if (partial) {
            headers.append("HTTP/1.1 206 Partial Content\r\n");
        } else {
            headers.append("HTTP/1.1 200 OK\r\n");
        }
        headers.append("Content-Type: ").append(contentType).append("\r\n");
        headers.append("Content-Length: ").append(contentLength).append("\r\n");
        headers.append("Accept-Ranges: bytes\r\n");
        if (partial) {
            headers.append("Content-Range: bytes ").append(start).append("-")
                    .append(end).append("/").append(fileLength).append("\r\n");
        }
        headers.append("Cache-Control: no-cache\r\n");
        headers.append("Access-Control-Allow-Origin: *\r\n");
        headers.append("Connection: close\r\n\r\n");
        output.write(headers.toString().getBytes(StandardCharsets.US_ASCII));
        if (!head && contentLength > 0) {
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                input.seek(start);
                byte[] buffer = new byte[64 * 1024];
                long remaining = contentLength;
                while (remaining > 0) {
                    int read = input.read(buffer, 0,
                            (int) Math.min(buffer.length, remaining));
                    if (read <= 0) {
                        break;
                    }
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
            }
        }
        output.flush();
    }

    private void sendRangeNotSatisfiable(Socket socket, long fileLength, boolean head)
            throws IOException {
        OutputStream output = socket.getOutputStream();
        String body = "Range not satisfiable";
        String headers = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                + "Content-Range: bytes */" + fileLength + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (!head) {
            output.write(body.getBytes(StandardCharsets.UTF_8));
        }
        output.flush();
    }

    private String guessContentType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (lower.endsWith(".h264") || lower.endsWith(".264")) {
            return "video/h264";
        }
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
            return "audio/x-mpegurl";
        }
        return "application/octet-stream";
    }

    private String buildFileListPage() {
        List<String[]> visible = new ArrayList<>();
        collectFileEntries(mediaDirectory, "", 0, visible);
        Collections.sort(visible, new Comparator<String[]>() {
            @Override
            public int compare(String[] left, String[] right) {
                return left[0].compareToIgnoreCase(right[0]);
            }
        });
        StringBuilder html = new StringBuilder();
        html.append("<!doctype html><html><head><meta charset=\"utf-8\">")
                .append("<title>CV60 files</title></head>")
                .append("<body style=\"font-family:sans-serif;background:#1e1e1e;color:#eee;padding:24px\">")
                .append("<h1>Файлы камеры</h1>")
                .append("<p><a style=\"color:#4dd0e1\" href=\"/\">Панорамные туры</a></p><ul>");
        if (visible.isEmpty()) {
            html.append("<li>Пока нет сохранённых файлов.</li>");
        } else {
            for (String[] entry : visible) {
                String rel = entry[0];
                html.append("<li><a style=\"color:#4dd0e1\" href=\"/files/")
                        .append(encodePath(rel)).append("\">")
                        .append(escapeHtml(rel))
                        .append("</a> — ").append(Math.max(1, Long.parseLong(entry[1]) / 1024))
                        .append(" КБ</li>");
            }
        }
        html.append("</ul></body></html>");
        return html.toString();
    }

    private void collectFileEntries(File directory, String relDir, int depth,
                                    List<String[]> out) {
        if (depth > MAX_MEDIA_DEPTH) {
            return;
        }
        File[] children = directory.listFiles();
        if (children == null) {
            return;
        }
        for (File file : children) {
            String name = file.getName();
            if (name.startsWith(".")) {
                continue;
            }
            String rel = relDir.isEmpty() ? name : relDir + "/" + name;
            if (file.isDirectory()) {
                collectFileEntries(file, rel, depth + 1, out);
            } else if (file.isFile()) {
                out.add(new String[]{rel, String.valueOf(file.length())});
            }
        }
    }

    /**
     * Преобразует относительный путь из URL в файл внутри каталога медиа.
     * Разрешены вложенные каталоги (туры), но не абсолютные пути, «..» и
     * скрытые сегменты.
     */
    private File resolveMediaFile(String relativePath) {
        if (relativePath == null) {
            return null;
        }
        String rel = relativePath.replace('\\', '/');
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isEmpty()) {
            return null;
        }
        for (String segment : rel.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)
                    || segment.startsWith(".")) {
                return null;
            }
        }
        try {
            File file = new File(mediaDirectory, rel);
            String canonical = file.getCanonicalPath();
            if (!canonical.startsWith(canonicalMediaDirectory)) {
                return null;
            }
            return file;
        } catch (IOException e) {
            return null;
        }
    }

    private static String encodeName(String name) {
        try {
            return URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return name;
        }
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    @Override
    public void close() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        for (StreamClient client : clients) {
            client.close();
        }
        clients.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final class StreamClient {
        private final Socket socket;
        private final OutputStream output;
        private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(STREAM_QUEUE_DEPTH);
        private final Thread writerThread;
        private volatile boolean waitingForKeyFrame = true;
        private volatile boolean closed;

        private StreamClient(Socket socket, OutputStream output) {
            this.socket = socket;
            this.output = output;
            this.writerThread = new Thread(this::writeLoop, "cv60-http-stream");
            this.writerThread.setDaemon(true);
            this.writerThread.start();
        }

        private void offerFrame(byte[] frame, boolean keyFrame, byte[] sps, byte[] pps) {
            if (closed) {
                return;
            }
            if (waitingForKeyFrame) {
                if (!keyFrame) {
                    return;
                }
                int needed = 1 + (sps != null ? 1 : 0) + (pps != null ? 1 : 0);
                if (queue.remainingCapacity() < needed) {
                    close();
                    return;
                }
                waitingForKeyFrame = false;
                if (sps != null) {
                    queue.offer(sps);
                }
                if (pps != null) {
                    queue.offer(pps);
                }
            }
            if (!queue.offer(frame)) {
                close();
            }
        }

        private void writeLoop() {
            try {
                while (!closed) {
                    byte[] frame = queue.poll(500, TimeUnit.MILLISECONDS);
                    if (frame == null) {
                        continue;
                    }
                    output.write(frame);
                    output.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                Log.d(TAG, "Stream client disconnected: " + e.getMessage());
            } finally {
                close();
            }
        }

        private void close() {
            if (closed) {
                return;
            }
            closed = true;
            clients.remove(this);
            writerThread.interrupt();
            closeQuietly(socket);
        }
    }
}
