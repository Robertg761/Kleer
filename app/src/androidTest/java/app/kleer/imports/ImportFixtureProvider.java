package app.kleer.imports;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-APK-only provider. Never exposes a supplied path or any preexisting/user file.
 * Android/JDK only: its separate APK process cannot load the target APK's Kotlin runtime.
 */
public final class ImportFixtureProvider extends ContentProvider {
    public static final String AUTHORITY = "app.kleer.import-fixture.test";
    public static final String TARGET = "app.kleer";
    private File root;
    private final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();

    private Context providerContext() {
        Context context = getContext();
        if (context == null) throw new IllegalStateException("Missing provider context");
        return context;
    }

    @Override public boolean onCreate() {
        root = new File(providerContext().getCacheDir(), "owned-import-fixtures");
        root.mkdirs();
        return true;
    }

    private void checkTarget() {
        String[] packages = providerContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (packages != null) {
            for (String name : packages) if (TARGET.equals(name)) return;
        }
        throw new IllegalStateException("Disposable test target required");
    }

    private String token(Uri uri) {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority()) || uri.getPathSegments().size() != 1) {
            throw new IllegalArgumentException("Invalid fixture URI");
        }
        String key = uri.getLastPathSegment();
        if (key == null || !UUID.fromString(key).toString().equals(key)) {
            throw new IllegalArgumentException("Invalid fixture token");
        }
        return key;
    }

    private File readable(Uri uri) {
        checkTarget();
        if (providerContext().checkCallingUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException("Fixture read grant required");
        }
        String key = token(uri);
        if (!counts.containsKey(key)) throw new IllegalArgumentException("Unknown fixture");
        File file = new File(root, key);
        if (!file.isFile()) throw new IllegalArgumentException("Missing fixture");
        return file;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        checkTarget();
        if ("put".equals(method)) {
            byte[] bytes = extras == null ? null : extras.getByteArray("bytes");
            if (bytes == null || bytes.length == 0 || bytes.length > 8 * 1024 * 1024) {
                throw new IllegalArgumentException("Invalid fixture size");
            }
            if (counts.size() >= 4) throw new IllegalArgumentException("Fixture limit reached");
            String key = UUID.randomUUID().toString();
            try (FileOutputStream output = new FileOutputStream(new File(root, key))) {
                output.write(bytes);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot write fixture", failure);
            }
            counts.put(key, new AtomicInteger());
            Uri uri = Uri.parse("content://" + AUTHORITY + "/" + key);
            providerContext().grantUriPermission(TARGET, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Bundle result = new Bundle();
            result.putString("uri", uri.toString());
            return result;
        }
        if ("reads".equals(method)) {
            AtomicInteger count = arg == null ? null : counts.get(arg);
            if (count == null) throw new IllegalArgumentException("Unknown fixture");
            Bundle result = new Bundle();
            result.putInt("reads", count.get());
            return result;
        }
        if ("remove".equals(method)) {
            if (arg == null) throw new IllegalArgumentException("Missing fixture URI");
            Uri uri = Uri.parse(arg);
            String key = token(uri);
            providerContext().revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            counts.remove(key);
            File file = new File(root, key);
            if (file.exists() && !file.delete()) throw new IllegalStateException("Cannot remove fixture");
            return Bundle.EMPTY;
        }
        throw new IllegalStateException("Unknown fixture operation");
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new IllegalArgumentException("Read-only fixture");
        File file = readable(uri);
        AtomicInteger count = counts.get(token(uri));
        if (count == null) throw new IllegalArgumentException("Unknown fixture");
        count.incrementAndGet();
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        readable(uri);
        return "application/x-bittorrent";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        File file = readable(uri);
        String[] columns = projection == null
                ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE } : projection.clone();
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = "controlled.torrent";
            else if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
            else throw new IllegalArgumentException("Unsupported fixture column");
        }
        MatrixCursor result = new MatrixCursor(columns);
        result.addRow(values);
        return result;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
