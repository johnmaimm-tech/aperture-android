package com.aperture.gallery;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.view.View;
import android.view.WindowManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.exifinterface.media.ExifInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.Iterator;
import java.util.zip.GZIPInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;

    private static final int FILE_REQUEST = 1001;
    private static final int MEDIA_PERMISSION_REQUEST = 2001;
    private static final int TRASH_REQUEST = 3001;

    private static final String HOME_URL = "https://aperture.local/";

    private volatile Map<String, Uri> mediaUris = new ConcurrentHashMap<>();
    private volatile String cachedMedia = null;
    private volatile String cachedTrashed = null;
    private volatile String pendingRange = null;
    private volatile boolean placesScanning = false;
    private volatile boolean placesStop = false;
    private volatile boolean placesLoaded = false;
    private final Map<String, double[]> placesCache = new ConcurrentHashMap<>();
    private final java.util.Set<String> placesNoGps =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private List<double[]> geoCities = null;
    private List<String> geoNames = null;
    private Map<String, String> geoCountries = null;
    private final Object placesLock = new Object();
    private FaceEngine faceEngine;
    private final android.util.LruCache<String, byte[]> thumbCache = new android.util.LruCache<>(96);

    private boolean permissionDialogShown = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ContentObserver mediaObserver;
    private final Runnable refreshRunnable = () -> {
        cachedMedia = null;
        cachedTrashed = null;
        notifyGallery();
    };

    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private boolean granted(String permission) {
        return Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(permission)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private boolean canReadImages() {
        if (Build.VERSION.SDK_INT < 33) {
            return granted("android.permission.READ_EXTERNAL_STORAGE");
        }
        return granted("android.permission.READ_MEDIA_IMAGES")
                || (Build.VERSION.SDK_INT >= 34
                && granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"));
    }

    private boolean canReadVideos() {
        if (Build.VERSION.SDK_INT < 33) {
            return granted("android.permission.READ_EXTERNAL_STORAGE");
        }
        return granted("android.permission.READ_MEDIA_VIDEO")
                || (Build.VERSION.SDK_INT >= 34
                && granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"));
    }

    private boolean isPartial() {
        return Build.VERSION.SDK_INT >= 34
                && granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                && !(granted("android.permission.READ_MEDIA_IMAGES")
                && granted("android.permission.READ_MEDIA_VIDEO"));
    }

    private void requestMediaPermissions() {
        if (Build.VERSION.SDK_INT < 23 || permissionDialogShown) return;

        ArrayList<String> list = new ArrayList<>();

        if (Build.VERSION.SDK_INT >= 34) {
            list.add("android.permission.READ_MEDIA_IMAGES");
            list.add("android.permission.READ_MEDIA_VIDEO");
            list.add("android.permission.READ_MEDIA_VISUAL_USER_SELECTED");
        } else if (Build.VERSION.SDK_INT >= 33) {
            list.add("android.permission.READ_MEDIA_IMAGES");
            list.add("android.permission.READ_MEDIA_VIDEO");
        } else {
            list.add("android.permission.READ_EXTERNAL_STORAGE");
            if (Build.VERSION.SDK_INT < 29) {
                list.add("android.permission.WRITE_EXTERNAL_STORAGE");
            }
        }

        if (Build.VERSION.SDK_INT >= 29) {
            list.add("android.permission.ACCESS_MEDIA_LOCATION");
        }

        boolean missing = false;
        for (String permission : list) {
            if (!granted(permission)) { missing = true; break; }
        }

        if (missing) {
            permissionDialogShown = true;
            requestPermissions(list.toArray(new String[0]),
                    MEDIA_PERMISSION_REQUEST);
        }
    }

    private void notifyGallery() {
        if (webView == null) return;
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.apertureMediaReady){window.apertureMediaReady();}",
                        null);
            }
        });
    }

    private void toast(final String message) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                message, Toast.LENGTH_SHORT).show());
    }

    private synchronized String scanMedia() {
        if (cachedMedia != null) return cachedMedia;

        JSONArray result = new JSONArray();
        Map<String, Uri> newUris = new ConcurrentHashMap<>();

        if (canReadImages()) {
            scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    false, result, newUris, null);
        }
        if (canReadVideos()) {
            scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    true, result, newUris, null);
        }

        mediaUris = newUris;
        cachedMedia = result.toString();
        return cachedMedia;
    }

    private void scanCollection(
            Uri collection,
            boolean video,
            JSONArray output,
            Map<String, Uri> uris,
            Bundle queryArgs
    ) {
        ArrayList<String> cols = new ArrayList<>();
        cols.add(MediaStore.MediaColumns._ID);
        cols.add(MediaStore.MediaColumns.DISPLAY_NAME);
        cols.add(MediaStore.MediaColumns.SIZE);
        cols.add(MediaStore.MediaColumns.DATE_ADDED);
        cols.add(video ? MediaStore.Video.Media.DATE_TAKEN
                : MediaStore.Images.Media.DATE_TAKEN);
        cols.add(MediaStore.MediaColumns.DATE_MODIFIED);
        cols.add(MediaStore.MediaColumns.MIME_TYPE);
        cols.add(video ? MediaStore.Video.Media.WIDTH
                : MediaStore.Images.Media.WIDTH);
        cols.add(video ? MediaStore.Video.Media.HEIGHT
                : MediaStore.Images.Media.HEIGHT);
        cols.add(MediaStore.Images.Media.BUCKET_ID);
        cols.add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME);
        if (Build.VERSION.SDK_INT >= 29) {
            cols.add(MediaStore.MediaColumns.RELATIVE_PATH);
        } else {
            cols.add(MediaStore.MediaColumns.DATA);
        }
        if (video) cols.add(MediaStore.Video.Media.DURATION);
        if (queryArgs != null && Build.VERSION.SDK_INT >= 30) {
            cols.add(MediaStore.MediaColumns.DATE_EXPIRES);
        }

        Cursor cursor = null;
        try {
            if (queryArgs != null && Build.VERSION.SDK_INT >= 26) {
                cursor = getContentResolver().query(
                        collection,
                        cols.toArray(new String[0]),
                        queryArgs,
                        null);
            } else {
                cursor = getContentResolver().query(
                        collection,
                        cols.toArray(new String[0]),
                        null,
                        null,
                        MediaStore.MediaColumns.DATE_ADDED + " DESC");
            }

            if (cursor == null) return;

            int idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
            int nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
            int sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE);
            int addedCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED);
            int takenCol = cursor.getColumnIndex(video
                    ? MediaStore.Video.Media.DATE_TAKEN
                    : MediaStore.Images.Media.DATE_TAKEN);
            int modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
            int mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
            int wCol = cursor.getColumnIndex(video
                    ? MediaStore.Video.Media.WIDTH : MediaStore.Images.Media.WIDTH);
            int hCol = cursor.getColumnIndex(video
                    ? MediaStore.Video.Media.HEIGHT : MediaStore.Images.Media.HEIGHT);
            int bidCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID);
            int bnmCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME);
            int pathCol = cursor.getColumnIndex(Build.VERSION.SDK_INT >= 29
                    ? MediaStore.MediaColumns.RELATIVE_PATH
                    : MediaStore.MediaColumns.DATA);
            int durCol = video
                    ? cursor.getColumnIndex(MediaStore.Video.Media.DURATION) : -1;
            int expCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_EXPIRES);

            while (cursor.moveToNext()) {
                try {
                    long id = cursor.getLong(idCol);
                    String name = nameCol >= 0 ? cursor.getString(nameCol) : null;
                    if (name == null || name.trim().isEmpty()) {
                        name = video ? "Video" : "Photo";
                    }

                    long size = sizeCol >= 0 ? cursor.getLong(sizeCol) : 0;
                    long added = addedCol >= 0 ? cursor.getLong(addedCol) : 0;
                    long taken = takenCol >= 0 && !cursor.isNull(takenCol)
                            ? cursor.getLong(takenCol) : 0;
                    long timestamp = taken > 0 ? taken / 1000 : added;
                    long modified = modCol >= 0 ? cursor.getLong(modCol) : 0;

                    String mime = mimeCol >= 0 && !cursor.isNull(mimeCol)
                            ? cursor.getString(mimeCol)
                            : (video ? "video/*" : "image/*");

                    long duration = durCol >= 0 && !cursor.isNull(durCol)
                            ? cursor.getLong(durCol) / 1000 : 0;

                    int width = wCol >= 0 ? cursor.getInt(wCol) : 0;
                    int height = hCol >= 0 ? cursor.getInt(hCol) : 0;

                    String bucket = bnmCol >= 0 ? cursor.getString(bnmCol) : null;
                    if (bucket == null || bucket.trim().isEmpty()) {
                        bucket = video ? "Videos" : "Photos";
                    }
                    long bucketId = bidCol >= 0 ? cursor.getLong(bidCol) : 0;

                    String relpath = pathCol >= 0 && !cursor.isNull(pathCol)
                            ? cursor.getString(pathCol) : "";

                    Uri contentUri = ContentUris.withAppendedId(collection, id);
                    String key = (video ? "video_" : "image_") + id;
                    uris.put(key, contentUri);

                    JSONObject item = new JSONObject();
                    item.put("id", "phone_" + key);
                    item.put("name", name);
                    item.put("kind", video ? "video" : "image");
                    item.put("size", size);
                    item.put("taken_at", timestamp);
                    item.put("modified", modified);
                    long expires = expCol >= 0 && !cursor.isNull(expCol)
                            ? cursor.getLong(expCol) : 0;
                    if (queryArgs != null) {
                        item.put("trashed", true);
                        item.put("deleted_at",
                                expires > 0 ? expires - 30L * 86400 : 0);
                    }
                    item.put("duration", duration);
                    item.put("width", width);
                    item.put("height", height);
                    item.put("bucket", bucket);
                    item.put("bucket_id", bucketId);
                    item.put("relpath", relpath);
                    item.put("app", bucket);
                    item.put("local", true);
                    item.put("favorite", 0);
                    item.put("mime", mime);
                    item.put("thumb_url", "https://aperture.local/thumb/" + key);
                    item.put("full_url", "https://aperture.local/media/" + key);
                    item.put("content_url", contentUri.toString());

                    output.put(item);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private Uri resolveUri(String key) {
        Uri uri = mediaUris.get(key);
        if (uri != null) return uri;
        try {
            if (key.startsWith("image_")) {
                long id = Long.parseLong(key.substring(6));
                uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
            } else if (key.startsWith("video_")) {
                long id = Long.parseLong(key.substring(6));
                uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
            }
            if (uri != null) mediaUris.put(key, uri);
        } catch (Exception ignored) {
        }
        return uri;
    }

    private void putTag(JSONObject o, String k, String v) {
        try {
            if (v != null && !v.trim().isEmpty()) o.put(k, v.trim());
        } catch (Exception ignored) {
        }
    }

    private String readExif(String key) {
        JSONObject o = new JSONObject();
        Uri uri = resolveUri(key);
        if (uri == null) return o.toString();

        InputStream in = null;
        try {
            Uri exifUri = uri;
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    exifUri = MediaStore.setRequireOriginal(uri);
                } catch (Exception ignored) {
                }
            }
            try {
                in = getContentResolver().openInputStream(exifUri);
            } catch (Exception e) {
                in = null;
            }
            if (in == null) in = getContentResolver().openInputStream(uri);
            if (in == null) return o.toString();

            ExifInterface exif = new ExifInterface(in);

            float[] latlong = new float[2];
            if (exif.getLatLong(latlong)) {
                o.put("lat", latlong[0]);
                o.put("lon", latlong[1]);
            }
            double alt = exif.getAltitude(Double.NaN);
            if (!Double.isNaN(alt)) o.put("altitude", alt);

            putTag(o, "datetime", exif.getAttribute(ExifInterface.TAG_DATETIME));
            putTag(o, "make", exif.getAttribute(ExifInterface.TAG_MAKE));
            putTag(o, "model", exif.getAttribute(ExifInterface.TAG_MODEL));
            putTag(o, "software", exif.getAttribute(ExifInterface.TAG_SOFTWARE));
            putTag(o, "exposure", exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME));
            putTag(o, "fnumber", exif.getAttribute(ExifInterface.TAG_F_NUMBER));
            putTag(o, "iso", exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY));
            putTag(o, "focal", exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH));
            putTag(o, "orientation", exif.getAttribute(ExifInterface.TAG_ORIENTATION));
            putTag(o, "flash", exif.getAttribute(ExifInterface.TAG_FLASH));
            putTag(o, "exif_width", exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH));
            putTag(o, "exif_height", exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH));
        } catch (Exception ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
        return o.toString();
    }

    private Bitmap decodeSampled(Uri uri, int max) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, bounds);
            in.close();
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while (Math.max(w, h) / sample > max * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            InputStream in2 = getContentResolver().openInputStream(uri);
            if (in2 == null) return null;
            Bitmap b = BitmapFactory.decodeStream(in2, null, opts);
            in2.close();
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private long sizeOf(Uri uri) {
        try {
            Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) { long s = c.getLong(0); c.close(); return s; }
                c.close();
            }
        } catch (Exception ignored) {}
        return -1;
    }

    private static class LimitedInputStream extends InputStream {
        private final InputStream src; private long skip; private long left;
        LimitedInputStream(InputStream src, long skip, long left) { this.src = src; this.skip = skip; this.left = left; }
        private void ensure() throws java.io.IOException {
            while (skip > 0) {
                long s = src.skip(skip);
                if (s > 0) { skip -= s; }
                else { if (src.read() == -1) throw new java.io.IOException("eof"); skip--; }
            }
        }
        @Override public int read() throws java.io.IOException {
            if (left <= 0) return -1;
            ensure();
            if (left <= 0) return -1;
            int b = src.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] buf, int off, int len) throws java.io.IOException {
            if (left <= 0) return -1;
            ensure();
            if (left <= 0) return -1;
            int want = (int) Math.min(len, left);
            int r = src.read(buf, off, want);
            if (r > 0) left -= r;
            return r;
        }
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8",
                404, "Not Found", new HashMap<>(), null);
    }

    private WebResourceResponse mediaResponse(String key, boolean thumbnail) {
        Uri uri = resolveUri(key);
        if (uri == null) return notFound();

        try {
            if (thumbnail) {
                byte[] cached = thumbCache.get(key);
                if (cached != null) {
                    Map<String, String> hh = new HashMap<>();
                    hh.put("Cache-Control", "private, max-age=86400");
                return new WebResourceResponse("image/jpeg", null, 200, "OK", hh, new ByteArrayInputStream(cached));
                }
                Bitmap bitmap = null;
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        bitmap = getContentResolver().loadThumbnail(
                                uri, new Size(384, 384), null);
                    } catch (Exception ignored) {
                    }
                } else {
                    try {
                        long id = ContentUris.parseId(uri);
                        bitmap = key.startsWith("video_")
                                ? MediaStore.Video.Thumbnails.getThumbnail(
                                getContentResolver(), id,
                                MediaStore.Video.Thumbnails.MINI_KIND, null)
                                : MediaStore.Images.Thumbnails.getThumbnail(
                                getContentResolver(), id,
                                MediaStore.Images.Thumbnails.MINI_KIND, null);
                    } catch (Exception ignored) {
                    }
                }
                if (bitmap == null) bitmap = decodeSampled(uri, 384);

                if (bitmap != null) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output);
                    bitmap.recycle();
                    thumbCache.put(key, output.toByteArray());
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cache-Control", "private, max-age=3600");
                    return new WebResourceResponse("image/jpeg", null,
                            200, "OK", headers,
                            new ByteArrayInputStream(output.toByteArray()));
                }
            }

            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "application/octet-stream";
            InputStream stream;
            try {
                android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
                stream = pfd != null ? new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                        : getContentResolver().openInputStream(uri);
            } catch (Exception e) {
                stream = getContentResolver().openInputStream(uri);
            }
            if (stream == null) return notFound();
            String range = pendingRange;
            pendingRange = null;
            long total = sizeOf(uri);
            if (range != null && range.startsWith("bytes=") && total > 0) {
                try {
                    String spec = range.substring(6);
                    long start = 0, end = total - 1;
                    int dash = spec.indexOf('-');
                    if (dash >= 0) {
                        String a = spec.substring(0, dash).trim();
                        String b2 = spec.substring(dash + 1).trim();
                        if (!a.isEmpty()) start = Long.parseLong(a);
                        if (!b2.isEmpty()) end = Long.parseLong(b2);
                    }
                    if (start < 0) start = 0;
                    if (start > end || start >= total) { start = 0; end = total - 1; }
                    if (end >= total) end = total - 1;
                    long len = end - start + 1;
                    Map<String, String> h = new HashMap<>();
                    h.put("Accept-Ranges", "bytes");
                    h.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                    h.put("Content-Length", String.valueOf(len));
                    h.put("Cache-Control", "private, max-age=3600");
                    return new WebResourceResponse(mime, null, 206, "Partial Content", h,
                            new LimitedInputStream(stream, start, len));
                } catch (Exception ignored) {
                }
            }
            Map<String, String> h2 = new HashMap<>();
            h2.put("Accept-Ranges", "bytes");
            if (total > 0) h2.put("Content-Length", String.valueOf(total));
            return new WebResourceResponse(mime, null, 200, "OK", h2, stream);
        } catch (Exception e) {
            return notFound();
        }
    }

    private WebResourceResponse shellResponse(String path) {
        String name;
        if (path == null || path.equals("/") || path.equals("/index.html")) {
            name = "index.html";
        } else if (path.equals("/app.js")) {
            name = "app.js";
        } else if (path.equals("/sw.js")) {
            name = "sw.js";
        } else if (path.equals("/manifest.webmanifest")) {
            name = "manifest.webmanifest";
        } else if (path.equals("/icon-192.png")) {
            name = "icon-192.png";
        } else if (path.equals("/icon-512.png")) {
            name = "icon-512.png";
        } else {
            return notFound();
        }

        String mime = name.endsWith(".html") ? "text/html"
                : name.endsWith(".js") ? "application/javascript"
                : name.endsWith(".webmanifest") ? "application/manifest+json"
                : "image/png";
        try {
            InputStream in = getAssets().open("web/" + name);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            return new WebResourceResponse(mime, "UTF-8",
                    200, "OK", headers,
                    new ByteArrayInputStream(buf.toByteArray()));
        } catch (Exception e) {
            return notFound();
        }
    }

    private void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    private void saveLocalCopy(final String key) {
        final Uri uri = resolveUri(key);
        if (uri == null) {
            toast("Media unavailable");
            return;
        }
        new Thread(() -> {
            try {
                String name = "Aperture_" + System.currentTimeMillis();
                String mime = getContentResolver().getType(uri);
                Cursor c = getContentResolver().query(uri,
                        new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                        null, null, null);
                if (c != null) {
                    try {
                        if (c.moveToFirst()) {
                            String dn = c.getString(0);
                            if (dn != null && !dn.trim().isEmpty()) name = dn;
                        }
                    } finally {
                        c.close();
                    }
                }

                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    values.put(MediaStore.Downloads.MIME_TYPE,
                            mime == null ? "application/octet-stream" : mime);
                    values.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri dest = getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (dest == null) throw new Exception("insert failed");
                    InputStream in = getContentResolver().openInputStream(uri);
                    OutputStream out = getContentResolver().openOutputStream(dest);
                    if (in == null || out == null) throw new Exception("stream failed");
                    copy(in, out);
                    out.close();
                    in.close();
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(dest, values, null, null);
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS);
                    File outFile = new File(dir, name);
                    InputStream in = getContentResolver().openInputStream(uri);
                    FileOutputStream out = new FileOutputStream(outFile);
                    if (in == null) throw new Exception("stream failed");
                    copy(in, out);
                    out.close();
                    in.close();
                    sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE,
                            Uri.fromFile(outFile)));
                }
                toast("Saved to Downloads");
            } catch (Exception e) {
                toast("Could not save copy");
            }
        }).start();
    }

    private synchronized String scanTrashed() {
        if (cachedTrashed != null) return cachedTrashed;
        JSONArray result = new JSONArray();
        if (Build.VERSION.SDK_INT >= 30
                && (canReadImages() || canReadVideos())) {
            Bundle args = new Bundle();
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,
                    MediaStore.MATCH_ONLY);
            Map<String, Uri> newUris =
                    new ConcurrentHashMap<>(mediaUris);
            if (canReadImages()) {
                scanCollection(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        false, result, newUris, args);
            }
            if (canReadVideos()) {
                scanCollection(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        true, result, newUris, args);
            }
            mediaUris = newUris;
        }
        cachedTrashed = result.toString();
        return cachedTrashed;
    }

    private void requestTrash(final List<Uri> uris, final boolean trash) {
        if (uris.isEmpty()) return;
        if (Build.VERSION.SDK_INT < 30) {
            toast("Trash requires Android 11 or newer");
            return;
        }
        try {
            PendingIntent pi = MediaStore.createTrashRequest(
                    getContentResolver(), uris, trash);
            startIntentSenderForResult(pi.getIntentSender(),
                    TRASH_REQUEST, null, 0, 0, 0);
        } catch (Exception e) {
            toast("Could not open system dialog");
        }
    }

    private void requestDelete(final List<Uri> uris) {
        if (uris.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(
                        getContentResolver(), uris);
                startIntentSenderForResult(pi.getIntentSender(),
                        TRASH_REQUEST, null, 0, 0, 0);
            } catch (Exception e) {
                toast("Could not open system dialog");
            }
            return;
        }
        new Thread(() -> {
            int ok = 0;
            for (Uri u : uris) {
                try {
                    ok += getContentResolver().delete(u, null, null);
                } catch (SecurityException se) {
                    if (Build.VERSION.SDK_INT >= 29
                            && se instanceof RecoverableSecurityException) {
                        final RecoverableSecurityException rse =
                                (RecoverableSecurityException) se;
                        runOnUiThread(() -> {
                            try {
                                startIntentSenderForResult(
                                        rse.getUserAction().getActionIntent()
                                                .getIntentSender(),
                                        TRASH_REQUEST, null, 0, 0, 0);
                            } catch (Exception ignored) {
                            }
                        });
                        return;
                    }
                } catch (Exception ignored) {
                }
            }
            cachedMedia = null;
            cachedTrashed = null;
            notifyGallery();
            toast(ok > 0 ? "Deleted" : "Could not delete");
        }).start();
    }

    private void ensurePlacesLoaded() {
        if (placesLoaded) return;
        synchronized (placesLock) {
            if (placesLoaded) return;
            try {
                File f = new File(getFilesDir(), "places.json");
                if (f.exists()) {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(new FileInputStream(f), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    JSONObject o = new JSONObject(sb.toString());
                    Iterator<String> it = o.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        JSONArray a = o.optJSONArray(k);
                        if (a != null && a.length() == 2) {
                            placesCache.put(k,
                                    new double[]{a.getDouble(0), a.getDouble(1)});
                        } else {
                            placesNoGps.add(k);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            placesLoaded = true;
        }
    }

    private String placesJson() {
        ensurePlacesLoaded();
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<String, double[]> e : placesCache.entrySet()) {
                o.put(e.getKey(),
                        new JSONArray().put(e.getValue()[0]).put(e.getValue()[1]));
            }
            for (String k : placesNoGps) o.put(k, 0);
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    private void savePlacesFile() {
        try {
            File f = new File(getFilesDir(), "places.json");
            File tmp = new File(getFilesDir(), "places.json.tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(placesJson().getBytes("UTF-8"));
            out.close();
            tmp.renameTo(f);
        } catch (Exception ignored) {
        }
    }

    private double[] gpsOf(String key) throws Exception {
        Uri uri = resolveUri(key);
        if (uri == null) return null;
        Uri u = uri;
        if (Build.VERSION.SDK_INT >= 29) {
            try { u = MediaStore.setRequireOriginal(uri); } catch (Exception ignored) {}
        }
        InputStream in = null;
        try {
            try { in = getContentResolver().openInputStream(u); } catch (Exception e) { in = null; }
            if (in == null) in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            ExifInterface exif = new ExifInterface(in);
            float[] ll = new float[2];
            if (exif.getLatLong(ll)) return new double[]{ll[0], ll[1]};
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }





    private void ensureGeo() {
        if (geoCities != null) return;
        synchronized (this) {
            if (geoCities != null) return;
            java.util.List<double[]> cities = new java.util.ArrayList<>();
            java.util.List<String> names = new java.util.ArrayList<>();
            try {
                InputStream in = getAssets().open("geo/cities15000.txt.gz");
                java.io.BufferedReader rd = new java.io.BufferedReader(new java.io.InputStreamReader(
                        new java.util.zip.GZIPInputStream(in), "UTF-8"));
                String line;
                while ((line = rd.readLine()) != null) {
                    String[] f = line.split("\t");
                    if (f.length < 15) continue;
                    try {
                        cities.add(new double[]{Double.parseDouble(f[4]), Double.parseDouble(f[5])});
                        names.add(f[1] + "\t" + f[8]);
                    } catch (Exception ignored) {}
                }
                rd.close();
            } catch (Exception ignored) {}
            java.util.Map<String, String> cm = new java.util.HashMap<>();
            try {
                InputStream in = getAssets().open("geo/countries.txt");
                java.io.BufferedReader rd = new java.io.BufferedReader(new java.io.InputStreamReader(in, "UTF-8"));
                String line;
                while ((line = rd.readLine()) != null) {
                    String[] f = line.split("\t");
                    if (f.length >= 5) cm.put(f[0], f[4]);
                }
                rd.close();
            } catch (Exception ignored) {}
            geoCountries = cm; geoNames = names; geoCities = cities;
        }
    }

    private String nearestPlaceName(double lat, double lon) {
        ensureGeo();
        if (geoCities == null || geoCities.isEmpty()) return "";
        int best=-1; double bestD=Double.MAX_VALUE;
        for (int i=0;i<geoCities.size();i++){
            double[] p=geoCities.get(i);
            double dx=p[0]-lat, dy=p[1]-lon, d=dx*dx+dy*dy;
            if(d<bestD){bestD=d;best=i;}
        }
        if(best<0) return "";
        String[] parts=geoNames.get(best).split("\t");
        String country=geoCountries!=null&&geoCountries.containsKey(parts[1])?geoCountries.get(parts[1]):parts[1];
        String label=parts[0]+", "+country;
        return bestD>0.09?"Near "+label:label;
    }

    private void startPlacesScan() {
        if (placesScanning) return;
        placesScanning = true;
        placesStop = false;
        ensurePlacesLoaded();
        Thread t = new Thread(() -> {
            int sinceSave = 0;
            try {
                JSONArray media = new JSONArray(scanMedia());
                for (int i = 0; i < media.length(); i++) {
                    if (placesStop) break;
                    JSONObject it = media.optJSONObject(i);
                    if (it == null) continue;
                    String id = it.optString("id", "");
                    if (!id.startsWith("phone_")) continue;
                    String key = id.substring(6);
                    if (placesCache.containsKey(key) || placesNoGps.contains(key)) continue;
                    try {
                        double[] ll = gpsOf(key);
                        if (ll != null) placesCache.put(key, ll);
                        else placesNoGps.add(key);
                    } catch (Exception ignored) {
                    }
                    sinceSave++;
                    if (sinceSave >= 40) {
                        sinceSave = 0;
                        savePlacesFile();
                        notifyPlaces();
                    }
                    try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                }
            } catch (Exception ignored) {
            }
            savePlacesFile();
            notifyPlaces();
            placesScanning = false;
        });
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private void notifyPeople() {
        if (webView == null) return;
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.aperturePeopleReady){window.aperturePeopleReady();}",
                        null);
            }
        });
    }

    private void notifyPlaces() {
        if (webView == null) return;
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.aperturePlacesReady){window.aperturePlacesReady();}",
                        null);
            }
        });
    }







    private volatile String iaListJson = "[]";
    private volatile String iaListStateStr = "idle";
    private volatile String iaUpJson = "{\"status\":\"Idle\",\"percent\":0}";

    private String iaRead(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192]; int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    private HttpURLConnection iaConn(String method, String url, String auth, String mime) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(30000);
        c.setReadTimeout(300000);
        if (auth != null) c.setRequestProperty("Authorization", auth);
        if (mime != null) c.setRequestProperty("Content-Type", mime);
        return c;
    }

    private String iaGrab(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return "";
        i += a.length();
        int j = s.indexOf(b, i);
        return j < 0 ? "" : s.substring(i, j);
    }

    private String iaXmlUnescape(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
    }

    private long iaParseIso(String iso) {
        try {
            String s = iso == null ? "" : iso;
            int dot = s.indexOf('.');
            if (dot > 0) s = s.substring(0, dot);
            else { int z = s.indexOf('Z'); if (z > 0) s = s.substring(0, z); }
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
            sdf.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            return sdf.parse(s).getTime() / 1000;
        } catch (Exception e) { return System.currentTimeMillis() / 1000; }
    }

    private void iaRefreshList() {
        if ("running".equals(iaListStateStr)) return;
        iaListStateStr = "running";
        final String auth = "LOW " + BuildConfig.IA_ACCESS + ":" + BuildConfig.IA_SECRET;
        new Thread(() -> {
            final java.util.List<JSONObject> collected =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<JSONObject>());
            try {
                HttpURLConnection root = iaConn("GET", "https://s3.us.archive.org/", auth, null);
                String xml = iaRead(root.getInputStream());
                final java.util.List<String> bl = new java.util.ArrayList<>();
                java.util.regex.Matcher bm = java.util.regex.Pattern.compile("<Name>(.*?)</Name>").matcher(xml);
                while (bm.find()) bl.add(iaXmlUnescape(bm.group(1)));
                Thread[] ws = new Thread[Math.min(4, Math.max(1, bl.size()))];
                final java.util.concurrent.atomic.AtomicInteger cur =
                        new java.util.concurrent.atomic.AtomicInteger(0);
                for (int w = 0; w < ws.length; w++) {
                    ws[w] = new Thread(() -> {
                        int ix;
                        while ((ix = cur.getAndIncrement()) < bl.size()) {
                            String b = bl.get(ix);
                            try {
                                HttpURLConnection c = iaConn("GET", "https://s3.us.archive.org/" + b, auth, null);
                                String bx = iaRead(c.getInputStream());
                                String[] chunks = bx.split("<Contents>");
                                for (int ci = 1; ci < chunks.length; ci++) {
                                    JSONObject it = iaParseContent(chunks[ci], b);
                                    if (it != null) collected.add(it);
                                }
                            } catch (Exception ignored) {}
                        }
                    });
                    ws[w].start();
                }
                for (Thread w : ws) { try { w.join(); } catch (Exception ig) {} }
                if (collected.isEmpty()) iaFallbackSearch(collected);
                JSONArray items = new JSONArray();
                int idx = 0;
                synchronized (collected) {
                    for (JSONObject it : collected) { it.put("id", idx++); items.put(it); }
                }
                iaListJson = items.toString();
                iaListStateStr = "done";
            } catch (Exception e) {
                iaListStateStr = "error";
            }
        }).start();
    }

    private JSONObject iaParseContent(String ch, String b) {
        try {
            String key = iaXmlUnescape(iaGrab(ch, "<Key>", "</Key>"));
            String sizeS = iaGrab(ch, "<Size>", "</Size>");
            String lm = iaGrab(ch, "<LastModified>", "</LastModified>");
            if (key.isEmpty()) return null;
            String low = key.toLowerCase();
            if (low.endsWith("_meta.xml") || low.endsWith("_files.xml") || low.endsWith(".torrent")
                    || low.endsWith(".sqlite") || low.contains("__ia_thumb") || low.endsWith("_thumb.jpg")) return null;
            long size = 0; try { size = Long.parseLong(sizeS); } catch (Exception ig) {}
            JSONObject it = new JSONObject();
            it.put("ia_id", b);
            it.put("ia_path", key);
            it.put("name", key.substring(key.lastIndexOf('/') + 1));
            it.put("size", size);
            it.put("kind", low.matches(".*\\.(mp4|mov|mkv|webm|3gp)$") ? "video" : "image");
            it.put("taken_at", iaParseIso(lm));
            it.put("storage_state", "cloud");
            it.put("cloud_folder", key.contains("/") ? key.substring(0, key.lastIndexOf('/')) : "");
            it.put("full_url", "https://archive.org/download/" + b + "/" + key.replace(" ", "%20"));
            it.put("thumb_url", "https://archive.org/download/" + b + "/" + key.replace(" ", "%20"));
            return it;
        } catch (Exception e) { return null; }
    }

    private void iaFallbackSearch(java.util.List<JSONObject> collected) {
        try {
            HttpURLConnection s2 = iaConn("GET",
                    "https://archive.org/advancedsearch.php?q=identifier%3Aaperture-*&fl%5B%5D=identifier&rows=500&output=json",
                    null, null);
            JSONObject resp2 = new JSONObject(iaRead(s2.getInputStream())).optJSONObject("response");
            JSONArray docs2 = resp2 == null ? new JSONArray() : resp2.optJSONArray("docs");
            if (docs2 == null) docs2 = new JSONArray();
            for (int i2 = 0; i2 < docs2.length(); i2++) {
                String id2 = docs2.optJSONObject(i2).optString("identifier", "");
                if (!id2.matches("aperture-[0-9a-f]{8,24}")) continue;
                try {
                    HttpURLConnection m2 = iaConn("GET", "https://archive.org/metadata/" + id2, null, null);
                    JSONObject meta2 = new JSONObject(iaRead(m2.getInputStream()));
                    JSONArray files2 = meta2.optJSONArray("files");
                    if (files2 == null) continue;
                    for (int f2 = 0; f2 < files2.length(); f2++) {
                        JSONObject fo2 = files2.optJSONObject(f2);
                        String name2 = fo2.optString("name", "");
                        String fmt2 = fo2.optString("format", "");
                        if (name2.isEmpty() || fmt2.contains("Metadata") || fmt2.contains("BitTorrent")
                                || fmt2.contains("Thumb") || name2.endsWith("_meta.xml") || name2.endsWith("_files.xml")) continue;
                        JSONObject it = new JSONObject();
                        it.put("ia_id", id2);
                        it.put("ia_path", name2);
                        it.put("name", name2.substring(name2.lastIndexOf('/') + 1));
                        it.put("size", fo2.optLong("size", 0));
                        it.put("kind", name2.toLowerCase().matches(".*\\.(mp4|mov|mkv|webm|3gp)$") ? "video" : "image");
                        it.put("taken_at", fo2.optLong("mtime", System.currentTimeMillis() / 1000));
                        it.put("storage_state", "cloud");
                        it.put("cloud_folder", name2.contains("/") ? name2.substring(0, name2.lastIndexOf('/')) : "");
                        it.put("full_url", "https://archive.org/download/" + id2 + "/" + name2.replace(" ", "%20"));
                        it.put("thumb_url", "https://archive.org/download/" + id2 + "/" + name2.replace(" ", "%20"));
                        collected.add(it);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private String iaItemId(String access) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest((access == null ? "" : access).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return "aperture-" + sb.toString();
        } catch (Exception e) {
            return "aperture-shared";
        }
    }

    private void iaUploadDo(final String key, final String name, final String access, final String secret) {
        final String auth = "LOW " + access + ":" + secret;
        new Thread(() -> {
            iaUpJson = "{\"status\":\"Uploading\",\"percent\":0}";
            try {
                Uri uri = resolveUri(key);
                if (uri == null) throw new Exception("no media");
                long size = 0;
                Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
                if (c != null) { if (c.moveToFirst()) size = c.getLong(0); c.close(); }
                String mime = getContentResolver().getType(uri);
                if (mime == null) mime = "application/octet-stream";
                String id = iaItemId(access);
                String path = name.replace("/", "_");
                int code = -1;
                for (int attempt = 0; attempt < 4 && code != 200 && code != 201; attempt++) {
                    if (attempt > 0) {
                        long wait = 2000L * (1L << (attempt - 1));
                        try { Thread.sleep(wait); } catch (Exception ig) {}
                        iaUpJson = "{\"status\":\"Uploading\",\"percent\":0}";
                    }
                    HttpURLConnection conn = iaConn("PUT", "https://s3.us.archive.org/" + id + "/" + path, auth, mime);
                    conn.setRequestProperty("x-archive-auto-make-bucket", "1");
                    conn.setRequestProperty("x-archive-meta-mediatype", mime.startsWith("video") ? "movies" : "image");
                    conn.setRequestProperty("x-archive-queue-derive", "0");
                    if (size > 0) conn.setRequestProperty("x-archive-size-hint", String.valueOf(size));
                    conn.setDoOutput(true);
                    if (size > 0) conn.setFixedLengthStreamingMode(size);
                    else conn.setChunkedStreamingMode(1 << 16);
                    InputStream in = getContentResolver().openInputStream(uri);
                    OutputStream out = conn.getOutputStream();
                    byte[] b = new byte[1 << 16]; int n; long done = 0;
                    while ((n = in.read(b)) > 0) {
                        out.write(b, 0, n); done += n;
                        if (size > 0) iaUpJson = "{\"status\":\"Uploading\",\"percent\":" + (int) (done * 100 / size) + "}";
                    }
                    out.flush(); out.close(); in.close();
                    code = conn.getResponseCode();
                    if (code == 503 || code == 500 || code == 502 || code == 429) continue;
                }
                if (code != 200 && code != 201) throw new Exception("HTTP " + code);
                iaUpJson = "{\"status\":\"Completed\",\"percent\":100}";
            } catch (Exception e) {
                iaUpJson = "{\"status\":\"Failed\",\"percent\":0,\"msg\":\""
                        + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
            }
        }).start();
    }

    private volatile String iaDlJson = "{\"status\":\"Idle\"}";

    private void iaForgetDo(final String iaId, final String path) {
        try {
            JSONArray arr = new JSONArray(iaListJson);
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (iaId.equals(o.optString("ia_id")) && path.equals(o.optString("ia_path"))) continue;
                keep.put(o);
            }
            for (int i = 0; i < keep.length(); i++) keep.optJSONObject(i).put("id", i);
            iaListJson = keep.toString();
        } catch (Exception ignored) {}
    }

    private void iaDownloadGallery(final String url, final String name, final String mime) {
        iaDlJson = "{\"status\":\"Downloading\"}";
        final boolean video = mime != null && mime.startsWith("video");
        new Thread(() -> {
            try {
                Uri coll = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                Cursor ex = getContentResolver().query(coll,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{name}, null);
                boolean exists = ex != null && ex.moveToFirst();
                if (ex != null) ex.close();
                if (exists) { iaDlJson = "{\"status\":\"Completed\"}"; return; }
                HttpURLConnection c = iaConn("GET", url, null, null);
                InputStream in = c.getInputStream();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime == null ? "application/octet-stream" : mime);
                if (Build.VERSION.SDK_INT >= 29) {
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES) + "/Aperture");
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                }
                Uri dest = getContentResolver().insert(
                        video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                              : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (dest == null) throw new Exception("insert failed");
                OutputStream out = getContentResolver().openOutputStream(dest);
                copy(in, out);
                out.close(); in.close();
                if (Build.VERSION.SDK_INT >= 29) {
                    values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(dest, values, null, null);
                }
                iaDlJson = "{\"status\":\"Completed\"}";
            } catch (Exception e) {
                iaDlJson = "{\"status\":\"Failed\"}";
            }
        }).start();
    }

    private void saveEditedBytes(byte[] bytes, String name) throws Exception {
        String base = name.replaceAll("\\.[a-zA-Z0-9]+$", "");
        if (base.trim().isEmpty()) base = "Aperture-edit";
        if (Build.VERSION.SDK_INT >= 29) {
            for (int attempt = 0; attempt < 60; attempt++) {
                String disp = base + (attempt == 0 ? "" : "-" + attempt) + ".jpg";
                Cursor ex = getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{disp}, null);
                boolean exists = ex != null && ex.moveToFirst();
                if (ex != null) ex.close();
                if (exists) continue;
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, disp);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/Aperture");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri dest = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (dest == null) throw new Exception("insert failed");
                OutputStream out = getContentResolver().openOutputStream(dest);
                if (out == null) throw new Exception("open failed");
                out.write(bytes);
                out.close();
                v.clear();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(dest, v, null, null);
                return;
            }
            throw new Exception("no free name");
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "Aperture");
            dir.mkdirs();
            File f = new File(dir, base + ".jpg");
            int n = 1;
            while (f.exists()) f = new File(dir, base + "-" + (n++) + ".jpg");
            FileOutputStream out = new FileOutputStream(f);
            out.write(bytes);
            out.close();
            android.media.MediaScannerConnection.scanFile(this,
                    new String[]{f.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
        }
    }


    private java.net.ServerSocket mediaSocket;
    private volatile int mediaPort = 0;
    private String mediaBase() { return mediaPort > 0 ? "http://127.0.0.1:" + mediaPort : "https://aperture.local"; }
    private void startMediaServer() {
        try {
            java.net.ServerSocket tmp = null;
            for (int p = 8765; p < 8785; p++) {
                try { tmp = new java.net.ServerSocket(p, 8, java.net.InetAddress.getByName("127.0.0.1")); break; }
                catch (Exception ignored) {}
            }
            if (tmp == null) return;
            final java.net.ServerSocket ss = tmp;
            mediaSocket = ss; mediaPort = ss.getLocalPort();
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        final java.net.Socket cl = ss.accept();
                        new Thread(() -> serveMediaClient(cl)).start();
                    } catch (Exception e) { return; }
                }
            });
            t.setDaemon(true); t.start();
        } catch (Exception ignored) {}
    }
    private Uri mediaUriForKey(String key) {
        try { Uri u = resolveUri(key); if (u != null) return u; } catch (Exception ignored) {}
        try {
            if (key.startsWith("image_"))
                return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.parseLong(key.substring(6)));
            if (key.startsWith("video_"))
                return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Long.parseLong(key.substring(6)));
        } catch (Exception ignored) {}
        return null;
    }

    private void serveMediaClient(java.net.Socket cl) {
        try {
            cl.setSoTimeout(20000);
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(cl.getInputStream()));
            String line = in.readLine(); if (line == null) { cl.close(); return; }
            String[] parts = line.split(" ");
            String method = parts[0]; String path = parts.length > 1 ? parts[1] : "/";
            String range = null; String l;
            while ((l = in.readLine()) != null && !l.isEmpty())
                if (l.toLowerCase().startsWith("range:")) range = l.substring(6).trim();
            java.io.OutputStream out = cl.getOutputStream();
            String key = path.startsWith("/media/") ? path.substring(7) : null;
            if (key == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes()); out.flush(); cl.close(); return; }
            Uri uri = mediaUriForKey(key);
            if (uri == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes()); out.flush(); cl.close(); return; }
            String mime = getContentResolver().getType(uri); if (mime == null) mime = "application/octet-stream";
            long total = sizeOf(uri); if (total < 0) total = 0;
            long start = 0, end = total > 0 ? total - 1 : 0; boolean partial = false;
            if (range != null && range.startsWith("bytes=") && total > 0) {
                try {
                    String spec = range.substring(6); int dash = spec.indexOf('-');
                    String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
                    if (!a.isEmpty()) start = Long.parseLong(a);
                    if (!b.isEmpty()) end = Long.parseLong(b);
                    if (start < 0) start = 0; if (end >= total) end = total - 1;
                    if (start > end || start >= total) { start = 0; end = total - 1; }
                    partial = true;
                } catch (Exception ignored) {}
            }
            long len = total > 0 ? end - start + 1 : 0;
            StringBuilder h = new StringBuilder();
            h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: ").append(mime).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Cache-Control: private, max-age=3600\r\n");
            if (total > 0) h.append("Content-Length: ").append(len).append("\r\n");
            if (partial) h.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            out.write(h.toString().getBytes());
            if (!method.equalsIgnoreCase("HEAD")) {
                InputStream body = getContentResolver().openInputStream(uri);
                if (body != null) {
                    long sk = start; byte[] buf = new byte[65536];
                    while (sk > 0) { long s = body.skip(sk); if (s <= 0) { if (body.read() < 0) break; sk--; } else sk -= s; }
                    long left = len > 0 ? len : Long.MAX_VALUE;
                    int r;
                    while (left > 0 && (r = body.read(buf, 0, (int) Math.min(buf.length, left))) > 0) { out.write(buf, 0, r); left -= r; }
                    body.close();
                }
            }
            out.flush(); cl.close();
        } catch (Exception e) { try { cl.close(); } catch (Exception ignored) {} }
    }
    private String onlinePlaceName(double lat, double lon) {
        try {
            File cache = new File(getFilesDir(), "placecache.json");
            JSONObject cj = new JSONObject();
            if (cache.exists()) {
                byte[] b = new byte[(int) cache.length()];
                FileInputStream fi = new FileInputStream(cache); fi.read(b); fi.close();
                cj = new JSONObject(new String(b, "UTF-8"));
            }
            String ck = String.format(java.util.Locale.US, "%.3f,%.3f", lat, lon);
            if (cj.has(ck)) return cj.optString(ck, "");
            String url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=" + lat + "&lon=" + lon + "&zoom=10";
            HttpURLConnection c = (HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(3000); c.setReadTimeout(3000);
            c.setRequestProperty("User-Agent", "ApertureGallery/1.5 (offline-first android gallery)");
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[4096]; int r;
            while ((r = is.read(b)) > 0) bo.write(b, 0, r); is.close();
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            JSONObject ad = j.optJSONObject("address");
            String nm = "";
            if (ad != null) {
                String city = ad.optString("city", ad.optString("town", ad.optString("village", ad.optString("county", ""))));
                String country = ad.optString("country", "");
                nm = city.isEmpty() ? country : (country.isEmpty() ? city : city + ", " + country);
            }
            if (nm.isEmpty()) nm = j.optString("name", "");
            cj.put(ck, nm);
            FileOutputStream fo = new FileOutputStream(cache); fo.write(cj.toString().getBytes("UTF-8")); fo.close();
            return nm;
        } catch (Exception e) { return ""; }
    }
    private String sha1Prefix(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { return "aperture"; }
    }

    private android.database.sqlite.SQLiteDatabase getTgDb() {
        return openOrCreateDatabase("tg_cloud.db", MODE_PRIVATE, null);
    }

    private void saveTgMapping(String key, int messageId, String fileId, String name, long size) {
        try {
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            d.execSQL("CREATE TABLE IF NOT EXISTS tg_map(key TEXT PRIMARY KEY, msg_id INTEGER, file_id TEXT, name TEXT, size INTEGER)");
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("key", key); v.put("msg_id", messageId); v.put("file_id", fileId); v.put("name", name); v.put("size", size);
            d.insertWithOnConflict("tg_map", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception ignored) {}
    }

    private String[] loadTgMapping(String key) {
        try {
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            d.execSQL("CREATE TABLE IF NOT EXISTS tg_map(key TEXT PRIMARY KEY, msg_id INTEGER, file_id TEXT, name TEXT, size INTEGER)");
            android.database.Cursor c = d.rawQuery("SELECT msg_id, file_id, name FROM tg_map WHERE key=?", new String[]{key});
            if (c.moveToFirst()) { String[] r = {String.valueOf(c.getInt(0)), c.getString(1), c.getString(2)}; c.close(); return r; }
            c.close();
        } catch (Exception ignored) {}
        return null;
    }

    private void deleteTgMapping(String key) {
        try { android.database.sqlite.SQLiteDatabase d = getTgDb(); d.delete("tg_map", "key=?", new String[]{key}); } catch (Exception ignored) {}
    }

    private String getAllTgMappings() {
        org.json.JSONArray arr = new org.json.JSONArray();
        try {
            ensureTgSchema();
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            android.database.Cursor c = d.rawQuery("SELECT key,name,size,mime,kind,ts FROM tg_map ORDER BY ts DESC", null);
            while (c.moveToNext()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("key", c.getString(0)); o.put("name", c.getString(1)); o.put("size", c.getLong(2));
                o.put("mime", c.isNull(3) ? "" : c.getString(3));
                o.put("kind", c.isNull(4) ? "" : c.getString(4));
                o.put("ts", c.getLong(5));
                arr.put(o);
            }
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    private String tgApi(String method, String query, byte[] body, String contentType) throws Exception {
        String url = "https://api.telegram.org/bot" + com.aperture.gallery.BuildConfig.TELEGRAM_BOT_TOKEN + "/" + method;
        if (query != null && !query.isEmpty()) url += "?" + query;
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(30000); c.setReadTimeout(120000);
        c.setRequestMethod(body == null ? "GET" : "POST");
        if (contentType != null) c.setRequestProperty("Content-Type", contentType);
        if (body != null) { c.setDoOutput(true); c.setFixedLengthStreamingMode(body.length); c.getOutputStream().write(body); }
        int code = c.getResponseCode();
        java.io.InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        if (is != null) { byte[] b = new byte[8192]; int r; while ((r = is.read(b)) > 0) bo.write(b, 0, r); is.close(); }
        return bo.toString("UTF-8");
    }

    private String tgGetFile(String fileId) throws Exception {
        String resp = tgApi("getFile", "file_id=" + java.net.URLEncoder.encode(fileId, "UTF-8"), null, null);
        org.json.JSONObject j = new org.json.JSONObject(resp);
        if (!j.optBoolean("ok")) throw new Exception(j.optString("description", "getFile failed"));
        return j.getJSONObject("result").getString("file_path");
    }

    private byte[] tgDownloadFile(String filePath) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("https://api.telegram.org/file/bot" + com.aperture.gallery.BuildConfig.TELEGRAM_BOT_TOKEN + "/" + filePath).openConnection();
        c.setConnectTimeout(30000); c.setReadTimeout(120000);
        java.io.InputStream is = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[65536]; int r; while ((r = is.read(b)) > 0) bo.write(b, 0, r);
        is.close(); return bo.toByteArray();
    }

    private static String tgEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) { char ch = s.charAt(i); if (ch == '"' || ch == '\\') sb.append('\\'); sb.append(ch); }
        return sb.toString();
    }

    private void ensureTgSchema() {
        try {
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            d.execSQL("CREATE TABLE IF NOT EXISTS tg_map(key TEXT PRIMARY KEY, msg_id INTEGER, file_id TEXT, name TEXT, size INTEGER)");
            d.execSQL("CREATE TABLE IF NOT EXISTS tg_meta(k TEXT PRIMARY KEY, v TEXT)");
            String[] cols = {"mime TEXT","kind TEXT","ts INTEGER","uniq TEXT","src TEXT","thumb TEXT"};
            for (String c : cols) { try { d.execSQL("ALTER TABLE tg_map ADD COLUMN " + c); } catch (Exception ignored) {} }
        } catch (Exception ignored) {}
    }
    private static String kindOf(String mime) {
        if (mime == null) return "file";
        if (mime.startsWith("video")) return "video";
        if (mime.startsWith("image")) return "image";
        if (mime.startsWith("audio")) return "audio";
        return "file";
    }
    private void saveTgMappingFull(String key, long msgId, String fileId, String name, long size, String mime, String kind, long ts, String src, String thumb) {
        try {
            ensureTgSchema();
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("key", key); v.put("msg_id", msgId); v.put("file_id", fileId); v.put("name", name); v.put("size", size);
            v.put("mime", mime); v.put("kind", kind); v.put("ts", ts); v.put("src", src); v.put("thumb", thumb);
            d.insertWithOnConflict("tg_map", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception ignored) {}
    }
    private org.json.JSONObject loadTgRow(String key) {
        try {
            ensureTgSchema();
            android.database.sqlite.SQLiteDatabase d = getTgDb();
            android.database.Cursor c = d.rawQuery("SELECT msg_id,file_id,name,size,mime,kind,ts,thumb FROM tg_map WHERE key=?", new String[]{key});
            if (c.moveToFirst()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("msg", c.getLong(0)); o.put("file", c.getString(1)); o.put("name", c.getString(2));
                o.put("size", c.getLong(3)); o.put("mime", c.isNull(4) ? "application/octet-stream" : c.getString(4));
                o.put("kind", c.isNull(5) ? "file" : c.getString(5)); o.put("ts", c.getLong(6));
                o.put("thumb", c.isNull(7) ? "" : c.getString(7));
                c.close(); return o;
            }
            c.close();
        } catch (Exception ignored) {}
        return null;
    }
    private File tgCacheDir(String sub) { File f = new File(getCacheDir(), sub); f.mkdirs(); return f; }
    private File tgFetch(String fileId, File dest) throws Exception {
        String path = tgGetFile(fileId);
        byte[] data = tgDownloadFile(path);
        java.io.FileOutputStream out = new java.io.FileOutputStream(dest);
        out.write(data); out.close();
        return dest;
    }
    private WebResourceResponse tgThumbResponse(String key) {
        try {
            org.json.JSONObject row = loadTgRow(key);
            if (row == null) return notFound();
            File f = new File(tgCacheDir("tgthumb"), key + ".jpg");
            if (!f.exists() || f.length() == 0) {
                String tid = row.optString("thumb", "");
                String kind = row.optString("kind", "file");
                String fid = (tid != null && !tid.isEmpty()) ? tid : row.optString("file", "");
                if (kind.equals("image") || (tid != null && !tid.isEmpty())) tgFetch(fid, f); else return notFound();
            }
            Map<String,String> h = new HashMap<>(); h.put("Cache-Control","private, max-age=86400");
            return new WebResourceResponse("image/jpeg", null, 200, "OK", h, new FileInputStream(f));
        } catch (Exception e) { return notFound(); }
    }
    private WebResourceResponse tgMediaResponse(String key, WebResourceRequest req) {
        try {
            org.json.JSONObject row = loadTgRow(key);
            if (row == null) return notFound();
            String name = row.optString("name", "file");
            File f = new File(tgCacheDir("tgmedia"), key + "_" + name.replaceAll("[^A-Za-z0-9._-]", "_"));
            if (!f.exists() || f.length() == 0) tgFetch(row.optString("file", ""), f);
            String mime = row.optString("mime", "application/octet-stream");
            final long len = f.length();
            String range = null;
            try { if (req != null && req.getRequestHeaders() != null) range = req.getRequestHeaders().get("Range"); } catch (Exception ignored) {}
            Map<String,String> h = new HashMap<>();
            h.put("Accept-Ranges", "bytes"); h.put("Cache-Control", "private, max-age=86400");
            if (range != null && range.startsWith("bytes=")) {
                String[] parts = range.substring(6).split("-");
                long start = 0, end = len - 1;
                try { if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]); } catch (Exception ignored) {}
                try { if (parts.length > 1 && !parts[1].isEmpty()) end = Long.parseLong(parts[1]); } catch (Exception ignored) {}
                if (start > end || start >= len) { start = 0; end = len - 1; }
                final long count = end - start + 1;
                final java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
                raf.seek(start);
                InputStream limited = new InputStream() {
                    long remaining = count;
                    public int read() throws java.io.IOException { if (remaining <= 0) return -1; int b = raf.read(); if (b >= 0) remaining--; return b; }
                    public int read(byte[] b, int off, int l) throws java.io.IOException { if (remaining <= 0) return -1; int n = raf.read(b, off, (int) Math.min(l, remaining)); if (n > 0) remaining -= n; return n; }
                    public void close() throws java.io.IOException { raf.close(); }
                };
                h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
                h.put("Content-Length", String.valueOf(count));
                return new WebResourceResponse(mime, null, 206, "Partial Content", h, limited);
            }
            h.put("Content-Length", String.valueOf(len));
            return new WebResourceResponse(mime, null, 200, "OK", h, new FileInputStream(f));
        } catch (Exception e) { return notFound(); }
    }

    private long tgSendDoc(String fileName, byte[] data, String mime) throws Exception {
        String boundary = "----ApertureIdx" + System.currentTimeMillis();
        java.io.ByteArrayOutputStream mp = new java.io.ByteArrayOutputStream();
        String p1 = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID + "\r\n";
        mp.write(p1.getBytes("UTF-8"));
        String p2 = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"" + fileName + "\"\r\nContent-Type: " + mime + "\r\n\r\n";
        mp.write(p2.getBytes("UTF-8"));
        mp.write(data);
        mp.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
        String resp = tgApi("sendDocument", "", mp.toByteArray(), "multipart/form-data; boundary=" + boundary);
        org.json.JSONObject j = new org.json.JSONObject(resp);
        if (!j.optBoolean("ok")) throw new Exception(j.optString("description", "sendDocument failed"));
        return j.getJSONObject("result").getLong("message_id");
    }
    private void tgWriteIndex(org.json.JSONArray arr, long oldPinId) throws Exception {
        long mid = tgSendDoc("aperture_index.json", arr.toString().getBytes("UTF-8"), "application/json");
        tgApi("pinChatMessage", "chat_id=" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID + "&message_id=" + mid + "&disable_notification=true", null, null);
        if (oldPinId > 0) { try { tgApi("deleteMessage", "chat_id=" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID + "&message_id=" + oldPinId, null, null); } catch (Exception ignored) {} }
    }

    private class TelegramBridge {
        @android.webkit.JavascriptInterface
        public String tgHasKeys() {
            return String.valueOf(!com.aperture.gallery.BuildConfig.TELEGRAM_BOT_TOKEN.isEmpty() && !com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID.isEmpty());
        }
        @android.webkit.JavascriptInterface
        public String tgList() { return getAllTgMappings(); }
        @android.webkit.JavascriptInterface
        public String tgUpload(String key, String name, String mime, long size) {
            try {
                Uri uri = resolveUri(key);
                if (uri == null) return "{\"ok\":false,\"error\":\"no media\"}";
                long fileSize = size;
                if (fileSize <= 0) {
                    android.database.Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
                    if (c != null) { if (c.moveToFirst()) fileSize = c.getLong(0); c.close(); }
                }
                if (fileSize <= 0) return "{\"ok\":false,\"error\":\"unknown size\"}";
                if (fileSize > 50L * 1024 * 1024) return "{\"ok\":false,\"error\":\"Telegram limits bot uploads to 50 MB\"}";
                String boundary = "----Aperture" + System.currentTimeMillis();
                String part1 = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID + "\r\n";
                String part2 = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"" + tgEscape(name) + "\"\r\nContent-Type: " + (mime == null ? "application/octet-stream" : mime) + "\r\n\r\n";
                String part3 = "\r\n--" + boundary + "--\r\n";
                byte[] pre = (part1 + part2).getBytes("UTF-8");
                byte[] post = part3.getBytes("UTF-8");
                long total = pre.length + fileSize + post.length;
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("https://api.telegram.org/bot" + com.aperture.gallery.BuildConfig.TELEGRAM_BOT_TOKEN + "/sendDocument").openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(30000); c.setReadTimeout(300000);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(total);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                java.io.OutputStream out = c.getOutputStream();
                out.write(pre);
                java.io.InputStream in = getContentResolver().openInputStream(uri);
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.write(post); out.flush(); out.close();
                int code = c.getResponseCode();
                java.io.InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                if (is != null) { byte[] b = new byte[8192]; int r; while ((r = is.read(b)) > 0) bo.write(b, 0, r); is.close(); }
                org.json.JSONObject j = new org.json.JSONObject(bo.toString("UTF-8"));
                if (!j.optBoolean("ok")) return "{\"ok\":false,\"error\":\"" + tgEscape(j.optString("description", "upload failed")) + "\"}";
                org.json.JSONObject msg = j.getJSONObject("result");
                int messageId = msg.getInt("message_id");
                org.json.JSONObject doc = msg.optJSONObject("document");
                String fileId = doc != null ? doc.getString("file_id") : "";
                saveTgMappingFull(key, messageId, fileId, name, fileSize, mime, kindOf(mime), System.currentTimeMillis() / 1000, "app", null);
                return "{\"ok\":true,\"status\":200,\"messageId\":" + messageId + "}";
            } catch (Exception e) { return "{\"ok\":false,\"error\":\"" + tgEscape(String.valueOf(e.getMessage())) + "\"}"; }
        }
        @android.webkit.JavascriptInterface
        public String tgDownload(String key) {
            try {
                org.json.JSONObject row = loadTgRow(key);
                if (row == null) return "{\"ok\":false,\"error\":\"not found\"}";
                String filePath = tgGetFile(row.optString("file"));
                byte[] data = tgDownloadFile(filePath);
                String name = row.optString("name", "file");
                String mime = row.optString("mime", "application/octet-stream");
                String kind = row.optString("kind", "file");
                if (kind.equals("file")) kind = kindOf(mime);
                if (Build.VERSION.SDK_INT < 29 && !kind.equals("image") && !kind.equals("video")) {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Aperture");
                    dir.mkdirs();
                    File outF = new File(dir, name);
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(outF);
                    fo.write(data); fo.close();
                    sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(outF)));
                    return "{\"ok\":true}";
                }
                Uri coll; String rel;
                if (kind.equals("video")) { coll = MediaStore.Video.Media.EXTERNAL_CONTENT_URI; rel = Environment.DIRECTORY_MOVIES + "/Aperture"; }
                else if (kind.equals("image")) { coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI; rel = Environment.DIRECTORY_PICTURES + "/Aperture"; }
                else { coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI; rel = Environment.DIRECTORY_DOWNLOADS + "/Aperture"; }
                android.content.ContentValues v = new android.content.ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                if (Build.VERSION.SDK_INT >= 29) { v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel); v.put(MediaStore.MediaColumns.IS_PENDING, 1); }
                Uri dest = getContentResolver().insert(coll, v);
                if (dest == null) return "{\"ok\":false,\"error\":\"insert failed\"}";
                java.io.OutputStream out = getContentResolver().openOutputStream(dest);
                out.write(data); out.close();
                if (Build.VERSION.SDK_INT >= 29) { v.clear(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); getContentResolver().update(dest, v, null, null); }
                return "{\"ok\":true}";
            } catch (Exception e) { return "{\"ok\":false,\"error\":\"" + tgEscape(String.valueOf(e.getMessage())) + "\"}"; }
        }
        @android.webkit.JavascriptInterface
        public String tgDelete(String key) {
            try {
                String[] map = loadTgMapping(key);
                if (map == null) return "{\"ok\":false}";
                String resp = tgApi("deleteMessage", "chat_id=" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID + "&message_id=" + map[0], null, null);
                org.json.JSONObject j = new org.json.JSONObject(resp);
                deleteTgMapping(key);
                return "{\"ok\":" + j.optBoolean("ok") + "}";
            } catch (Exception e) { return "{\"ok\":false}"; }
        }
        @android.webkit.JavascriptInterface
        public String tgGetAll() {
            try { return getAllTgMappings(); } catch (Exception e) { return "[]"; }
        }
        @android.webkit.JavascriptInterface
        public String tgSync() {
            try {
                ensureTgSchema();
                android.database.sqlite.SQLiteDatabase d = getTgDb();
                long pinId = 0; org.json.JSONArray remote = null;
                try {
                    String cr = tgApi("getChat", "chat_id=" + com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID, null, null);
                    org.json.JSONObject cj = new org.json.JSONObject(cr);
                    if (cj.optBoolean("ok")) {
                        org.json.JSONObject pin = cj.getJSONObject("result").optJSONObject("pinned_message");
                        if (pin != null) {
                            pinId = pin.optLong("message_id");
                            org.json.JSONObject doc = pin.optJSONObject("document");
                            if (doc != null && "aperture_index.json".equals(doc.optString("file_name"))) {
                                String fp = tgGetFile(doc.optString("file_id"));
                                byte[] bd = tgDownloadFile(fp);
                                remote = new org.json.JSONArray(new String(bd, "UTF-8"));
                            }
                        }
                    }
                } catch (Exception ignored) {}
                int added = 0;
                if (remote != null) {
                    for (int i = 0; i < remote.length(); i++) {
                        org.json.JSONObject e = remote.getJSONObject(i);
                        String key = e.optString("key"); if (key.isEmpty()) continue;
                        saveTgMappingFull(key, e.optLong("msg"), e.optString("file"), e.optString("name"), e.optLong("size"), e.optString("mime"), e.optString("kind"), e.optLong("ts"), e.optString("src", "channel"), e.optString("thumb", ""));
                        added++;
                    }
                }
                try {
                    String resp = tgApi("getUpdates", "timeout=0&limit=100", null, null);
                    org.json.JSONObject j = new org.json.JSONObject(resp);
                    if (j.optBoolean("ok")) {
                        org.json.JSONArray arr = j.optJSONArray("result");
                        if (arr != null) for (int i = 0; i < arr.length(); i++) {
                            org.json.JSONObject up = arr.getJSONObject(i);
                            org.json.JSONObject msg = up.optJSONObject("channel_post");
                            if (msg == null) msg = up.optJSONObject("message");
                            if (msg == null) continue;
                            org.json.JSONObject chat = msg.optJSONObject("chat");
                            if (chat == null) continue;
                            if (!String.valueOf(chat.optLong("id")).equals(com.aperture.gallery.BuildConfig.TELEGRAM_CHANNEL_ID)) continue;
                            long msgId = msg.optLong("message_id"); long date = msg.optLong("date");
                            String fileId = null, name = null, mime = null, thumb = null; long size = 0;
                            org.json.JSONObject doc = msg.optJSONObject("document");
                            org.json.JSONObject vid = msg.optJSONObject("video");
                            org.json.JSONArray ph = msg.optJSONArray("photo");
                            org.json.JSONObject aud = msg.optJSONObject("audio");
                            if (doc != null) { fileId = doc.optString("file_id"); name = doc.optString("file_name", "file"); mime = doc.optString("mime_type", "application/octet-stream"); size = doc.optLong("file_size"); org.json.JSONObject th = doc.optJSONObject("thumbnail"); if (th != null) thumb = th.optString("file_id"); }
                            else if (vid != null) { fileId = vid.optString("file_id"); name = vid.optString("file_name", "video.mp4"); mime = vid.optString("mime_type", "video/mp4"); size = vid.optLong("file_size"); org.json.JSONObject th = vid.optJSONObject("thumbnail"); if (th != null) thumb = th.optString("file_id"); }
                            else if (ph != null && ph.length() > 0) { org.json.JSONObject big = ph.getJSONObject(ph.length() - 1); fileId = big.optString("file_id"); name = "photo_" + msgId + ".jpg"; mime = "image/jpeg"; size = big.optLong("file_size"); thumb = ph.getJSONObject(Math.min(1, ph.length() - 1)).optString("file_id"); }
                            else if (aud != null) { fileId = aud.optString("file_id"); name = aud.optString("file_name", "audio.mp3"); mime = aud.optString("mime_type", "audio/mpeg"); size = aud.optLong("file_size"); }
                            else continue;
                            if (fileId == null || fileId.isEmpty()) continue;
                            if ("aperture_index.json".equals(name)) continue;
                            saveTgMappingFull("tg_" + msgId, msgId, fileId, name, size, mime, kindOf(mime), date, "channel", thumb);
                            added++;
                        }
                    }
                } catch (Exception ignored) {}
                org.json.JSONArray local = new org.json.JSONArray();
                android.database.Cursor c = d.rawQuery("SELECT key,msg_id,file_id,name,size,mime,kind,ts,src,thumb FROM tg_map ORDER BY ts DESC, key", null);
                while (c.moveToNext()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("key", c.getString(0)); o.put("msg", c.getLong(1)); o.put("file", c.getString(2)); o.put("name", c.getString(3)); o.put("size", c.getLong(4));
                    o.put("mime", c.isNull(5) ? "" : c.getString(5)); o.put("kind", c.isNull(6) ? "" : c.getString(6)); o.put("ts", c.getLong(7));
                    o.put("src", c.isNull(8) ? "channel" : c.getString(8)); o.put("thumb", c.isNull(9) ? "" : c.getString(9));
                    local.put(o);
                }
                c.close();
                boolean same = remote != null && remote.toString().equals(local.toString());
                if (!same && local.length() > 0) { try { tgWriteIndex(local, pinId); } catch (Exception ignored) {} }
                return "{\"ok\":true,\"added\":" + added + "}";
            } catch (Exception e) { return "{\"ok\":false,\"error\":\"" + tgEscape(String.valueOf(e.getMessage())) + "\"}"; }
        }
    }

    private class MediaBridge {

        @JavascriptInterface
        public String getMedia() {
            try {
                return scanMedia();
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public boolean hasPermission() {
            return canReadImages() || canReadVideos();
        }

        @JavascriptInterface
        public void requestPermission() {
            runOnUiThread(() -> requestMediaPermissions());
        }

        @JavascriptInterface
        public boolean isPartialAccess() {
            return isPartial();
        }

        @JavascriptInterface
        public String getExif(String key) {
            try {
                return readExif(key);
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void saveCopy(String key) {
            saveLocalCopy(key);
        }

        @JavascriptInterface
        public String getPlaces() {
            try { return placesJson(); } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void scanPlaces() {
            startPlacesScan();
        }

        @JavascriptInterface
        public String placeName(double lat, double lon) {
            try {
                String nm = nearestPlaceName(lat, lon);
                if (nm != null && !nm.isEmpty()) return nm;
            } catch (Exception ignored) {}
            try { return onlinePlaceName(lat, lon); } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public void startFaceScan() { faceEngine.startScan(); }

        @JavascriptInterface
        public void stopFaceScan() { faceEngine.stopScan(); }

        @JavascriptInterface
        public String faceScanStatus() { return faceEngine.status(); }

        @JavascriptInterface
        public String getPeople() { return faceEngine.getPeople(); }

        @JavascriptInterface
        public String getPersonMedia(int personId) { return faceEngine.getPersonMedia(personId); }

        @JavascriptInterface
        public void renamePerson(int id, String label) { faceEngine.renamePerson(id, label); }

        @JavascriptInterface
        public String getPersonFaces(int personId) { return faceEngine.getPersonFaces(personId); }

        @JavascriptInterface
        public void mergePeople(int src, int dst) { faceEngine.mergePeople(src, dst); }

        @JavascriptInterface
        public void splitFace(int faceId) { faceEngine.splitFace(faceId); }

        @JavascriptInterface
        public void reassignFace(int faceId, int personId) { faceEngine.reassignFace(faceId, personId); }

        @JavascriptInterface
        public void openInPlayer(String key) {
            final Uri u = resolveUri(key);
            if (u == null) { toast("Media unavailable"); return; }
            final String type = getContentResolver().getType(u);
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(u, type == null ? "*/*" : type);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(i);
                } catch (Exception e) { toast("No player available"); }
            });
        }


        @JavascriptInterface
        public String mediaBase() { return MainActivity.this.mediaBase(); }

        @JavascriptInterface
        public String apUploadNow(String key, String name, String mime, long size) {
            return iaUploadLocal(key, name, mime, size);
        }

        @JavascriptInterface
        public String iaUploadLocal(String key, String name, String mime, long size) {
            int status = 0; String err = "";
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    Uri uri = resolveUri(key);
                    if (uri == null) return "{\"ok\":false,\"error\":\"no media\"}";
                    long total = size > 0 ? size : sizeOf(uri);
                    String item = iaItemId(BuildConfig.IA_ACCESS);
                    String enc = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20");
                    java.net.URL u = new java.net.URL("https://s3.us.archive.org/" + item + "/" + enc);
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(30000); c.setReadTimeout(120000);
                    c.setDoOutput(true); c.setFixedLengthStreamingMode(total > 0 ? total : 0);
                    c.setRequestMethod("PUT");
                    c.setRequestProperty("Authorization", "LOW " + BuildConfig.IA_ACCESS + ":" + BuildConfig.IA_SECRET);
                    c.setRequestProperty("Content-Type", mime == null ? "application/octet-stream" : mime);
                    c.setRequestProperty("x-archive-queue-derive", "0");
                    c.setRequestProperty("x-archive-size-hint", String.valueOf(total > 0 ? total : 0));
                    c.setRequestProperty("x-archive-auto-make-bucket", "1");
                    OutputStream os = c.getOutputStream();
                    InputStream is = getContentResolver().openInputStream(uri);
                    byte[] buf = new byte[1 << 16]; int r;
                    while (is != null && (r = is.read(buf)) > 0) os.write(buf, 0, r);
                    if (is != null) is.close();
                    os.flush(); os.close();
                    status = c.getResponseCode();
                    if (status == 200 || status == 201) return "{\"ok\":true,\"status\":" + status + "}";
                    err = "HTTP " + status;
                    if (status != 429 && status < 500) break;
                } catch (Exception e) { err = String.valueOf(e.getMessage()); }
                try { Thread.sleep(1000L * (1 << attempt)); } catch (Exception ignored) {}
            }
            return "{\"ok\":false,\"status\":" + status + ",\"error\":\"" + err.replace("\"", "'") + "\"}";
        }

        @JavascriptInterface
        public double getPersonThreshold(int id) { return faceEngine.getPersonThreshold(id); }

        @JavascriptInterface
        public void setPersonThreshold(int id, double t) { faceEngine.setPersonThreshold(id, t); }

        @JavascriptInterface
        public void saveEditedPhoto(String base64, String name) {
            final String data = base64 == null ? "" : base64;
            final String nm = (name == null || name.trim().isEmpty()) ? "Aperture-edit.jpg" : name.trim();
            new Thread(() -> {
                try {
                    int comma = data.indexOf(',');
                    byte[] bytes = android.util.Base64.decode(
                            comma >= 0 ? data.substring(comma + 1) : data,
                            android.util.Base64.DEFAULT);
                    saveEditedBytes(bytes, nm);
                    toast("Saved " + nm);
                } catch (Exception e) { toast("Could not save edit"); }
            }).start();
        }

        @JavascriptInterface
        public void setImmersive(final boolean on) {
            runOnUiThread(() -> {
                View decor = getWindow().getDecorView();
                if (on) {
                    decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
                } else {
                    decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
                }
            });
        }

        @JavascriptInterface
        public void shareMedia(String keysJson) {
            try {
                JSONArray arr = new JSONArray(keysJson);
                final ArrayList<Uri> uris = new ArrayList<>();
                String common = null;
                boolean mixed = false;
                for (int i = 0; i < arr.length(); i++) {
                    Uri u = resolveUri(arr.getString(i));
                    if (u == null) continue;
                    uris.add(u);
                    String t = getContentResolver().getType(u);
                    if (t == null) t = "*/*";
                    String base = t.contains("/") ? t.substring(0, t.indexOf('/')) : "*";
                    if (common == null) common = base;
                    else if (!common.equals(base)) mixed = true;
                }
                if (uris.isEmpty()) { toast("Nothing to share"); return; }
                final String type = mixed ? "*/*" : (common == null ? "*/*" : common + "/*");
                runOnUiThread(() -> {
                    Intent intent = new Intent(uris.size() > 1
                            ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
                    intent.setType(type);
                    if (uris.size() > 1) {
                        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                    } else {
                        intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                    }
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(intent, "Share via"));
                });
            } catch (Exception e) {
                toast("Could not share");
            }
        }

        @JavascriptInterface
        public boolean iaHasKeys() {
            return !BuildConfig.IA_ACCESS.isEmpty() && !BuildConfig.IA_SECRET.isEmpty();
        }

        @JavascriptInterface
        public void iaRefresh() { iaRefreshList(); }

        @JavascriptInterface
        public String iaList() { return iaListJson; }

        @JavascriptInterface
        public String iaListState() { return iaListStateStr; }

        @JavascriptInterface
        public void iaUpload(String key, String name, String access, String secret) {
            String a = (access == null || access.isEmpty()) ? BuildConfig.IA_ACCESS : access;
            String s = (secret == null || secret.isEmpty()) ? BuildConfig.IA_SECRET : secret;
            iaUploadDo(key, name, a, s);
        }

        @JavascriptInterface
        public String iaUploadStatus() { return iaUpJson; }

        @JavascriptInterface
        public void iaDelete(String id, String path, String access, String secret) {
            final String a = (access == null || access.isEmpty()) ? BuildConfig.IA_ACCESS : access;
            final String s = (secret == null || secret.isEmpty()) ? BuildConfig.IA_SECRET : secret;
            new Thread(() -> {
                try {
                    HttpURLConnection c = iaConn("DELETE", "https://s3.us.archive.org/" + id + "/" + path,
                            "LOW " + a + ":" + s, null);
                    c.getResponseCode();
                } catch (Exception ignored) {}
            }).start();
        }

        @JavascriptInterface
        public void iaDownload(String id, String path, String name) {
            DownloadManager.Request r = new DownloadManager.Request(
                    Uri.parse("https://archive.org/download/" + id + "/" + path));
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(r);
            toast("Download started");
        }

        @JavascriptInterface
        public void iaForget(String iaId, String path) { iaForgetDo(iaId, path); }

        @JavascriptInterface
        public void iaDownloadToGallery(String id, String path, String name, String kind) {
            String low = name == null ? "" : name.toLowerCase();
            String mime = low.endsWith(".png") ? "image/png"
                    : low.endsWith(".webp") ? "image/webp"
                    : low.endsWith(".gif") ? "image/gif"
                    : low.endsWith(".mp4") ? "video/mp4"
                    : low.endsWith(".mov") ? "video/quicktime"
                    : low.endsWith(".mkv") ? "video/x-matroska"
                    : low.endsWith(".webm") ? "video/webm"
                    : "image/jpeg";
            iaDownloadGallery("https://archive.org/download/" + id + "/" + String.valueOf(path).replace(" ", "%20"), name, mime);
        }

        @JavascriptInterface
        public String iaDownloadStatus() { return iaDlJson; }

        @JavascriptInterface
        public void faceRescan() { faceEngine.clearAll(); faceEngine.startScan(); }

        @JavascriptInterface
        public String getPersonMediaAlone(int personId) { return faceEngine.getPersonMediaAlone(personId); }

        @JavascriptInterface
        public String getPeopleMediaExact(String csv) { return faceEngine.getPeopleMediaExact(csv); }

        @JavascriptInterface
        public void refresh() {
            cachedMedia = null;
            cachedTrashed = null;
            notifyGallery();
        }

        @JavascriptInterface
        public String getTrashedMedia() {
            try {
                return scanTrashed();
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void trashMedia(String keysJson, boolean trash) {
            try {
                JSONArray arr = new JSONArray(keysJson);
                final List<Uri> uris = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    Uri u = resolveUri(arr.getString(i));
                    if (u != null) uris.add(u);
                }
                runOnUiThread(() -> requestTrash(uris, trash));
            } catch (Exception e) {
                toast("Could not update trash");
            }
        }

        @JavascriptInterface
        public void deleteMedia(String keysJson) {
            try {
                JSONArray arr = new JSONArray(keysJson);
                final List<Uri> uris = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    Uri u = resolveUri(arr.getString(i));
                    if (u != null) uris.add(u);
                }
                runOnUiThread(() -> requestDelete(uris));
            } catch (Exception e) {
                toast("Could not delete");
            }
        }
    }

    private void hideCustomView() {
        if (customView == null) return;
        FrameLayout decor = (FrameLayout) getWindow().getDecorView();
        decor.removeView(customView);
        customView = null;
        webView.setVisibility(View.VISIBLE);
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (customViewCallback != null) {
            customViewCallback.onCustomViewHidden();
            customViewCallback = null;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(false);
        settings.setLoadWithOverviewMode(true);
        settings.setRenderPriority(WebSettings.RenderPriority.HIGH);

        startMediaServer();
        webView.addJavascriptInterface(new MediaBridge(), "ApertureMedia");
        webView.addJavascriptInterface(new TelegramBridge(), "ApertureTG");
        faceEngine = new FaceEngine(this, () -> notifyPeople());

        webView.setWebViewClient(new WebViewClient() {

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("aperture.local".equals(url.getHost())) {
                    String path = url.getPath();
                    if (path != null && path.startsWith("/tgthumb/")) return tgThumbResponse(path.substring(9));
                    if (path != null && path.startsWith("/tgmedia/")) return tgMediaResponse(path.substring(9), request);
                    if (path != null && path.startsWith("/thumb/")) {
                        return mediaResponse(path.substring(7), true);
                    }
                    if (path != null && path.startsWith("/media/")) {
                        pendingRange = request.getRequestHeaders().get("Range");
                        return mediaResponse(path.substring(7), false);
                    }
                    if (path != null && path.startsWith("/face/")) {
                        try {
                            int fid = Integer.parseInt(path.substring(6));
                            File f = faceEngine.faceFile(fid);
                            if (f.exists()) {
                                return new WebResourceResponse("image/jpeg", null,
                                        200, "OK", new HashMap<>(),
                                        new FileInputStream(f));
                            }
                        } catch (Exception ignored) {
                        }
                        return notFound();
                    }
                    return shellResponse(path);
                }
                return super.shouldInterceptRequest(view, request);
            }

            @SuppressWarnings("deprecation")
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, String url) {
                Uri parsed = Uri.parse(url);
                if ("aperture.local".equals(parsed.getHost())) {
                    String path = parsed.getPath();
                    if (path != null && path.startsWith("/thumb/")) {
                        return mediaResponse(path.substring(7), true);
                    }
                    if (path != null && path.startsWith("/media/")) {
                        pendingRange = null;
                        return mediaResponse(path.substring(7), false);
                    }
                    if (path != null && path.startsWith("/face/")) {
                        try {
                            int fid = Integer.parseInt(path.substring(6));
                            File f = faceEngine.faceFile(fid);
                            if (f.exists()) {
                                return new WebResourceResponse("image/jpeg", null,
                                        200, "OK", new HashMap<>(),
                                        new FileInputStream(f));
                            }
                        } catch (Exception ignored) {
                        }
                        return notFound();
                    }
                    return shellResponse(path);
                }
                return super.shouldInterceptRequest(view, url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view, ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, FILE_REQUEST);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this,
                            "Unable to open file picker", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                webView.setVisibility(View.GONE);
                FrameLayout decor = (FrameLayout) getWindow().getDecorView();
                decor.addView(view, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }

            @Override
            public void onHideCustomView() {
                hideCustomView();
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                                        String contentDisposition, String mimeType,
                                        long contentLength) {
                Uri u = Uri.parse(url);
                if ("aperture.local".equals(u.getHost())) {
                    String p = u.getPath();
                    if (p != null && p.startsWith("/media/")) {
                        saveLocalCopy(p.substring(7));
                    }
                    return;
                }
                DownloadManager.Request request =
                        new DownloadManager.Request(u);
                request.setMimeType(mimeType);
                request.addRequestHeader("User-Agent", userAgent);
                request.setNotificationVisibility(DownloadManager.Request
                        .VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS,
                        "Aperture_" + System.currentTimeMillis());
                DownloadManager manager = (DownloadManager)
                        getSystemService(Context.DOWNLOAD_SERVICE);
                manager.enqueue(request);
                Toast.makeText(MainActivity.this,
                        "Download started", Toast.LENGTH_SHORT).show();
            }
        });

        mediaObserver = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                mainHandler.removeCallbacks(refreshRunnable);
                mainHandler.postDelayed(refreshRunnable, 600);
            }
        };
        getContentResolver().registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
        getContentResolver().registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);

        if (savedInstanceState == null) {
            webView.loadUrl(HOME_URL);
        } else {
            webView.restoreState(savedInstanceState);
        }

        requestMediaPermissions();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == MEDIA_PERMISSION_REQUEST) {
            permissionDialogShown = false;
            cachedMedia = null;
            notifyGallery();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) notifyGallery();
    }

    @Override
    protected void onActivityResult(
            int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == TRASH_REQUEST) {
            if (resultCode == Activity.RESULT_OK) {
                cachedMedia = null;
                cachedTrashed = null;
                notifyGallery();
            }
            return;
        }
        if (requestCode == FILE_REQUEST && fileCallback != null) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
        }
    }

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            hideCustomView();
            return;
        }
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        webView.evaluateJavascript(
                "(function(){return (window.apertureBack&&window.apertureBack())?true:false;})()",
                value -> {
                    if ("true".equals(value)) return;
                    if (webView.canGoBack()) webView.goBack();
                    else finish();
                });
    }

    @Override
    protected void onDestroy() {
        if (mediaObserver != null) {
            getContentResolver().unregisterContentObserver(mediaObserver);
        }
        mainHandler.removeCallbacks(refreshRunnable);
        placesStop = true;
        if (faceEngine != null) faceEngine.shutdown();
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        if (webView != null) webView.destroy();
        super.onDestroy();
    }
}
