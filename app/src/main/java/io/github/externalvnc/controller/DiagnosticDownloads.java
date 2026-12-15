package io.github.externalvnc.controller;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.annotation.RequiresApi;
import io.github.externalvnc.app.DiagnosticArchive;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** One visible ZIP only after every declared entry has been written and closed. */
final class DiagnosticDownloads {
    private static final String FOLDER = "ExternalVNC";

    private DiagnosticDownloads() { }

    static void save(ContentResolver resolver, DiagnosticArchive archive) throws IOException {
        if (!archive.fileName().matches("external-vnc-v[a-zA-Z0-9._-]+\\.zip"))
            throw new IOException("Invalid archive name");
        if (Build.VERSION.SDK_INT >= 29) savePending(resolver, archive);
        else saveLegacy(archive);
    }

    @RequiresApi(29)
    private static void savePending(ContentResolver resolver, DiagnosticArchive archive) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, archive.fileName());
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Downloads entry unavailable");
        try {
            OutputStream output = resolver.openOutputStream(uri, "w");
            if (output == null) throw new IOException("Downloads stream unavailable");
            archive.write(output);
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Could not publish archive");
        } catch (IOException | RuntimeException failure) {
            try { resolver.delete(uri, null, null); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @SuppressWarnings("deprecation") // API 26–28 path, protected by legacy permission only.
    private static void saveLegacy(DiagnosticArchive archive) throws IOException {
        File directory = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("Downloads folder unavailable");
        var target = new File(directory, archive.fileName()).toPath();
        var partial = File.createTempFile(".external-vnc-", ".tmp", directory).toPath();
        try {
            if (Files.exists(target)) throw new IOException("Archive name already exists");
            archive.write(Files.newOutputStream(partial));
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(partial);
        }
    }
}
