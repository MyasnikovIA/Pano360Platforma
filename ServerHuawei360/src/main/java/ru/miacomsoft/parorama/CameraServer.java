package ru.miacomsoft.parorama;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Central relay for Huawei CV60 cameras.
 *
 * <p>Сервер слушает два внешних порта. Видео-порт принимает
 * cv60-stream-v1 (raw video+audio) и отдаёт клиентские потоки
 * video.h264/audio.aac. Порт управления обслуживает HTTP command/upload API,
 * телеметрию (JSON POST) и Scrcpy relay. Desktop clients use /api/client/*;
 * their passwords are checked by sending a verify_password command to the
 * camera, so the server never persists or knows the device password.</p>
 */
public final class CameraServer {
    private static final long CAMERA_STALE_MS = 15_000L;
    private static final String TOKEN_HEADER = "X-CV60-Token";
    private static final int MAX_PACKET = 8 * 1024 * 1024;

    public static final class DeviceInfo {
        public final String name;
        public final boolean online;
        public final boolean video;
        public final boolean audio;
        public final int width;
        public final int height;
        public final int fps;
        public final String audioCodec;
        public final String telemetry;
        public final long lastSeen;
        public final int uploads;

        DeviceInfo(DeviceState d) {
            this.name = d.name;
            this.online = d.isOnline();
            this.video = d.videoSocket != null;
            this.audio = d.audioSocketActive;
            this.width = d.width;
            this.height = d.height;
            this.fps = d.fps;
            this.audioCodec = d.audio;
            this.telemetry = d.telemetry.toString();
            this.lastSeen = d.lastSeen;
            this.uploads = d.uploads.size();
        }
    }

    public static final class UploadInfo {
        public final String device;
        public final String kind;
        public final String name;
        public final long size;
        public final long time;
        public final File file;

        UploadInfo(String device, String kind, String name, long size, long time, File file) {
            this.device = device;
            this.kind = kind;
            this.name = name;
            this.size = size;
            this.time = time;
            this.file = file;
        }
    }

    private static final class ClientSession {
        final String device;
        final String clientPasswordHash;

        ClientSession(String device, String clientPasswordHash) {
            this.device = device;
            this.clientPasswordHash = clientPasswordHash;
        }
    }

    private static final class Command {
        final String id;
        final String type;
        final JSONObject params;
        final List<JSONObject> statuses = new ArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        volatile JSONObject result;
        volatile boolean ok;

        Command(String id, String type, JSONObject params) {
            this.id = id;
            this.type = type;
            this.params = params == null ? new JSONObject() : params;
        }

        synchronized void addStatus(JSONObject status) {
            statuses.add(status);
            if ("result".equals(status.optString("status"))) {
                ok = status.optBoolean("ok", false);
                result = status.optJSONObject("result");
                done.countDown();
            }
        }

        boolean await(long timeoutMs) {
            try {
                return done.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        synchronized JSONObject toJson() {
            JSONObject object = new JSONObject();
            object.put("id", id);
            object.put("type", type);
            object.put("ok", ok);
            JSONArray array = new JSONArray();
            for (JSONObject status : statuses) {
                array.put(status);
            }
            object.put("statuses", array);
            if (result != null) {
                object.put("result", result);
            }
            return object;
        }
    }

    private static final class StreamSubscriber {
        final boolean video;
        final LinkedBlockingQueue<byte[]> queue;
        volatile boolean closed;
        volatile boolean awaitingKeyframe;

        StreamSubscriber(boolean video, int capacity) {
            this.video = video;
            this.queue = new LinkedBlockingQueue<>(capacity);
            this.awaitingKeyframe = video;
        }

        void onVideo(boolean keyframe, byte[] payload, byte[] config) {
            if (closed) {
                return;
            }
            if (awaitingKeyframe) {
                if (!keyframe) {
                    return;
                }
                awaitingKeyframe = false;
                if (config != null && config.length > 0 && !queue.offer(config)) {
                    close();
                    return;
                }
            }
            if (!queue.offer(payload)) {
                close();
            }
        }

        void onAudio(byte[] payload) {
            if (!closed && !queue.offer(payload)) {
                close();
            }
        }

        byte[] poll() throws InterruptedException {
            return queue.poll(250, TimeUnit.MILLISECONDS);
        }

        void close() {
            closed = true;
        }
    }

    private final class DeviceState {
        final String name;
        volatile String token = "";
        volatile Socket videoSocket;
        volatile int width;
        volatile int height;
        volatile int fps = 25;
        volatile String audio = "none";
        volatile boolean audioSocketActive;
        volatile JSONObject telemetry = new JSONObject();
        volatile long lastSeen = System.currentTimeMillis();
        volatile byte[] videoConfig;
        final Deque<Command> queue = new ArrayDeque<>();
        final Map<String, Command> commands = new ConcurrentHashMap<>();
        final List<StreamSubscriber> videoSubscribers = new CopyOnWriteArrayList<>();
        final List<StreamSubscriber> audioSubscribers = new CopyOnWriteArrayList<>();
        final List<LiveSubscriber> liveSubscribers = new CopyOnWriteArrayList<>();
        final List<UploadInfo> uploads = new CopyOnWriteArrayList<>();

        DeviceState(String name) {
            this.name = name;
        }

        boolean isOnline() {
            return videoSocket != null;
        }

        Command enqueue(String type, JSONObject params, boolean internal, boolean first) {
            String id = "cmd-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            Command command = new Command(id, type, params);
            synchronized (queue) {
                if (first) {
                    queue.addFirst(command);
                } else {
                    queue.addLast(command);
                }
            }
            commands.put(id, command);
            log("queued " + type + " for " + name);
            return command;
        }

        Command nextCommand() {
            synchronized (queue) {
                return queue.pollFirst();
            }
        }

        void acceptStatus(String id, JSONObject status) {
            Command command = commands.get(id);
            if (command == null) {
                return;
            }
            command.addStatus(status);
            if ("result".equals(status.optString("status"))) {
                commands.remove(id);
            }
        }

        void handleVideo(boolean keyframe, byte[] payload, long timestampMs) {
            if (keyframe) {
                byte[] config = extractParameterSets(payload);
                if (config.length > 0) {
                    videoConfig = config;
                }
            }
            for (StreamSubscriber subscriber : videoSubscribers) {
                subscriber.onVideo(keyframe, payload, videoConfig);
            }
            for (LiveSubscriber subscriber : liveSubscribers) {
                subscriber.onVideo(keyframe, payload, videoConfig, timestampMs);
            }
        }

        void handleAudio(byte[] payload, long timestampMs) {
            audioSocketActive = true;
            for (StreamSubscriber subscriber : audioSubscribers) {
                subscriber.onAudio(payload);
            }
            for (LiveSubscriber subscriber : liveSubscribers) {
                subscriber.onAudio(payload, timestampMs);
            }
        }
    }

    private final File dataDir;
    private final File uploadsDir;
    private final int controlPort;
    private final int videoPort;
    private final int relayInternalPort;
    private final Map<String, DeviceState> devices = new ConcurrentHashMap<>();
    private final Map<String, ClientSession> clientSessions = new ConcurrentHashMap<>();
    private final WebProxy webProxy = new WebProxy();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "cv60-server");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running;
    private HttpServer httpServer;
    private ServerSocket videoServerSocket;
    private ServerSocket streamServerSocket;
    private TcpMux controlMux;
    private TcpMux videoMux;
    private int internalHttpPort;
    private int internalVideoPort;
    private int internalStreamPort;

