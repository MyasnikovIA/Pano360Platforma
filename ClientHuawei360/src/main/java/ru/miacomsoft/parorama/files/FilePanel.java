package ru.miacomsoft.parorama.files;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Одна панель двухпанельного файлового менеджера (левая — Windows,
 * правая — Android).
 */
public class FilePanel extends JPanel {

    private final FileBackend backend;
    private final FileCommanderPanel commander;

    private final JTextField pathField = new JTextField();
    private final EntryTableModel model = new EntryTableModel();
    private final JTable table = new JTable(model);
    private JLabel titleLabel;

    private volatile String currentPath;
    private final AtomicLong loadSeq = new AtomicLong();

    public FilePanel(FileBackend backend, FileCommanderPanel commander) {
        this.backend = backend;
        this.commander = commander;
        buildUi();
        navigate(backend.defaultDir());
    }

    // =====================================================================
    // UI
    // =====================================================================

    private void buildUi() {
        setLayout(new BorderLayout(2, 2));

        JPanel top = new JPanel(new BorderLayout(4, 4));
        JButton upBtn = new JButton("Вверх");
        upBtn.addActionListener(e -> up());
        JButton refreshBtn = new JButton("Обновить");
        refreshBtn.addActionListener(e -> refresh());
        JButton rootsBtn = new JButton("Диски");
        rootsBtn.setToolTipText("Выбрать диск или хранилище");
        rootsBtn.addActionListener(e -> showRootsMenu(rootsBtn));
        JPanel navButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
        navButtons.add(upBtn);
        navButtons.add(refreshBtn);
        navButtons.add(rootsBtn);
        top.add(navButtons, BorderLayout.WEST);
        pathField.addActionListener(e -> navigate(pathField.getText().trim()));
        pathField.setToolTipText("Введите путь и нажмите Enter");
        pathField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(FocusEvent e) {
                commander.setActivePanel(FilePanel.this);
            }
        });
        top.add(pathField, BorderLayout.CENTER);
        titleLabel = new JLabel(" " + backend.label() + " ");
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD));
        top.add(titleLabel, BorderLayout.EAST);
        add(top, BorderLayout.NORTH);

        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setRowHeight(22);
        table.setFillsViewportHeight(true);
        table.setDragEnabled(true);
        table.setDropMode(DropMode.ON);
        table.setTransferHandler(new PanelTransferHandler());
        table.getColumnModel().getColumn(0).setPreferredWidth(260);
        table.getColumnModel().getColumn(1).setPreferredWidth(90);
        table.getColumnModel().getColumn(2).setPreferredWidth(130);

        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                commander.setActivePanel(FilePanel.this);
                if (e.getClickCount() == 2) {
                    int row = table.rowAtPoint(e.getPoint());
                    if (row < 0) {
                        return;
                    }
                    FileEntry entry = model.get(table.convertRowIndexToModel(row));
                    if (entry.directory) {
                        navigate(entry.path);
                    }
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowPopup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowPopup(e);
            }
        });
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                commander.setActivePanel(FilePanel.this);
            }
        });

        add(new JScrollPane(table), BorderLayout.CENTER);
    }

    private void maybeShowPopup(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int row = table.rowAtPoint(e.getPoint());
        if (row >= 0 && !table.isRowSelected(row)) {
            table.setRowSelectionInterval(row, row);
        }
        commander.setActivePanel(this);

        JPopupMenu menu = new JPopupMenu();
        JMenuItem open = new JMenuItem("Открыть");
        open.addActionListener(a -> openSelected());
        JMenuItem copy = new JMenuItem("Копировать");
        copy.addActionListener(a -> commander.copySelection(this, false));
        JMenuItem move = new JMenuItem("Переместить");
        move.addActionListener(a -> commander.copySelection(this, true));
        JMenuItem paste = new JMenuItem("Вставить");
        paste.setEnabled(commander.hasClipboard());
        paste.addActionListener(a -> commander.pasteInto(this));
        JMenuItem delete = new JMenuItem("Удалить");
        delete.addActionListener(a -> commander.deleteSelection(this));
        JMenuItem rename = new JMenuItem("Переименовать…");
        rename.addActionListener(a -> commander.renameSelection(this));
        JMenuItem mkdir = new JMenuItem("Новая папка…");
        mkdir.addActionListener(a -> commander.mkdir(this));
        JMenuItem download = new JMenuItem("Скачать в…");
        download.setEnabled(!backend.isLocal());
        download.addActionListener(a -> commander.downloadSelectedTo(this));
        JMenuItem up = new JMenuItem("Вверх");
        up.addActionListener(a -> up());
        JMenuItem refresh = new JMenuItem("Обновить");
        refresh.addActionListener(a -> refresh());

        menu.add(open);
        menu.add(copy);
        menu.add(move);
        menu.add(paste);
        menu.addSeparator();
        menu.add(delete);
        menu.add(rename);
        menu.add(mkdir);
        menu.addSeparator();
        menu.add(download);
        menu.add(up);
        menu.add(refresh);
        menu.show(table, e.getX(), e.getY());
    }

    private void openSelected() {
        List<FileEntry> entries = getSelectedEntries();
        if (entries.size() == 1 && entries.get(0).directory) {
            navigate(entries.get(0).path);
        }
    }

    /** Обновить подпись панели (например, при смене транспорта ADB/приложение). */
    public void updateTitle() {
        if (titleLabel != null) {
            titleLabel.setText(" " + backend.label() + " ");
        }
    }

    private void showRootsMenu(final JButton anchor) {
        new SwingWorker<List<FileEntry>, Void>() {
            @Override
            protected List<FileEntry> doInBackground() throws Exception {
                return backend.roots();
            }

            @Override
            protected void done() {
                try {
                    List<FileEntry> roots = get();
                    JPopupMenu menu = new JPopupMenu();
                    if (roots.isEmpty()) {
                        JMenuItem none = new JMenuItem("Список дисков недоступен");
                        none.setEnabled(false);
                        menu.add(none);
                    } else {
                        for (FileEntry root : roots) {
                            JMenuItem item = new JMenuItem(root.name + "   " + root.path);
                            item.addActionListener(a -> navigate(root.path));
                            menu.add(item);
                        }
                    }
                    menu.show(anchor, 0, anchor.getHeight());
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    commander.appendLog("Диски: " + cause.getMessage());
                }
            }
        }.execute();
    }

    // =====================================================================
    // Навигация
    // =====================================================================

    public void navigate(String path) {
        if (path == null) {
            return;
        }
        path = path.trim();
        if (path.isEmpty()) {
            return;
        }
        pathField.setText(path);
        commander.setActivePanel(this);
        loadAsync(path);
    }

    public void refresh() {
        String p = currentPath;
        if (p != null && !p.isEmpty()) {
            loadAsync(p);
        } else {
            loadAsync(backend.defaultDir());
        }
    }

    /**
     * Сбросить содержимое панели при переключении Android-устройства.
     * Следующий refresh() загрузит уже каталог нового устройства.
     */
    public void clearForDeviceChange(String defaultDir) {
        loadSeq.incrementAndGet();
        model.setEntries(new ArrayList<>());
        table.clearSelection();
        String target = defaultDir == null ? "" : defaultDir.trim();
        if (target.isEmpty()) {
            target = backend.defaultDir();
        }
        currentPath = target;
        pathField.setText(target);
        updateTitle();
    }

    public void up() {
        String parent = backend.parent(currentPath);
        if (parent != null) {
            navigate(parent);
        }
    }

    private void loadAsync(final String path) {
        final long seq = loadSeq.incrementAndGet();
        new SwingWorker<List<FileEntry>, Void>() {
            @Override
            protected List<FileEntry> doInBackground() throws Exception {
                return backend.list(path);
            }

            @Override
            protected void done() {
                if (seq != loadSeq.get()) {
                    return;
                }
                try {
                    List<FileEntry> entries = get();
                    currentPath = path;
                    pathField.setText(path);
                    model.setEntries(entries);
                    table.clearSelection();
                    updateTitle();
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    commander.appendLog(backend.label() + ": " + cause.getMessage());
                    String restore = currentPath;
                    if (restore != null) {
                        pathField.setText(restore);
                    }
                }
            }
        }.execute();
    }

    // =====================================================================
    // Доступ для контроллера
    // =====================================================================

    public FileBackend getBackend() {
        return backend;
    }

    public boolean isLocal() {
        return backend.isLocal();
    }

    public String getCurrentPath() {
        return currentPath;
    }

    public List<FileEntry> getSelectedEntries() {
        List<FileEntry> out = new ArrayList<>();
        for (int row : table.getSelectedRows()) {
            int modelRow = table.convertRowIndexToModel(row);
            if (modelRow >= 0 && modelRow < model.getRowCount()) {
                out.add(model.get(modelRow));
            }
        }
        return out;
    }

    // =====================================================================
    // Модель таблицы
    // =====================================================================

    private final class EntryTableModel extends AbstractTableModel {
        private final String[] columns = {"Имя", "Размер", "Изменён"};
        private final List<FileEntry> rows = new ArrayList<>();

        void setEntries(List<FileEntry> entries) {
            rows.clear();
            rows.addAll(entries);
            fireTableDataChanged();
        }

        FileEntry get(int row) {
            return rows.get(row);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            FileEntry e = rows.get(row);
            switch (column) {
                case 0:
                    return e.directory ? e.name + "/" : e.name;
                case 1:
                    return e.directory ? "" : formatSize(e.size);
                default:
                    return formatTime(e.modified);
            }
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " Б";
        }
        double value = bytes;
        String[] units = {"КБ", "МБ", "ГБ", "ТБ"};
        int i = -1;
        do {
            value /= 1024.0;
            i++;
        } while (value >= 1024.0 && i < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", value, units[i]);
    }

    private static String formatTime(long millis) {
        if (millis <= 0) {
            return "";
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(millis));
    }

    // =====================================================================
    // Drag & Drop
    // =====================================================================

    private final class PanelTransferHandler extends TransferHandler {
        @Override
        public int getSourceActions(JComponent c) {
            return COPY;
        }

        @Override
        protected Transferable createTransferable(JComponent c) {
            final List<FileEntry> entries = getSelectedEntries();
            if (entries.isEmpty()) {
                return null;
            }
            if (backend.isLocal()) {
                final List<File> files = new ArrayList<>();
                for (FileEntry e : entries) {
                    files.add(new File(e.path));
                }
                return new Transferable() {
                    @Override
                    public DataFlavor[] getTransferDataFlavors() {
                        return new DataFlavor[]{DataFlavor.javaFileListFlavor};
                    }

                    @Override
                    public boolean isDataFlavorSupported(DataFlavor flavor) {
                        return DataFlavor.javaFileListFlavor.equals(flavor);
                    }

                    @Override
                    public Object getTransferData(DataFlavor flavor) {
                        return files;
                    }
                };
            }
            final String payload = commander.encodeTransfer(entries, false);
            return new StringSelection(payload);
        }

        @Override
        public boolean canImport(TransferSupport support) {
            if (!support.isDrop()) {
                return false;
            }
            return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                    || support.isDataFlavorSupported(DataFlavor.stringFlavor);
        }

        @Override
        public boolean importData(TransferSupport support) {
            if (!canImport(support)) {
                return false;
            }
            try {
                Transferable t = support.getTransferable();
                if (support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    Object data = t.getTransferData(DataFlavor.javaFileListFlavor);
                    if (data instanceof List) {
                        List<File> files = new ArrayList<>();
                        for (Object o : (List<?>) data) {
                            if (o instanceof File) {
                                files.add((File) o);
                            }
                        }
                        if (!files.isEmpty()) {
                            commander.importLocalFiles(files, FilePanel.this);
                            return true;
                        }
                    }
                }
                if (support.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                    Object data = t.getTransferData(DataFlavor.stringFlavor);
                    if (data instanceof String) {
                        FileCommanderPanel.TransferData td =
                                commander.decodeTransfer((String) data);
                        if (td != null && !td.entries.isEmpty()) {
                            commander.importEntries(td.entries, td.fromLocal, FilePanel.this);
                            return true;
                        }
                    }
                }
            } catch (Exception ex) {
                commander.appendLog("Ошибка drag&drop: " + ex.getMessage());
            }
            return false;
        }
    }
}
