package app.avoska.open;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/** Reads the ACTION_VIEW grant in the standalone test APK's process and UID. */
public final class ResilienceViewerActivity extends Activity {
    private static final Object REPORT_LOCK = new Object();

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView title = new TextView(this);
        title.setText("Resilience viewer");
        setContentView(title);
        Intent intent = getIntent();
        Uri uri = intent.getData();
        record("{\"event\":\"opened\",\"uri\":" + (uri == null ? "null" : JSONObject.quote(uri.toString())) + "}");
        new Thread(() -> read(intent, uri), "resilience-viewer").start();
    }

    private void read(Intent intent, Uri uri) {
        try {
            if (!Intent.ACTION_VIEW.equals(intent.getAction()) || uri == null
                    || !"content".equals(uri.getScheme()) || !"app.avoska.files".equals(uri.getAuthority())
                    || (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
                throw new IllegalArgumentException("Expected Avoska's granted content URI");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long bytes = 0;
            try (InputStream stream = Objects.requireNonNull(getContentResolver().openInputStream(uri))) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    digest.update(buffer, 0, count);
                    bytes += count;
                }
            }
            StringBuilder sha256 = new StringBuilder(64);
            for (byte value : digest.digest()) {
                sha256.append(Character.forDigit((value & 0xFF) >>> 4, 16));
                sha256.append(Character.forDigit(value & 0xF, 16));
            }
            record("{\"event\":\"read\",\"bytes\":" + bytes + ",\"sha256\":\"" + sha256 + "\"}");
        } catch (Exception error) {
            record("{\"event\":\"error\",\"exception\":" + JSONObject.quote(error.getClass().getSimpleName()) + "}");
        }
    }

    private void record(String event) {
        synchronized (REPORT_LOCK) {
            try (OutputStream report = openFileOutput("resilience-viewer.jsonl", MODE_APPEND)) {
                report.write((event + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new IllegalStateException("Could not write the viewer report", error);
            }
        }
    }
}