    public CameraServer(File dataDir, int controlPort, int videoPort, int relayInternalPort) {
        this.dataDir = dataDir;
        this.uploadsDir = new File(dataDir, "uploads");
        this.controlPort = controlPort;
        this.videoPort = videoPort;
        this.relayInternalPort = relayInternalPort;
        //noinspection ResultOfMethodCallIgnored
        this.uploadsDir.mkdirs();
    }

    public void setRelayServer(ru.miacomsoft.scrcpy.server.RelayServer relay) {
        webProxy.setRelayServer(relay);
    }

    public int getControlPort() {
        return controlPort;
    }

    public int getHttpPort() {
        return controlPort;
    }

    public int getVideoPort() {
        return videoPort;
    }

    public int getStreamPort() {
        return videoPort;
    }

    public File getDataDir() {
        return dataDir;
    }

    public File getUploadsDir() {
        return uploadsDir;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        running = true;
        try {
            httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            httpServer.createContext("/", this::handleHttp);
            httpServer.setExecutor(executor);
            httpServer.start();
            internalHttpPort = httpServer.getAddress().getPort();

            videoServerSocket = new ServerSocket();
            videoServerSocket.setReuseAddress(true);
            videoServerSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            internalVideoPort = videoServerSocket.getLocalPort();
            streamServerSocket = new ServerSocket();
            streamServerSocket.setReuseAddress(true);
            streamServerSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            internalStreamPort = streamServerSocket.getLocalPort();

            executor.execute(() -> acceptLoop(videoServerSocket, this::handleVideoConnection, "video"));
            executor.execute(() -> acceptLoop(streamServerSocket, this::handleStreamConnection, "stream"));

            // Один внешний видео-порт: JSON-рукопожатие камеры -> приём видео,
            // HTTP-запрос потока клиента -> выдача video.h264/audio.aac,
            // остальные HTTP-запросы (в том числе /live/) -> HTTP-обработчик.
            videoMux = new TcpMux("video", videoPort,
                    this::videoTargetPort,
                    executor);
            videoMux.start();

            // Один внешний порт управления: HTTP/API -> HTTP-обработчик,
            // JSON-протокол Scrcpy -> внутренний relay.
            controlMux = new TcpMux("control", controlPort,
                    line -> looksLikeJson(line) ? relayInternalPort : internalHttpPort,
                    executor);
            controlMux.start();

            executor.execute(this::watchdogLoop);
            log("Started control port " + controlPort
                    + " (HTTP/API/telemetry/Scrcpy relay) and video port " + videoPort);
        } catch (IOException | RuntimeException e) {
            stop();
            throw e;
        }
    }

    private static boolean looksLikeJson(String line) {
        return line != null && line.trim().startsWith("{");
    }

    private int videoTargetPort(String firstLine) {
        if (looksLikeJson(firstLine)) {
            return internalVideoPort;
        }
        if (isClientStreamRequest(firstLine)) {
            return internalStreamPort;
        }
        return internalHttpPort;
    }

    private static boolean isClientStreamRequest(String line) {
        if (line == null) {
            return false;
        }
        String text = line.trim();
        int methodEnd = text.indexOf(' ');
        if (methodEnd <= 0) {
            return false;
        }
        int pathEnd = text.indexOf(' ', methodEnd + 1);
        String path = pathEnd > methodEnd
                ? text.substring(methodEnd + 1, pathEnd)
                : text.substring(methodEnd + 1);
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        return path.startsWith("/api/client/devices/") && path.contains("/stream/");
    }

    private void watchdogLoop() {
        while (running) {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long now = System.currentTimeMillis();
            for (DeviceState device : new ArrayList<>(devices.values())) {
                if (now - device.lastSeen <= CAMERA_STALE_MS) {
                    continue;
                }
                log("Camera offline (no data " + (now - device.lastSeen) + " ms): "
                        + device.name);
                closeQuietly(device.videoSocket);
                synchronized (device) {
                    device.videoSocket = null;
                    device.audioSocketActive = false;
                }
                devices.remove(device.name, device);
                clientSessions.entrySet().removeIf(entry ->
                        device.name.equals(entry.getValue().device));
            }
        }
    }

