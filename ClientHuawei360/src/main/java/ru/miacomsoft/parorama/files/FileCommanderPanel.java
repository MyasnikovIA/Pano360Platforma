package ru.miacomsoft.parorama.files;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.scrcpy.gui.ScrcpyPanel;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Вкладка «File»: двухпанельный файловый менеджер в стиле Windows Commander.
 *
 * Левая панель — локальный компьютер (Windows), правая — Android-устройство
 * через ADB (тот же транспорт, что использует вкладка «Scrcpy (ADB)»).
 *
 * Поддерживается:
 *   • навигация по каталогам (двойной клик, «Вверх», поле пути);
 *   • копирование / перемещение / вставка (кнопки, контекстное меню, F5/F6);
 *   • удаление, переименование, создание папок — с обеих сторон;
 *   • загрузка файлов/папок на устройство (кнопка, drag&drop из Проводника);
 *   • скачивание файлов/папок с устройства (кнопка, drag&drop в левую панель);
 *   • drag&drop между панелями и из Проводника Windows.
 */
public class FileCommanderPanel extends JPanel {

    private static final String TRANSFER_PREFIX = "HUAWEI-FILE-ENTRIES:";

    public static final class TransferData {
        public final List<FileEntry> entries;
        public final boolean fromLocal;

        public TransferData(List<FileEntry> entries, boolean fromLocal) {
            this.entries = entries;
            this.fromLocal = fromLocal;
        }
    }

    private final LocalFileBackend localBackend = new LocalFileBackend();
    private final AdbFileBackend adbBackend = new AdbFileBackend();

    private final FilePanel localPanel;
    private final FilePanel remotePanel;
    private FilePanel activePanel;

    private List<FileEntry> clipboard = new ArrayList<>();
    private boolean clipboardFromLocal;
    private boolean clipboardMove;

    private final JButton pasteButton = new JButton("Вставить");
    private final JLabel adbStatusLabel = new JLabel("ADB: проверка…");
    private final JTextArea logArea = new JTextArea(7, 80);

    private ScrcpyPanel scrcpyPanel;
    private Supplier<String> deviceSupplier;
    private final AtomicBoolean autoConnecting = new AtomicBoolean(false);

    @FunctionalInterface
    private interface Work {
        void run() throws Exception;
    }

    public FileCommanderPanel() {
        localPanel = new FilePanel(localBackend, this);
        remotePanel = new FilePanel(adbBackend, this);
        activePanel = localPanel;
        buildUi();
        updateButtons();
        refreshAdbStatus();
    }

    // =====================================================================
    // UI
    // =====================================================================

