package app.avoska.ui.share;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Another app's files to share. It belongs to the standalone test APK, so it runs in that APK's
 * process and UID, where Kotlin's library is not available: hence Java. {@code call("revoke")}
 * makes it refuse to open files from then on, as Android refuses a read once the share target has
 * closed and its read permission has ended; {@code call("reset")} undoes it.
 */
public final class ForeignShareProvider extends ContentProvider {
    public static final String AUTHORITY = "test.avoska.shared";
    public static final int SIZE = 16 * 1024 * 1024;

    private static volatile boolean revoked = false;

    public static Uri uri(String name) {
        return Uri.parse("content://" + AUTHORITY + "/" + name);
    }

    /** The content of {@code name}: the same in this provider's process and the test's. */
    public static byte[] bytes(String name) {
        byte[] bytes = new byte[SIZE];
        int seed = name.hashCode();
        for (int i = 0; i < SIZE; i++) bytes[i] = (byte) (i * 31 + seed);
        return bytes;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[] {uri.getLastPathSegment(), SIZE});
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (revoked) throw new SecurityException("The read permission has ended");
        String name = uri.getLastPathSegment();
        File file = new File(getContext().getCacheDir(), name);
        if (file.length() != SIZE) {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes(name));
            } catch (IOException e) {
                throw new FileNotFoundException(e.toString());
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        revoked = "revoke".equals(method);
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