    public synchronized void stop() {
        running = false;
        if (controlMux != null) {
            controlMux.close();
        }
        if (videoMux != null) {
            videoMux.close();
        }
        if (httpServer != null) {
            httpServer.stop(0);
        }
        closeQuietly(videoServerSocket);
        closeQuietly(streamServerSocket);
        for (DeviceState device : devices.values()) {
            closeQuietly(device.videoSocket);
            for (StreamSubscriber subscriber : device.videoSubscribers) {
                subscriber.close();
            }
            for (StreamSubscriber subscriber : device.audioSubscribers) {
                subscriber.close();
            }
        }
        executor.shutdownNow();
    }

    public List<DeviceInfo> getDeviceInfos() {
        List<DeviceInfo> result = new ArrayList<>();
        for (DeviceState device : devices.values()) {
            result.add(new DeviceInfo(device));
        }
        result.sort(Comparator.comparing(info -> info.name));
        return result;
    }

    public List<UploadInfo> getUploads(String deviceName) {
        DeviceState device = devices.get(deviceName);
        if (device == null) {
            return new ArrayList<>();
        }
        List<UploadInfo> result = new ArrayList<>(device.uploads);
        result.sort(Comparator.comparingLong((UploadInfo info) -> info.time).reversed());
        return result;
    }

    public JSONObject runAdminCommand(String deviceName, String type, JSONObject params,
                                      long timeoutMs) throws Exception {
        DeviceState device = devices.get(deviceName);
        if (device == null) {
            throw new IOException("Устройство не найдено");
        }
        Command command = device.enqueue(type, params, false, false);
        if (!command.await(timeoutMs)) {
            throw new TimeoutException("Устройство не ответило на " + type);
        }
        return command.toJson();
    }

    private interface SocketHandler {
        void handle(Socket socket);
    }

