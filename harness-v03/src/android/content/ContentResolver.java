package android.content;

import android.net.Uri;
import android.os.Bundle;

import java.io.OutputStream;

public class ContentResolver {
    public Bundle call(Uri uri, String method, String arg, Bundle extras) {
        return new Bundle();
    }
    public Uri insert(Uri uri, ContentValues values) { return null; }
    public OutputStream openOutputStream(Uri uri) { return null; }
    public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
    public void notifyChange(Uri uri, Object observer) { }
}
