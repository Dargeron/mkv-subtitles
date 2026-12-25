package com.dargeron.mkvtracks;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStatVfs;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.Locale;

/**
 * A file being saved through Android's file access framework.
 *
 * <p>In a folder, the file is called "name.part" until it is complete. A file that the user named in
 * the system's save screen exists under its final name from the start, so it can only be removed again.
 */
final class Destination {
    /** A problem with this place. Another one may well work. */
    static final class PlaceException extends MediaException {
        PlaceException(String message) {
            super(message);
        }

        PlaceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final String UNFINISHED = ".part";
    private static final String ANY_TYPE = "application/octet-stream";

    private final ContentResolver resolver;
    private final Job.Item item;
    private final Uri folder;
    private boolean renameLater;

    Destination(Context context, Job job, Job.Item item) {
        resolver = context.getContentResolver();
        this.item = item;
        folder = job.folder;
    }

    /** Creates the file if it is to go in a folder. */
    void create() throws IOException {
        if (folder == null) return;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder));
        item.output = newDocument(parent, item.name + UNFINISHED);
        renameLater = supportsRename(item.output);
        if (!renameLater) {
            delete(item.output);
            item.output = newDocument(parent, item.name);
        }
    }

    private Uri newDocument(Uri parent, String name) throws IOException {
        try {
            Uri created = DocumentsContract.createDocument(resolver, parent, ANY_TYPE, name);
            if (created != null) return created;
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            throw new PlaceException("Android did not allow a new file in this folder. Choose another folder.", error);
        } catch (IOException error) {
            throw new PlaceException("The new file could not be created in this folder. Choose another folder.", error);
        }
        throw new PlaceException("The new file could not be created in this folder. Choose another folder.");
    }

    private boolean supportsRename(Uri document) {
        try (Cursor cursor = resolver.query(document, new String[] { Document.COLUMN_FLAGS }, null, null, null)) {
            return cursor != null && cursor.moveToFirst()
                    && (cursor.getInt(0) & Document.FLAG_SUPPORTS_RENAME) != 0;
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** @param expectedBytes the length of the new file, or a value below zero if it is not known */
    TrackOutput open(long expectedBytes) throws IOException {
        ParcelFileDescriptor descriptor = openForWriting();
        FileOutputStream stream = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor);
        FileChannel seekable = null;
        try {
            // Cloud storage and other providers can hand out a pipe, which only takes bytes in order.
            Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            seekable = stream.getChannel();
            StructStatVfs space = Os.fstatvfs(descriptor.getFileDescriptor());
            if (space != null && space.f_blocks > 0) {
                long free = space.f_bavail * space.f_frsize;
                if (free < expectedBytes) {
                    stream.close();
                    throw notEnoughSpace(expectedBytes, free);
                }
            }
        } catch (ErrnoException error) {
            // Unknown free space is not a reason to stop.
        }
        return new TrackOutput(stream, seekable);
    }

    private ParcelFileDescriptor openForWriting() throws PlaceException {
        Exception problem = null;
        // Some providers do not know the mode that empties the file first.
        for (String mode : new String[] { "wt", "w" }) {
            try {
                ParcelFileDescriptor descriptor = resolver.openFileDescriptor(item.output, mode);
                if (descriptor != null) return descriptor;
            } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException | IOException error) {
                if (problem == null) problem = error;
            }
        }
        throw new PlaceException("The new file could not be opened for writing. Choose another place for it.", problem);
    }

    static PlaceException notEnoughSpace(long needed, long free) {
        return new PlaceException("There is not enough free space. This needs " + size(needed)
                + " and " + size(Math.max(0, free)) + " is free.");
    }

    static String size(long bytes) {
        double value = bytes / 1000.0;
        if (value < 1000) return String.format(Locale.getDefault(), "%.0f KB", Math.max(1, value));
        value /= 1000;
        if (value < 1000) return String.format(Locale.getDefault(), value < 10 ? "%.1f MB" : "%.0f MB", value);
        return String.format(Locale.getDefault(), "%.2f GB", value / 1000);
    }

    /** Gives a finished file its final name and returns it. */
    String complete() {
        if (renameLater) {
            try {
                Uri renamed = DocumentsContract.renameDocument(resolver, item.output, item.name);
                if (renamed != null) item.output = renamed;
            } catch (Exception error) {
                // The content is safe. Its name still ends in ".part", and the app reports that name.
            }
        }
        return displayName(resolver, item.output, item.name);
    }

    void discard() {
        if (item.output != null) delete(item.output);
        if (folder != null) item.output = null;
    }

    private void delete(Uri document) {
        delete(resolver, document);
    }

    static boolean delete(ContentResolver resolver, Uri document) {
        try {
            return DocumentsContract.deleteDocument(resolver, document);
        } catch (Exception error) {
            return false;
        }
    }

    static String displayName(ContentResolver resolver, Uri uri, String fallback) {
        try (Cursor cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException error) {
            // The name is only for display.
        }
        return fallback;
    }
}
