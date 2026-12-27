package ru.miacomsoft.cv60.storage;

import android.content.Context;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Local repository for captured photos and videos.
 *
 * <p>By default files are stored in the shared DCIM/Huawei360 folder.  A SAF
 * tree can be used for any other location (microSD, USB drive), in which case
 * the repository works in the app-private staging folder and {@link SafExporter}
 * mirrors finished files to the selected tree.</p>
 *
 * <pre>
 * Android/data/ru.miacomsoft.parorama/files/HuaweiCV60/
 * </pre>
 *
 * The directory is also exposed by the built-in HTTP file browser.
 */
public final class MediaRepository {
    private static final String DIRECTORY_NAME = "HuaweiCV60";

    private final File mediaDirectory;
    private volatile File outputDirectory;

    public MediaRepository(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) {
            base = context.getFilesDir();
        }
        this.mediaDirectory = new File(base, DIRECTORY_NAME);
        if (!mediaDirectory.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mediaDirectory.mkdirs();
        }
    }

    public MediaRepository(File mediaDirectory) {
        this.mediaDirectory = mediaDirectory;
        if (!mediaDirectory.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mediaDirectory.mkdirs();
        }
    }

    public File getMediaDirectory() {
        return mediaDirectory;
    }

    /**
     * Каталог, в который складываются новые фото/видео. Пока тур активен,
     * CameraSession выставляет здесь каталог тура; временные файлы всегда
     * остаются в основном каталоге.
     */
    public void setOutputDirectory(File directory) {
        this.outputDirectory = directory;
    }

    public File getOutputDirectory() {
        return outputDirectory;
    }

    private File outputDirectory() {
        File dir = outputDirectory;
        if (dir == null) {
            ensureDirectory();
            return mediaDirectory;
        }
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public File newPhotoFile() {
        return new File(outputDirectory(), "CV60_" + timestamp() + ".jpg");
    }

    public File newVideoFile() {
        return new File(outputDirectory(), "CV60_" + timestamp() + ".mp4");
    }

    public File newRawVideoFile() {
        return new File(outputDirectory(), "CV60_" + timestamp() + ".h264");
    }

    public File newTempFile(String suffix) {
        ensureDirectory();
        return new File(mediaDirectory, ".tmp_" + timestamp() + suffix);
    }

    private void ensureDirectory() {
        if (!mediaDirectory.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mediaDirectory.mkdirs();
        }
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
    }
}
