package ru.miacomsoft.parorama.files;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** ZIP-упаковка/распаковка для передачи каталогов между ПК и Android. */
public final class ZipUtil {

    private ZipUtil() {
    }

    public static void zipPaths(List<String> paths, File zipFile) throws IOException {
        File parent = zipFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + parent);
        }
        Set<String> usedRoots = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            for (String p : paths) {
                File f = new File(p);
                if (!f.exists()) {
                    throw new IOException("Не найдено: " + p);
                }
                String rootName = f.getName();
                String unique = rootName;
                int index = 2;
                while (!usedRoots.add(unique)) {
                    unique = rootName + "_" + index;
                    index++;
                }
                addEntry(f, unique, zos);
            }
        }
    }

    private static void addEntry(File src, String entryName, ZipOutputStream zos)
            throws IOException {
        Path path = src.toPath();
        if (Files.isSymbolicLink(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            String dirName = entryName.endsWith("/") ? entryName : entryName + "/";
            zos.putNextEntry(new ZipEntry(dirName));
            zos.closeEntry();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                for (Path child : stream) {
                    addEntry(child.toFile(), dirName + child.getFileName(), zos);
                }
            }
        } else if (Files.isRegularFile(path)) {
            zos.putNextEntry(new ZipEntry(entryName));
            try (InputStream in = Files.newInputStream(path)) {
                copy(in, zos);
            }
            zos.closeEntry();
        }
    }

    public static void unzip(File zipFile, File destDir) throws IOException {
        Path dest = destDir.toPath().toAbsolutePath().normalize();
        if (!Files.isDirectory(dest)) {
            Files.createDirectories(dest);
        }
        byte[] buffer = new byte[64 * 1024];
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.isEmpty() || name.startsWith("/") || name.contains("..")) {
                    zis.closeEntry();
                    continue;
                }
                Path target = dest.resolve(name).normalize();
                if (!target.startsWith(dest)) {
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory() || name.endsWith("/")) {
                    Files.createDirectories(target);
                } else {
                    Path parent = target.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    try (OutputStream out = Files.newOutputStream(target)) {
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

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            if (read > 0) {
                out.write(buffer, 0, read);
            }
        }
    }
}
