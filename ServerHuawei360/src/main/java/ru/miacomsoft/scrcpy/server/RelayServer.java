package ru.miacomsoft.scrcpy.server;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Relay-сервер: единый TCP-порт для control и data-каналов.
 */
public final class RelayServer {

    private final ServerConfig config;
    private final DeviceRegistry registry = new DeviceRegistry();
    private final Map<String, PendingWebTunnel> webTunnelWaiters = new ConcurrentHashMap<>();

    private static final class PendingWebTunnel {
        final String device;
        final int targetPort;
        final CompletableFuture<Socket> dataSocket = new CompletableFuture<>();

        PendingWebTunnel(String device, int targetPort) {
            this.device = device;
            this.targetPort = targetPort;
        }
    }

    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private Thread acceptThread;

    private ScheduledExecutorService scheduler;
    private ExecutorService bridgePool;

    public RelayServer(ServerConfig config) {
        this.config = config;
    }

    public DeviceRegistry registry() {
        return registry;
    }

    public ServerConfig config() {
        return config;
    }

    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    public void log(String message) {
        System.out.println("[" + java.time.LocalTime.now() + "] [relay] " + message);
    }

    // ==================================================================
    // Web reverse-proxy tunnels
    // ==================================================================

    public boolean isAndroidRegistered(String device) {
        return registry.findAndroid(device) != null;
    }

