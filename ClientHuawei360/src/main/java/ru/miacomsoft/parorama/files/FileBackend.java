package ru.miacomsoft.parorama.files;

import java.io.IOException;
import java.util.List;

/**
 * Абстракция файловой системы для двухпанельного менеджера:
 * локальный Windows-диск или Android-устройство (ADB).
 */
public interface FileBackend {

    boolean isLocal();

    String label();

    String defaultDir();

    List<FileEntry> list(String dirPath) throws IOException;

    void delete(String path) throws IOException;

    void mkdir(String path) throws IOException;

    void rename(String fromPath, String toPath) throws IOException;

    /** Копировать/переместить внутри одной файловой системы в каталог dstDir. */
    void copyWithin(List<String> srcPaths, String dstDir, boolean move) throws IOException;

    /** Родительский каталог или null для корня. */
    String parent(String path);

    String join(String dir, String name);
}
