package app.avoska.open;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.provider.OpenableColumns;
import java.io.InputStream;

/**
 * An app that receives a shared file. It belongs to the standalone test APK, so it runs in that
 * APK's process and UID, where Kotlin's library is not available: hence Java. It tries what the
 * grant of the intent allows and tells the {@link #REPORT} messenger how each attempt ended.
 */
public final class ShareReceiverActivity extends Activity {
    public static final String REPORT = "report";
    /** A URI the intent grants nothing for. */
    public static final String OTHER = "other";
    public static final String ALLOWED = "allowed";

    private interface Attempt {
        void run() throws Exception;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        new Thread(() -> {
            Message message = Message.obtain();
            message.setData(receive(intent));
            try {
                intent.getParcelableExtra(REPORT, Messenger.class).send(message);
            } catch (RemoteException e) {
                throw new IllegalStateException(e);
            } finally {
                runOnUiThread(this::finish);
            }
        }, "share-receiver").start();
    }

    private Bundle receive(Intent intent) {
        Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        Uri other = intent.getParcelableExtra(OTHER, Uri.class);
        Bundle report = new Bundle();
        report.putString("read", attempt(() -> {
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                cursor.moveToFirst();
                report.putString("name", cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)));
            }
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                report.putByteArray("bytes", input.readAllBytes());
            }
        }));
        report.putString("readOther", attempt(() -> getContentResolver().openInputStream(other).close()));
        report.putString("write", attempt(() -> getContentResolver().openFileDescriptor(uri, "rw").close()));
        report.putString("delete", attempt(() -> getContentResolver().delete(uri, null, null)));
        return report;
    }

    /** {@link #ALLOWED}, or the class of the exception that refused it. */
    private static String attempt(Attempt attempt) {
        try {
            attempt.run();
            return ALLOWED;
        } catch (Exception e) {
            return e.getClass().getName();
        }
    }
}