    private void acceptLoop(ServerSocket serverSocket, SocketHandler handler, String label) {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                executor.execute(() -> handler.handle(socket));
            } catch (IOException e) {
                if (running) {
                    log(label + " accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handleVideoConnection(Socket socket) {
        DeviceState device = null;
        try {
            socket.setTcpNoDelay(true);
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            String line = readLine(input, 16384);
            if (line == null || line.trim().isEmpty()) {
                return;
            }
            JSONObject handshake = new JSONObject(line);
            String name = handshake.optString("device", "").trim();
            if (name.isEmpty()) {
                return;
            }
            String token = handshake.optString("token", "");
            device = devices.computeIfAbsent(name, DeviceState::new);
            synchronized (device) {
                Socket previous = device.videoSocket;
                device.videoSocket = socket;
                device.token = token;
                device.width = handshake.optInt("width", 0);
                device.height = handshake.optInt("height", 0);
                device.fps = handshake.optInt("fps", 25);
                device.audio = handshake.optString("audio", "none");
                device.audioSocketActive = !"none".equalsIgnoreCase(device.audio);
                device.lastSeen = System.currentTimeMillis();
                closeQuietly(previous);
            }
            log("Camera connected: " + name + " " + device.width + "x" + device.height);
            DataInputStream data = new DataInputStream(input);
            byte[] header = new byte[16];
            while (running) {
                try {
                    data.readFully(header);
                } catch (java.io.EOFException e) {
                    break;
                }
                int type = header[0] & 0xFF;
                int flags = header[1] & 0xFF;
                int length = ((header[4] & 0xFF) << 24) | ((header[5] & 0xFF) << 16)
                        | ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
                long timestampMs = 0L;
                for (int i = 8; i < 16; i++) {
                    timestampMs = (timestampMs << 8) | (header[i] & 0xFFL);
                }
                if (timestampMs <= 0L) {
                    timestampMs = System.currentTimeMillis();
                }
                if (length <= 0 || length > MAX_PACKET) {
                    break;
                }
                byte[] payload = new byte[length];
                data.readFully(payload);
                device.lastSeen = System.currentTimeMillis();
                if (type == 1) {
                    device.handleVideo((flags & 1) != 0, payload, timestampMs);
                } else if (type == 2) {
                    device.handleAudio(payload, timestampMs);
                }
            }
        } catch (Exception e) {
            if (running) {
                log("Video connection error: " + e.getMessage());
            }
        } finally {
            if (device != null && device.videoSocket == socket) {
                synchronized (device) {
                    if (device.videoSocket == socket) {
                        device.videoSocket = null;
                        device.audioSocketActive = false;
                    }
                }
                log("Camera disconnected: " + device.name);
            }
            closeQuietly(socket);
        }
    }

    private void handleHttp(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                addCors(exchange);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if (path.startsWith("/api/v1/devices/")) {
                handleDeviceApi(exchange, path, method);
                return;
            }
            if (path.startsWith("/api/client/")) {
                handleClientApi(exchange, path, method);
                return;
            }
            if (path.startsWith("/live/")) {
                handleLiveApi(exchange, path, method);
                return;
            }
            if (path.startsWith("/web/")) {
                webProxy.handle(exchange);
                return;
            }
            if ("/".equals(path) || "/status".equals(path)) {
                JSONObject status = new JSONObject();
                status.put("server", "Huawei360");
                status.put("controlPort", controlPort);
                status.put("httpPort", controlPort);
                status.put("videoPort", videoPort);
                // Алиасы для старых клиентов: телеметрия и relay теперь
                // работают на порту управления, клиентский поток — на видео-порту.
                status.put("telemetryPort", controlPort);
                status.put("relayPort", controlPort);
                status.put("streamPort", videoPort);
                status.put("devices", getDeviceInfos().size());
                sendJson(exchange, 200, status);
                return;
            }
            sendJson(exchange, 404, error("not found"));
        } catch (Exception e) {
            log("HTTP error: " + e.getMessage());
            try {
                sendJson(exchange, 500, error(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
    }

    private void handleStreamConnection(Socket socket) {
        StreamSubscriber subscriber = null;
        DeviceState device = null;
        boolean video = false;
        try {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                return;
            }
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // request headers are not needed here
            }
            String[] requestParts = requestLine.split(" ");
            if (requestParts.length < 2) {
                return;
            }
            String method = requestParts[0];
            URI uri = URI.create("http://localhost" + requestParts[1]);
            String[] parts = uri.getRawPath().split("/");
            Map<String, String> query = parseQuery(uri.getRawQuery());
            if (parts.length != 7 || !"api".equals(parts[1]) || !"client".equals(parts[2])
                    || !"devices".equals(parts[3]) || !"stream".equals(parts[5])) {
                sendRawResponse(socket.getOutputStream(), 404, "Not Found",
                        "text/plain", "not found");
                return;
            }
            String name = decode(parts[4]);
            String kind = parts[6];
            video = "video".equals(kind) || "video.h264".equals(kind);
            boolean audio = "audio".equals(kind) || "audio.aac".equals(kind);
            if (!video && !audio) {
                sendRawResponse(socket.getOutputStream(), 404, "Not Found",
                        "text/plain", "stream type");
                return;
            }
            device = devices.get(name);
            if (device == null) {
                sendRawResponse(socket.getOutputStream(), 404, "Not Found",
                        "text/plain", "device not found");
                return;
            }
            if (!clientTokenValid(name, query.get("token"))) {
                sendRawResponse(socket.getOutputStream(), 403, "Forbidden",
                        "text/plain", "auth required");
                return;
            }
            if (video && device.videoSocket == null) {
                sendRawResponse(socket.getOutputStream(), 503, "Service Unavailable",
                        "text/plain", "video not active");
                return;
            }
            if (audio && !"aac".equalsIgnoreCase(device.audio)) {
                sendRawResponse(socket.getOutputStream(), 404, "Not Found",
                        "text/plain", "audio not active");
                return;
            }
            OutputStream output = socket.getOutputStream();
            String headers = "HTTP/1.0 200 OK\r\n"
                    + "Content-Type: " + (video ? "video/h264" : "audio/aac") + "\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: close\r\n"
                    + "Access-Control-Allow-Origin: *\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            if ("HEAD".equalsIgnoreCase(method)) {
                return;
            }
            subscriber = new StreamSubscriber(video, video ? 64 : 512);
            if (video) {
                device.videoSubscribers.add(subscriber);
            } else {
                device.audioSubscribers.add(subscriber);
            }
            while (running && !subscriber.closed) {
                byte[] payload = subscriber.poll();
                if (payload == null) {
                    continue;
                }
                output.write(payload);
                output.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (running) {
                log("Stream socket error: " + e.getMessage());
            }
        } finally {
            if (subscriber != null && device != null) {
                subscriber.close();
                if (video) {
                    device.videoSubscribers.remove(subscriber);
                } else {
                    device.audioSubscribers.remove(subscriber);
                }
            }
            closeQuietly(socket);
        }
    }

    private static void sendRawResponse(OutputStream output, int code, String reason,
                                        String contentType, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.0 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n"
                + "Access-Control-Allow-Origin: *\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    private void handleDeviceApi(HttpExchange exchange, String path, String method)
            throws IOException {
        String rest = path.substring("/api/v1/devices/".length());
        String[] parts = rest.split("/");
        if (parts.length == 0) {
            sendJson(exchange, 404, error("device required"));
            return;
        }
        String name = decode(parts[0]);
        DeviceState device = devices.get(name);
        String token = exchange.getRequestHeaders().getFirst(TOKEN_HEADER);
        if (device == null) {
            sendJson(exchange, 404, error("device not registered"));
            return;
        }
        if (token == null || !token.equals(device.token)) {
            sendJson(exchange, 403, error("bad device token"));
            return;
        }
        if (parts.length == 3 && "commands".equals(parts[1]) && "next".equals(parts[2])
                && "GET".equalsIgnoreCase(method)) {
            Command command = device.nextCommand();
            if (command == null) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JSONObject body = new JSONObject();
            JSONObject object = new JSONObject();
            object.put("id", command.id);
            object.put("type", command.type);
            object.put("params", command.params);
            body.put("command", object);
            sendJson(exchange, 200, body);
            return;
        }
        if (parts.length == 4 && "commands".equals(parts[1]) && "status".equals(parts[3])
                && "POST".equalsIgnoreCase(method)) {
            JSONObject status = new JSONObject(readBody(exchange));
            String id = decode(parts[2]);
            device.acceptStatus(id, status);
            sendJson(exchange, 200, new JSONObject().put("ok", true));
            return;
        }
        // Телеметрия теперь идёт по тому же порту управления, что и HTTP API.
        // Android-приложение отправляет её сюда (JSON) вместо отдельного TCP-порта.
        if (parts.length == 2 && "telemetry".equals(parts[1])
                && "POST".equalsIgnoreCase(method)) {
            try {
                JSONObject telemetry = new JSONObject(readBody(exchange));
                device.telemetry = telemetry;
                device.lastSeen = System.currentTimeMillis();
                sendJson(exchange, 200, new JSONObject().put("ok", true));
            } catch (Exception e) {
                sendJson(exchange, 400, error("bad telemetry"));
            }
            return;
        }
        if (parts.length == 2 && "upload".equals(parts[1])
                && "POST".equalsIgnoreCase(method)) {
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            String kind = safeName(query.getOrDefault("kind", "file"));
            String fileName = query.getOrDefault("name", "");
            if (!validFileName(fileName)) {
                sendJson(exchange, 400, error("bad file name"));
                return;
            }
            File target = new File(new File(uploadsDir, safeName(name)), kind);
            //noinspection ResultOfMethodCallIgnored
            target.mkdirs();
            File file = new File(target, fileName);
            try (InputStream input = exchange.getRequestBody()) {
                Files.copy(input, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            UploadInfo upload = new UploadInfo(name, kind, fileName, file.length(),
                    System.currentTimeMillis(), file);
            device.uploads.add(upload);
            log("Upload " + name + "/" + fileName + " (" + file.length() + " bytes)");
            sendJson(exchange, 200, new JSONObject().put("ok", true));
            return;
        }
        // Отдача файла, ранее загруженного клиентом для передачи на устройство
        // (команда fs_put). Доступна только Android-устройству по его токену.
        if (parts.length == 3 && "fs".equals(parts[1]) && "download".equals(parts[2])
                && ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))) {
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            String fileName = query.getOrDefault("name", "");
            if (!validFileName(fileName)) {
                sendJson(exchange, 400, error("bad file name"));
                return;
            }
            File dir = new File(new File(uploadsDir, safeName(name)), "fs_up");
            File file = new File(dir, fileName);
            if (!file.isFile()) {
                sendJson(exchange, 404, error("fs file not found"));
                return;
            }
            sendStoredFile(exchange, file, fileName);
            return;
        }
        sendJson(exchange, 404, error("unknown device API"));
    }

    /**
     * Public IP-camera style endpoints for VLC:
     * <pre>
     *   /live/&lt;device&gt;/stream.flv?audio=1  (H.264 + AAC)
     *   /live/&lt;device&gt;/stream.flv?audio=0  (H.264 only)
     *   /live/&lt;device&gt;/mjpeg               (MJPEG)
     * </pre>
     * Credentials can be sent as HTTP Basic (URL userinfo
     * {@code http://device:password@host:port/...}), as
     * {@code ?auth=base64(device:password)}, or as
     * {@code ?user=...&password=...}.  The password may be the literal device
     * password or its SHA-256 hash (the client stores the hash).
     */
    private void handleLiveApi(HttpExchange exchange, String path, String method)
            throws IOException {
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            sendJson(exchange, 405, error("method not allowed"));
            return;
        }
        String rest = path.substring("/live/".length());
        String[] parts = rest.split("/");
        if (parts.length != 2) {
            sendJson(exchange, 404, error("live URL must be /live/<device>/<stream>"));
            return;
        }
        String name = decode(parts[0]);
        String kind = parts[1].toLowerCase(Locale.ROOT);
        boolean flv = "stream.flv".equals(kind) || "stream".equals(kind)
                || "video.flv".equals(kind);
        boolean mjpeg = "mjpeg".equals(kind) || "stream.mjpeg".equals(kind);
        boolean jpeg = "snapshot.jpg".equals(kind) || "snapshot.jpeg".equals(kind)
                || "snapshot".equals(kind) || "jpeg".equals(kind) || "jpg".equals(kind);
        if (!flv && !mjpeg && !jpeg) {
            sendJson(exchange, 404, error("stream must be stream.flv?audio=1/0, mjpeg or snapshot.jpg"));
            return;
        }
        DeviceState device = devices.get(name);
        if (device == null || !device.isOnline()) {
            sendJson(exchange, 404, error("device offline"));
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        if (!authenticateLive(device, exchange, query)) {
            return;
        }
        if (device.videoSocket == null) {
            sendJson(exchange, 503, error("video not active"));
            return;
        }
        if (mjpeg) {
            serveMjpegLive(exchange, device, method);
            return;
        }
        if (jpeg) {
            serveJpegSnapshot(exchange, device, method);
            return;
        }
        String audioParam = query.getOrDefault("audio", "1").trim();
        boolean wantAudio = !("0".equals(audioParam) || "false".equalsIgnoreCase(audioParam)
                || "no".equalsIgnoreCase(audioParam) || "off".equalsIgnoreCase(audioParam));
        boolean audio = wantAudio && "aac".equalsIgnoreCase(device.audio);
        serveFlvLive(exchange, device, method, audio);
    }

    private void serveFlvLive(HttpExchange exchange, DeviceState device, String method,
                              boolean withAudio) throws IOException {
        addCors(exchange);
        exchange.getResponseHeaders().set("Content-Type", "video/x-flv");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-store");
        exchange.getResponseHeaders().set("Pragma", "no-cache");
        exchange.getResponseHeaders().set("Connection", "close");
        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        LiveSubscriber subscriber = new LiveSubscriber(withAudio);
        device.liveSubscribers.add(subscriber);
        try {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                FlvLiveMuxer muxer = new FlvLiveMuxer(output, withAudio);
                muxer.writeHeader();
                while (running && !subscriber.isClosed()) {
                    LivePacket packet = subscriber.poll();
                    if (packet == null) {
                        continue;
                    }
                    if (packet.video) {
                        muxer.onVideo(packet.keyframe, packet.payload, packet.config,
                                packet.timestampMs);
                    } else {
                        muxer.onAudio(packet.payload, packet.timestampMs);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // VLC/ffmpeg closed the connection.
        } finally {
            subscriber.close();
            device.liveSubscribers.remove(subscriber);
            exchange.close();
        }
    }

    private void serveMjpegLive(HttpExchange exchange, DeviceState device, String method)
            throws IOException {
        addCors(exchange);
        exchange.getResponseHeaders().set("Content-Type",
                "multipart/x-mixed-replace; boundary=frame");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-store");
        exchange.getResponseHeaders().set("Pragma", "no-cache");
        exchange.getResponseHeaders().set("Connection", "close");
        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        LiveSubscriber subscriber = new LiveSubscriber(false);
        device.liveSubscribers.add(subscriber);
        int width = device.width;
        int height = device.height;
        MjpegLiveEncoder encoder = new MjpegLiveEncoder(width, height);
        try {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                while (running && !subscriber.isClosed()) {
                    LivePacket packet = subscriber.poll();
                    if (packet == null || !packet.video) {
                        continue;
                    }
                    byte[] jpeg = encoder.encode(packet.keyframe, packet.payload, packet.config);
                    if (jpeg == null || jpeg.length == 0) {
                        continue;
                    }
                    String part = "--frame\r\n"
                            + "Content-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpeg.length + "\r\n\r\n";
                    output.write(part.getBytes(StandardCharsets.US_ASCII));
                    output.write(jpeg);
                    output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // VLC/ffmpeg closed the connection.
        } finally {
            subscriber.close();
            device.liveSubscribers.remove(subscriber);
            exchange.close();
        }
    }

    /**
     * One JPEG frame for a plain image URL (browser/img tag/ffmpeg snapshot).
     * It starts at the next video keyframe, decodes one picture and returns it
     * with Content-Length. Unlike MJPEG/FLV this response ends immediately.
     */
    private void serveJpegSnapshot(HttpExchange exchange, DeviceState device, String method)
            throws IOException {
        addCors(exchange);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-store");
        exchange.getResponseHeaders().set("Pragma", "no-cache");
        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        LiveSubscriber subscriber = new LiveSubscriber(false);
        device.liveSubscribers.add(subscriber);
        MjpegLiveEncoder encoder = new MjpegLiveEncoder(device.width, device.height);
        byte[] jpeg = null;
        try {
            long deadline = System.currentTimeMillis() + 8000L;
            while (running && !subscriber.isClosed() && System.currentTimeMillis() < deadline) {
                LivePacket packet = subscriber.poll();
                if (packet == null || !packet.video) {
                    continue;
                }
                jpeg = encoder.encode(packet.keyframe, packet.payload, packet.config);
                if (jpeg != null && jpeg.length > 0) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            subscriber.close();
            device.liveSubscribers.remove(subscriber);
        }
        if (jpeg == null || jpeg.length == 0) {
            sendJson(exchange, 504, error("no video frame"));
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
        exchange.getResponseHeaders().set("Content-Disposition",
                "inline; filename=\"snapshot.jpg\"");
        exchange.sendResponseHeaders(200, jpeg.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(jpeg);
        }
        exchange.close();
    }

    private boolean authenticateLive(DeviceState device, HttpExchange exchange,
                                     Map<String, String> query) throws IOException {
        String username = null;
        String password = null;
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(
                        authorization.substring(6).trim()), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon >= 0) {
                    username = decoded.substring(0, colon);
                    password = decoded.substring(colon + 1);
                }
            } catch (RuntimeException ignored) {
                password = null;
            }
        }
        if (password == null) {
            String encoded = query.get("auth");
            if (encoded != null && !encoded.isEmpty()) {
                try {
                    String decoded = new String(Base64.getDecoder().decode(encoded),
                            StandardCharsets.UTF_8);
                    int colon = decoded.indexOf(':');
                    if (colon >= 0) {
                        username = decoded.substring(0, colon);
                        password = decoded.substring(colon + 1);
                    }
                } catch (RuntimeException ignored) {
                    password = null;
                }
            }
        }
        if (password == null) {
            String value = query.get("password");
            if (value != null) {
                username = query.getOrDefault("user",
                        query.getOrDefault("username", device.name));
                password = value;
            }
        }
        if (password == null) {
            exchange.getResponseHeaders().set("WWW-Authenticate",
                    "Basic realm=\"Huawei360\"");
            sendJson(exchange, 401, error("authentication required"));
            return false;
        }
        if (username != null && !username.isEmpty() && !username.equals(device.name)) {
            sendJson(exchange, 403, error("wrong device name"));
            return false;
        }
        JSONObject params = new JSONObject();
        params.put("passwordHash", passwordHash(password));
        Command command = device.enqueue("verify_password", params, true, true);
        if (!command.await(30000L)) {
            sendJson(exchange, 504, error("device did not answer"));
            return false;
        }
        if (!command.ok || command.result == null
                || !command.result.optBoolean("match", false)) {
            sendJson(exchange, 403, error("wrong device password"));
            return false;
        }
        return true;
    }

    private static String passwordHash(String password) {
        String value = password == null ? "" : password;
        if (value.length() == 64 && value.matches("[0-9a-fA-F]{64}")) {
            return value.toLowerCase(Locale.ROOT);
        }
        return sha256Hex(value);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((value == null ? "" : value)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                result.append(Character.forDigit((b >>> 4) & 0xF, 16));
                result.append(Character.forDigit(b & 0xF, 16));
            }
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void handleClientApi(HttpExchange exchange, String path, String method)
            throws IOException {
        String rest = path.substring("/api/client/".length());
        String[] parts = rest.split("/");
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        if (parts.length == 1 && "devices".equals(parts[0])
                && "GET".equalsIgnoreCase(method)) {
            sendJson(exchange, 200, devicesJson());
            return;
        }
        if (parts.length == 1 && "auth".equals(parts[0])
                && "POST".equalsIgnoreCase(method)) {
            authenticateClient(exchange);
            return;
        }
        if (parts.length >= 3 && "devices".equals(parts[0])) {
            String name = decode(parts[1]);
            DeviceState device = devices.get(name);
            if (device == null) {
                sendJson(exchange, 404, error("device not found"));
                return;
            }
            if (parts.length == 3 && "files".equals(parts[2])
                    && "GET".equalsIgnoreCase(method)) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                Command listCommand = device.enqueue("list_files", new JSONObject(),
                        false, false);
                if (!listCommand.await(30000)) {
                    sendJson(exchange, 504, error("device did not answer"));
                    return;
                }
                if (!listCommand.ok || listCommand.result == null) {
                    sendJson(exchange, 502, error("list_files failed"));
                    return;
                }
                sendJson(exchange, 200, listCommand.result);
                return;
            }
            if (parts.length == 3 && "command".equals(parts[2])
                    && "POST".equalsIgnoreCase(method)) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                clientCommand(exchange, device);
                return;
            }
            if (parts.length == 3 && "download".equals(parts[2])
                    && "GET".equalsIgnoreCase(method)) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                downloadFile(exchange, device, query.get("name"));
                return;
            }
            if (parts.length == 4 && "fs".equals(parts[2])) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                String action = parts[3];
                if ("upload".equals(action) && "POST".equalsIgnoreCase(method)) {
                    String fileName = query.getOrDefault("name", "");
                    if (!validFileName(fileName)) {
                        sendJson(exchange, 400, error("bad file name"));
                        return;
                    }
                    File dir = new File(new File(uploadsDir, safeName(name)), "fs_up");
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    File file = new File(dir, fileName);
                    try (InputStream input = exchange.getRequestBody()) {
                        Files.copy(input, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                    JSONObject response = new JSONObject();
                    response.put("ok", true);
                    response.put("name", fileName);
                    response.put("size", file.length());
                    sendJson(exchange, 200, response);
                    return;
                }
                if ("download".equals(action)
                        && ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))) {
                    String fileName = query.getOrDefault("name", "");
                    if (!validFileName(fileName)) {
                        sendJson(exchange, 400, error("bad file name"));
                        return;
                    }
                    File dir = new File(new File(uploadsDir, safeName(name)), "fs");
                    File file = new File(dir, fileName);
                    if (!file.isFile()) {
                        sendJson(exchange, 404, error("fs file not found"));
                        return;
                    }
                    sendStoredFile(exchange, file, fileName);
                    return;
                }
                if ("delete".equals(action) && "POST".equalsIgnoreCase(method)) {
                    String fileName = query.getOrDefault("name", "");
                    if (!validFileName(fileName)) {
                        sendJson(exchange, 400, error("bad file name"));
                        return;
                    }
                    String kind = query.getOrDefault("kind", "fs");
                    if (!"fs".equals(kind) && !"fs_up".equals(kind)) {
                        kind = "fs";
                    }
                    File dir = new File(new File(uploadsDir, safeName(name)), kind);
                    File file = new File(dir, fileName);
                    boolean deleted = file.isFile() && file.delete();
                    if (deleted) {
                        final File target = file;
                        device.uploads.removeIf(u -> u.file != null && u.file.equals(target));
                    }
                    JSONObject response = new JSONObject();
                    response.put("ok", true);
                    response.put("deleted", deleted);
                    sendJson(exchange, 200, response);
                    return;
                }
                sendJson(exchange, 400, error("bad fs action"));
                return;
            }
            if (parts.length == 4 && "stream".equals(parts[2])
                    && ("video".equals(parts[3]) || "video.h264".equals(parts[3]))) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                stream(exchange, device, true);
                return;
            }
            if (parts.length == 4 && "stream".equals(parts[2])
                    && ("audio".equals(parts[3]) || "audio.aac".equals(parts[3]))) {
                if (!clientTokenValid(name, query.get("token"))) {
                    sendJson(exchange, 403, error("auth required"));
                    return;
                }
                stream(exchange, device, false);
                return;
            }
        }
        sendJson(exchange, 404, error("unknown client API"));
    }

    private void authenticateClient(HttpExchange exchange) throws IOException {
        JSONObject body = new JSONObject(readBody(exchange));
        String name = body.optString("device", "");
        String passwordHash = body.optString("devicePasswordHash", "");
        String clientPasswordHash = body.optString("clientPasswordHash", "");
        DeviceState device = devices.get(name);
        if (device == null || !device.isOnline()) {
            sendJson(exchange, 404, error("device offline"));
            return;
        }
        JSONObject params = new JSONObject();
        params.put("passwordHash", passwordHash);
        Command command = device.enqueue("verify_password", params, true, true);
        if (!command.await(30000)) {
            sendJson(exchange, 504, error("device did not answer"));
            return;
        }
        if (!command.ok || command.result == null
                || !command.result.optBoolean("match", false)) {
            sendJson(exchange, 403, error("wrong device password"));
            return;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        clientSessions.put(token, new ClientSession(name, clientPasswordHash));
        JSONObject response = new JSONObject();
        response.put("ok", true);
        response.put("token", token);
        response.put("device", name);
        response.put("controlPort", controlPort);
        response.put("videoPort", videoPort);
        response.put("relayPort", controlPort);
        response.put("streamPort", videoPort);
        sendJson(exchange, 200, response);
    }

    private void clientCommand(HttpExchange exchange, DeviceState device) throws IOException {
        JSONObject body = new JSONObject(readBody(exchange));
        String type = body.optString("type", "").trim();
        JSONObject params = body.optJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }
        if (type.isEmpty() || "verify_password".equalsIgnoreCase(type)
                || "auth".equalsIgnoreCase(type)) {
            sendJson(exchange, 400, error("bad command"));
            return;
        }
        Command command = device.enqueue(type, params, false, false);
        String lowerType = type.toLowerCase(Locale.ROOT);
        long timeoutMs = ("fs_fetch".equals(lowerType) || "fs_put".equals(lowerType)
                || "fs_find_apks".equals(lowerType)) ? 300000L : 120000L;
        if (!command.await(timeoutMs)) {
            sendJson(exchange, 504, error("command timeout"));
            return;
        }
        JSONObject response = command.toJson();
        response.put("ok", command.ok);
        sendJson(exchange, 200, response);
    }

    private void downloadFile(HttpExchange exchange, DeviceState device, String requestedName)
            throws IOException {
        if (!validFileName(requestedName)) {
            sendJson(exchange, 400, error("bad file name"));
            return;
        }
        JSONObject params = new JSONObject();
        params.put("file", requestedName);
        Command command = device.enqueue("send_file", params, false, false);
        if (!command.await(120000)) {
            sendJson(exchange, 504, error("device did not send file"));
            return;
        }
        if (!command.ok) {
            sendJson(exchange, 502, error("device refused file"));
            return;
        }
        UploadInfo upload = findUpload(device, requestedName);
        if (upload == null) {
            sendJson(exchange, 404, error("uploaded file not found"));
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", mimeType(upload.file.getName()));
        exchange.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"" + upload.file.getName() + "\"");
        long length = upload.file.length();
        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, length);
        try (FileInputStream input = new FileInputStream(upload.file);
             OutputStream output = exchange.getResponseBody()) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    output.write(buffer, 0, read);
                }
            }
        }
    }

    private void stream(HttpExchange exchange, DeviceState device, boolean video) throws IOException {
        if (video && device.videoSocket == null) {
            sendJson(exchange, 503, error("video not active"));
            return;
        }
        if (!video && !"aac".equalsIgnoreCase(device.audio)) {
            sendJson(exchange, 404, error("audio not active"));
            return;
        }
        StreamSubscriber subscriber = new StreamSubscriber(video, video ? 64 : 512);
        if (video) {
            device.videoSubscribers.add(subscriber);
        } else {
            device.audioSubscribers.add(subscriber);
        }
        addCors(exchange);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Content-Type", video ? "video/h264" : "audio/aac");
        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            device.videoSubscribers.remove(subscriber);
            device.audioSubscribers.remove(subscriber);
            return;
        }
        try {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                while (running && !subscriber.closed) {
                    byte[] payload = subscriber.poll();
                    if (payload == null) {
                        continue;
                    }
                    output.write(payload);
                    output.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        } finally {
            subscriber.close();
            if (video) {
                device.videoSubscribers.remove(subscriber);
            } else {
                device.audioSubscribers.remove(subscriber);
            }
            exchange.close();
        }
    }

    /** Отдать сохранённый файл (передача файлового менеджера). */
    private void sendStoredFile(HttpExchange exchange, File file, String fileName)
            throws IOException {
        String baseName = fileName == null ? file.getName() : fileName;
        exchange.getResponseHeaders().set("Content-Type", mimeType(baseName));
        exchange.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"" + baseName.replace("\"", "") + "\"");
        long length = file.length();
        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, length);
        try (InputStream input = new FileInputStream(file);
             OutputStream output = exchange.getResponseBody()) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    output.write(buffer, 0, read);
                }
            }
        }
    }

    private boolean clientTokenValid(String device, String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        ClientSession session = clientSessions.get(token);
        return session != null && session.device.equals(device);
    }

    private JSONObject devicesJson() {
        JSONObject result = new JSONObject();
        JSONArray array = new JSONArray();
        for (DeviceInfo info : getDeviceInfos()) {
            JSONObject object = new JSONObject();
            object.put("name", info.name);
            object.put("online", info.online);
            object.put("video", info.video);
            object.put("audio", info.audioCodec);
            object.put("audioActive", info.audio);
            object.put("width", info.width);
            object.put("height", info.height);
            object.put("fps", info.fps);
            object.put("lastSeen", info.lastSeen);
            object.put("uploads", info.uploads);
            object.put("telemetry", new JSONObject(info.telemetry));
            array.put(object);
        }
        result.put("devices", array);
        return result;
    }

    private JSONObject uploadsJson(DeviceState device) {
        JSONObject result = new JSONObject();
        JSONArray array = new JSONArray();
        for (UploadInfo upload : getUploads(device.name)) {
            JSONObject object = new JSONObject();
            object.put("kind", upload.kind);
            object.put("name", upload.name);
            object.put("size", upload.size);
            object.put("time", upload.time);
            array.put(object);
        }
        result.put("files", array);
        return result;
    }

    private UploadInfo findUpload(DeviceState device, String name) {
        UploadInfo best = null;
        for (UploadInfo upload : device.uploads) {
            if (upload.name.equals(name) && (best == null || upload.time >= best.time)) {
                best = upload;
            }
        }
        return best;
    }

    private static byte[] extractParameterSets(byte[] data) {
        ByteArrayOutputStream config = new ByteArrayOutputStream();
        int index = 0;
        while (index + 4 < data.length) {
            int start = -1;
            int length = 0;
            if (data[index] == 0 && data[index + 1] == 0 && data[index + 2] == 1) {
                start = index + 3;
                length = 3;
            } else if (index + 5 < data.length && data[index] == 0
                    && data[index + 1] == 0 && data[index + 2] == 0
                    && data[index + 3] == 1) {
                start = index + 4;
                length = 4;
            }
            if (start < 0) {
                index++;
                continue;
            }
            int end = data.length;
            for (int i = start; i + 2 < data.length; i++) {
                if (data[i] == 0 && data[i + 1] == 0
                        && (data[i + 2] == 1 || (data[i + 2] == 0
                        && i + 3 < data.length && data[i + 3] == 1))) {
                    end = i;
                    break;
                }
            }
            int type = data[start] & 0x1F;
            if (type == 7 || type == 8) {
                config.write(data, index, length + (end - start));
            }
            index = end;
        }
        return config.toByteArray();
    }

    private static String readLine(InputStream input, int max) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int read;
        while ((read = input.read()) >= 0) {
            if (read == '\n') {
                return output.toString("UTF-8");
            }
            if (read != '\r') {
                output.write(read);
            }
            if (output.size() > max) {
                throw new IOException("line too long");
            }
        }
        return output.size() == 0 ? null : output.toString("UTF-8");
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    output.write(buffer, 0, read);
                    if (output.size() > 2 * 1024 * 1024) {
                        throw new IOException("body too large");
                    }
                }
            }
            return output.toString("UTF-8");
        }
    }

    private static void sendJson(HttpExchange exchange, int code, JSONObject body)
            throws IOException {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        addCors(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, data.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(data);
        }
    }

    private static void addCors(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers",
                "Content-Type, X-CV60-Token");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods",
                "GET, POST, OPTIONS");
    }

    private static JSONObject error(String message) {
        JSONObject object = new JSONObject();
        object.put("ok", false);
        object.put("error", message == null ? "error" : message);
        return object;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> result = new ConcurrentHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            result.put(decode(key), decode(value));
        }
        return result;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }

    private static boolean validFileName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 200
                && !name.contains("/") && !name.contains("\\") && !name.contains("..");
    }

    private static String safeName(String value) {
        if (value == null || value.isEmpty()) {
            return "file";
        }
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                result.append(c);
            } else {
                result.append('_');
            }
        }
        return result.toString();
    }

    private static String mimeType(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        return "application/octet-stream";
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void log(String message) {
        System.out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + message);
    }
}
