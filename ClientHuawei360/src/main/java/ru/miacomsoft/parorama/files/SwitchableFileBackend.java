package ru.miacomsoft.parorama.files;

import org.json.JSONObject;

import java.io.IOException;
import java.util.List;

/**
 * Файловый бэкенд Android с переключением транспорта:
 *   AUTO — сначала ADB, при неудаче приложение;
 *   ADB  — только ADB;
 *   APP  — только приложение.
 */
public class SwitchableFileBackend implements FileBackend {

    public enum Mode {
        AUTO("Авто (ADB → приложение)"),
        ADB("Только ADB"),
        APP("Только приложение");

        public final String label;

        Mode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }

        public static Mode fromName(String name) {
            if (name != null) {
                for (Mode m : values()) {
                    if (m.name().equalsIgnoreCase(name)) {
                        return m;
                    }
                }
            }
            return AUTO;
        }
    }

    @FunctionalInterface
    private interface Op<T> {
        T apply(FileBackend backend) throws IOException;
    }

    private final AdbFileBackend adb;
    private final AppFileBackend app;
    private volatile Mode mode;
    private volatile String transport = "";
    private volatile Runnable transportListener;

    public SwitchableFileBackend(AdbFileBackend adb, AppFileBackend app, Mode mode) {
        this.adb = adb;
        this.app = app;
        this.mode = mode == null ? Mode.AUTO : mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode == null ? Mode.AUTO : mode;
        this.transport = "";
        notifyTransport();
    }

    public Mode getMode() {
        return mode;
    }

    public void setTransportListener(Runnable listener) {
        this.transportListener = listener;
    }

    private void notifyTransport() {
        Runnable listener = transportListener;
        if (listener != null) {
            javax.swing.SwingUtilities.invokeLater(listener);
        }
    }

    private void mark(String value) {
        boolean changed = !value.equals(transport);
        transport = value;
        if (changed) {
            notifyTransport();
        }
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public String label() {
        Mode m = mode;
        if (m == Mode.APP) {
            return "Android (приложение)";
        }
        if (m == Mode.ADB) {
            return "Android (ADB)";
        }
        if ("ADB".equals(transport)) {
            return "Android (ADB)";
        }
        if (transport != null && transport.startsWith("приложение")) {
            return "Android (приложение)";
        }
        return "Android (авто)";
    }

    @Override
    public String defaultDir() {
        return "/sdcard";
    }

    public String transportStatus() {
        Mode m = mode;
        if (m == Mode.APP) {
            return "Передача: приложение";
        }
        if (m == Mode.ADB) {
            return "Передача: ADB";
        }
        if ("ADB".equals(transport)) {
            return "Передача: ADB";
        }
        if (transport != null && transport.startsWith("приложение")) {
            return "Передача: " + transport;
        }
        return "Передача: авто (ADB → приложение)";
    }

    private <T> T execute(Op<T> op) throws IOException {
        Mode m = mode;
        if (m == Mode.APP) {
            T result = op.apply(app);
            mark("приложение");
            return result;
        }
        if (m == Mode.ADB) {
            T result = op.apply(adb);
            mark("ADB");
            return result;
        }
        IOException adbError = null;
        boolean adbListed = false;
        try {
            adbListed = adb.connectedSerial() != null;
            if (adbListed) {
                T result = op.apply(adb);
                mark("ADB");
                return result;
            }
        } catch (IOException e) {
            adbError = e;
        } catch (RuntimeException e) {
            adbError = new IOException(e.getMessage(), e);
        }
        try {
            T result = op.apply(app);
            if (!adbListed) {
                mark("приложение (ADB недоступен)");
            } else if (adbError != null) {
                mark("приложение (ADB не сработал)");
            } else {
                mark("приложение");
            }
            return result;
        } catch (IOException appError) {
            if (adbError != null) {
                throw new IOException("ADB: " + adbError.getMessage()
                        + "; приложение: " + appError.getMessage(), appError);
            }
            throw appError;
        }
    }

    @Override
    public List<FileEntry> list(String dirPath) throws IOException {
        return execute(b -> b.list(dirPath));
    }

    @Override
    public void delete(String path) throws IOException {
        execute(b -> {
            b.delete(path);
            return null;
        });
    }

    @Override
    public void mkdir(String path) throws IOException {
        execute(b -> {
            b.mkdir(path);
            return null;
        });
    }

    @Override
    public void rename(String fromPath, String toPath) throws IOException {
        execute(b -> {
            b.rename(fromPath, toPath);
            return null;
        });
    }

    @Override
    public void copyWithin(List<String> srcPaths, String dstDir, boolean move)
            throws IOException {
        execute(b -> {
            b.copyWithin(srcPaths, dstDir, move);
            return null;
        });
    }

    @Override
    public String parent(String path) {
        return adb.parent(path);
    }

    @Override
    public String join(String dir, String name) {
        return adb.join(dir, name);
    }

    @Override
    public List<FileEntry> roots() throws IOException {
        return execute(FileBackend::roots);
    }

    @Override
    public List<FileEntry> findApks() throws IOException {
        return execute(FileBackend::findApks);
    }

    @Override
    public void upload(List<String> localPaths, String remoteDir) throws IOException {
        execute(b -> {
            b.upload(localPaths, remoteDir);
            return null;
        });
    }

    @Override
    public void download(List<String> remotePaths, String localDir) throws IOException {
        execute(b -> {
            b.download(remotePaths, localDir);
            return null;
        });
    }

    /**
     * Запросить у Android разрешение на доступ к файлам (через приложение,
     * а при недоступности — через ADB).
     */
    public String requestPermission() throws IOException {
        String appError = null;
        try {
            JSONObject result = app.requestPermission();
            boolean granted = result.optBoolean("granted", false);
            boolean requested = result.optBoolean("requested", false);
            if (granted || requested) {
                mark("приложение");
                return requested ? "Запрос разрешения отправлен через приложение"
                        : "Доступ к файлам уже разрешён";
            }
            appError = "запрос не отправлен";
        } catch (IOException e) {
            appError = e.getMessage();
        }
        try {
            adb.requestStoragePermission();
            mark("ADB");
            return "Запрос разрешения отправлен через ADB";
        } catch (IOException e) {
            throw new IOException("Не удалось запросить разрешение. Приложение: "
                    + appError + "; ADB: " + e.getMessage());
        }
    }
}
