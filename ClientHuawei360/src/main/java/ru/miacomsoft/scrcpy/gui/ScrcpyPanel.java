package ru.miacomsoft.scrcpy.gui;

import ru.miacomsoft.scrcpy.net.LocalAdbBridge;
import ru.miacomsoft.scrcpy.net.RelayClient;
import ru.miacomsoft.scrcpy.util.Config;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JToolBar;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Window;
import java.io.File;
import java.io.IOException;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Главное окно Windows-клиента.
 * <p>
 * Изменения по сравнению с предыдущей версией:
 * <ul>
 *   <li>{@link #resolveAdbPath()} — ищет {@code adb.exe} рядом со {@code scrcpy.exe}
 *       (папка scrcpy-win64 обычно содержит и scrcpy.exe, и adb.exe). Раньше
 *       запуск шёл по голому {@code "adb"}, и если папка scrcpy не была в PATH,
 *       {@code adb connect / wait-for-device} падали с
 *       {@code CreateProcess error=2}, после чего scrcpy падал с кодом 1.</li>
 *   <li>В команду scrcpy добавлен {@code --adb=<путь>}, чтобы scrcpy.exe
 *       использовал тот же adb.exe, что и мы, независимо от PATH.</li>
 *   <li>Поля {@link #relay} и {@link #bridge} объявлены {@code volatile}, и
 *       {@link #closeNetworkQuiet()} обнуляет их <b>до</b> вызова {@code close()}.
 *       Это устраняет гонку «Address already in use: bind» из лога: колбэк
 *       {@code onConnectionLost}, приходящий из фонового потока
 *       {@link RelayClient}, больше не запускает реконнект после явного закрытия.</li>
 * </ul>
 */
public class ScrcpyPanel extends JPanel {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    private final Config config = Config.load();
    private final Supplier<String> defaultDevicePassword;

    private final DefaultTableModel tableModel = new DefaultTableModel(
            new Object[]{"Устройство", "Онлайн", "Инфо"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable deviceTable = new JTable(tableModel);

    private final JButton settingsBtn = new JButton("Настройки");
    private final JButton refreshBtn = new JButton("Обновить");
    private final JButton connectBtn = new JButton("Подключиться");
    private final JButton disconnectBtn = new JButton("Отключиться");

    private final JLabel statusLabel = new JLabel(" ");
    private final JTextArea logArea = new JTextArea(6, 80);

    // --- сетевые компоненты ---
    // volatile: доступ из фонового потока RelayClient (onConnectionLost) и EDT.
    private volatile RelayClient relay;
    private volatile LocalAdbBridge bridge;
    private ConnectDialog activeConnectDialog;
    private volatile Process scrcpyProcess;
    private volatile String sessionDevice;
    private final AtomicLong sessionEndSerial = new AtomicLong();

    // --- состояние ---
    private final List<RelayClient.DeviceInfo> devices = new ArrayList<>();
    private volatile boolean exiting = false;

    /** Один auto-reconnect в полёте за раз. */
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempt = new AtomicInteger(0);
    /** Защита от параллельных connectRelayAndBridge. */
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    /** Нужно переподключиться к новому адресу relay после текущей попытки. */
    private final AtomicBoolean endpointUpdatePending = new AtomicBoolean(false);

    public ScrcpyPanel(Supplier<String> defaultDevicePassword) {
        this.defaultDevicePassword = defaultDevicePassword;
        buildUi();

        if (config.isConfigured()) {
            SwingUtilities.invokeLater(() -> connectRelayAndBridge(true));
        } else {
            setStatus("Настройте подключение (кнопка «Настройки»).");
            appendLog("Конфигурация не задана. Откройте «Настройки».");
        }
    }

    // ==================================================================
    // UI
    // ==================================================================

    private void buildUi() {
        JToolBar toolbar = new JToolBar();
        toolbar.setFloatable(false);
        toolbar.add(settingsBtn);
        toolbar.addSeparator();
        toolbar.add(refreshBtn);
        toolbar.addSeparator();
        toolbar.add(connectBtn);
        toolbar.add(disconnectBtn);

        settingsBtn.addActionListener(e -> onSettings());
        refreshBtn.addActionListener(e -> onRefresh());
        connectBtn.addActionListener(e -> onConnect());
        disconnectBtn.addActionListener(e -> onDisconnect());

        deviceTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        deviceTable.setRowHeight(22);
        deviceTable.getSelectionModel().addListSelectionListener(e -> updateButtons());
        JScrollPane tableScroll = new JScrollPane(deviceTable);

        logArea.setEditable(false);
        logArea.setFont(new java.awt.Font("Monospaced", java.awt.Font.PLAIN, 12));
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(BorderFactory.createTitledBorder("Лог"));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, logScroll);
        split.setDividerLocation(260);
        split.setResizeWeight(0.7);

        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        statusBar.add(statusLabel, BorderLayout.WEST);

        setLayout(new BorderLayout());
        add(toolbar, BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);
        add(statusBar, BorderLayout.SOUTH);

        updateButtons();
    }

    private void updateButtons() {
        RelayClient r = relay;
        boolean connected = r != null && r.isConnected();
        boolean hasSession = connected && r.getCurrentSession() != null;
        boolean hasSelection = deviceTable.getSelectedRow() >= 0;

        refreshBtn.setEnabled(connected);
        connectBtn.setEnabled(connected && hasSelection && !hasSession);
        disconnectBtn.setEnabled(hasSession);
        settingsBtn.setEnabled(true);
    }

    // ==================================================================
    // Установка / закрытие сети
    // ==================================================================

    /**
     * Открывает relay-соединение и поднимает локальный ADB-форвардер.
     * Сетевые операции выполняются в фоновом потоке; EDT не блокируется.
     * По завершении поля {@link #relay} и {@link #bridge} выставляются
     * через {@code invokeLater}.
     *
     * @param showErrorDialog показывать модальный диалог при ошибке
     *                        (только для явных пользовательских действий:
     *                        старт приложения, «Настройки»)
     */
    private void connectRelayAndBridge(boolean showErrorDialog) {
        if (exiting) return;
        if (!connecting.compareAndSet(false, true)) return;

        final String relayHost = config.getRelayHost();
        final int relayPort = config.getRelayPort();
        appendLog("Подключение к relay " + relayHost + ":" + relayPort + "…");
        setStatus("Подключение к relay " + relayHost + ":" + relayPort + "…");

        Thread t = new Thread(() -> {
            RelayClient newRelay = null;
            LocalAdbBridge newBridge = null;
            try {
                newRelay = new RelayClient(
                        relayHost,
                        relayPort,
                        config.getClientName(),
                        config.getClientPassword(),
                        new RelayListener());
                newRelay.connect(); // бросит IOException при провале регистрации

                newBridge = new LocalAdbBridge(newRelay, config.getLocalPort(), new BridgeListener());
                newBridge.start();
            } catch (Exception e) {
                RelayClient finalRelay = newRelay;
                SwingUtilities.invokeLater(() -> {
                    connecting.set(false);
                    setStatus("Не удалось подключиться к relay: " + e.getMessage());
                    appendLog("Ошибка подключения к relay: " + e.getMessage());
                    if (finalRelay != null) {
                        try { finalRelay.close(); } catch (RuntimeException ignored) {}
                    }
                    if (endpointUpdatePending.getAndSet(false)) {
                        connectRelayAndBridge(showErrorDialog);
                        return;
                    }
                    if (showErrorDialog) {
                        JOptionPane.showMessageDialog(this,
                                "Не удалось подключиться к relay:\n" + e.getMessage(),
                                "Ошибка", JOptionPane.ERROR_MESSAGE);
                    } else {
                        reconnecting.set(false);
                        scheduleReconnect();
                    }
                });
                return;
            }

            RelayClient finalRelay = newRelay;
            LocalAdbBridge finalBridge = newBridge;
            SwingUtilities.invokeLater(() -> {
                connecting.set(false);
                if (endpointUpdatePending.getAndSet(false)) {
                    // Текущая попытка уже к устаревшему адресу — закрываем её
                    // и сразу подключаемся к новому.
                    try { finalRelay.close(); } catch (RuntimeException ignored) {}
                    try { finalBridge.close(); } catch (RuntimeException ignored) {}
                    closeNetworkQuiet();
                    reconnectAttempt.set(0);
                    reconnecting.set(false);
                    connectRelayAndBridge(showErrorDialog);
                    return;
                }
                reconnectAttempt.set(0);
                reconnecting.set(false);

                // Заменяем сетевые компоненты только после успешного старта.
                closeNetworkQuiet();
                relay = finalRelay;
                bridge = finalBridge;

                setStatus("Подключено к relay. Локальный ADB: 127.0.0.1:" + config.getLocalPort());
                appendLog("Регистрация на relay прошла успешно.");
                appendLog("Локальный ADB-форвардер: 127.0.0.1:" + config.getLocalPort());

                updateButtons();
                onRefresh();
            });
        }, "relay-connect");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Планирует auto-reconnect с backoff. Не более одной попытки в полёте.
     */
    private void scheduleReconnect() {
        if (exiting) return;
        if (!reconnecting.compareAndSet(false, true)) return;

        int attempt = reconnectAttempt.incrementAndGet();
        long delayMs = Math.min(30_000L, 3_000L * attempt);
        appendLog("Переподключение через " + (delayMs / 1000) + " с (попытка " + attempt + ")…");
        setStatus("Переподключение к relay через " + (delayMs / 1000) + " с…");

        Thread t = new Thread(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                reconnecting.set(false);
                return;
            }
            SwingUtilities.invokeLater(() -> {
                if (exiting) {
                    reconnecting.set(false);
                    return;
                }
                reconnecting.set(false);
                connectRelayAndBridge(false);
            });
        }, "relay-reconnect");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Немедленное закрытие сети. Обнуляет поля до close(), чтобы
     * {@code onConnectionLost}, приходящий из фонового потока RelayClient,
     * не запускал реконнект после явного закрытия.
     */
    private void closeNetwork() {
        closeNetworkQuiet();
        updateButtons();
    }

    /**
     * Обнуляет {@link #bridge} и {@link #relay} ДО вызова {@code close()}.
     * Это важно: {@link RelayClient#close()} может синхронно/асинхронно
     * вызвать {@code onConnectionLost}, и обработчик увидит {@code relay == null},
     * а значит не запустит лишний реконнект (иначе — гонка и
     * {@code Address already in use: bind} на локальном порту).
     */
    private void closeNetworkQuiet() {
        LocalAdbBridge b = bridge;
        RelayClient r = relay;
        bridge = null;
        relay = null;
        sessionDevice = null;
        if (b != null) {
            try { b.close(); } catch (RuntimeException ignored) {}
        }
        if (r != null) {
            try { r.close(); } catch (RuntimeException ignored) {}
        }
    }

    public void shutdown() {
        exiting = true;
        killScrcpy();
        RelayClient r = relay;
        if (r != null && r.getCurrentSession() != null) {
            try { r.requestDisconnect(); } catch (RuntimeException ignored) {}
        }
        closeNetwork();
    }

    public void rememberDevicePassword(String deviceName, String password) {
        config.rememberDevicePassword(deviceName, password);
    }

    /**
     * Обновляет адрес relay из адреса сервера. Relay является частью сервера
     * и работает на его порту управления, поэтому отдельная настройка
     * больше не нужна. При изменении текущая сессия переподключается.
     */
    public void updateRelayEndpoint(String host, int port) {
        if (host == null || host.trim().isEmpty() || port <= 0) {
            return;
        }
        final String nextHost = host.trim();
        SwingUtilities.invokeLater(() -> {
            if (exiting) {
                return;
            }
            if (nextHost.equals(config.getRelayHost())
                    && port == config.getRelayPort()) {
                return;
            }
            config.setRelayHost(nextHost);
            config.setRelayPort(port);
            config.save();
            appendLog("Relay-сервер изменён: " + nextHost + ":" + port);
            if (!config.isConfigured()) {
                setStatus("Настройки Scrcpy не заполнены.");
                return;
            }
            endpointUpdatePending.set(true);
            if (connecting.get()) {
                // Текущая попытка завершится и сама переподключится.
                return;
            }
            endpointUpdatePending.set(false);
            closeNetwork();
            reconnectAttempt.set(0);
            reconnecting.set(false);
            connectRelayAndBridge(true);
        });
    }

    /**
     * Программное (без диалога) подключение ADB-сессии к Android-агенту по
     * сохранённому паролю. Используется вкладкой File для доступа к файловой
     * системе устройства. Вызывать из фонового потока.
     */
    public synchronized boolean ensureAdbSession(String deviceName) {
        if (deviceName == null || deviceName.isEmpty()) {
            return false;
        }
        RelayClient r = relay;
        if (r == null || !r.isConnected()) {
            appendLog("ADB: нет соединения с relay");
            return false;
        }
        String activeSession = r.getCurrentSession();
        boolean switched = false;
        if (activeSession != null && !activeSession.isEmpty()
                && !deviceName.equals(sessionDevice)) {
            // File должен работать с камерой, выбранной в списке. В relay
            // одновременно живёт одна сессия, поэтому старую закрываем и
            // ждём подтверждения сервера до запроса новой.
            long serial = sessionEndSerial.get();
            appendLog("ADB: переключение сессии на «" + deviceName + "»");
            try {
                r.requestDisconnect();
            } catch (RuntimeException e) {
                appendLog("ADB: ошибка закрытия старой сессии: " + e.getMessage());
            }
            if (!waitForSessionEnd(serial, 5000L)) {
                appendLog("ADB: сервер не подтвердил закрытие старой сессии");
            }
            sessionDevice = null;
            switched = true;
        }

        String session = r.getCurrentSession();
        boolean newConnection = false;
        if (session == null || session.isEmpty()) {
            if (switched) {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            String password = config.getDevicePassword(deviceName);
            if (password == null) {
                password = "";
            }
            try {
                session = r.requestConnect(deviceName, password)
                        .get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                appendLog("ADB: подключение к «" + deviceName + "» не удалось: " + msg(e));
                return false;
            }
            if (session == null || session.isEmpty()) {
                return false;
            }
            sessionDevice = deviceName;
            newConnection = true;
        } else if (!deviceName.equals(sessionDevice)) {
            // Сессия могла быть установлена вне File. Переподключаем adb,
            // чтобы не остаться на прежнем устройстве.
            sessionDevice = deviceName;
            newConnection = true;
        }

        LocalAdbBridge b = bridge;
        if (b == null || !b.isRunning()) {
            try {
                b = new LocalAdbBridge(r, config.getLocalPort(), new BridgeListener());
                b.start();
                bridge = b;
            } catch (IOException e) {
                appendLog("ADB: не удалось запустить локальный мост: " + e.getMessage());
                return false;
            }
        }
        if (newConnection) {
            forceAdbReconnect();
        } else {
            adbConnectLocal();
        }
        final String connectedSession = session;
        SwingUtilities.invokeLater(() -> {
            setStatus("Сессия активна: " + deviceName
                    + " (session=" + connectedSession + ")");
            updateButtons();
        });
        return true;
    }

    private boolean waitForSessionEnd(long serialBefore, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (sessionEndSerial.get() != serialBefore) {
                return true;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return sessionEndSerial.get() != serialBefore;
    }

    private void forceAdbReconnect() {
        try {
            String adbPath = resolveAdbPath();
            String addr = "127.0.0.1:" + config.getLocalPort();
            runProcess(adbPath, "disconnect", addr);
            runProcess(adbPath, "connect", addr);
            runProcessWithTimeout(15000L, adbPath, "-s", addr, "wait-for-device");
        } catch (Exception e) {
            appendLog("ADB: не удалось переподключить локальный adb: " + e.getMessage());
        }
        adbConnectLocal();
    }

    /** Подключить локальный adb к мосту, не разрывая уже активное подключение. */
    private void adbConnectLocal() {
        try {
            String adbPath = resolveAdbPath();
            String addr = "127.0.0.1:" + config.getLocalPort();
            if (isAdbDeviceOnline(adbPath, addr)) {
                return;
            }
            runProcess(adbPath, "connect", addr);
            runProcessWithTimeout(15000L, adbPath, "-s", addr, "wait-for-device");
        } catch (Exception e) {
            appendLog("ADB: adb connect: " + e.getMessage());
        }
    }

    private boolean isAdbDeviceOnline(String adbPath, String addr) {
        try {
            ProcessBuilder pb = new ProcessBuilder(adbPath, "devices");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out;
            try (java.io.InputStream in = p.getInputStream()) {
                out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            p.waitFor(10, TimeUnit.SECONDS);
            for (String line : out.split("\\R")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && parts[0].equals(addr) && "device".equals(parts[1])) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private Window ownerWindow() {
        Window window = SwingUtilities.getWindowAncestor(this);
        return window;
    }

    // ==================================================================
    // Кнопки
    // ==================================================================

    private void onSettings() {
        boolean saved = SettingsDialog.openAndSave(ownerWindow(), config);
        if (!saved) return;

        appendLog("Настройки сохранены, переподключение к relay…");
        // Явное действие пользователя — переспрашиваем сеть.
        closeNetwork();
        connectRelayAndBridge(true);
    }

    private void onRefresh() {
        RelayClient r = relay;
        if (r == null || !r.isConnected()) {
            setStatus("Нет соединения с relay.");
            return;
        }
        setStatus("Запрос списка устройств…");
        r.requestDevices().whenComplete((list, ex) ->
                SwingUtilities.invokeLater(() -> {
                    if (ex != null) {
                        setStatus("Не удалось получить список: " + msg(ex));
                        appendLog("Ошибка запроса списка: " + msg(ex));
                    } else {
                        setStatus("Список устройств обновлён (" + list.size() + ").");
                    }
                }));
    }

    private void onConnect() {
        int row = deviceTable.getSelectedRow();
        if (row < 0) {
            JOptionPane.showMessageDialog(this, "Выберите устройство в таблице.",
                    "Не выбрано", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        String target = String.valueOf(tableModel.getValueAt(row, 0));
        boolean online = "Да".equals(tableModel.getValueAt(row, 1));
        if (!online) {
            JOptionPane.showMessageDialog(this, "Устройство «" + target + "» offline.",
                    "Недоступно", JOptionPane.WARNING_MESSAGE);
            return;
        }
        RelayClient r = relay;
        if (r == null || !r.isConnected()) {
            JOptionPane.showMessageDialog(this, "Нет соединения с relay.",
                    "Ошибка", JOptionPane.WARNING_MESSAGE);
            return;
        }

        if (defaultDevicePassword != null) {
            String sharedPassword = defaultDevicePassword.get();
            if (sharedPassword != null && !sharedPassword.isEmpty()) {
                config.rememberDevicePassword(target, sharedPassword);
            }
        }
        ConnectDialog dlg = new ConnectDialog(ownerWindow(), r, config, target);
        activeConnectDialog = dlg;
        String session;
        try {
            session = dlg.showDialog();
        } finally {
            activeConnectDialog = null;
        }
        if (session == null) {
            appendLog("Подключение к «" + target + "» отменено.");
            updateButtons();
            return;
        }

        sessionDevice = target;
        appendLog("Подключение к «" + target + "» установлено, session=" + session);

        // Проверяем, жив ли мост. Если он упал после 10 ошибок — перезапускаем.
        LocalAdbBridge b = bridge;
        if (b == null || !b.isRunning()) {
            try {
                appendLog("Перезапуск локального ADB-форвардера…");
                b = new LocalAdbBridge(r, config.getLocalPort(), new BridgeListener());
                b.start();
                bridge = b;
            } catch (IOException e) {
                appendLog("Ошибка перезапуска моста: " + e.getMessage());
                setStatus("Ошибка перезапуска моста");
                return;
            }
        }

        setStatus("Сессия активна: " + target + " (session=" + session + ")");
        updateButtons();

        launchScrcpy();
    }

    private void onDisconnect() {
        RelayClient r = relay;
        if (r == null) return;
        int res = JOptionPane.showConfirmDialog(this,
                "Отключиться от активной сессии?",
                "Отключение", JOptionPane.OK_CANCEL_OPTION);
        if (res != JOptionPane.OK_OPTION) return;

        // Локально останавливаем scrcpy сразу — иначе он будет висеть.
        killScrcpy();

        r.requestDisconnect();
        sessionDevice = null;
        appendLog("Запрошено отключение сессии.");
        setStatus("Отключение…");
        updateButtons();
    }

    // ==================================================================
    // ★ НОВОЕ: поиск adb.exe рядом со scrcpy.exe
    // ==================================================================

    /**
     * Возвращает путь к {@code adb.exe}.
     * <p>
     * Порядок поиска:
     * <ol>
     *   <li>{@code adb.exe} в той же папке, что и {@code scrcpy.exe}
     *       (сборка scrcpy-win64 всегда кладёт их рядом);</li>
     *   <li>{@code adb.exe} в родительской папке (на случай, если
     *       {@code scrcpyPath} указывает на подкаталог);</li>
     *   <li>голое {@code "adb"} — из системного PATH.</li>
     * </ol>
     * Это лечит {@code CreateProcess error=2} в логе, когда папка scrcpy
     * не добавлена в PATH.
     */
    private String resolveAdbPath() {
        String scrcpy = config.getScrcpyPath();
        if (scrcpy != null && !scrcpy.isBlank()) {
            File f = new File(scrcpy);
            File dir = f.isFile() ? f.getParentFile() : f;

            // 1) рядом со scrcpy.exe
            File fromDir = findAdbIn(dir);
            if (fromDir != null) return fromDir.getAbsolutePath();

            // 2) на уровень выше (на случай вложенных папок)
            if (dir != null) {
                File parent = dir.getParentFile();
                File fromParent = findAdbIn(parent);
                if (fromParent != null) return fromParent.getAbsolutePath();
            }
        }
        // 3) fallback — из PATH
        return "adb";
    }

    private static File findAdbIn(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File win = new File(dir, "adb.exe");
        if (win.isFile()) return win;
        File any = new File(dir, "adb");
        if (any.isFile()) return any;
        return null;
    }

    // ==================================================================
    // Запуск scrcpy
    // ==================================================================

    private void launchScrcpy() {
        final String localAddr = "127.0.0.1:" + config.getLocalPort();
        final String adbPath = resolveAdbPath();
        killScrcpy(); // на всякий случай, если был старый

        Thread t = new Thread(() -> {
            try {
                appendLog("Используется adb: " + adbPath);

                // 1) Сброс старых подключений ADB
                appendLog("Сброс старых подключений ADB для " + localAddr + "…");
                runProcess(adbPath, "disconnect", localAddr);
                Thread.sleep(1000);

                // 2) Подключение
                appendLog("Подключение ADB к " + localAddr + "…");
                int rc = runProcess(adbPath, "connect", localAddr);
                if (rc != 0) {
                    appendLog("adb connect завершился с кодом " + rc);
                }

                // 3) Ожидание готовности с таймаутом
                appendLog("Ожидание готовности устройства (до 20 с)…");
                int waitRc = runProcessWithTimeout(20_000L,
                        adbPath, "-s", localAddr, "wait-for-device");
                if (waitRc == -2) {
                    appendLog("ВНИМАНИЕ: таймаут ожидания устройства. Проверьте, "
                            + "выполнен ли 'adb tcpip 5555' на самом Android.");
                    SwingUtilities.invokeLater(() -> {
                        RelayClient r = relay;
                        if (r != null && r.isConnected()) {
                            r.requestDisconnect();
                        }
                        setStatus("Устройство не ответило по ADB. Сессия закрывается.");
                        updateButtons();
                    });
                    return;
                }
                if (waitRc != 0) {
                    appendLog("ВНИМАНИЕ: Устройство не ответило (offline). "
                            + "Проверьте, выполнен ли 'adb tcpip 5555' на самом Android.");
                }

                // 4) Формирование команды запуска scrcpy
                String scrcpy = config.getScrcpyPath();
                File scrcpyFile = new File(scrcpy);
                String command = scrcpyFile.isFile() ? scrcpyFile.getAbsolutePath() : scrcpy;

                List<String> cmd = new ArrayList<>();
                cmd.add(command);
                cmd.add("-s");
                cmd.add(localAddr);

                String extraArgs = config.getScrcpyArgs();
                if (extraArgs != null && !extraArgs.trim().isEmpty()) {
                    String[] parts = extraArgs.trim().split("\\s+");
                    Collections.addAll(cmd, parts);
                }

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.inheritIO();
                Process p = pb.start();
                scrcpyProcess = p;
                appendLog("scrcpy запущен: " + String.join(" ", cmd));
                int scrcpyRc = p.waitFor();
                appendLog("scrcpy завершился с кодом " + scrcpyRc);

                // 5) Завершение сессии. Если это тот же процесс — сбрасываем поле.
                if (scrcpyProcess == p) scrcpyProcess = null;

                SwingUtilities.invokeLater(() -> {
                    if (exiting) return;
                    RelayClient r = relay;
                    if (r != null && r.isConnected() && r.getCurrentSession() != null) {
                        r.requestDisconnect();
                    }
                    setStatus("scrcpy завершён, сессия закрыта.");
                    updateButtons();
                });
            } catch (Exception e) {
                appendLog("Ошибка запуска: " + e.getMessage());
                SwingUtilities.invokeLater(() -> setStatus("Ошибка запуска scrcpy: " + e.getMessage()));
            }
        }, "scrcpy-launcher");
        t.setDaemon(true);
        t.start();
    }

    private void killScrcpy() {
        Process p = scrcpyProcess;
        scrcpyProcess = null;
        if (p == null || !p.isAlive()) return;
        try {
            p.destroy();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int runProcess(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            Process p = pb.start();
            return p.waitFor();
        } catch (Exception e) {
            appendLog("Не удалось выполнить " + String.join(" ", cmd) + ": " + e.getMessage());
            return -1;
        }
    }

    /**
     * Вариант {@link #runProcess} с таймаутом. Возвращает код процесса,
     * {@code -1} при ошибке запуска и {@code -2} при таймауте.
     */
    private int runProcessWithTimeout(long timeoutMs, String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            Process p = pb.start();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return -2;
            }
            return p.exitValue();
        } catch (Exception e) {
            appendLog("Не удалось выполнить " + String.join(" ", cmd) + ": " + e.getMessage());
            return -1;
        }
    }
    // ==================================================================
    // Слушатель RelayClient
    // ==================================================================

    private final class RelayListener implements RelayClient.Listener {

        @Override
        public void onRegistered() {
            SwingUtilities.invokeLater(() -> {
                appendLog("Регистрация на relay подтверждена.");
                updateButtons();
            });
        }

        @Override
        public void onRegisterError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Relay отклонил регистрацию: " + reason);
                setStatus("Регистрация отклонена: " + reason);
                updateButtons();
            });
        }

        @Override
        public void onDevices(List<RelayClient.DeviceInfo> list) {
            SwingUtilities.invokeLater(() -> updateDeviceTable(list));
        }

        @Override
        public void onDeviceListChanged() {
            SwingUtilities.invokeLater(() -> {
                appendLog("Список устройств изменился, обновляем…");
                // Relay protocol sends only a change notification; the actual
                // device list must be requested again. Without this request
                // removed devices stayed in the table until a manual update.
                onRefresh();
            });
        }

        @Override
        public void onConnectPending() {
            SwingUtilities.invokeLater(() -> {
                setStatus("Ожидание подтверждения на устройстве…");
                appendLog("Сервер ждёт подтверждения от Android.");
                ConnectDialog dlg = activeConnectDialog;
                if (dlg != null) dlg.showPendingState();
            });
        }

        @Override
        public void onConnectOk(String session) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Сервер подтвердил сессию: " + session);
                updateButtons();
            });
        }

        @Override
        public void onConnectError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Ошибка подключения: " + reason);
                setStatus("Ошибка подключения: " + reason);
                updateButtons();
            });
        }

        @Override
        public void onSessionEnded(String reason) {
            // Сервер прислал disconnected: сессия закрыта, relay жив.
            sessionDevice = null;
            sessionEndSerial.incrementAndGet();
            SwingUtilities.invokeLater(() -> {
                if (exiting) return;
                appendLog("Сессия завершена: " + (reason == null || reason.isEmpty() ? "—" : reason));
                killScrcpy();
                setStatus("Сессия закрыта (" + (reason == null || reason.isEmpty() ? "—" : reason) + ").");
                updateButtons();
            });
        }

        @Override
        public void onConnectionLost(String reason) {
            // Потеряна связь с relay (IOException в reader или send). Нужен реконнект.
            SwingUtilities.invokeLater(() -> handleConnectionLost(reason));
        }
    }

    /**
     * Обработка потери связи с relay.
     * <p>
     * Важно: если {@link #relay} уже {@code null}, значит потеря связи —
     * следствие явного {@link #closeNetworkQuiet()} (настройки, выход,
     * смена конфигурации). Реконнект в этом случае не нужен.
     */
    private void handleConnectionLost(String reason) {
        if (exiting) return;
        if (relay == null) return; // уже закрыто явно

        appendLog("Соединение с relay потеряно: " + (reason == null ? "—" : reason));
        setStatus("Отключено от relay: " + (reason == null ? "—" : reason));
        closeNetwork();
        scheduleReconnect();
    }

    // ==================================================================
    // Слушатель LocalAdbBridge
    // ==================================================================

    private final class BridgeListener implements LocalAdbBridge.Listener {

        @Override
        public void onLog(String message) {
            SwingUtilities.invokeLater(() -> appendLog("[bridge] " + message));
        }

        @Override
        public void onChannelOpened(int channelNumber) {
        }

        @Override
        public void onChannelClosed(int channelNumber) {
        }

        @Override
        public void onFatalError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("[bridge] FATAL: " + reason);
                setStatus("Локальный форвардер остановлен: " + reason);
            });
        }

        @Override
        public void onMaxRetriesReached() {
            SwingUtilities.invokeLater(() -> {
                appendLog("[bridge] Достигнут лимит ошибок. Принудительное отключение.");
                setStatus("Сессия разорвана из-за ошибок. Подключитесь вручную.");
                killScrcpy();
                RelayClient r = relay;
                if (r != null && r.isConnected() && r.getCurrentSession() != null) {
                    r.requestDisconnect();
                }
                updateButtons();
            });
        }
    }

    // ==================================================================
    // Таблица и лог
    // ==================================================================

    private void updateDeviceTable(List<RelayClient.DeviceInfo> list) {
        List<String> previousNames = new ArrayList<>();
        for (RelayClient.DeviceInfo d : devices) {
            previousNames.add(d.name);
        }
        Set<String> newNames = new HashSet<>();
        for (RelayClient.DeviceInfo d : list) {
            newNames.add(d.name);
        }
        devices.clear();
        devices.addAll(list);
        tableModel.setRowCount(0);
        for (RelayClient.DeviceInfo d : list) {
            tableModel.addRow(new Object[]{
                    d.name,
                    d.online ? "Да" : "Нет",
                    d.info
                });
            }
        for (String oldName : previousNames) {
            if (!newNames.contains(oldName)) {
                appendLog("Устройство отключено: " + oldName);
                setStatus("Устройство отключено: " + oldName);
            }
        }
        updateButtons();
    }

    private void appendLog(String message) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> appendLog(message));
            return;
        }
        String line = "[" + LocalTime.now().format(TS) + "] " + message + "\n";
        logArea.append(line);
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    private void setStatus(String text) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> setStatus(text));
            return;
        }
        statusLabel.setText(text);
    }

    private static String msg(Throwable ex) {
        if (ex == null) return "unknown";
        Throwable c = ex;
        if (c instanceof CompletionException && c.getCause() != null) c = c.getCause();
        String m = c.getMessage();
        return (m == null || m.isEmpty()) ? c.getClass().getSimpleName() : m;
    }
}
