package ru.miacomsoft.filemanager_android.remote;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import ru.miacomsoft.filemanager_android.MainActivity;

/**
 * Файловый посредник для работы клиента с файловой системой Android
 * без ADB (через команды, которые доставляются приложению сервером).
 *
 * Поддерживается внутренняя память, MicroSD и USB-накопители.
 */
public final class FsSupport {
    private static final String TAG = "CV60-Fs";
    private static final int MAX_LIST_ENTRIES = 5000;
    private static final int MAX_APK_RESULTS = 2000;
    private static final long APK_SCAN_BUDGET_MS = 180000L;

    private static final String[] SYSTEM_APK_DIRS = {
            "/system/app", "/system/priv-app", "/system_ext/app",
            "/product/app", "/vendor/app"
    };

    private static final class VolumeInfo {
        final File dir;
        final String label;
        final boolean removable;

        VolumeInfo(File dir, String label, boolean removable) {
            this.dir = dir;
            this.label = label;
            this.removable = removable;
        }
    }

    private FsSupport() {
    }

    // =====================================================================
    // Права доступа
    // =====================================================================

    public static JSONObject permissionStatus(Context context) throws Exception {
        JSONObject o = new JSONObject();
        boolean read = Build.VERSION.SDK_INT < 23
                || context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean write = Build.VERSION.SDK_INT < 23
                || context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean legacyStorage = context.getApplicationInfo().targetSdkVersion < 30;
        boolean allFiles = legacyStorage || Build.VERSION.SDK_INT < 30
                || Environment.isExternalStorageManager();
        o.put("read", read);
        o.put("write", write);
        o.put("allFiles", allFiles);
        o.put("legacyStorage", legacyStorage);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("granted", read && write && allFiles);
        return o;
    }

    /**
     * Запускает на устройстве окно подтверждения доступа к файлам.
     * Возвращает текущее состояние прав и признак запроса.
     */
    public static JSONObject requestPermission(Context context) throws Exception {
        JSONObject result = permissionStatus(context);
        boolean read = result.optBoolean("read", false);
        boolean write = result.optBoolean("write", false);
        boolean allFiles = result.optBoolean("allFiles", false);
        boolean needRuntime = Build.VERSION.SDK_INT >= 23 && (!read || !write);
        boolean needAllFiles = Build.VERSION.SDK_INT >= 30 && !allFiles;
        if (!needRuntime && !needAllFiles) {
            result.put("requested", false);
            return result;
        }
        try {
            Intent intent = new Intent(context, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra("request_storage_permission", true);
            context.startActivity(intent);
            result.put("requested", true);
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission: " + t);
            result.put("requested", false);
            result.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
        }
        return result;
    }

    // =====================================================================
    // Справочник хранилищ
    // =====================================================================

    public static JSONObject roots(Context context) throws Exception {
        JSONArray array = new JSONArray();
        Set<String> seen = new HashSet<>();
        addRoot(array, seen, "/", "Корень", false);
        for (VolumeInfo v : storageVolumes(context)) {
            addRoot(array, seen, v.dir.getAbsolutePath(), v.label, v.removable);
        }
        JSONObject result = new JSONObject();
        result.put("roots", array);
        try {
            result.put("access", permissionStatus(context));
        } catch (Exception ignored) {
        }
        return result;
    }

    private static void addRoot(JSONArray array, Set<String> seen,
                                String path, String label, boolean removable) {
        if (path == null || !seen.add(path)) {
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("name", label);
            o.put("path", path);
            o.put("removable", removable);
            o.put("dir", true);
            array.put(o);
        } catch (Exception ignored) {
        }
    }

    private static List<VolumeInfo> storageVolumes(Context context) {
        LinkedHashMap<String, VolumeInfo> map = new LinkedHashMap<>();
        File primary = Environment.getExternalStorageDirectory();
        addVolume(map, primary, "Внутренняя память", false);
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                StorageManager sm = (StorageManager) context.getSystemService(
                        Context.STORAGE_SERVICE);
                if (sm != null) {
                    for (StorageVolume v : sm.getStorageVolumes()) {
                        File dir = null;
                        if (Build.VERSION.SDK_INT >= 30) {
                            try {
                                dir = v.getDirectory();
                            } catch (Throwable ignored) {
                            }
                        }
                        if (dir == null) {
                            continue;
                        }
                        String label = null;
                        try {
                            if (Build.VERSION.SDK_INT >= 24) {
                                label = v.getDescription(context);
                            }
                        } catch (Throwable ignored) {
                        }
                        if (label == null || label.trim().isEmpty()) {
                            label = "Хранилище";
                        }
                        addVolume(map, dir, label, v.isRemovable());
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "storageVolumes: " + t);
        }
        File[] storageChildren = new File("/storage").listFiles();
        if (storageChildren != null) {
            for (File c : storageChildren) {
                String n = c.getName();
                if ("self".equals(n) || "emulated".equals(n)) {
                    continue;
                }
                if (c.isDirectory()) {
                    addVolume(map, c, "Накопитель " + n, true);
                }
            }
        }
        return new ArrayList<>(map.values());
    }

    private static void addVolume(Map<String, VolumeInfo> map, File dir,
                                  String label, boolean removable) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        String key;
        try {
            key = dir.getCanonicalPath();
        } catch (Exception e) {
            key = dir.getAbsolutePath();
        }
        if (!map.containsKey(key)) {
            map.put(key, new VolumeInfo(dir, label, removable));
        }
    }

