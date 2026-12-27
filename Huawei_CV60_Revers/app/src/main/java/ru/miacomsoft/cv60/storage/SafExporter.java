package ru.miacomsoft.cv60.storage;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Mirrors completed camera files from the private staging folder into a
 * document tree selected with ACTION_OPEN_DOCUMENT_TREE.  The document tree
 * API is what gives the app access to microSD cards and USB drives without
 * requiring MANAGE_EXTERNAL_STORAGE.
 *
 * <p>Nested folders (in particular a tour directory created by
 * {@code TourManager}) are mirrored recursively: the directory is created in
 * the selected tree and all photos, sidecar JSON files and the tour manifest
 * are copied into it.</p>
 */
public final class SafExporter {
    private static final String TAG = "CV60-Export";
    private static final long SCAN_INTERVAL_MS = 2000L;

    private static final class DocInfo {
        final String documentId;
        final long size;
        final long lastModified;
        final boolean dir;

        DocInfo(String documentId, long size, long lastModified, boolean dir) {
            this.documentId = documentId;
            this.size = size;
            this.lastModified = lastModified;
            this.dir = dir;
        }
    }

    private final ContentResolver resolver;
    private final File sourceDirectory;
    private final Uri treeUri;
    private final String rootDocumentId;
    private final Map<String, String> lastStamp = new HashMap<>();
    private final Map<String, String> exportedStamp = new HashMap<>();
    private volatile boolean running;
    private Thread thread;

    public SafExporter(Context context, File sourceDirectory, String treeUri) {
        this.resolver = context.getApplicationContext().getContentResolver();
        this.sourceDirectory = sourceDirectory;
        this.treeUri = Uri.parse(treeUri);
        this.rootDocumentId = DocumentsContract.getTreeDocumentId(this.treeUri);
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, "cv60-saf-export");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void loop() {
        while (running) {
            try {
                scanOnce();
            } catch (Throwable t) {
                Log.w(TAG, "SAF sync failed: " + t.getMessage());
            }
            try {
                Thread.sleep(SCAN_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void scanOnce() {
        if (!sourceDirectory.isDirectory()) {
            return;
        }
        scanDirectory(sourceDirectory, rootDocumentId, "");
    }

    private void scanDirectory(File sourceDir, String parentDocumentId, String relPrefix) {
        File[] files = sourceDir.listFiles();
        if (files == null) {
            return;
        }
        Map<String, DocInfo> children = listChildren(parentDocumentId);
        for (File file : files) {
            String name = file.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (file.isDirectory()) {
                DocInfo existing = children.get(name);
                String directoryId = null;
                if (existing != null && existing.dir) {
                    directoryId = existing.documentId;
                } else if (existing == null) {
                    try {
                        Uri created = DocumentsContract.createDocument(resolver,
                                documentUri(parentDocumentId),
                                DocumentsContract.Document.MIME_TYPE_DIR, name);
                        if (created != null) {
                            directoryId = DocumentsContract.getDocumentId(created);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Cannot create folder " + relPrefix + name + ": "
                                + t.getMessage());
                    }
                }
                if (directoryId != null) {
                    scanDirectory(file, directoryId, relPrefix + name + "/");
                }
                continue;
            }
            if (!file.isFile()) {
                continue;
            }

            String rel = relPrefix + name;
            long size = file.length();
            long modified = file.lastModified();
            String stamp = size + ":" + modified;
            String previous = lastStamp.put(rel, stamp);
            if (previous == null || !previous.equals(stamp)) {
                // Wait until a file has stopped growing (video recording, JPEG
                // rewrite, manifest update) before copying it.
                continue;
            }
            if (stamp.equals(exportedStamp.get(rel))) {
                continue;
            }
            DocInfo target = children.get(name);
            if (target != null && target.dir) {
                continue;
            }
            if (target != null && target.size == size
                    && target.lastModified > 0 && target.lastModified >= modified) {
                exportedStamp.put(rel, stamp);
                continue;
            }
            try {
                Uri documentUri = target != null
                        ? DocumentsContract.buildDocumentUriUsingTree(treeUri, target.documentId)
                        : DocumentsContract.createDocument(resolver,
                        documentUri(parentDocumentId), mimeType(name), name);
                if (documentUri == null) {
                    continue;
                }
                copy(file, documentUri);
                exportedStamp.put(rel, stamp);
                children.put(name, new DocInfo(
                        DocumentsContract.getDocumentId(documentUri),
                        size, System.currentTimeMillis(), false));
                Log.i(TAG, "Exported " + rel);
            } catch (Throwable t) {
                Log.w(TAG, "Export failed for " + rel + ": " + t.getMessage());
            }
        }
    }

    private Uri documentUri(String documentId) {
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId);
    }

    private Map<String, DocInfo> listChildren(String parentDocumentId) {
        Map<String, DocInfo> result = new HashMap<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, parentDocumentId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
            if (cursor == null) {
                return result;
            }
            int idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
            int modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
            int mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            while (cursor.moveToNext()) {
                String id = idColumn >= 0 ? cursor.getString(idColumn) : null;
                String name = nameColumn >= 0 ? cursor.getString(nameColumn) : null;
                if (id == null || name == null) {
                    continue;
                }
                String mime = mimeColumn >= 0 ? cursor.getString(mimeColumn) : null;
                boolean dir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                long size = sizeColumn >= 0 && !cursor.isNull(sizeColumn)
                        ? cursor.getLong(sizeColumn) : -1L;
                long modified = modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)
                        ? cursor.getLong(modifiedColumn) : 0L;
                result.put(name, new DocInfo(id, size, modified, dir));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cannot list SAF children: " + t.getMessage());
        }
        return result;
    }

    private void copy(File source, Uri target) throws Exception {
        try (InputStream input = new FileInputStream(source);
             OutputStream output = resolver.openOutputStream(target, "wt")) {
            if (output == null) {
                throw new java.io.IOException("output stream is null");
            }
            copyStream(input, output);
        } catch (IllegalArgumentException | SecurityException | java.io.FileNotFoundException e) {
            // Some providers do not understand "wt"; "w" is the common fallback.
            try (InputStream input = new FileInputStream(source);
                 OutputStream output = resolver.openOutputStream(target, "w")) {
                if (output == null) {
                    throw new java.io.IOException("output stream is null");
                }
                copyStream(input, output);
            }
        }
    }

    private static void copyStream(InputStream input, OutputStream output) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read > 0) {
                output.write(buffer, 0, read);
            }
        }
        output.flush();
    }

    private static String mimeType(String name) {
        String lower = name.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        return "application/octet-stream";
    }
}
