package ru.miacomsoft.parorama.files;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Вкладка «APK» правой (Android) панели: список всех APK-файлов устройства
 * и скачивание выбранных/всех на компьютер.
 */
public class ApkPanel extends JPanel {

    private final FileCommanderPanel owner;
    private final JTextField filterField = new JTextField(16);
    private final JLabel statusLabel = new JLabel("APK: —");
    private final ApkTableModel model = new ApkTableModel();
    private final JTable table = new JTable(model);
    private List<FileEntry> allEntries = new ArrayList<>();
    private final AtomicLong loadSeq = new AtomicLong();

    public ApkPanel(FileCommanderPanel owner) {
        this.owner = owner;
        buildUi();
    }

    /** Очистить список при смене Android-устройства. */
    public void clear() {
        loadSeq.incrementAndGet();
        allEntries = new ArrayList<>();
        applyFilter();
        statusLabel.setText("APK: —");
    }

    private void buildUi() {
        setLayout(new BorderLayout(4, 4));

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JButton refreshBtn = new JButton("Обновить");
        refreshBtn.addActionListener(e -> refresh());
        JButton downloadSelBtn = new JButton("Скачать выбранные");
        downloadSelBtn.addActionListener(e -> downloadSelected());
        JButton downloadAllBtn = new JButton("Скачать все");
        downloadAllBtn.addActionListener(e -> downloadAll());
        top.add(refreshBtn);
        top.add(downloadSelBtn);
        top.add(downloadAllBtn);
        top.add(new JLabel("Фильтр:"));
        filterField.setToolTipText("Фильтр по имени или пути APK");
        filterField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { applyFilter(); }
            @Override public void removeUpdate(DocumentEvent e) { applyFilter(); }
            @Override public void changedUpdate(DocumentEvent e) { applyFilter(); }
        });
        top.add(filterField);
        add(top, BorderLayout.NORTH);

        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setRowHeight(22);
        table.setFillsViewportHeight(true);
        table.getColumnModel().getColumn(0).setPreferredWidth(240);
        table.getColumnModel().getColumn(1).setPreferredWidth(90);
        table.getColumnModel().getColumn(2).setPreferredWidth(380);
        add(new JScrollPane(table), BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(statusLabel, BorderLayout.WEST);
        add(bottom, BorderLayout.SOUTH);
    }

    /** Перечитать список APK с устройства. */
    public void refresh() {
        final long seq = loadSeq.incrementAndGet();
        statusLabel.setText("Поиск APK…");
        owner.appendLog("Поиск APK на устройстве…");
        new SwingWorker<List<FileEntry>, Void>() {
            @Override
            protected List<FileEntry> doInBackground() throws Exception {
                return owner.getRemoteBackend().findApks();
            }

            @Override
            protected void done() {
                if (seq != loadSeq.get()) {
                    return;
                }
                try {
                    allEntries = new ArrayList<>(get());
                    applyFilter();
                    owner.appendLog("Найдено APK: " + allEntries.size());
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    allEntries = new ArrayList<>();
                    applyFilter();
                    owner.appendLog("APK: " + cause.getMessage());
                }
            }
        }.execute();
    }

    private void applyFilter() {
        String filter = filterField.getText();
        filter = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        List<FileEntry> visible = new ArrayList<>();
        for (FileEntry e : allEntries) {
            if (filter.isEmpty()
                    || e.name.toLowerCase(Locale.ROOT).contains(filter)
                    || e.path.toLowerCase(Locale.ROOT).contains(filter)) {
                visible.add(e);
            }
        }
        model.setEntries(visible);
        if (allEntries.isEmpty()) {
            statusLabel.setText("APK: не найдено");
        } else {
            statusLabel.setText("APK: " + visible.size() + " / " + allEntries.size());
        }
    }

    private List<FileEntry> selectedEntries() {
        List<FileEntry> out = new ArrayList<>();
        for (int row : table.getSelectedRows()) {
            int modelRow = table.convertRowIndexToModel(row);
            if (modelRow >= 0 && modelRow < model.getRowCount()) {
                out.add(model.get(modelRow));
            }
        }
        return out;
    }

    private void downloadSelected() {
        List<FileEntry> entries = selectedEntries();
        if (entries.isEmpty()) {
            owner.appendLog("Выберите APK в списке");
            return;
        }
        download(entries);
    }

    private void downloadAll() {
        if (allEntries.isEmpty()) {
            owner.appendLog("Список APK пуст — нажмите «Обновить»");
            return;
        }
        download(new ArrayList<>(allEntries));
    }

    private void download(List<FileEntry> entries) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Куда скачать APK");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setAcceptAllFileFilterUsed(false);
        File cur = owner.getLocalCurrentDir();
        if (cur != null && cur.isDirectory()) {
            chooser.setCurrentDirectory(cur);
        }
        if (chooser.showDialog(this, "Скачать сюда") != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File dir = chooser.getSelectedFile();
        if (dir == null) {
            return;
        }
        owner.downloadEntriesTo(entries, dir);
    }

    private static final class ApkTableModel extends AbstractTableModel {
        private final String[] columns = {"Имя", "Размер", "Расположение"};
        private List<FileEntry> rows = new ArrayList<>();

        void setEntries(List<FileEntry> entries) {
            rows = new ArrayList<>(entries);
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
                    return e.name;
                case 1:
                    return formatSize(e.size);
                default:
                    return e.path;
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
}
