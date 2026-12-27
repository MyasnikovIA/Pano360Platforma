package ru.miacomsoft.parorama.files;

import ru.miacomsoft.scrcpy.util.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Файловая система Android-устройства через ADB (тот же транспорт,
 * что использует вкладка «Scrcpy (ADB)»).
 */
public class AdbFileBackend implements FileBackend {

    private volatile String adbPath;
    private volatile String serial;

    public AdbFileBackend() {
        this.adbPath = resolveAdbPath();
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public String label() {
        return "Android (ADB)";
    }

    @Override
    public String defaultDir() {
        return "/sdcard";
    }

    @Override
    public List<FileEntry> roots() throws IOException {
        List<FileEntry> out = new ArrayList<>();
        out.add(new FileEntry("Корень", "/", true, 0, 0));
        out.add(new FileEntry("Внутренняя память", "/sdcard", true, 0, 0));
        try {
            Result r = shell("ls -1a " + shq("/storage"), 15000);
            for (String line : r.output.split("\\R")) {
                String n = line.trim();
                if (n.isEmpty() || n.startsWith(".") || n.equals("emulated")
                        || n.equals("self")) {
                    continue;
                }
                out.add(new FileEntry(n, "/storage/" + n, true, 0, 0));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    @Override
    public List<FileEntry> findApks() throws IOException {
        ensureSerial();
        List<String> scanRoots = new ArrayList<>();
        scanRoots.add("/storage/emulated/0/");
        try {
            Result storage = shell("ls -1a " + shq("/storage"), 15000);
            for (String line : storage.output.split("\\R")) {
                String n = line.trim();
                if (n.isEmpty() || n.startsWith(".") || n.equals("emulated")
                        || n.equals("self")) {
                    continue;
                }
                scanRoots.add("/storage/" + n + "/");
            }
        } catch (Exception ignored) {
        }
        scanRoots.add("/system/app/");
        scanRoots.add("/system/priv-app/");
        scanRoots.add("/system_ext/app/");
        scanRoots.add("/product/app/");
        scanRoots.add("/vendor/app/");
        List<String> quoted = new ArrayList<>();
        for (String root : scanRoots) {
            quoted.add(shq(root));
        }
        String command = "find " + String.join(" ", quoted)
                + " -type f -iname '*.apk' -exec stat -c '%s %n' {} + 2>/dev/null";
        Result r = shell(command, 120000);
        List<FileEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String line : r.output.split("\\R")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            int split = line.indexOf(' ');
            if (split <= 0) {
                continue;
            }
            long size;
            try {
                size = Long.parseLong(line.substring(0, split));
            } catch (Exception e) {
                continue;
            }
            String path = line.substring(split + 1).trim();
            if (path.isEmpty() || !seen.add(path)) {
                continue;
            }
            int slash = path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path;
            out.add(new FileEntry(name, path, false, size, 0));
        }
        out.sort(Comparator.comparing((FileEntry e) -> e.name,
                String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    @Override
    public void upload(List<String> localPaths, String remoteDir) throws IOException {
        push(localPaths, remoteDir);
    }

    @Override
    public void download(List<String> remotePaths, String localDir) throws IOException {
        pull(remotePaths, localDir);
    }

    /** Открыть на Android окно запроса разрешения на доступ к файлам. */
    public void requestStoragePermission() throws IOException {
        String s = ensureSerial();
        Result r = run(Arrays.asList(adb(), "-s", s, "shell", "am", "start", "-n",
                "ru.miacomsoft.parorama/ru.miacomsoft.cv60.MainActivity",
                "--ez", "request_storage_permission", "true"), 30000);
        if (r.exit != 0) {
            throw new IOException(r.output.trim().isEmpty()
                    ? "adb am start error" : r.output.trim());
        }
    }

    public String getAdbPath() {
        return adb();
    }

    /**
     * Путь к adb. Пересчитывается при каждом вызове, потому что настройки
     * scrcpy/путь к adb могут быть заданы уже после создания панели File.
     */
    private String adb() {
        String resolved = resolveAdbPath();
        if (resolved != null && !"adb".equals(resolved)) {
            adbPath = resolved;
            return resolved;
        }
        return adbPath == null ? "adb" : adbPath;
    }

    /** Серийный номер подключённого ADB-устройства или null. */
    public String connectedSerial() {
        try {
            return ensureSerial();
        } catch (IOException e) {
            return null;
        }
    }

    private static String resolveAdbPath() {
        try {
            Config cfg = Config.load();
            String scrcpy = cfg.getScrcpyPath();
            if (scrcpy != null && !scrcpy.isBlank()) {
                File f = new File(scrcpy);
                File dir = f.isFile() ? f.getParentFile() : f;
                File adb = findAdb(dir);
                if (adb != null) {
                    return adb.getAbsolutePath();
                }
                if (dir != null) {
                    adb = findAdb(dir.getParentFile());
                    if (adb != null) {
                        return adb.getAbsolutePath();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "adb";
    }

    private static File findAdb(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        File win = new File(dir, "adb.exe");
        if (win.isFile()) {
            return win;
        }
        File any = new File(dir, "adb");
        return any.isFile() ? any : null;
    }

    private synchronized String ensureSerial() throws IOException {
        String wanted = "127.0.0.1:" + Config.load().getLocalPort();
        Result r = run(Arrays.asList(adb(), "devices"), 15000);
        String first = null;
        for (String line : r.output.split("\\R")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("List of devices")) {
                continue;
            }
            String[] parts = line.split("\\s+");
            if (parts.length < 2 || !"device".equals(parts[1])) {
                continue;
            }
            if (parts[0].equals(wanted)) {
                serial = wanted;
                return wanted;
            }
            if (serial != null && parts[0].equals(serial)) {
                return serial;
            }
            if (first == null) {
                first = parts[0];
            }
        }
        if (first != null) {
            serial = first;
            return first;
        }
        serial = null;
        throw new IOException("ADB-устройство не найдено. "
                + "Подключитесь во вкладке «Scrcpy (ADB)».");
    }

    private static final class Result {
        final int exit;
        final String output;

        Result(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }

    private Result run(List<String> cmd, long timeoutMs) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] data = new byte[8192];
            int n;
            while ((n = in.read(data)) != -1) {
                buf.write(data, 0, n);
            }
        }
        try {
            if (timeoutMs > 0) {
                if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                    throw new IOException("Таймаут ADB-команды");
                }
            } else {
                p.waitFor();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("ADB-команда прервана");
        }
        String out = buf.toString(StandardCharsets.UTF_8);
        return new Result(p.exitValue(), out);
    }

    private Result shell(String command, long timeoutMs) throws IOException {
        String s = ensureSerial();
        List<String> cmd = new ArrayList<>();
        cmd.add(adb());
        cmd.add("-s");
        cmd.add(s);
        cmd.add("shell");
        cmd.add(command);
        return run(cmd, timeoutMs);
    }

    private Result shellOk(String command, long timeoutMs) throws IOException {
        Result r = shell(command, timeoutMs);
        if (r.exit != 0) {
            String msg = r.output.trim();
            throw new IOException(msg.isEmpty() ? "ADB shell error" : msg);
        }
        return r;
    }

    private static String shq(String value) {
        return "'" + (value == null ? "" : value.replace("'", "'\\''")) + "'";
    }

    private static String normalize(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String p = path.replace('\\', '/').trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p;
    }

    @Override
    public List<FileEntry> list(String dirPath) throws IOException {
        String dir = normalize(dirPath);
        // Завершающий "/" нужен, чтобы ls показал содержимое симлинка-каталога
        // (например, /sdcard -> /storage/self/primary), а не сам симлинк.
        String lsDir = dir.endsWith("/") ? dir : dir + "/";
        Result r = shell("ls -la " + shq(lsDir), 30000);
        String out = r.output;
        if (r.exit != 0 || out.contains("No such file or directory")
                || out.contains("Permission denied")) {
            String msg = out.trim();
            throw new IOException(msg.isEmpty()
                    ? "Не удалось прочитать каталог " + dir : msg);
        }
        List<FileEntry> entries = new ArrayList<>();
        for (String raw : out.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("total ")) {
                continue;
            }
            char type = line.charAt(0);
            if (type != 'd' && type != '-' && type != 'l') {
                continue;
            }
            String[] parts = line.split("\\s+");
            if (parts.length < 8) {
                continue;
            }
            int nameIndex = 7;
            if (!parts[5].matches("\\d{4}-\\d{2}-\\d{2}")) {
                if (parts.length < 9) {
                    continue;
                }
                nameIndex = 8;
            }
            StringBuilder name = new StringBuilder(parts[nameIndex]);
            for (int i = nameIndex + 1; i < parts.length; i++) {
                name.append(' ').append(parts[i]);
            }
            String n = name.toString();
            int arrow = n.indexOf(" -> ");
            if (arrow >= 0) {
                n = n.substring(0, arrow);
            }
            if (n.equals(".") || n.equals("..")) {
                continue;
            }
            boolean isDir = type == 'd';
            long size = 0;
            try {
                size = Long.parseLong(parts[4]);
            } catch (Exception ignored) {
            }
            entries.add(new FileEntry(n, join(dir, n), isDir, isDir ? 0 : size, 0));
        }
        entries.sort(Comparator.comparing((FileEntry e) -> !e.directory)
                .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    @Override
    public void delete(String path) throws IOException {
        shellOk("rm -rf " + shq(normalize(path)), 120000);
    }

    @Override
    public void mkdir(String path) throws IOException {
        shellOk("mkdir -p " + shq(normalize(path)), 30000);
    }

    @Override
    public void rename(String fromPath, String toPath) throws IOException {
        shellOk("mv " + shq(normalize(fromPath)) + " " + shq(normalize(toPath)), 60000);
    }

    @Override
    public void copyWithin(List<String> srcPaths, String dstDir, boolean move) throws IOException {
        String d = normalize(dstDir);
        for (String sp : srcPaths) {
            String src = normalize(sp);
            String target = join(d, basename(src));
            if (src.equals(target)) {
                continue;
            }
            shellOk("rm -rf " + shq(target), 120000);
            shellOk((move ? "mv " : "cp -r ") + shq(src) + " " + shq(d + "/"), 600000);
        }
    }

    /** Загрузить локальные файлы/каталоги на устройство. */
    public void push(List<String> localPaths, String remoteDir) throws IOException {
        String dir = normalize(remoteDir);
        mkdir(dir);
        for (String lp : localPaths) {
            Result r = run(Arrays.asList(adb(), "-s", ensureSerial(),
                    "push", lp, dir + "/"), 0);
            if (r.exit != 0) {
                throw new IOException("adb push: " + r.output.trim());
            }
        }
    }

    /** Скачать файлы/каталоги с устройства в локальный каталог. */
    public void pull(List<String> remotePaths, String localDir) throws IOException {
        Files.createDirectories(Paths.get(localDir));
        for (String rp : remotePaths) {
            Result r = run(Arrays.asList(adb(), "-s", ensureSerial(),
                    "pull", normalize(rp), localDir), 0);
            if (r.exit != 0) {
                throw new IOException("adb pull: " + r.output.trim());
            }
        }
    }

    @Override
    public String parent(String path) {
        String p = normalize(path);
        if (p.equals("/")) {
            return null;
        }
        int i = p.lastIndexOf('/');
        if (i <= 0) {
            return "/";
        }
        return p.substring(0, i);
    }

    @Override
    public String join(String dir, String name) {
        String d = normalize(dir);
        if (d.equals("/")) {
            return "/" + name;
        }
        return d + "/" + name;
    }

    private static String basename(String path) {
        String p = normalize(path);
        int i = p.lastIndexOf('/');
        return i < 0 ? p : p.substring(i + 1);
    }
}