    private void buildUi() {
        setLayout(new BorderLayout(4, 4));
        setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));

        JPanel north = new JPanel();
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JButton refreshBtn = new JButton("Обновить");
        refreshBtn.addActionListener(e -> {
            tryAutoConnect();
            refreshPanels();
        });
        JButton copyBtn = new JButton("Копировать");
        copyBtn.addActionListener(e -> copySelection(activePanel, false));
        JButton moveBtn = new JButton("Переместить");
        moveBtn.addActionListener(e -> copySelection(activePanel, true));
        pasteButton.addActionListener(e -> pasteInto(activePanel));
        JButton deleteBtn = new JButton("Удалить");
        deleteBtn.addActionListener(e -> deleteSelection(activePanel));
        JButton renameBtn = new JButton("Переименовать");
        renameBtn.addActionListener(e -> renameSelection(activePanel));
        JButton mkdirBtn = new JButton("Новая папка");
        mkdirBtn.addActionListener(e -> mkdir(activePanel));
        JButton downloadBtn = new JButton("Скачать в…");
        downloadBtn.setToolTipText("Скачать выбранные файлы/каталоги с Android в выбранный каталог ПК");
        downloadBtn.addActionListener(e -> downloadSelectedTo(remotePanel));
        JButton uploadBtn = new JButton("Загрузить на устройство");
        uploadBtn.setToolTipText("Загрузить выбранные файлы/каталоги из левой панели "
                + "в текущий каталог Android (правая панель)");
        uploadBtn.addActionListener(e -> uploadSelectedToDevice());

        row1.add(refreshBtn);
        row1.add(copyBtn);
        row1.add(moveBtn);
        row1.add(pasteButton);
        row1.add(deleteBtn);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        row2.add(renameBtn);
        row2.add(mkdirBtn);
        row2.add(downloadBtn);
        row2.add(uploadBtn);

        JPanel row3 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        row3.add(adbStatusLabel);

        north.add(row1);
        north.add(row2);
        north.add(row3);
        add(north, BorderLayout.NORTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, localPanel, remotePanel);
        split.setResizeWeight(0.5);
        split.setDividerLocation(0.5);
        add(split, BorderLayout.CENTER);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JPanel south = new JPanel(new BorderLayout());
        JLabel hint = new JLabel("Drag&drop: из Проводника Windows — в правую панель (загрузка на Android), "
                + "из правой панели — в левую (скачивание). F5 — копировать, F6 — переместить, F8 — удалить.");
        hint.setForeground(new Color(110, 110, 110));
        hint.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
        south.add(hint, BorderLayout.NORTH);
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setPreferredSize(new Dimension(0, 120));
        south.add(logScroll, BorderLayout.CENTER);
        add(south, BorderLayout.SOUTH);

        bindKey(KeyEvent.VK_F5, "copy", () -> copySelection(activePanel, false));
        bindKey(KeyEvent.VK_F6, "move", () -> copySelection(activePanel, true));
        bindKey(KeyEvent.VK_F7, "mkdir", () -> mkdir(activePanel));
        bindKey(KeyEvent.VK_F8, "delete", () -> deleteSelection(activePanel));
    }

    private void bindKey(int keyCode, String name, Runnable action) {
        getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
                .put(KeyStroke.getKeyStroke(keyCode, 0), name);
        getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (action != null) {
                    action.run();
                }
            }
        });
    }

    public void onShown() {
        tryAutoConnect();
        refreshPanels();
    }

    public void setScrcpyPanel(ScrcpyPanel scrcpyPanel) {
        this.scrcpyPanel = scrcpyPanel;
    }

    public void setDeviceSupplier(Supplier<String> deviceSupplier) {
        this.deviceSupplier = deviceSupplier;
    }

    /**
     * Автоматически поднимает ADB-сессию для текущей камеры (если ещё не
     * подключена), чтобы вкладка File работала сразу после подключения камеры.
     */
    private void tryAutoConnect() {
        final ScrcpyPanel sp = scrcpyPanel;
        final Supplier<String> sup = deviceSupplier;
        if (sp == null || sup == null) {
            return;
        }
        final String name = sup.get();
        if (name == null || name.isEmpty()) {
            return;
        }
        if (!autoConnecting.compareAndSet(false, true)) {
            return;
        }
        appendLog("Проверка ADB…");
        new SwingWorker<Boolean, Void>() {
            @Override
            protected Boolean doInBackground() {
                if (adbBackend.connectedSerial() != null) {
                    return true;
                }
                return sp.ensureAdbSession(name);
            }

            @Override
            protected void done() {
                autoConnecting.set(false);
                try {
                    boolean ok = Boolean.TRUE.equals(get());
                    if (!ok) {
                        appendLog("ADB не подключён: откройте вкладку «Scrcpy (ADB)» "
                                + "и подключитесь вручную");
                    }
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    appendLog("ADB: " + cause.getMessage());
                }
                refreshPanels();
            }
        }.execute();
    }

    public void refreshPanels() {
        if (localPanel != null) {
            localPanel.refresh();
        }
        if (remotePanel != null) {
            remotePanel.refresh();
        }
        refreshAdbStatus();
    }

    private void refreshAdbStatus() {
        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                return adbBackend.connectedSerial();
            }

            @Override
            protected void done() {
                try {
                    String s = get();
                    if (s == null) {
                        adbStatusLabel.setText("ADB: не подключён (подключитесь во вкладке «Scrcpy (ADB)»)");
                        adbStatusLabel.setForeground(new Color(170, 0, 0));
                    } else {
                        adbStatusLabel.setText("ADB: " + s);
                        adbStatusLabel.setForeground(new Color(0, 110, 0));
                    }
                } catch (Exception ex) {
                    adbStatusLabel.setText("ADB: ошибка");
                    adbStatusLabel.setForeground(new Color(170, 0, 0));
                }
            }
        }.execute();
    }

    // =====================================================================
    // Операции
    // =====================================================================

    public void setActivePanel(FilePanel panel) {
        if (panel != null) {
            activePanel = panel;
        }
    }

    public boolean hasClipboard() {
        return !clipboard.isEmpty();
    }

    public void copySelection(FilePanel source, boolean move) {
        if (source == null) {
            return;
        }
        List<FileEntry> entries = source.getSelectedEntries();
        if (entries.isEmpty()) {
            appendLog("Не выбраны файлы или каталоги");
            return;
        }
        clipboard = new ArrayList<>(entries);
        clipboardFromLocal = source.isLocal();
        clipboardMove = move;
        updateButtons();
        appendLog((move ? "Переместить: " : "Копировать: ") + entries.size()
                + " объект(ов) из " + source.getBackend().label());
    }

    public void pasteInto(FilePanel target) {
        if (target == null || clipboard.isEmpty()) {
            return;
        }
        final List<FileEntry> items = new ArrayList<>(clipboard);
        final boolean fromLocal = clipboardFromLocal;
        final boolean move = clipboardMove;
        final String dstDir = target.getCurrentPath();
        final boolean toLocal = target.isLocal();
        final List<String> srcPaths = paths(items);
        if (dstDir == null || dstDir.isBlank()) {
            appendLog("Не выбран каталог назначения");
            return;
        }

        if (fromLocal && toLocal) {
            runTask(move ? "Перемещение" : "Копирование",
                    () -> localBackend.copyWithin(srcPaths, dstDir, move),
                    move ? this::clearClipboard : null);
        } else if (!fromLocal && !toLocal) {
            runTask(move ? "Перемещение на устройстве" : "Копирование на устройстве",
                    () -> adbBackend.copyWithin(srcPaths, dstDir, move),
                    move ? this::clearClipboard : null);
        } else if (fromLocal) {
            runTask(move ? "Перемещение на устройство" : "Загрузка на устройство", () -> {
                adbBackend.push(srcPaths, dstDir);
                if (move) {
                    for (String p : srcPaths) {
                        localBackend.delete(p);
                    }
                }
            }, move ? this::clearClipboard : null);
        } else {
            runTask(move ? "Перемещение на ПК" : "Скачивание на ПК", () -> {
                adbBackend.pull(srcPaths, dstDir);
                if (move) {
                    for (String p : srcPaths) {
                        adbBackend.delete(p);
                    }
                }
            }, move ? this::clearClipboard : null);
        }
    }

    private void clearClipboard() {
        clipboard = new ArrayList<>();
        clipboardFromLocal = false;
        clipboardMove = false;
        updateButtons();
    }

    public void deleteSelection(FilePanel panel) {
        if (panel == null) {
            return;
        }
        final List<FileEntry> entries = panel.getSelectedEntries();
        if (entries.isEmpty()) {
            appendLog("Не выбраны файлы или каталоги");
            return;
        }
        for (FileEntry e : entries) {
            if (panel.getBackend().parent(e.path) == null) {
                appendLog("Нельзя удалить корень: " + e.path);
                return;
            }
        }
        String msg = entries.size() == 1
                ? "Удалить «" + entries.get(0).name + "»?"
                : "Удалить выбранные объекты (" + entries.size() + ")?";
        int answer = JOptionPane.showConfirmDialog(this, msg, "Удаление",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer != JOptionPane.OK_OPTION) {
            return;
        }
        final FileBackend backend = panel.getBackend();
        runTask("Удаление", () -> {
            for (FileEntry e : entries) {
                backend.delete(e.path);
            }
        }, null);
    }

    public void renameSelection(FilePanel panel) {
        if (panel == null) {
            return;
        }
        List<FileEntry> entries = panel.getSelectedEntries();
        if (entries.size() != 1) {
            appendLog("Для переименования выберите один объект");
            return;
        }
        FileEntry e = entries.get(0);
        String name = (String) JOptionPane.showInputDialog(this, "Новое имя:",
                "Переименование", JOptionPane.PLAIN_MESSAGE, null, null, e.name);
        if (name == null) {
            return;
        }
        name = name.trim();
        if (name.isEmpty() || name.equals(e.name)) {
            return;
        }
        if (name.contains("/") || name.contains("\\")) {
            appendLog("Имя не должно содержать / и \\");
            return;
        }
        final FileBackend backend = panel.getBackend();
        final String dst = backend.join(panel.getCurrentPath(), name);
        runTask("Переименование", () -> backend.rename(e.path, dst), null);
    }

    public void mkdir(FilePanel panel) {
        if (panel == null) {
            return;
        }
        String name = (String) JOptionPane.showInputDialog(this, "Имя новой папки:",
                "Новая папка", JOptionPane.PLAIN_MESSAGE, null, null, "NewFolder");
        if (name == null) {
            return;
        }
        name = name.trim();
        if (name.isEmpty()) {
            return;
        }
        if (name.contains("/") || name.contains("\\")) {
            appendLog("Имя не должно содержать / и \\");
            return;
        }
        final FileBackend backend = panel.getBackend();
        final String path = backend.join(panel.getCurrentPath(), name);
        runTask("Создание папки", () -> backend.mkdir(path), null);
    }

    public void downloadSelectedTo(FilePanel source) {
        List<FileEntry> entries = source == null ? new ArrayList<>() : source.getSelectedEntries();
        if (entries.isEmpty() && !clipboard.isEmpty() && !clipboardFromLocal) {
            entries = new ArrayList<>(clipboard);
        }
        if (entries.isEmpty()) {
            appendLog("Не выбраны файлы для скачивания (выделите их в правой панели)");
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Куда скачать с Android");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setAcceptAllFileFilterUsed(false);
        File cur = new File(localPanel.getCurrentPath() == null
                ? System.getProperty("user.home") : localPanel.getCurrentPath());
        while (cur != null && !cur.isDirectory()) {
            cur = cur.getParentFile();
        }
        if (cur != null) {
            chooser.setCurrentDirectory(cur);
        }
        if (chooser.showDialog(this, "Скачать сюда") != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File dir = chooser.getSelectedFile();
        if (dir == null) {
            return;
        }
        final List<String> src = paths(entries);
        final String target = dir.getAbsolutePath();
        runTask("Скачивание на ПК", () -> adbBackend.pull(src, target), null);
    }

    public void uploadSelectedToDevice() {
        List<FileEntry> entries = localPanel.getSelectedEntries();
        if (entries.isEmpty() && !clipboard.isEmpty() && clipboardFromLocal) {
            entries = new ArrayList<>(clipboard);
        }
        if (entries.isEmpty()) {
            appendLog("Не выбраны файлы для загрузки (выделите их в левой панели)");
            return;
        }
        String dst = remotePanel.getCurrentPath();
        if (dst == null || dst.isBlank()) {
            appendLog("Не выбран каталог Android (правая панель)");
            return;
        }
        final List<String> src = paths(entries);
        final String target = dst;
        runTask("Загрузка на устройство", () -> adbBackend.push(src, target), null);
    }

    // =====================================================================
    // Drag & Drop
    // =====================================================================

    public void importLocalFiles(List<File> files, FilePanel target) {
        if (target == null || files == null || files.isEmpty()) {
            return;
        }
        final List<String> src = new ArrayList<>();
        for (File f : files) {
            src.add(f.getAbsolutePath());
        }
        final String dst = target.getCurrentPath();
        if (dst == null || dst.isBlank()) {
            appendLog("Не выбран каталог назначения");
            return;
        }
        if (target.isLocal()) {
            runTask("Копирование", () -> localBackend.copyWithin(src, dst, false), null);
        } else {
            runTask("Загрузка на устройство", () -> adbBackend.push(src, dst), null);
        }
    }

    public void importEntries(List<FileEntry> entries, boolean fromLocal, FilePanel target) {
        if (target == null || entries == null || entries.isEmpty()) {
            return;
        }
        final List<String> src = paths(entries);
        final String dst = target.getCurrentPath();
        if (dst == null || dst.isBlank()) {
            appendLog("Не выбран каталог назначения");
            return;
        }
        if (target.isLocal()) {
            if (fromLocal) {
                runTask("Копирование", () -> localBackend.copyWithin(src, dst, false), null);
            } else {
                runTask("Скачивание на ПК", () -> adbBackend.pull(src, dst), null);
            }
        } else {
            if (fromLocal) {
                runTask("Загрузка на устройство", () -> adbBackend.push(src, dst), null);
            } else {
                runTask("Копирование на устройстве",
                        () -> adbBackend.copyWithin(src, dst, false), null);
            }
        }
    }

    public String encodeTransfer(List<FileEntry> entries, boolean fromLocal) {
        JSONObject root = new JSONObject();
        root.put("fromLocal", fromLocal);
        JSONArray array = new JSONArray();
        for (FileEntry e : entries) {
            JSONObject item = new JSONObject();
            item.put("name", e.name);
            item.put("path", e.path);
            item.put("dir", e.directory);
            item.put("size", e.size);
            item.put("modified", e.modified);
            array.put(item);
        }
        root.put("entries", array);
        return TRANSFER_PREFIX + root.toString();
    }

    public TransferData decodeTransfer(String payload) {
        if (payload == null || !payload.startsWith(TRANSFER_PREFIX)) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(payload.substring(TRANSFER_PREFIX.length()));
            JSONArray array = root.optJSONArray("entries");
            List<FileEntry> list = new ArrayList<>();
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.optJSONObject(i);
                    if (item != null) {
                        list.add(new FileEntry(item.optString("name"),
                                item.optString("path"), item.optBoolean("dir"),
                                item.optLong("size"), item.optLong("modified")));
                    }
                }
            }
            return new TransferData(list, root.optBoolean("fromLocal", false));
        } catch (Exception e) {
            return null;
        }
    }

    // =====================================================================
    // Вспомогательное
    // =====================================================================

    private static List<String> paths(List<FileEntry> entries) {
        List<String> out = new ArrayList<>();
        for (FileEntry e : entries) {
            out.add(e.path);
        }
        return out;
    }

    private void updateButtons() {
        if (pasteButton != null) {
            pasteButton.setEnabled(!clipboard.isEmpty());
        }
    }

    public void appendLog(String message) {
        if (message == null) {
            return;
        }
        if (SwingUtilities.isEventDispatchThread()) {
            if (logArea != null) {
                logArea.append(message + "\n");
                logArea.setCaretPosition(logArea.getDocument().getLength());
            }
        } else {
            SwingUtilities.invokeLater(() -> appendLog(message));
        }
    }

    private void runTask(String title, Work work, Runnable onSuccess) {
        appendLog("→ " + title + "...");
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                work.run();
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();
                    appendLog("✓ " + title);
                    if (onSuccess != null) {
                        onSuccess.run();
                    }
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    appendLog("✗ " + title + ": " + cause.getMessage());
                }
                updateButtons();
                refreshPanels();
            }
        }.execute();
    }
}