    // =====================================================================
    // Навигация и операции с файлами
    // =====================================================================

    private static void requirePath(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            throw new IOException("Путь не указан");
        }
        if (!path.startsWith("/")) {
            throw new IOException("Путь должен быть абсолютным: " + path);
        }
    }

    public static JSONObject list(String path) throws Exception {
        requirePath(path);
        File dir = new File(path);
        if (!dir.exists()) {
            throw new IOException("Каталог не найден: " + path);
        }
        if (!dir.isDirectory()) {
            throw new IOException("Не каталог: " + path);
        }
        File[] files = dir.listFiles();
        if (files == null && !dir.canRead()) {
            throw new IOException("Нет доступа к каталогу: " + path);
        }
        List<File> sorted = new ArrayList<>();
        if (files != null) {
            Collections.addAll(sorted, files);
        }
        Collections.sort(sorted, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean ad = a.isDirectory();
                boolean bd = b.isDirectory();
                if (ad != bd) {
                    return ad ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        JSONArray array = new JSONArray();
        int count = 0;
        for (File f : sorted) {
            if (count >= MAX_LIST_ENTRIES) {
                break;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("path", f.getAbsolutePath());
                o.put("dir", f.isDirectory());
                o.put("size", f.isDirectory() ? 0L : f.length());
                o.put("modified", f.lastModified());
                array.put(o);
                count++;
            } catch (Exception ignored) {
            }
        }
        JSONObject result = new JSONObject();
        result.put("path", dir.getAbsolutePath());
        result.put("entries", array);
        return result;
    }

    public static JSONObject delete(JSONArray paths) throws Exception {
        JSONArray deleted = new JSONArray();
        JSONArray failed = new JSONArray();
        if (paths != null) {
            for (int i = 0; i < paths.length(); i++) {
                String path = paths.optString(i, "");
                try {
                    requirePath(path);
                    File f = new File(path);
                    if (f.getParentFile() == null) {
                        throw new IOException("Нельзя удалить корень");
                    }
                    if (!f.exists() && !isSymlink(f)) {
                        throw new IOException("Не найдено");
                    }
                    deleteRecursive(f);
                    deleted.put(path);
                } catch (Exception e) {
                    JSONObject err = new JSONObject();
                    err.put("path", path);
                    err.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                    failed.put(err);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("deleted", deleted);
        result.put("failed", failed);
        return result;
    }

    public static JSONObject mkdir(String path) throws Exception {
        requirePath(path);
        File dir = new File(path);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + path);
        }
        JSONObject result = new JSONObject();
        result.put("path", dir.getAbsolutePath());
        return result;
    }

    public static JSONObject rename(String from, String to) throws Exception {
        requirePath(from);
        requirePath(to);
        File src = new File(from);
        File dst = new File(to);
        if (!src.exists()) {
            throw new IOException("Не найдено: " + from);
        }
        if (src.getParentFile() == null) {
            throw new IOException("Нельзя переименовать корень");
        }
        if (dst.getParentFile() == null) {
            throw new IOException("Нельзя заменить корень");
        }
        String srcPath = src.getAbsolutePath();
        String dstPath = dst.getAbsolutePath();
        if (srcPath.equals(dstPath)) {
            JSONObject result = new JSONObject();
            result.put("path", dstPath);
            return result;
        }
        if (src.isDirectory() && dstPath.startsWith(srcPath + File.separator)) {
            throw new IOException("Нельзя переместить каталог внутрь себя");
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + parent);
        }
        if (dst.exists() || isSymlink(dst)) {
            deleteRecursive(dst);
        }
        if (!src.renameTo(dst)) {
            copyRecursive(src, dst);
            deleteRecursive(src);
        }
        JSONObject result = new JSONObject();
        result.put("path", dst.getAbsolutePath());
        return result;
    }

    public static JSONObject copy(JSONArray paths, String dstDir, boolean move)
            throws Exception {
        requirePath(dstDir);
        File dstRoot = new File(dstDir);
        if (!dstRoot.isDirectory() && !dstRoot.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + dstDir);
        }
        JSONArray done = new JSONArray();
        JSONArray failed = new JSONArray();
        if (paths != null) {
            for (int i = 0; i < paths.length(); i++) {
                String path = paths.optString(i, "");
                try {
                    requirePath(path);
                    File src = new File(path);
                    if (!src.exists()) {
                        throw new IOException("Не найдено");
                    }
                    if (src.getParentFile() == null) {
                        throw new IOException("Нельзя копировать корень");
                    }
                    File dst = new File(dstRoot, src.getName());
                    String srcPath = src.getAbsolutePath();
                    String dstPath = dst.getAbsolutePath();
                    if (srcPath.equals(dstPath)) {
                        done.put(path);
                        continue;
                    }
                    if (src.isDirectory() && dstPath.startsWith(srcPath + File.separator)) {
                        throw new IOException("Нельзя переместить каталог внутрь себя");
                    }
                    if (dst.exists() || isSymlink(dst)) {
                        deleteRecursive(dst);
                    }
                    if (move) {
                        if (!src.renameTo(dst)) {
                            copyRecursive(src, dst);
                            deleteRecursive(src);
                        }
                    } else {
                        copyRecursive(src, dst);
                    }
                    done.put(path);
                } catch (Exception e) {
                    JSONObject err = new JSONObject();
                    err.put("path", path);
                    err.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                    failed.put(err);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("done", done);
        result.put("failed", failed);
        return result;
    }

    // =====================================================================
    // Поиск APK
    // =====================================================================

    public static JSONObject findApks(Context context) throws Exception {
        List<File> roots = new ArrayList<>();
        for (VolumeInfo v : storageVolumes(context)) {
            roots.add(v.dir);
        }
        for (String p : SYSTEM_APK_DIRS) {
            File d = new File(p);
            if (d.isDirectory()) {
                roots.add(d);
            }
        }
        Set<String> seenDirs = new HashSet<>();
        Set<String> seenFiles = new HashSet<>();
        List<JSONObject> out = new ArrayList<>();
        int[] count = {0};
        boolean[] truncated = {false};
        long deadline = System.currentTimeMillis() + APK_SCAN_BUDGET_MS;
        for (File root : roots) {
            scanApks(root, seenDirs, seenFiles, out, count, truncated, deadline);
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int c = a.optString("name").compareToIgnoreCase(b.optString("name"));
                if (c != 0) {
                    return c;
                }
                return a.optString("path").compareToIgnoreCase(b.optString("path"));
            }
        });
        JSONArray array = new JSONArray();
        for (JSONObject o : out) {
            array.put(o);
        }
        JSONObject result = new JSONObject();
        result.put("files", array);
        result.put("truncated", truncated[0]);
        return result;
    }

    private static void scanApks(File dir, Set<String> seenDirs, Set<String> seenFiles,
                                 List<JSONObject> out, int[] count, boolean[] truncated,
                                 long deadline) {
        if (dir == null || count[0] >= MAX_APK_RESULTS
                || System.currentTimeMillis() > deadline) {
            if (count[0] >= MAX_APK_RESULTS || System.currentTimeMillis() > deadline) {
                truncated[0] = true;
            }
            return;
        }
        String canonicalDir;
        try {
            canonicalDir = dir.getCanonicalPath();
        } catch (Exception e) {
            canonicalDir = dir.getAbsolutePath();
        }
        if (!seenDirs.add(canonicalDir)) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (count[0] >= MAX_APK_RESULTS || System.currentTimeMillis() > deadline) {
                truncated[0] = true;
                return;
            }
            if (isSymlink(f)) {
                continue;
            }
            String name = f.getName();
            if (f.isDirectory()) {
                if ("Android".equalsIgnoreCase(dir.getName())
                        && ("data".equalsIgnoreCase(name) || "obb".equalsIgnoreCase(name))) {
                    continue;
                }
                if (name.equalsIgnoreCase(".thumbnails") || name.equalsIgnoreCase("lost.dir")
                        || name.equalsIgnoreCase(".trash") || name.equalsIgnoreCase(".cache")) {
                    continue;
                }
                scanApks(f, seenDirs, seenFiles, out, count, truncated, deadline);
            } else if (f.isFile()) {
                if (!name.toLowerCase(Locale.US).endsWith(".apk")) {
                    continue;
                }
                try {
                    String canonicalFile = f.getCanonicalPath();
                    if (!seenFiles.add(canonicalFile)) {
                        continue;
                    }
                    JSONObject o = new JSONObject();
                    o.put("name", name);
                    o.put("path", canonicalFile);
                    o.put("dir", false);
                    o.put("size", f.length());
                    o.put("modified", f.lastModified());
                    out.add(o);
                    count[0]++;
                } catch (Exception ignored) {
                }
            }
        }
    }

    // =====================================================================
    // ZIP
    // =====================================================================

    public static void zipFiles(List<File> files, File zipFile) throws IOException {
        File parent = zipFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + parent);
        }
        Set<String> usedRoots = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            for (File f : files) {
                if (f == null) {
                    continue;
                }
                if (!f.exists()) {
                    throw new IOException("Не найдено: " + f);
                }
                String rootName = f.getName();
                String unique = rootName;
                int index = 2;
                while (!usedRoots.add(unique)) {
                    unique = rootName + "_" + index;
                    index++;
                }
                addZipEntry(f, unique, zos);
            }
        }
    }

    private static void addZipEntry(File src, String entryName, ZipOutputStream zos)
            throws IOException {
        if (isSymlink(src)) {
            return;
        }
        if (src.isDirectory()) {
            String dirName = entryName.endsWith("/") ? entryName : entryName + "/";
            zos.putNextEntry(new ZipEntry(dirName));
            zos.closeEntry();
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    addZipEntry(c, dirName + c.getName(), zos);
                }
            }
        } else if (src.isFile()) {
            zos.putNextEntry(new ZipEntry(entryName));
            try (InputStream in = new FileInputStream(src)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0) {
                        zos.write(buffer, 0, read);
                    }
                }
            }
            zos.closeEntry();
        }
    }

    public static void unzip(File zipFile, File destDir) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + destDir);
        }
        String destPath = destDir.getCanonicalPath();
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.isEmpty() || name.startsWith("/") || name.contains("..")) {
                    zis.closeEntry();
                    continue;
                }
                File target = new File(destDir, name);
                String canonical = target.getCanonicalPath();
                if (!canonical.equals(destPath)
                        && !canonical.startsWith(destPath + File.separator)) {
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory() || name.endsWith("/")) {
                    if (!target.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        target.mkdirs();
                    }
                } else {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (OutputStream out = new FileOutputStream(target)) {
                        int read;
                        while ((read = zis.read(buffer)) >= 0) {
                            if (read > 0) {
                                out.write(buffer, 0, read);
                            }
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    // =====================================================================
    // Копирование / удаление
    // =====================================================================

    private static void deleteRecursive(File file) throws IOException {
        if (isSymlink(file)) {
            if (!file.delete()) {
                throw new IOException("Не удалось удалить: " + file);
            }
            return;
        }
        if (!file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        if (!file.delete()) {
            throw new IOException("Не удалось удалить: " + file);
        }
    }

    private static void copyRecursive(File src, File dst) throws IOException {
        if (isSymlink(src)) {
            throw new IOException("Символические ссылки не поддерживаются: " + src);
        }
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                throw new IOException("Не удалось создать каталог: " + dst);
            }
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    copyRecursive(c, new File(dst, c.getName()));
                }
            }
        } else if (src.isFile()) {
            copyFile(src, dst);
        }
    }

    public static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                }
            }
        }
    }

    private static boolean isSymlink(File file) {
        if (file == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                return java.nio.file.Files.isSymbolicLink(file.toPath());
            }
        } catch (Throwable ignored) {
        }
        try {
            File parent = file.getParentFile();
            if (parent == null) {
                return false;
            }
            String canonical = file.getCanonicalPath();
            String absolute = new File(parent.getCanonicalFile(), file.getName())
                    .getAbsolutePath();
            return !canonical.equals(absolute);
        } catch (Exception e) {
            return false;
        }
    }
}
