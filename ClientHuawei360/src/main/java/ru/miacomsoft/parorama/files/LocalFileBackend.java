package ru.miacomsoft.parorama.files;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Локальная файловая система Windows (текущий компьютер, где запущен клиент).
 */
public class LocalFileBackend implements FileBackend {

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public String label() {
        return "Windows";
    }

    @Override
    public String defaultDir() {
        return System.getProperty("user.home");
    }

    @Override
    public List<FileEntry> roots() {
        List<FileEntry> out = new ArrayList<>();
        File[] roots = File.listRoots();
        if (roots != null) {
            for (File r : roots) {
                if (r != null) {
                    out.add(new FileEntry(r.getPath(), r.getAbsolutePath(), true, 0, 0));
                }
            }
        }
        return out;
    }

    @Override
    public List<FileEntry> list(String dirPath) throws IOException {
        Path dir = Paths.get(dirPath);
        if (!Files.isDirectory(dir)) {
            throw new IOException("Каталог не найден: " + dir);
        }
        List<FileEntry> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                boolean isDir = Files.isDirectory(p);
                long size = 0;
                long modified = 0;
                try {
                    if (!isDir) {
                        size = Files.size(p);
                    }
                    modified = Files.getLastModifiedTime(p).toMillis();
                } catch (IOException ignored) {
                }
                out.add(new FileEntry(p.getFileName().toString(),
                        p.toAbsolutePath().toString(), isDir, size, modified));
            }
        }
        out.sort(Comparator.comparing((FileEntry e) -> !e.directory)
                .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    @Override
    public void delete(String path) throws IOException {
        deleteRecursive(Paths.get(path));
    }

    @Override
    public void mkdir(String path) throws IOException {
        Files.createDirectories(Paths.get(path));
    }

    @Override
    public void rename(String fromPath, String toPath) throws IOException {
        Files.move(Paths.get(fromPath), Paths.get(toPath),
                StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void copyWithin(List<String> srcPaths, String dstDir, boolean move) throws IOException {
        Path dstRoot = Paths.get(dstDir);
        if (!Files.isDirectory(dstRoot)) {
            throw new IOException("Каталог назначения не найден: " + dstRoot);
        }
        for (String sp : srcPaths) {
            Path src = Paths.get(sp).toAbsolutePath().normalize();
            Path dst = dstRoot.resolve(src.getFileName()).normalize();
            if (src.equals(dst)) {
                continue;
            }
            if (move) {
                try {
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ex) {
                    copyRecursive(src, dst);
                    deleteRecursive(src);
                }
            } else {
                copyRecursive(src, dst);
            }
        }
    }

    @Override
    public String parent(String path) {
        Path parent = Paths.get(path).getParent();
        return parent == null ? null : parent.toString();
    }

    @Override
    public String join(String dir, String name) {
        return Paths.get(dir).resolve(name).toString();
    }

    private static void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> paths = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(path)) {
                stream.sorted(Comparator.reverseOrder()).forEach(paths::add);
            }
            IOException first = null;
            for (Path p : paths) {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        } else {
            Files.delete(path);
        }
    }

    private static void copyRecursive(Path src, Path dst) throws IOException {
        if (Files.isDirectory(src)) {
            Files.createDirectories(dst);
            try (Stream<Path> stream = Files.walk(src)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Path parent = target.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } else {
            Path parent = dst.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
