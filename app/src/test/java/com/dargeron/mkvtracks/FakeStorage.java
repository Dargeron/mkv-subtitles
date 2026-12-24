package com.dargeron.mkvtracks;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import org.robolectric.Robolectric;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;

/** A folder on disk that answers like Android's storage provider. */
public class FakeStorage extends ContentProvider {
    static final String AUTHORITY = "test.documents";
    static File root;
    static boolean canRename;
    /** Makes files disappear behind an error while they are written, as an unplugged card would. */
    static boolean refuseWrites;
    /** Holds up a save until it is opened, for a look at the state in between. */
    static java.util.concurrent.CountDownLatch gate;
    static volatile boolean waiting;

    static void start() throws IOException {
        root = Files.createTempDirectory("storage").toFile();
        canRename = true;
        refuseWrites = false;
        gate = null;
        waiting = false;
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.grantUriPermissions = true;
        Robolectric.buildContentProvider(FakeStorage.class).create(info);
    }

    static File file(String name) {
        return new File(root, name);
    }

    static Uri document(String name) {
        return DocumentsContract.buildDocumentUri(AUTHORITY, name);
    }

    static Uri folder() {
        return DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:Movies/Show");
    }

    /** What the system's save screen does before it returns. */
    static Uri newDocument(String name) throws IOException {
        file(name).createNewFile();
        return document(name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String argument, Bundle extras) {
        Uri uri = extras.getParcelable("uri");
        Bundle result = new Bundle();
        try {
            switch (method) {
                case "android:createDocument": {
                    File created = unique(extras.getString(Document.COLUMN_DISPLAY_NAME));
                    if (!created.createNewFile()) throw new IllegalStateException();
                    result.putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, created.getName()));
                    return result;
                }
                case "android:renameDocument": {
                    File target = unique(extras.getString(Document.COLUMN_DISPLAY_NAME));
                    if (!of(uri).renameTo(target)) throw new IllegalStateException();
                    result.putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, target.getName()));
                    return result;
                }
                case "android:deleteDocument":
                    if (!of(uri).delete()) throw new IllegalStateException("Nothing to delete");
                    return result;
                default: return null;
            }
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static File unique(String name) {
        File result = file(name);
        for (int i = 1; result.exists(); i++) result = file(name.replaceFirst("(\\.[^.]+)$", " (" + i + ")$1"));
        return result;
    }

    private static File of(Uri uri) {
        return file(DocumentsContract.getDocumentId(uri));
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (refuseWrites && mode.contains("w")) throw new FileNotFoundException("open failed: EIO (I/O error)");
        try {
            if (gate != null && mode.contains("w")) {
                waiting = true;
                gate.await();
            }
        } catch (InterruptedException error) {
            throw new IllegalStateException(error);
        }
        File file = of(uri);
        if (!file.exists()) throw new FileNotFoundException(file.getPath());
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String selection, String[] arguments, String order) {
        MatrixCursor cursor = new MatrixCursor(columns);
        if (!of(uri).exists()) return cursor;
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (column.equals(Document.COLUMN_DISPLAY_NAME)) row.add(column, of(uri).getName());
            if (column.equals(Document.COLUMN_FLAGS)) row.add(column, canRename ? Document.FLAG_SUPPORTS_RENAME : 0);
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] arguments) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] arguments) {
        return 0;
    }
}
