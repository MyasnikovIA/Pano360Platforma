package ru.miacomsoft.parorama;

import org.json.JSONObject;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Swing control panel for the relay server.  It shows registered cameras,
 * their telemetry and lets the operator send camera commands and inspect
 * uploaded files.
 */
public final class ServerFrame extends JFrame {
    private final CameraServer server;
    private final Runnable onShutdown;
    private final DefaultTableModel deviceModel;
    private final JTable deviceTable;
    private final JTextArea telemetryArea;
    private final JTextArea logArea;
    private final DefaultListModel<String> uploadsModel = new DefaultListModel<>();
    private final JList<String> uploadsList;
    private final List<JButton> commandButtons = new ArrayList<>();
    private boolean commandRunning;

    public ServerFrame(CameraServer server, int relayPort, Runnable onShutdown) {
        super("Huawei360 Server");
        this.server = server;
        this.onShutdown = onShutdown;
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setSize(1180, 760);
        setLocationRelativeTo(null);

        JLabel header = new JLabel("  HTTP " + server.getHttpPort()
                + "   |   видео/звук " + server.getVideoPort()
                + "   |   телеметрия " + server.getTelemetryPort()
                + "   |   поток клиентам " + server.getStreamPort()
                + "   |   Scrcpy relay " + relayPort
                + "   |   файлы " + server.getUploadsDir().getAbsolutePath());
        header.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        add(header, BorderLayout.NORTH);

        deviceModel = new DefaultTableModel(new Object[]{
                "Устройство", "Онлайн", "Видео", "Звук", "Размер", "FPS", "Файлов"
        }, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        deviceTable = new JTable(deviceModel);
        deviceTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        deviceTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                refreshSelected();
            }
        });
        telemetryArea = new JTextArea(8, 40);
        telemetryArea.setEditable(false);
        telemetryArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JSplitPane center = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                new JScrollPane(deviceTable), new JScrollPane(telemetryArea));
        center.setResizeWeight(0.45);
        add(center, BorderLayout.CENTER);

        JPanel tools = new JPanel(new BorderLayout(6, 6));
        tools.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        JPanel buttons = new JPanel(new GridLayout(0, 2, 4, 4));
        addButton(buttons, "Фото", "take_photo", new JSONObject(), 90000);
        addButton(buttons, "Фото + JSON", "take_and_send_photo", new JSONObject(), 120000);
        addButton(buttons, "Старт записи", "start_recording", new JSONObject(), 30000);
        addButton(buttons, "Стоп + видео", "stop_and_send_video", new JSONObject(), 120000);
        addButton(buttons, "Последнее фото", "send_photo", new JSONObject(), 60000);
        addButton(buttons, "Последнее видео", "send_video", new JSONObject(), 60000);
        addButton(buttons, "Тур старт", "start_tour", new JSONObject(), 15000);
        addButton(buttons, "Тур стоп", "stop_tour", new JSONObject(), 15000);
        addButton(buttons, "Список файлов", "list_files", new JSONObject(), 30000);
        JButton openFolder = new JButton("Открыть папку загрузок");
        openFolder.addActionListener(e -> openUploadsFolder());
        buttons.add(openFolder);
        tools.add(buttons, BorderLayout.NORTH);

        uploadsList = new JList<>(uploadsModel);
        tools.add(new JScrollPane(uploadsList), BorderLayout.CENTER);
        add(tools, BorderLayout.EAST);

        logArea = new JTextArea(7, 80);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        add(new JScrollPane(logArea), BorderLayout.SOUTH);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (onShutdown != null) {
                    onShutdown.run();
                } else {
                    server.stop();
                }
            }
        });
        Timer timer = new Timer(1000, e -> refreshDevices());
        timer.start();
    }

    private void addButton(JPanel parent, String label, String command,
                           JSONObject params, long timeoutMs) {
        JButton button = new JButton(label);
        button.addActionListener(e -> runCommand(command, params, timeoutMs));
        commandButtons.add(button);
        parent.add(button);
    }

    private void refreshDevices() {
        String selected = selectedDevice();
        List<CameraServer.DeviceInfo> infos = server.getDeviceInfos();
        deviceModel.setRowCount(0);
        int selectedRow = -1;
        for (int i = 0; i < infos.size(); i++) {
            CameraServer.DeviceInfo info = infos.get(i);
            deviceModel.addRow(new Object[]{
                    info.name, info.online ? "да" : "нет", info.video ? "да" : "нет",
                    info.audio ? "да" : "нет",
                    info.width > 0 ? info.width + "x" + info.height : "-",
                    info.fps, info.uploads
            });
            if (info.name.equals(selected)) {
                selectedRow = i;
            }
        }
        if (selectedRow >= 0) {
            deviceTable.setRowSelectionInterval(selectedRow, selectedRow);
        }
        if (selectedRow < 0) {
            telemetryArea.setText("");
            uploadsModel.clear();
        } else {
            refreshSelected();
        }
    }

    private void refreshSelected() {
        String name = selectedDevice();
        if (name == null) {
            telemetryArea.setText("");
            uploadsModel.clear();
            return;
        }
        for (CameraServer.DeviceInfo info : server.getDeviceInfos()) {
            if (info.name.equals(name)) {
                telemetryArea.setText(new JSONObject(info.telemetry).toString(2));
                break;
            }
        }
        uploadsModel.clear();
        for (CameraServer.UploadInfo upload : server.getUploads(name)) {
            uploadsModel.addElement(upload.kind + " / " + upload.name
                    + "  (" + upload.size + " байт)");
        }
    }

    private String selectedDevice() {
        int row = deviceTable.getSelectedRow();
        if (row < 0) {
            return null;
        }
        return String.valueOf(deviceModel.getValueAt(row, 0));
    }

    private void runCommand(String type, JSONObject params, long timeoutMs) {
        String device = selectedDevice();
        if (device == null) {
            log("Выберите устройство");
            return;
        }
        if (commandRunning) {
            log("Другая команда ещё выполняется");
            return;
        }
        commandRunning = true;
        for (JButton button : commandButtons) {
            button.setEnabled(false);
        }
        log("→ " + device + ": " + type);
        new Thread(() -> {
            String message;
            try {
                JSONObject result = server.runAdminCommand(device, type, params, timeoutMs);
                message = "← " + type + ": " + result.toString();
            } catch (Exception e) {
                message = "Ошибка " + type + ": " + e.getMessage();
            }
            final String output = message;
            SwingUtilities.invokeLater(() -> {
                log(output);
                commandRunning = false;
                for (JButton button : commandButtons) {
                    button.setEnabled(true);
                }
                refreshSelected();
            });
        }, "admin-" + type).start();
    }

    private void openUploadsFolder() {
        File directory = server.getUploadsDir();
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(directory);
            } else {
                log("Папка загрузок: " + directory.getAbsolutePath());
            }
        } catch (Exception e) {
            log("Папка загрузок: " + directory.getAbsolutePath());
        }
    }

    private void log(String message) {
        logArea.append(message + "\n");
        logArea.setCaretPosition(logArea.getDocument().getLength());
        System.out.println(message);
    }
}
