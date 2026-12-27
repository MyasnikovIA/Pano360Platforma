package ru.miacomsoft.parorama;

import org.json.JSONArray;
import org.json.JSONObject;

import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery;
import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.component.EmbeddedMediaPlayerComponent;

import ru.miacomsoft.scrcpy.gui.ScrcpyPanel;
import ru.miacomsoft.scrcpy.util.Config;
import ru.miacomsoft.parorama.files.FileCommanderPanel;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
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
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.prefs.Preferences;

/**
 * Desktop client: lists cameras registered on the relay, authenticates with
 * the camera password (verified by the camera through the relay), embeds a
 * VLC video+audio player, sends commands and downloads camera files.
 */
public final class ClientFrame extends JFrame {
    private final JTextField serverField = new JTextField(28);
    private final JLabel statusLabel = new JLabel("Не подключено");
    private final JLabel deviceNoticeLabel = new JLabel(" ");
    private final DefaultListModel<DeviceItem> deviceModel = new DefaultListModel<>();
    private final JList<DeviceItem> deviceList = new JList<>(deviceModel);
    private final JTextArea telemetryArea = new JTextArea(8, 34);
    private final JTextArea logArea = new JTextArea(10, 60);
    private final JTextArea vlcLinksArea = new JTextArea(18, 72);
    private final DefaultListModel<String> fileModel = new DefaultListModel<>();
    private final JList<String> fileList = new JList<>(fileModel);
    private final DefaultListModel<String> downloadedModel = new DefaultListModel<>();
    private final JList<String> downloadedList = new JList<>(downloadedModel);
    private final JLabel downloadDirLabel = new JLabel("Каталог загрузок: ");
    private final List<JButton> controlButtons = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Preferences prefs = Preferences.userRoot()
            .node("ru/miacomsoft/parorama/client");
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final AtomicBoolean authRunning = new AtomicBoolean(false);
    private final JPanel videoHolder = new JPanel(new BorderLayout());
    private EmbeddedMediaPlayerComponent videoComponent;
    private MediaPlayer audioPlayer;
    private ScrcpyPanel scrcpyPanel;
    private FileCommanderPanel fileCommander;
    private String currentDevice;
    private String pendingPasswordDevice;
    private String pendingPassword;
    private final Map<String, String> sessionPasswords = new HashMap<>();
    private String token;
    private int streamPort = -1;
    private boolean commandRunning;
    private boolean suppressSelection;

