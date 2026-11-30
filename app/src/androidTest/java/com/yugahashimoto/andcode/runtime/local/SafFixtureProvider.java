package com.yugahashimoto.andcode.runtime.local;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.CursorWindow;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import java.util.concurrent.atomic.AtomicInteger;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Synthetic document provider used only by the instrumentation APK. */
public class SafFixtureProvider extends ContentProvider {
    private static final AtomicInteger partialOpenCount = new AtomicInteger();
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        if ("resetPartialCount".equals(method)) partialOpenCount.set(0);
        if ("partialCount".equals(method)) result.putInt("count", partialOpenCount.get());
        return result;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        if ("children".equals(uri.getLastPathSegment()) && uri.getPathSegments().size() > 1
                && "listfail".equals(uri.getPathSegments().get(1))) {
            throw new IllegalStateException("synthetic list failure");
        }
        String[] columns = projection != null ? projection : new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID};
        boolean partial = uri.getPathSegments().size() > 1 && "partial".equals(uri.getPathSegments().get(1))
                && "children".equals(uri.getLastPathSegment());
        MatrixCursor cursor = partial ? new MatrixCursor(columns) {
            @Override public void fillWindow(int position, CursorWindow window) {
                if (position > 0) throw new IllegalStateException("synthetic cursor failure");
                window.clear();
                window.setStartPosition(0);
                window.setNumColumns(columns.length);
                window.allocRow();
                for (int column = 0; column < columns.length; column++) {
                    if (DocumentsContract.Document.COLUMN_DOCUMENT_ID.equals(columns[column])) {
                        window.putString("readme000", 0, column);
                    }
                }
            }
        } : new MatrixCursor(columns);
        boolean unknown = uri.getPathSegments().size() > 1 && "unknown".equals(uri.getPathSegments().get(1));
        String documentId = uri.getLastPathSegment();
        boolean isFile = "children".equals(documentId) || documentId.startsWith("readme");
        boolean escape = uri.getPathSegments().size() > 1 && "escape".equals(uri.getPathSegments().get(1));
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            switch (columns[i]) {
                case DocumentsContract.Document.COLUMN_DOCUMENT_ID: row[i] = isFile ? "readme" : "root"; break;
                case DocumentsContract.Document.COLUMN_DISPLAY_NAME: row[i] = isFile ? (escape ? "../escaped.txt" : "readme.txt") : "demo"; break;
                case DocumentsContract.Document.COLUMN_MIME_TYPE: row[i] = isFile ? (unknown ? null : "text/plain") : DocumentsContract.Document.MIME_TYPE_DIR; break;
                case DocumentsContract.Document.COLUMN_FLAGS: row[i] = 0; break;
                case DocumentsContract.Document.COLUMN_SIZE: row[i] = 13; break;
                case DocumentsContract.Document.COLUMN_LAST_MODIFIED: row[i] = 0L; break;
                default: row[i] = null;
            }
        }
        cursor.addRow(row);
        if (partial) cursor.addRow(row);
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri.getPathSegments().size() > 1 && "unreadable".equals(uri.getPathSegments().get(1))) {
            throw new FileNotFoundException("synthetic provider failure");
        }
        if (uri.getPathSegments().size() > 1 && "partial".equals(uri.getPathSegments().get(1))) {
            partialOpenCount.incrementAndGet();
        }
        File file = new File(getContext().getCacheDir(), "saf-fixture.txt");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("selected file".getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new FileNotFoundException(error.toString());
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