    /**
     * Verifies a web URL credential against the Scrcpy agent registration.
     * The client may send the literal device password, its SHA-256 in hex
     * (the desktop client's saved form), or AuthUtil's Base64 SHA-256.
     */
    public boolean verifyAndroidPassword(String device, String presented) {
        RegisteredAndroid android = registry.findAndroid(device);
        if (android == null || presented == null) {
            return false;
        }
        String stored = android.passHash();
        if (stored == null || stored.isEmpty()) {
            return false;
        }
        if (presented.matches("[0-9a-fA-F]{64}")) {
            try {
                byte[] hash = new byte[32];
                for (int i = 0; i < 32; i++) {
                    hash[i] = (byte) Integer.parseInt(
                            presented.substring(i * 2, i * 2 + 2), 16);
                }
                return AuthUtil.safeEquals(Base64.getEncoder().encodeToString(hash), stored);
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        if (presented.length() == 44 && AuthUtil.safeEquals(presented, stored)) {
            return true;
        }
        return AuthUtil.verify(presented, stored);
    }

    public Socket openWebTunnel(String device, int targetPort) throws IOException {
        if (targetPort < 1 || targetPort > 65535) {
            throw new IOException("invalid web port");
        }
        RegisteredAndroid android = registry.findAndroid(device);
        if (android == null) {
            throw new IOException("device not registered");
        }
        String tunnelId = UUID.randomUUID().toString().replace("-", "");
        PendingWebTunnel pending = new PendingWebTunnel(device, targetPort);
        webTunnelWaiters.put(tunnelId, pending);
        boolean sent = android.control().send(
                MessageUtil.webTunnelRequest(tunnelId, targetPort));
        if (!sent) {
            webTunnelWaiters.remove(tunnelId, pending);
            throw new IOException("cannot ask Android to open web tunnel");
        }
        try {
            return pending.dataSocket.get(15, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            webTunnelWaiters.remove(tunnelId, pending);
            throw new IOException("web tunnel timeout");
        } catch (ExecutionException e) {
            webTunnelWaiters.remove(tunnelId, pending);
            String reason = e.getCause() == null ? "failed" : e.getCause().getMessage();
            throw new IOException("web tunnel failed: " + reason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            webTunnelWaiters.remove(tunnelId, pending);
            throw new IOException("web tunnel interrupted");
        }
    }

    public void failWebTunnel(String tunnel, String reason) {
        if (tunnel == null || tunnel.isEmpty()) {
            return;
        }
        PendingWebTunnel pending = webTunnelWaiters.remove(tunnel);
        if (pending != null) {
            pending.dataSocket.completeExceptionally(
                    new IOException(reason == null ? "web tunnel failed" : reason));
        }
    }

    // ==================================================================
    // Старт / стоп
    // ==================================================================

    public void start() throws IOException {
        registry.setListener(new RegistryListener());
        scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "relay-scheduler");
            t.setDaemon(true);
            return t;
        });
        bridgePool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "relay-bridge");
            t.setDaemon(true);
            return t;
        });

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(config.getBindAddress(), config.getPort()), config.getBacklog());
        this.serverSocket = ss;
        this.running = true;

        scheduler.scheduleAtFixedRate(this::idleSweepSafe, 60, 60, TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::androidLivenessSafe, 10, 5, TimeUnit.SECONDS);

        Thread t = new Thread(this::acceptLoop, "relay-accept");
        t.setDaemon(true);
        this.acceptThread = t;
        t.start();
    }

    /**
     * Фактический локальный порт, на котором слушает relay. Нужен, когда
     * сервер запускает relay на loopback-порту 0 и выставляет один внешний
     * порт управления (HTTP + relay) через мультиплексор.
     */
    public int getLocalPort() {
        ServerSocket ss = this.serverSocket;
        return ss == null ? -1 : ss.getLocalPort();
    }

    public void stop() {
        if (!running) return;
        running = false;
        log("Остановка сервера…");

        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }

        for (RegisteredWindows w : registry.allWindows()) {
            registry.removeWindows(w, "server_shutdown");
        }
        for (RegisteredAndroid a : registry.allAndroids()) {
            registry.removeAndroid(a, "server_shutdown");
        }
        for (PendingWebTunnel pending : webTunnelWaiters.values()) {
            pending.dataSocket.completeExceptionally(
                    new IOException("relay shutting down"));
        }
        webTunnelWaiters.clear();

        if (scheduler != null) scheduler.shutdownNow();
        if (bridgePool != null) bridgePool.shutdownNow();
        log("Сервер остановлен.");
    }

    // ==================================================================
    // Accept
    // ==================================================================

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                sock.setTcpNoDelay(true);
                sock.setKeepAlive(true);
                Thread t = new Thread(() -> handleConnection(sock), "relay-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    log("accept error: " + e.getMessage());
                }
                return;
            }
        }
    }

    // ==================================================================
    // Диспетчеризация первого сообщения
    // ==================================================================

    private void handleConnection(Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            String firstLine = readLineRaw(in);
            if (firstLine == null || firstLine.isEmpty()) {
                closeSilently(sock);
                return;
            }
            JSONObject first = MessageUtil.parse(firstLine);
            if (first == null) {
                closeSilently(sock);
                return;
            }
            String type = MessageUtil.type(first);

            if (MessageUtil.T_OPEN_CHANNEL.equals(type)) {
                handleDataChannel(sock, first);
            } else if (MessageUtil.T_WEB_TUNNEL_OPEN.equals(type)) {
                handleWebTunnelOpen(sock, first);
            } else if (MessageUtil.T_REGISTER_ANDROID.equals(type) || MessageUtil.T_REGISTER_WIN.equals(type)) {
                ControlConnection cc = new ControlConnection(sock);
                ControlSession session = new ControlSession(this, cc, first);
                session.start();
            } else {
                log("Неизвестное первое сообщение: " + type);
                closeSilently(sock);
            }
        } catch (IOException e) {
            closeSilently(sock);
        }
    }

    // ==================================================================
    // Data-канал
    // ==================================================================

    private void handleDataChannel(Socket sock, JSONObject msg) {
        String sessionId = MessageUtil.optString(msg, "session", "");
        int channel = MessageUtil.optInt(msg, "channel", -1);
        String side = MessageUtil.optString(msg, "side", "");

        if (sessionId.isEmpty() || channel < 0) {
            sendAndClose(sock, MessageUtil.channelErr("bad_request"));
            return;
        }

        Session session = registry.findSession(sessionId);
        if (session == null || session.isClosed()) {
            sendAndClose(sock, MessageUtil.channelErr("session_not_found"));
            return;
        }
        if (session.state() != Session.State.ACTIVE) {
            sendAndClose(sock, MessageUtil.channelErr("session_not_active"));
            return;
        }

        ChannelSlot slot = session.getOrCreateChannel(channel);

        ChannelSlot.AttachResult result;
        boolean isWin = false;

        if ("android".equals(side)) {
            result = slot.attachAndroid(sock);
        } else if ("win".equals(side)) {
            result = slot.attachWindows(sock);
            isWin = true;
        } else {
            // Fallback: Windows всегда приходит первым (инициирует adb connect).
            if (slot.windowsSocket() == null) {
                result = slot.attachWindows(sock);
                isWin = true;
            } else if (slot.androidSocket() == null) {
                result = slot.attachAndroid(sock);
            } else {
                sendAndClose(sock, MessageUtil.channelErr("rejected"));
                return;
            }
        }

        if (result == ChannelSlot.AttachResult.REJECTED) {
            sendAndClose(sock, MessageUtil.channelErr("rejected"));
            return;
        }

        // Между attach и подтверждением сессию могли закрыть.
        // Если это произошло — закрываем слот и сообщаем ошибкой.
        if (session.isClosed()) {
            slot.close();
            session.removeChannel(channel);
            sendAndClose(sock, MessageUtil.channelErr("session_not_found"));
            return;
        }

        // Подтверждаем канал этому сокету
        boolean ok = sendRaw(sock, MessageUtil.channelOk(sessionId, channel));
        if (!ok) {
            // Не удалось подтвердить — слот закрываем и убираем из Session.channels,
            // иначе повторный open_channel с тем же номером получит мёртвый слот.
            slot.close();
            session.removeChannel(channel);
            return;
        }

        if (result == ChannelSlot.AttachResult.WAITING) {
            // Партнёр ещё не подключился
            scheduleChannelWatchdog(slot);
            serverLogChannel(session, channel, side, "WAITING");

            // ВАЖНО: если это Windows-клиент, мы должны попросить Android открыть парный канал!
            if (isWin) {
                session.android().control().send(MessageUtil.channelRequest(sessionId, channel));
            }
        } else {
            // Пара сложилась — запускаем прозрачный мост
            bridgePool.submit(() -> new ChannelBridge(slot).run());
            serverLogChannel(session, channel, side, "PAIRED");
        }
    }

    private void handleWebTunnelOpen(Socket sock, JSONObject msg) {
        String tunnel = MessageUtil.optString(msg, "tunnel", "");
        String device = MessageUtil.optString(msg, "device", "");
        PendingWebTunnel pending = tunnel.isEmpty()
                ? null : webTunnelWaiters.remove(tunnel);
        if (pending == null
                || (!device.isEmpty() && !device.equals(pending.device))) {
            log("web tunnel rejected: tunnel=" + tunnel + " device=" + device);
            closeSilently(sock);
            return;
        }
        if (!pending.dataSocket.complete(sock)) {
            closeSilently(sock);
        } else {
            log("web tunnel paired: " + device + " -> 127.0.0.1:" + pending.targetPort);
        }
    }

    private void scheduleChannelWatchdog(ChannelSlot slot) {
        scheduler.schedule(() -> {
            if (slot.closeIfWaiting()) {
                slot.owner().removeChannel(slot.channelNumber());
                log("watchdog: канал " + slot + " закрыт (пара не пришла)");
            }
        }, config.getChannelPairTimeoutMs(), TimeUnit.MILLISECONDS);
    }

    private void serverLogChannel(Session session, int channel, String side, String state) {
        log("channel " + state + ": session=" + session.id()
                + " #" + channel + " side=" + (side.isEmpty() ? "?" : side));
    }

    // ==================================================================
    // Idle sweep
    // ==================================================================

    /**
     * Обёртка, чтобы {@link RuntimeException} не убивал {@code scheduleAtFixedRate}
     * (по контракту Executors при исключении периодическая задача отменяется).
     */
    private void idleSweepSafe() {
        try {
            idleSweep();
        } catch (RuntimeException e) {
            log("idleSweep error: " + e);
        }
    }

    private void idleSweep() {
        long now = System.currentTimeMillis();
        long timeout = config.getSessionIdleTimeoutMs();
        for (Session s : registry.allSessions()) {
            if (now - s.lastActivity() > timeout) {
                log("idle: закрываю session=" + s.id());
                // Уведомления (disconnected для ACTIVE) отправит closeSessionInternal.
                // Дублировать здесь не нужно.
                s.windows().endConnect();
                registry.closeSession(s, "idle_timeout");
            }
        }
    }

    private void androidLivenessSafe() {
        try {
            androidLiveness();
        } catch (RuntimeException e) {
            log("androidLiveness error: " + e);
        }
    }

    private void androidLiveness() {
        long now = System.currentTimeMillis();
        long timeout = config.getAndroidHeartbeatTimeoutMs();
        for (RegisteredAndroid android : registry.allAndroids()) {
            if (now - android.lastActivity() > timeout) {
                log("Android heartbeat timeout: " + android.name());
                registry.removeAndroid(android, "heartbeat_timeout");
            }
        }
    }

    // ==================================================================
    // Listener реестра — рассылка device_list_changed
    // ==================================================================

    private final class RegistryListener implements DeviceRegistry.Listener {
        @Override public void onAndroidRegistered(RegisteredAndroid a) {
            broadcastDeviceListChanged();
        }
        @Override public void onAndroidRemoved(RegisteredAndroid a) {
            broadcastDeviceListChanged();
        }
        @Override public void onWindowsRegistered(RegisteredWindows w) { }
        @Override public void onWindowsRemoved(RegisteredWindows w) { }
        @Override public void onSessionCreated(Session s) { }
        @Override public void onSessionRemoved(Session s) { }
    }

    private void broadcastDeviceListChanged() {
        JSONObject msg = MessageUtil.deviceListChanged();
        for (RegisteredWindows w : registry.allWindows()) {
            w.control().send(msg);
        }
    }

    // ==================================================================
    // Утилиты
    // ==================================================================

    private static String readLineRaw(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return buf.toString(StandardCharsets.UTF_8);
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private boolean sendRaw(Socket sock, JSONObject obj) {
        try {
            sock.getOutputStream().write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void sendAndClose(Socket sock, JSONObject obj) {
        sendRaw(sock, obj);
        closeSilently(sock);
    }

    private static void closeSilently(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