    public ClientFrame() {
        super("Huawei360 Client");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setSize(1440, 900);
        setLocationRelativeTo(null);

        serverField.setText(prefs.get("server", "http://127.0.0.1:8000"));
        JPanel cameraPanel = new JPanel(new BorderLayout());
        JPanel north = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        north.add(new JLabel("Сервер:"));
        north.add(serverField);
        north.add(new JLabel("ПКМ по устройству — подключение, смена пароля"));
        north.add(statusLabel);

        JPanel west = new JPanel(new BorderLayout(4, 4));
        west.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        west.add(new JLabel("Камеры на сервере"), BorderLayout.NORTH);
        deviceList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        deviceList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    connectSelected();
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowDeviceMenu(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowDeviceMenu(e);
            }
        });
        west.add(new JScrollPane(deviceList), BorderLayout.CENTER);
        JButton refresh = new JButton("Обновить список");
        refresh.addActionListener(e -> refreshDevices(true));
        JPanel westSouth = new JPanel(new BorderLayout(0, 2));
        deviceNoticeLabel.setForeground(new Color(170, 0, 0));
        westSouth.add(deviceNoticeLabel, BorderLayout.NORTH);
        westSouth.add(refresh, BorderLayout.SOUTH);
        west.add(westSouth, BorderLayout.SOUTH);
        west.setPreferredSize(new Dimension(280, 0));
        cameraPanel.add(west, BorderLayout.WEST);

        initializeVideo();
        // Вкладки области видео: View (текущий просмотр, по умолчанию) и
        // File (двухпанельный файловый менеджер Windows Commander).
        JTabbedPane centerTabs = new JTabbedPane();
        centerTabs.addTab("View", videoHolder);
        fileCommander = new FileCommanderPanel();
        centerTabs.addTab("File", fileCommander);
        centerTabs.addChangeListener(e -> {
            if (centerTabs.getSelectedComponent() == fileCommander) {
                fileCommander.onShown();
            }
        });
        cameraPanel.add(centerTabs, BorderLayout.CENTER);

        JPanel east = new JPanel(new BorderLayout(4, 4));
        east.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        east.setPreferredSize(new Dimension(430, 0));
        JPanel buttons = new JPanel(new GridLayout(0, 2, 4, 4));
        addCommandButton(buttons, "Фото", "take_photo");
        addCommandButton(buttons, "Фото + JSON", "take_and_send_photo");
        addCommandButton(buttons, "Старт записи", "start_recording");
        addCommandButton(buttons, "Стоп + видео", "stop_and_send_video");
        addCommandButton(buttons, "Последнее фото", "send_photo");
        addCommandButton(buttons, "Последнее видео", "send_video");
        addCommandButton(buttons, "Тур старт", "start_tour");
        addCommandButton(buttons, "Тур стоп", "stop_tour");
        addCommandButton(buttons, "Список файлов", "list_files");
        JButton vlcLinks = new JButton("Ссылки подключения");
        vlcLinks.addActionListener(e -> showVlcLinksDialog());
        buttons.add(vlcLinks);
        east.add(buttons, BorderLayout.NORTH);

        telemetryArea.setEditable(false);
        telemetryArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JPanel filesPanel = new JPanel(new BorderLayout(4, 4));
        fileList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        fileList.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowFileMenu(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowFileMenu(e);
            }
        });
        filesPanel.add(new JScrollPane(fileList), BorderLayout.CENTER);
        JButton download = new JButton("Скачать выбранные файлы");
        download.addActionListener(e -> downloadSelected());
        filesPanel.add(download, BorderLayout.SOUTH);
        JPanel downloadsPanel = new JPanel(new BorderLayout(4, 4));
        downloadsPanel.add(downloadDirLabel, BorderLayout.NORTH);
        downloadedList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        downloadsPanel.add(new JScrollPane(downloadedList), BorderLayout.CENTER);
        JPanel downloadButtons = new JPanel(new GridLayout(2, 1, 4, 4));
        JButton deleteDownloaded = new JButton("Удалить выбранные");
        deleteDownloaded.addActionListener(e -> deleteDownloadedSelected());
        JButton refreshDownloads = new JButton("Обновить");
        refreshDownloads.addActionListener(e -> refreshDownloadedList());
        downloadButtons.add(deleteDownloaded);
        downloadButtons.add(refreshDownloads);
        downloadsPanel.add(downloadButtons, BorderLayout.SOUTH);
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Файлы камеры", filesPanel);
        tabs.addTab("Телеметрия", new JScrollPane(telemetryArea));
        tabs.addTab("Скачанные (Windows)", downloadsPanel);
        vlcLinksArea.setEditable(false);
        vlcLinksArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        vlcLinksArea.setLineWrap(false);
        vlcLinksArea.setText("Подключитесь к устройству — готовые ссылки появятся здесь автоматически.");
        JPanel vlcPanel = new JPanel(new BorderLayout(4, 4));
        vlcPanel.add(new JLabel("Готовые адреса VLC/веб. "
                + "Хост, пароль и порт веб-сервера — в «Хост/пароль/порт…»."),
                BorderLayout.NORTH);
        vlcPanel.add(new JScrollPane(vlcLinksArea), BorderLayout.CENTER);
        JPanel vlcButtons = new JPanel(new GridLayout(1, 3, 4, 4));
        JButton copyVlcLinks = new JButton("Копировать всё");
        copyVlcLinks.addActionListener(e -> copyVlcLinks());
        JButton configureVlcLinks = new JButton("Хост/пароль/порт…");
        configureVlcLinks.addActionListener(e -> showVlcLinksDialog());
        JButton refreshVlcLinks = new JButton("Обновить");
        refreshVlcLinks.addActionListener(e -> refreshVlcLinksTab());
        vlcButtons.add(copyVlcLinks);
        vlcButtons.add(configureVlcLinks);
        vlcButtons.add(refreshVlcLinks);
        vlcPanel.add(vlcButtons, BorderLayout.SOUTH);
        tabs.addTab("Ссылки подключения", vlcPanel);
        tabs.addChangeListener(e -> {
            if (tabs.getSelectedComponent() == downloadsPanel) {
                refreshDownloadedList();
            }
        });
        east.add(tabs, BorderLayout.CENTER);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        east.add(new JScrollPane(logArea), BorderLayout.SOUTH);
        cameraPanel.add(east, BorderLayout.EAST);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                disconnectCurrent();
                if (scrcpyPanel != null) {
                    scrcpyPanel.shutdown();
                }
                prefs.put("server", serverField.getText().trim());
                if (audioPlayer != null) {
                    audioPlayer.release();
                    audioPlayer = null;
                }
                if (videoComponent != null) {
                    videoComponent.release();
                }
                System.exit(0);
            }
        });
        setControlsEnabled(false);
        Timer timer = new Timer(3000, e -> refreshDevices(false));
        timer.start();

        seedScrcpyConfig();
        scrcpyPanel = new ScrcpyPanel(() -> "");
        serverField.addActionListener(e -> syncScrcpyRelayEndpoint());
        serverField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                syncScrcpyRelayEndpoint();
            }
        });
        fileCommander.setScrcpyPanel(scrcpyPanel);
        fileCommander.setAppContext(() -> serverUrl(), () -> currentDevice, () -> token);
        JTabbedPane mainTabs = new JTabbedPane();
        mainTabs.addTab("Камера", cameraPanel);
        mainTabs.addTab("Scrcpy (ADB)", scrcpyPanel);
        JPanel root = new JPanel(new BorderLayout());
        root.add(north, BorderLayout.NORTH);
        root.add(mainTabs, BorderLayout.CENTER);
        setContentPane(root);
        refreshDownloadedList();
    }

    private void initializeVideo() {
        try {
            if (new NativeDiscovery().discover()) {
                videoComponent = new EmbeddedMediaPlayerComponent();
                audioPlayer = videoComponent.mediaPlayerFactory().mediaPlayers()
                        .newMediaPlayer();
                videoComponent.setPreferredSize(new Dimension(800, 450));
                videoHolder.add(videoComponent, BorderLayout.CENTER);
                return;
            }
        } catch (Throwable ignored) {
        }
        JLabel label = new JLabel("VLC не найден. Установите VLC и перезапустите клиент.",
                SwingConstants.CENTER);
        videoHolder.add(label, BorderLayout.CENTER);
    }

    private void seedScrcpyConfig() {
        Config config = Config.load();
        try {
            URI uri = URI.create(serverUrl());
            String serverHost = uri.getHost();
            int controlPort = uri.getPort() > 0 ? uri.getPort()
                    : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            boolean changed = false;
            // Relay — часть сервера, поэтому всегда берём адрес и порт
            // управления из адреса сервера. Это же исправляет старый 7000.
            if (serverHost != null
                    && (!serverHost.equals(config.getRelayHost())
                    || config.getRelayPort() != controlPort)) {
                config.setRelayHost(serverHost);
                config.setRelayPort(controlPort);
                changed = true;
            }
            if (!config.isConfigured()) {
                config.setClientName("HuaweiClient");
                config.setClientPassword("client");
                String scrcpyPath = "C:\\scrcpy-win64-v3.3.4\\scrcpy.exe";
                if (new java.io.File(scrcpyPath).isFile()) {
                    config.setScrcpyPath(scrcpyPath);
                }
                changed = true;
            }
            if (changed) {
                config.save();
            }
        } catch (Exception ignored) {
        }
    }

    private void addCommandButton(JPanel parent, String label, String type) {
        JButton button = new JButton(label);
        if ("start_tour".equals(type)) {
            button.addActionListener(e -> startTourWithNameDialog());
        } else {
            button.addActionListener(e -> sendCommand(type));
        }
        controlButtons.add(button);
        parent.add(button);
    }

    private void startTourWithNameDialog() {
        String defaultName = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
                .format(new Date());
        Object answer = JOptionPane.showInputDialog(this,
                "Название тура (будет создана папка с этим именем):",
                "Новый панорамный тур", JOptionPane.PLAIN_MESSAGE, null, null,
                defaultName);
        if (answer == null) {
            return;
        }
        String name = answer.toString().trim();
        if (name.isEmpty()) {
            name = defaultName;
        }
        JSONObject params = new JSONObject();
        params.put("name", name);
        sendCommand("start_tour", params);
    }

    private void setControlsEnabled(boolean enabled) {
        for (JButton button : controlButtons) {
            button.setEnabled(enabled);
        }
    }

    private String serverUrl() {
        String value = serverField.getText().trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private void syncScrcpyRelayEndpoint() {
        ScrcpyPanel panel = scrcpyPanel;
        if (panel == null) {
            return;
        }
        try {
            URI uri = URI.create(serverUrl());
            String host = uri.getHost();
            if (host == null || host.trim().isEmpty()) {
                return;
            }
            int port = uri.getPort() > 0 ? uri.getPort()
                    : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            panel.updateRelayEndpoint(host, port);
        } catch (Exception ignored) {
        }
    }

    private void refreshDevices(boolean showErrors) {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        String server = serverUrl();
        if (server.isEmpty()) {
            refreshing.set(false);
            return;
        }
        new Thread(() -> {
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                URI.create(server + "/api/client/devices"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() != 200) {
                    throw new java.io.IOException("HTTP " + response.statusCode());
                }
                JSONObject root = new JSONObject(response.body());
                JSONArray array = root.optJSONArray("devices");
                SwingUtilities.invokeLater(() -> updateDevices(array));
            } catch (Exception e) {
                if (showErrors) {
                    SwingUtilities.invokeLater(() -> setStatus("Ошибка сервера: " + e.getMessage()));
                }
            } finally {
                refreshing.set(false);
            }
        }, "devices-refresh").start();
    }

    private void updateDevices(JSONArray array) {
        String selected = null;
        DeviceItem selectedItem = deviceList.getSelectedValue();
        if (selectedItem != null) {
            selected = selectedItem.name;
        }
        List<DeviceItem> items = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object != null) {
                    items.add(new DeviceItem(object));
                }
            }
        }
        List<String> previousNames = new ArrayList<>();
        for (int i = 0; i < deviceModel.size(); i++) {
            previousNames.add(deviceModel.get(i).name);
        }
        Set<String> newNames = new HashSet<>();
        for (DeviceItem item : items) {
            newNames.add(item.name);
        }
        List<String> removed = new ArrayList<>();
        for (String oldName : previousNames) {
            if (!newNames.contains(oldName)) {
                removed.add(oldName);
            }
        }
        suppressSelection = true;
        deviceModel.clear();
        int selectedIndex = -1;
        for (int i = 0; i < items.size(); i++) {
            deviceModel.addElement(items.get(i));
            if (items.get(i).name.equals(selected)) {
                selectedIndex = i;
            }
        }
        if (selectedIndex >= 0) {
            deviceList.setSelectedIndex(selectedIndex);
        }
        suppressSelection = false;
        if (!removed.isEmpty()) {
            String lost = String.join(", ", removed);
            deviceNoticeLabel.setText("Отключено: " + lost);
            log("Устройство отключено: " + lost);
            setStatus("Устройство отключено: " + lost);
        }
        DeviceItem current = findDevice(currentDevice);
        if (current != null) {
            telemetryArea.setText(current.telemetry.toString(2));
            if (!current.online) {
                setStatus("Камера " + current.name + " не в сети");
            }
        } else if (currentDevice != null) {
            String lostDevice = currentDevice;
            disconnectCurrent();
            setStatus("Устройство отключено: " + lostDevice);
        }
    }

    private DeviceItem findDevice(String name) {
        if (name == null) {
            return null;
        }
        for (int i = 0; i < deviceModel.size(); i++) {
            DeviceItem item = deviceModel.get(i);
            if (item.name.equals(name)) {
                return item;
            }
        }
        return null;
    }

    private void connectSelected() {
        DeviceItem item = deviceList.getSelectedValue();
        if (item == null) {
            return;
        }
        if (!item.online) {
            setStatus("Камера не в сети");
            return;
        }
        if (item.name.equals(currentDevice)) {
            return;
        }
        if (!authRunning.compareAndSet(false, true)) {
            return;
        }
        disconnectCurrent();
        String server = serverUrl();
        String emptyHash = sha256("");
        String remembered = prefs.get(rememberedKey(server, item.name), null);
        String fallbackHash = null;
        // Пустой пароль Android тоже допустим: сначала пробуем именно его,
        // затем сохранённый, а при отказе спрашиваем пароль у пользователя.
        if (remembered != null && !remembered.equals(emptyHash)) {
            fallbackHash = remembered;
        }
        final String finalHash = emptyHash;
        final String finalFallback = fallbackHash;
        setStatus("Авторизация " + item.name + "...");
        new Thread(() -> authenticate(server, item, finalHash, finalFallback, false),
                "client-auth").start();
    }

    private void maybeShowDeviceMenu(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int index = deviceList.locationToIndex(e.getPoint());
        if (index < 0 || index >= deviceModel.size()) {
            return;
        }
        suppressSelection = true;
        deviceList.setSelectedIndex(index);
        suppressSelection = false;
        DeviceItem item = deviceModel.get(index);
        JPopupMenu menu = new JPopupMenu();
        JMenuItem connect = new JMenuItem("Подключиться");
        connect.addActionListener(a -> connectSelected());
          JMenuItem disconnect = new JMenuItem("Отключиться");
          disconnect.addActionListener(a -> disconnectCurrent());
          JMenuItem connectionLinks = new JMenuItem(
                  "Ссылки для подключения (VLC / MJPEG / JPEG / WEB)...");
          connectionLinks.addActionListener(a -> showVlcLinksDialog());
        JMenuItem change = new JMenuItem("Сменить пароль...");
        change.addActionListener(a -> changeDevicePassword(item));
        JMenuItem forget = new JMenuItem("Забыть пароль");
        forget.addActionListener(a -> forgetDevicePassword());
        String remembered = prefs.get(rememberedKey(serverUrl(), item.name), null);
        JMenuItem saved = new JMenuItem(remembered != null
                ? "Сохранённый пароль: есть" : "Сохранённый пароль: нет");
        saved.setEnabled(false);
          menu.add(connect);
          menu.add(disconnect);
          if (token != null && item.name.equals(currentDevice)) {
              menu.add(connectionLinks);
          }
          menu.addSeparator();
        menu.add(change);
        menu.add(forget);
        menu.addSeparator();
        menu.add(saved);
        menu.show(deviceList, e.getX(), e.getY());
    }

    private void maybeShowFileMenu(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int index = fileList.locationToIndex(e.getPoint());
        if (index < 0 || index >= fileModel.size()) {
            return;
        }
        if (!fileList.isSelectedIndex(index)) {
            fileList.setSelectedIndex(index);
        }
        JPopupMenu menu = new JPopupMenu();
        JMenuItem download = new JMenuItem("Скачать выбранные");
        download.addActionListener(a -> downloadSelected());
        JMenuItem delete = new JMenuItem("Удалить с устройства");
        delete.addActionListener(a -> deleteDeviceSelected());
        JMenuItem refresh = new JMenuItem("Обновить список");
        refresh.addActionListener(a -> sendCommand("list_files"));
        menu.add(download);
        menu.add(delete);
        menu.addSeparator();
        menu.add(refresh);
        menu.show(fileList, e.getX(), e.getY());
    }

    private void deleteDeviceSelected() {
        List<String> selected = new ArrayList<>(fileList.getSelectedValuesList());
        if (selected.isEmpty()) {
            log("Выберите файл или файлы в списке");
            return;
        }
        if (token == null || currentDevice == null) {
            setStatus("Сначала подключитесь к камере");
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                "Удалить выбранные файлы (" + selected.size()
                        + ") с Android-устройства? Действие необратимо.",
                "Удаление файлов устройства", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.OK_OPTION) {
            return;
        }
        JSONObject params = new JSONObject();
        JSONArray files = new JSONArray();
        for (String name : selected) {
            files.put(name);
        }
        params.put("files", files);
        sendCommand("delete_files", params);
    }

    private void changeDevicePassword(DeviceItem item) {
        if (item == null) {
            return;
        }
        if (authRunning.get()) {
            setStatus("Дождитесь завершения проверки пароля");
            return;
        }
        String password = askDevicePassword(item.name, true);
        if (password == null) {
            return;
        }
        String server = serverUrl();
        String hash = sha256(password);
        prefs.put(rememberedKey(server, item.name), hash);
        pendingPasswordDevice = item.name;
        pendingPassword = password;
        if (item.name.equals(currentDevice)) {
            disconnectCurrent();
        }
        authRunning.set(true);
        setStatus("Проверка нового пароля " + item.name + "...");
        new Thread(() -> authenticate(server, item, hash, null, true),
                "client-auth").start();
    }

    private void forgetDevicePassword() {
        DeviceItem item = deviceList.getSelectedValue();
        String target = item != null ? item.name : currentDevice;
        if (target == null) {
            setStatus("Выберите камеру");
            return;
        }
        prefs.remove(rememberedKey(serverUrl(), target));
        sessionPasswords.remove(serverUrl() + "|" + target);
        try {
            if (scrcpyPanel != null) {
                scrcpyPanel.rememberDevicePassword(target, null);
            }
        } catch (Exception ignored) {
        }
        if (target.equals(pendingPasswordDevice)) {
            pendingPasswordDevice = null;
            pendingPassword = null;
        }
        setStatus("Сохранённый пароль удалён: " + target);
    }

    private String askDevicePassword(String device, boolean change) {
        JPasswordField field = new JPasswordField(24);
        JCheckBox remember = new JCheckBox("Запомнить пароль", true);
        JPanel panel = new JPanel(new BorderLayout(0, 6));
        panel.add(new JLabel((change ? "Новый пароль камеры «" : "Пароль камеры «")
                + device + "»:"), BorderLayout.NORTH);
        JPanel row = new JPanel(new GridLayout(2, 1));
        row.add(field);
        row.add(remember);
        panel.add(row, BorderLayout.CENTER);
        int result = JOptionPane.showConfirmDialog(this, panel,
                change ? "Смена пароля" : "Подключение к камере",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) {
            return null;
        }
        String password = new String(field.getPassword());
        if (remember.isSelected()) {
            prefs.put(rememberedKey(serverUrl(), device), sha256(password));
        }
        return password;
    }

    private void authenticate(String server, DeviceItem item, String devicePasswordHash,
                              String fallbackHash, boolean manualPassword) {
        try {
            JSONObject body = new JSONObject();
            body.put("device", item.name);
            body.put("devicePasswordHash", devicePasswordHash);
            body.put("clientPasswordHash", devicePasswordHash);
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                            URI.create(server + "/api/client/auth"))
                    .timeout(Duration.ofSeconds(40))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                            StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JSONObject result = new JSONObject(response.body());
            if (response.statusCode() == 200 && result.optBoolean("ok")) {
                String newToken = result.optString("token", "");
                int newStreamPort = result.optInt("videoPort",
                        result.optInt("streamPort", -1));
                SwingUtilities.invokeLater(() -> {
                    authRunning.set(false);
                    token = newToken;
                    streamPort = newStreamPort;
                    currentDevice = item.name;
                    deviceNoticeLabel.setText(" ");
                    refreshDownloadedList();
                    if (pendingPasswordDevice != null
                            && pendingPasswordDevice.equals(item.name)
                            && scrcpyPanel != null) {
                        scrcpyPanel.rememberDevicePassword(item.name, pendingPassword);
                    } else if (sha256("").equals(devicePasswordHash)
                            && scrcpyPanel != null) {
                        scrcpyPanel.rememberDevicePassword(item.name, "");
                    }
                    if (pendingPasswordDevice != null
                            && pendingPasswordDevice.equals(item.name)
                            && pendingPassword != null) {
                        sessionPasswords.put(server + "|" + item.name, pendingPassword);
                    } else if (sha256("").equals(devicePasswordHash)) {
                        sessionPasswords.put(server + "|" + item.name, "");
                    }
                    pendingPasswordDevice = null;
                    pendingPassword = null;
                    setStatus("Подключено: " + item.name);
                    refreshVlcLinksTab();
                    log("Ссылки для подключения готовы: вкладка «Ссылки подключения»");
                    setControlsEnabled(true);
                    startStream(item, newToken);
                    if (fileCommander != null) {
                        fileCommander.onDeviceChanged();
                    }
                    logConnectionLinks();
                    // Сразу подтягиваем список файлов, чтобы он был доступен
                    // для выбора и скачивания без ручного нажатия кнопки.
                    sendCommand("list_files");
                });
            } else {
                if (response.statusCode() == 403) {
                    if (fallbackHash != null && !fallbackHash.equals(devicePasswordHash)) {
                        final String nextHash = fallbackHash;
                        new Thread(() -> authenticate(server, item, nextHash, null, false),
                                "client-auth").start();
                        return;
                    }
                    prefs.remove(rememberedKey(server, item.name));
                    pendingPasswordDevice = null;
                    pendingPassword = null;
                    boolean wrongPassword = !sha256("").equals(devicePasswordHash);
                    if (manualPassword) {
                        SwingUtilities.invokeLater(() -> {
                            authRunning.set(false);
                            JOptionPane.showMessageDialog(this,
                                    "Пароль для камеры «" + item.name + "» не подходит. "
                                            + "Нажмите на устройство и введите актуальный пароль.",
                                    "Неверный пароль", JOptionPane.WARNING_MESSAGE);
                            setStatus("Требуется ввести актуальный пароль для "
                                    + item.name);
                        });
                        return;
                    }
                    SwingUtilities.invokeLater(() ->
                            promptForPassword(server, item, wrongPassword));
                    return;
                }
                SwingUtilities.invokeLater(() -> {
                    authRunning.set(false);
                    pendingPasswordDevice = null;
                    pendingPassword = null;
                    setStatus("Не подключено: " + result.optString("error", "HTTP "
                            + response.statusCode()));
                    suppressSelection = true;
                    deviceList.clearSelection();
                    suppressSelection = false;
                });
            }
        } catch (Exception e) {
            SwingUtilities.invokeLater(() -> {
                authRunning.set(false);
                pendingPasswordDevice = null;
                pendingPassword = null;
                setStatus("Ошибка авторизации: " + e.getMessage());
            });
        }
    }

    private void promptForPassword(String server, DeviceItem item, boolean wrongPassword) {
        if (wrongPassword) {
            JOptionPane.showMessageDialog(this,
                    "Пароль для камеры «" + item.name + "» не подходит. "
                            + "Введите его заново.",
                    "Неверный пароль", JOptionPane.WARNING_MESSAGE);
        }
        String password = askDevicePassword(item.name, wrongPassword);
        if (password == null) {
            authRunning.set(false);
            setStatus("Требуется ввести актуальный пароль для " + item.name);
            return;
        }
        pendingPasswordDevice = item.name;
        pendingPassword = password;
        String hash = sha256(password);
        setStatus("Повторная авторизация " + item.name + "...");
        new Thread(() -> authenticate(server, item, hash, null, true),
                "client-auth").start();
    }

    private void startStream(DeviceItem item, String authToken) {
        if (videoComponent == null) {
            log("Плеер VLC недоступен");
            return;
        }
        if (!item.video) {
            log("Видео с камеры сейчас не передаётся");
            return;
        }
        String server = serverUrl();
        String base;
        try {
            URI uri = URI.create(server);
            int port = streamPort > 0 ? streamPort : uri.getPort();
            base = uri.getScheme() + "://" + uri.getHost()
                    + (port > 0 ? ":" + port : "")
                    + "/api/client/devices/" + encodePath(item.name) + "/stream/";
        } catch (Exception e) {
            base = server + "/api/client/devices/" + encodePath(item.name) + "/stream/";
        }
        String videoUrl = base + "video.h264?token=" + encodeQuery(authToken);
        String audioUrl = base + "audio.aac?token=" + encodeQuery(authToken);
        try {
            if (item.audioActive) {
                videoComponent.mediaPlayer().media().prepare(videoUrl,
                        ":network-caching=300", ":no-video-title-show", ":demux=h264");
                videoComponent.mediaPlayer().controls().start();
                if (audioPlayer != null) {
                    audioPlayer.media().play(audioUrl, ":network-caching=300");
                }
            } else {
                videoComponent.mediaPlayer().media().play(videoUrl,
                        ":network-caching=300", ":no-video-title-show", ":demux=h264");
                if (audioPlayer != null) {
                    audioPlayer.controls().stop();
                }
            }
              log("Встроенный VLC (внутренний токен): " + videoUrl);
        } catch (Throwable t) {
            log("Ошибка видео: " + t.getMessage());
        }
    }

    private void disconnectCurrent() {
        if (videoComponent != null) {
            try {
                videoComponent.mediaPlayer().controls().stop();
            } catch (Throwable ignored) {
            }
        }
        if (audioPlayer != null) {
            try {
                audioPlayer.controls().stop();
            } catch (Throwable ignored) {
            }
        }
        currentDevice = null;
        token = null;
        streamPort = -1;
        if (fileCommander != null) {
            fileCommander.onDeviceDisconnected();
        }
          telemetryArea.setText("");
          fileModel.clear();
          refreshVlcLinksTab();
          setControlsEnabled(false);
        refreshDownloadedList();
        if (videoComponent != null) {
            setStatus("Не подключено");
        }
    }

    private String preferredLinkHost() {
        String host = "";
        try {
            URI uri = URI.create(serverUrl());
            if (uri.getHost() != null && !uri.getHost().isEmpty()) {
                host = uri.getHost();
            }
        } catch (Exception ignored) {
        }
        if (!host.isEmpty() && !isLoopbackHost(host)) {
            return host;
        }
        String lan = detectLanIpv4();
        if (lan != null) {
            return lan;
        }
        return host.isEmpty() ? "127.0.0.1" : host;
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        return value.equals("localhost") || value.startsWith("127.")
                || value.equals("::1") || value.equals("[::1]");
    }

    private static String detectLanIpv4() {
        String preferred = null;
        String fallback = null;
        try {
            for (NetworkInterface networkInterface : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                if (networkInterface == null || !networkInterface.isUp()
                        || networkInterface.isLoopback()) {
                    continue;
                }
                String name = ((networkInterface.getName() == null ? ""
                        : networkInterface.getName()) + " "
                        + (networkInterface.getDisplayName() == null ? ""
                        : networkInterface.getDisplayName())).toLowerCase(Locale.ROOT);
                if (name.contains("vpn") || name.contains("tun") || name.contains("tap")
                        || name.contains("docker") || name.contains("vmware")
                        || name.contains("virtual") || name.contains("vbox")
                        || name.contains("hyper-v") || name.contains("tailscale")
                        || name.contains("wireguard") || name.contains("zerotier")) {
                    continue;
                }
                for (InetAddress address : Collections.list(
                        networkInterface.getInetAddresses())) {
                    if (!(address instanceof Inet4Address) || address.isLoopbackAddress()
                            || address.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = address.getHostAddress();
                    if (ip.startsWith("192.168.")) {
                        return ip;
                    }
                    if (preferred == null && (ip.startsWith("10.")
                            || ip.matches("172\\.(1[6-9]|2\\d|3[01])\\..*"))) {
                        preferred = ip;
                    } else if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return preferred != null ? preferred : fallback;
    }

    private int serverHttpPort() {
        try {
            URI uri = URI.create(serverUrl());
            if (uri.getPort() > 0) {
                return uri.getPort();
            }
        } catch (Exception ignored) {
        }
        return 8000;
    }

    private int currentVideoPort(int fallback) {
        return streamPort > 0 ? streamPort : fallback;
    }

    private String currentLinkPassword() {
        String known = sessionPasswords.get(serverUrl() + "|" + currentDevice);
        if (known == null) {
            known = prefs.get(rememberedKey(serverUrl(), currentDevice), "");
        }
        return known;
    }

    private int preferredWebPort() {
        DeviceItem item = findDevice(currentDevice);
        if (item != null) {
            int port = item.telemetry.optInt("localServerPort", 0);
            if (port > 0 && port <= 65535) {
                return port;
            }
            port = item.telemetry.optInt("port", 0);
            if (port > 0 && port <= 65535) {
                return port;
            }
        }
        return 8080;
    }

    private static final class LinkEntry {
        final String label;
        final String url;

        LinkEntry(String label, String url) {
            this.label = label;
            this.url = url;
        }
    }

    private List<LinkEntry> connectionLinks(String device, String host, int port,
                                            String password) {
        return connectionLinks(device, host, port, currentVideoPort(port), password,
                preferredWebPort());
    }

    private List<LinkEntry> connectionLinks(String device, String host, int port,
                                            int videoPort, String password, int webPort) {
        List<LinkEntry> result = new ArrayList<>();
        String userInfo = encodePath(device) + ":" + encodePath(password);
        String path = "/live/" + encodePath(device);
        // /live-потоки теперь отдаются на видео-порту; HTTP API и web-прокси
        // остаются на порту управления.
        String withUser = "http://" + userInfo + "@" + host + ":" + videoPort + path;
        String withoutUser = "http://" + host + ":" + videoPort + path;
        String base64 = Base64.getEncoder().encodeToString(
                (device + ":" + password).getBytes(StandardCharsets.UTF_8));
        String auth = encodeQuery(base64);
        result.add(new LinkEntry("MJPEG (поток)", withUser + "/mjpeg"));
        result.add(new LinkEntry("VLC — видео + звук", withUser + "/stream.flv?audio=1"));
        result.add(new LinkEntry("VLC — видео без звука", withUser + "/stream.flv?audio=0"));
        result.add(new LinkEntry("JPEG-кадр (один снимок)", withUser + "/snapshot.jpg"));
        result.add(new LinkEntry("MJPEG (BASE64-авторизация)",
                withoutUser + "/mjpeg?auth=" + auth));
        result.add(new LinkEntry("VLC — видео + звук (BASE64)",
                withoutUser + "/stream.flv?audio=1&auth=" + auth));
        result.add(new LinkEntry("VLC — видео без звука (BASE64)",
                withoutUser + "/stream.flv?audio=0&auth=" + auth));
        result.add(new LinkEntry("JPEG-кадр (BASE64)",
                withoutUser + "/snapshot.jpg?auth=" + auth));
        String webPath = "/web/" + encodePath(device) + "/" + webPort + "/";
        result.add(new LinkEntry("Веб-интерфейс Android",
                "http://" + userInfo + "@" + host + ":" + port + webPath));
        result.add(new LinkEntry("Веб-интерфейс Android (BASE64)",
                "http://" + host + ":" + port + webPath + "?auth=" + auth));
        return result;
    }

    private String buildVlcLinks(String device, String host, int port, String password) {
        return buildVlcLinks(device, host, port, currentVideoPort(port), password,
                preferredWebPort());
    }

    private String buildVlcLinks(String device, String host, int port, int videoPort,
                                 String password, int webPort) {
        StringBuilder text = new StringBuilder();
        text.append("Устройство: ").append(device).append('\n')
                .append("Управление/HTTP: http://").append(host).append(':').append(port)
                .append("\nВидео-порт: ").append(videoPort)
                .append("\n\n");
        for (LinkEntry entry : connectionLinks(device, host, port, videoPort, password, webPort)) {
            text.append(entry.label).append('\n').append(entry.url).append("\n\n");
        }
        return text.toString();
    }

    private void logConnectionLinks() {
        if (currentDevice == null) {
            return;
        }
        List<LinkEntry> links = connectionLinks(currentDevice, preferredLinkHost(),
                serverHttpPort(), currentLinkPassword());
        log("Готовые адреса подключения:");
        for (int i = 0; i < Math.min(4, links.size()); i++) {
            LinkEntry entry = links.get(i);
            String line = entry.label + ": " + entry.url;
            log(line);
            System.out.println(line);
        }
        if (links.size() > 8) {
            LinkEntry web = links.get(8);
            String line = web.label + ": " + web.url;
            log(line);
            System.out.println(line);
        }
    }

    private void refreshVlcLinksTab() {
        if (currentDevice == null) {
            vlcLinksArea.setText("Подключитесь к устройству — готовые ссылки появятся здесь автоматически.");
            return;
        }
        vlcLinksArea.setText(buildVlcLinks(currentDevice, preferredLinkHost(),
                serverHttpPort(), currentLinkPassword()));
        vlcLinksArea.setCaretPosition(0);
    }

    private void copyVlcLinks() {
        String text = vlcLinksArea.getText();
        if (text == null || text.trim().isEmpty()) {
            setStatus("Нет готовых ссылок");
            return;
        }
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                new StringSelection(text), null);
        setStatus("Ссылки скопированы в буфер обмена");
    }

    private void copyTextToClipboard(String text, String status) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                new StringSelection(text == null ? "" : text), null);
        setStatus(status);
    }

    private void showVlcLinksDialog() {
        if (currentDevice == null) {
            setStatus("Сначала подключитесь к камере");
            return;
        }
        String host = preferredLinkHost();
        int port = serverHttpPort();
        String known = currentLinkPassword();

        JDialog dialog = new JDialog(this, "Подключение к " + currentDevice, true);
        JPanel top = new JPanel(new GridBagLayout());
        top.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 8));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(2, 2, 2, 2);
        gc.anchor = GridBagConstraints.WEST;
        gc.gridy = 0;

        JTextField hostField = new JTextField(host, 18);
        JTextField portField = new JTextField(String.valueOf(port), 5);
        JTextField videoPortField = new JTextField(String.valueOf(currentVideoPort(port)), 5);
        JTextField passwordField = new JTextField(known, 48);
        JTextField webPortField = new JTextField(String.valueOf(preferredWebPort()), 5);
        gc.gridx = 0;
        top.add(new JLabel("Хост сервера:"), gc);
        gc.gridx = 1;
        top.add(hostField, gc);
        gc.gridx = 2;
        top.add(new JLabel("Порт управления:"), gc);
        gc.gridx = 3;
        top.add(portField, gc);
        gc.gridx = 4;
        top.add(new JLabel("Видео-порт:"), gc);
        gc.gridx = 5;
        top.add(videoPortField, gc);

        gc.gridy++;
        gc.gridx = 0;
        top.add(new JLabel("Пароль (обычный или SHA-256):"), gc);
        gc.gridx = 1;
        gc.gridwidth = 3;
        top.add(passwordField, gc);
        gc.gridwidth = 1;

        gc.gridy++;
        gc.gridx = 0;
        top.add(new JLabel("Порт веб-сервера Android:"), gc);
        gc.gridx = 1;
        top.add(webPortField, gc);

        JPanel rowsPanel = new JPanel();
        rowsPanel.setLayout(new BoxLayout(rowsPanel, BoxLayout.Y_AXIS));
        JScrollPane rowsScroll = new JScrollPane(rowsPanel);
        rowsScroll.getVerticalScrollBar().setUnitIncrement(16);

        Runnable generate = () -> {
            String h = hostField.getText().trim();
            String p = portField.getText().trim();
            String password = passwordField.getText();
            int webPort;
            try {
                webPort = Integer.parseInt(webPortField.getText().trim());
            } catch (Exception e) {
                webPort = preferredWebPort();
            }
            if (webPort < 1 || webPort > 65535) {
                webPort = preferredWebPort();
            }
            if (!h.contains("://") && h.indexOf(':') > 0
                    && h.indexOf(':') == h.lastIndexOf(':')
                    && !h.startsWith("[")) {
                h = "http://" + h;
            }
            if (h.contains("://")) {
                try {
                    URI uri = URI.create(h);
                    if (uri.getHost() != null) {
                        h = uri.getHost();
                    }
                    if (uri.getPort() > 0) {
                        p = String.valueOf(uri.getPort());
                    }
                } catch (Exception ignored) {
                }
            }
            while (h.endsWith("/")) {
                h = h.substring(0, h.length() - 1);
            }
            int httpPort;
            try {
                httpPort = Integer.parseInt(p);
            } catch (Exception e) {
                httpPort = 8000;
            }
            int videoPort;
            try {
                videoPort = Integer.parseInt(videoPortField.getText().trim());
            } catch (Exception e) {
                videoPort = currentVideoPort(httpPort);
            }
            if (videoPort < 1 || videoPort > 65535) {
                videoPort = currentVideoPort(httpPort);
            }
            if (h.isEmpty()) {
                h = "127.0.0.1";
            }
            List<LinkEntry> links = connectionLinks(currentDevice, h, httpPort, videoPort,
                    password, webPort);
            rowsPanel.removeAll();
            for (LinkEntry entry : links) {
                JPanel row = new JPanel(new BorderLayout(4, 4));
                row.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createEmptyBorder(4, 4, 4, 4),
                        BorderFactory.createLineBorder(new Color(200, 200, 200))));
                JPanel head = new JPanel(new BorderLayout(4, 4));
                head.add(new JLabel(entry.label), BorderLayout.CENTER);
                JButton copy = new JButton("Копировать");
                copy.addActionListener(ev -> copyTextToClipboard(entry.url,
                        "Скопировано: " + entry.label));
                head.add(copy, BorderLayout.EAST);
                JTextField urlField = new JTextField(entry.url);
                urlField.setEditable(false);
                urlField.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                urlField.setCaretPosition(0);
                row.add(head, BorderLayout.NORTH);
                row.add(urlField, BorderLayout.CENTER);
                rowsPanel.add(row);
            }
            rowsPanel.add(Box.createVerticalStrut(4));
            rowsPanel.revalidate();
            rowsPanel.repaint();
            vlcLinksArea.setText(buildVlcLinks(currentDevice, h, httpPort, videoPort,
                    password, webPort));
            vlcLinksArea.setCaretPosition(0);
        };
        generate.run();

        JButton generateButton = new JButton("Сформировать");
        generateButton.addActionListener(e -> generate.run());
        JButton copyButton = new JButton("Копировать всё");
        copyButton.addActionListener(e -> copyTextToClipboard(
                vlcLinksArea.getText(), "Все ссылки скопированы в буфер обмена"));
        JButton closeButton = new JButton("Закрыть");
        closeButton.addActionListener(e -> dialog.dispose());

        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bottom.add(new JLabel("Сервер принимает обычный пароль или SHA-256."));
        bottom.add(generateButton);
        bottom.add(copyButton);
        bottom.add(closeButton);

        dialog.getContentPane().setLayout(new BorderLayout(4, 4));
        dialog.getContentPane().add(top, BorderLayout.NORTH);
        dialog.getContentPane().add(rowsScroll, BorderLayout.CENTER);
        dialog.getContentPane().add(bottom, BorderLayout.SOUTH);
        dialog.setSize(1150, 720);
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private void sendCommand(String type) {
        sendCommand(type, new JSONObject());
    }

    private void sendCommand(String type, JSONObject params) {
        if (token == null || currentDevice == null) {
            setStatus("Сначала подключитесь к камере");
            return;
        }
        if (commandRunning) {
            log("Другая команда ещё выполняется");
            return;
        }
        commandRunning = true;
        final String device = currentDevice;
        final String authToken = token;
        final String server = serverUrl();
        final JSONObject finalParams = params == null ? new JSONObject() : params;
        setControlsEnabled(false);
        log("→ " + type);
        new Thread(() -> {
            String message;
            JSONObject result = null;
            try {
                JSONObject body = new JSONObject();
                body.put("type", type);
                body.put("params", finalParams);
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                URI.create(server + "/api/client/devices/"
                                        + encodePath(device) + "/command?token="
                                        + encodeQuery(authToken)))
                        .timeout(Duration.ofSeconds(130))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                                StandardCharsets.UTF_8)).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                result = new JSONObject(response.body());
                message = response.statusCode() == 200
                        ? "← " + type + ": " + result.optString("ok")
                        : "Ошибка " + type + " HTTP " + response.statusCode();
            } catch (Exception e) {
                message = "Ошибка " + type + ": " + e.getMessage();
            }
            final String logMessage = message;
            final JSONObject finalResult = result;
            SwingUtilities.invokeLater(() -> {
                log(logMessage);
                if (finalResult != null) {
                    log(finalResult.toString(2));
                    if ("list_files".equals(type)) {
                        JSONArray files = finalResult.optJSONArray("files");
                        if (files == null) {
                            JSONObject resultObject = finalResult.optJSONObject("result");
                            files = resultObject == null ? null
                                    : resultObject.optJSONArray("files");
                        }
                        fileModel.clear();
                        if (files != null) {
                            for (int i = 0; i < files.length(); i++) {
                                JSONObject file = files.optJSONObject(i);
                                if (file != null) {
                                    fileModel.addElement(file.optString("name"));
                                }
                            }
                        }
                    }
                }
                commandRunning = false;
                setControlsEnabled(token != null);
                refreshDevices(false);
                if (finalResult != null && finalResult.optBoolean("ok", false)
                        && ("take_photo".equals(type)
                        || "take_and_send_photo".equals(type)
                        || "stop_and_send_video".equals(type)
                        || "delete_files".equals(type))) {
                    SwingUtilities.invokeLater(() -> sendCommand("list_files"));
                }
            });
        }, "client-command").start();
    }

    private Path effectiveDownloadDir() {
        String saved = prefs.get("download_dir", "");
        if (saved != null && !saved.trim().isEmpty()) {
            try {
                return Paths.get(saved.trim());
            } catch (RuntimeException ignored) {
            }
        }
        if (currentDevice != null && !currentDevice.isEmpty()) {
            return Paths.get(System.getProperty("user.home"),
                    "Huawei360Downloads", safeName(currentDevice));
        }
        return Paths.get(System.getProperty("user.home"), "Huawei360Downloads");
    }

    private void refreshDownloadedList() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::refreshDownloadedList);
            return;
        }
        Path directory = effectiveDownloadDir();
        downloadDirLabel.setText("Каталог загрузок: " + directory);
        downloadedModel.clear();
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (java.util.stream.Stream<Path> stream = Files.list(directory)) {
            stream.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(downloadedModel::addElement);
        } catch (IOException e) {
            log("Не удалось прочитать каталог загрузок: " + e.getMessage());
        }
    }

    private void deleteDownloadedSelected() {
        List<String> selected = downloadedList.getSelectedValuesList();
        if (selected.isEmpty()) {
            log("Выберите скачанный файл в списке");
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                "Удалить выбранные файлы (" + selected.size()
                        + ") из папки загрузок Windows-клиента?",
                "Удаление скачанных файлов", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.OK_OPTION) {
            return;
        }
        final Path directory = effectiveDownloadDir();
        new Thread(() -> {
            int deleted = 0;
            for (String name : selected) {
                Path target = directory.resolve(name).normalize();
                if (!target.startsWith(directory)) {
                    continue;
                }
                try {
                    if (Files.deleteIfExists(target)) {
                        deleted++;
                    }
                } catch (IOException e) {
                    log("Не удалось удалить " + target + ": " + e.getMessage());
                }
            }
            final int count = deleted;
            SwingUtilities.invokeLater(() -> {
                log("Удалено скачанных файлов: " + count);
                refreshDownloadedList();
            });
        }, "client-delete-downloads").start();
    }

    private void downloadSelected() {
        List<String> selected = new ArrayList<>(fileList.getSelectedValuesList());
        if (selected.isEmpty()) {
            log("Выберите файл или файлы в списке");
            return;
        }
        if (token == null || currentDevice == null) {
            setStatus("Сначала подключитесь к камере");
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Выберите каталог для сохранения выбранных файлов");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setMultiSelectionEnabled(false);
        File initial = effectiveDownloadDir().toFile();
        while (initial != null && !initial.isDirectory()) {
            initial = initial.getParentFile();
        }
        if (initial != null) {
            chooser.setCurrentDirectory(initial);
        }
        if (chooser.showDialog(this, "Сохранить сюда") != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File chosen = chooser.getSelectedFile();
        if (chosen == null) {
            return;
        }
        prefs.put("download_dir", chosen.getAbsolutePath());
        try {
            prefs.flush();
        } catch (Exception ignored) {
        }
        final Path directory = chosen.toPath();
        downloadDirLabel.setText("Каталог загрузок: " + directory);
        refreshDownloadedList();
        final String device = currentDevice;
        final String authToken = token;
        final String server = serverUrl();
        new Thread(() -> {
            for (String name : selected) {
                log("↓ " + name);
                try {
                    HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(
                                    URI.create(server + "/api/client/devices/"
                                            + encodePath(device) + "/download?token="
                                            + encodeQuery(authToken) + "&name="
                                            + encodeQuery(name)))
                            .timeout(Duration.ofSeconds(130)).GET().build(),
                            HttpResponse.BodyHandlers.ofInputStream());
                    if (response.statusCode() != 200) {
                        String error = new String(response.body().readAllBytes(),
                                StandardCharsets.UTF_8);
                        log("Ошибка загрузки " + name + ": " + error);
                        continue;
                    }
                    Path target = directory.resolve(name).normalize();
                    if (!target.startsWith(directory)) {
                        log("Недопустимое имя файла: " + name);
                        continue;
                    }
                    try (InputStream input = response.body()) {
                        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    log("Сохранено: " + target);
                } catch (Exception e) {
                    log("Ошибка загрузки " + name + ": " + e.getMessage());
                }
            }
            SwingUtilities.invokeLater(this::refreshDownloadedList);
        }, "client-download").start();
    }

    private void setStatus(String message) {
        statusLabel.setText(message);
    }

    private void log(String message) {
        if (SwingUtilities.isEventDispatchThread()) {
            appendLog(message);
        } else {
            SwingUtilities.invokeLater(() -> appendLog(message));
        }
    }

    private void appendLog(String message) {
        logArea.append(message + "\n");
        logArea.setCaretPosition(logArea.getDocument().getLength());
        System.out.println(message);
    }

    private static String rememberedKey(String server, String device) {
        return "dev_" + sha256(server + "|" + device);
    }

    private static String clientPasswordKey(String server) {
        return "cli_" + sha256(server);
    }

    private static String sha256(String value) {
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

    private static String encodePath(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String safeName(String value) {
        if (value == null || value.isEmpty()) {
            return "camera";
        }
        return value.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static final class DeviceItem {
        final String name;
        final boolean online;
        final boolean video;
        final boolean audioActive;
        final JSONObject telemetry;

        DeviceItem(JSONObject object) {
            this.name = object.optString("name", "?");
            this.online = object.optBoolean("online", false);
            this.video = object.optBoolean("video", false);
            this.audioActive = object.optBoolean("audioActive", false);
            JSONObject t = object.optJSONObject("telemetry");
            this.telemetry = t == null ? new JSONObject() : t;
        }

        @Override
        public String toString() {
            return name + (online ? "   [в сети]" : "   [ОТКЛЮЧЕНО]")
                    + (video ? " ▶" : "") + (audioActive ? " ♪" : "");
        }
    }
}
