package com.aperture.gallery;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.ContentUris;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Size;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;

    private static final int FILE_REQUEST = 1001;
    private static final int MEDIA_PERMISSION_REQUEST = 2001;

    private final String HOME_URL =
            "https://aperture-szlu.onrender.com";

    private final Map<String, Uri> mediaUris =
            new ConcurrentHashMap<>();

    private boolean permissionDialogShown = false;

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

    private void requestMediaPermissions() {
        if (Build.VERSION.SDK_INT < 23 || permissionDialogShown) return;

        String[] permissions;

        if (Build.VERSION.SDK_INT >= 34) {
            permissions = new String[] {
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO",
                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
            };
        } else if (Build.VERSION.SDK_INT >= 33) {
            permissions = new String[] {
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO"
            };
        } else {
            permissions = new String[] {
                    "android.permission.READ_EXTERNAL_STORAGE"
            };
        }

        boolean missing = false;

        for (String permission : permissions) {
            if (!granted(permission)) {
                missing = true;
                break;
            }
        }

        if (missing) {
            permissionDialogShown = true;
            requestPermissions(permissions, MEDIA_PERMISSION_REQUEST);
        }
    }

    private void notifyGallery() {
        if (webView == null) return;

        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.apertureMediaReady){window.apertureMediaReady();}",
                        null
                );
            }
        });
    }

    private JSONArray scanMedia() {
        JSONArray result = new JSONArray();
        mediaUris.clear();

        if (canReadImages()) {
            scanCollection(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    false,
                    result
            );
        }

        if (canReadVideos()) {
            scanCollection(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    true,
                    result
            );
        }

        return result;
    }

    private void scanCollection(
            Uri collection,
            boolean video,
            JSONArray output
    ) {
        String[] columns;

        if (video) {
            columns = new String[] {
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DATE_TAKEN,
                    MediaStore.Video.Media.MIME_TYPE,
                    MediaStore.Video.Media.DURATION
            };
        } else {
            columns = new String[] {
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.SIZE,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.DATE_TAKEN,
                    MediaStore.Images.Media.MIME_TYPE
            };
        }

        Cursor cursor = null;

        try {
            cursor = getContentResolver().query(
                    collection,
                    columns,
                    null,
                    null,
                    MediaStore.MediaColumns.DATE_ADDED + " DESC"
            );

            if (cursor == null) return;

            int idCol = cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns._ID);
            int nameCol = cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.DISPLAY_NAME);
            int sizeCol = cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.SIZE);
            int addedCol = cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.DATE_ADDED);
            int takenCol = cursor.getColumnIndex(
                    MediaStore.MediaColumns.DATE_TAKEN);
            int mimeCol = cursor.getColumnIndex(
                    MediaStore.MediaColumns.MIME_TYPE);
            int durationCol = video
                    ? cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                    : -1;

            while (cursor.moveToNext()) {
                long id = cursor.getLong(idCol);
                String name = cursor.getString(nameCol);

                if (name == null || name.trim().isEmpty()) {
                    name = video ? "Video" : "Photo";
                }

                long size = cursor.getLong(sizeCol);
                long added = cursor.getLong(addedCol);
                long taken = takenCol >= 0 && !cursor.isNull(takenCol)
                        ? cursor.getLong(takenCol) : 0;

                long timestamp = taken > 0
                        ? taken / 1000
                        : added;

                String mime = mimeCol >= 0 && !cursor.isNull(mimeCol)
                        ? cursor.getString(mimeCol)
                        : (video ? "video/*" : "image/*");

                long duration = durationCol >= 0
                        && !cursor.isNull(durationCol)
                        ? cursor.getLong(durationCol) / 1000
                        : 0;

                Uri contentUri = ContentUris.withAppendedId(
                        collection, id);

                String key = (video ? "video_" : "image_") + id;
                mediaUris.put(key, contentUri);

                JSONObject item = new JSONObject();

                item.put("id", "phone_" + key);
                item.put("name", name);
                item.put("kind", video ? "video" : "image");
                item.put("size", size);
                item.put("taken_at", timestamp);
                item.put("duration", duration);
                item.put("app", "On this phone");
                item.put("local", true);
                item.put("favorite", 0);
                item.put("mime", mime);
                item.put("thumb_url",
                        "https://aperture.local/thumb/" + key);
                item.put("full_url",
                        "https://aperture.local/media/" + key);

                output.put(item);
            }

        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private WebResourceResponse mediaResponse(
            String key,
            boolean thumbnail
    ) {
        Uri uri = mediaUris.get(key);

        if (uri == null) {
            return new WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    404,
                    "Not Found",
                    new HashMap<>(),
                    null
            );
        }

        try {
            if (thumbnail && Build.VERSION.SDK_INT >= 29) {
                Bitmap bitmap = getContentResolver().loadThumbnail(
                        uri,
                        new Size(640, 640),
                        null
                );

                ByteArrayOutputStream output =
                        new ByteArrayOutputStream();

                bitmap.compress(
                        Bitmap.CompressFormat.JPEG,
                        82,
                        output
                );

                bitmap.recycle();

                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "private, max-age=3600");

                return new WebResourceResponse(
                        "image/jpeg",
                        null,
                        200,
                        "OK",
                        headers,
                        new java.io.ByteArrayInputStream(output.toByteArray())
                );
            }

            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "application/octet-stream";

            InputStream stream = getContentResolver().openInputStream(uri);

            if (stream == null) {
                return new WebResourceResponse(
                        "text/plain", "UTF-8", null);
            }

            return new WebResourceResponse(
                    mime,
                    null,
                    stream
            );

        } catch (Exception e) {
            return new WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    404,
                    "Media unavailable",
                    new HashMap<>(),
                    null
            );
        }
    }

    private class MediaBridge {

        @JavascriptInterface
        public String getMedia() {
            try {
                return scanMedia().toString();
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
        settings.setMixedContentMode(
                WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.addJavascriptInterface(
                new MediaBridge(),
                "ApertureMedia"
        );

        webView.setWebViewClient(new WebViewClient() {

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view,
                    WebResourceRequest request
            ) {
                Uri url = request.getUrl();

                if ("aperture.local".equals(url.getHost())) {
                    String path = url.getPath();

                    if (path != null && path.startsWith("/thumb/")) {
                        return mediaResponse(
                                path.substring("/thumb/".length()),
                                true
                        );
                    }

                    if (path != null && path.startsWith("/media/")) {
                        return mediaResponse(
                                path.substring("/media/".length()),
                                false
                        );
                    }
                }

                return super.shouldInterceptRequest(view, request);
            }

            @SuppressWarnings("deprecation")
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view,
                    String url
            ) {
                Uri parsed = Uri.parse(url);

                if ("aperture.local".equals(parsed.getHost())) {
                    String path = parsed.getPath();

                    if (path != null && path.startsWith("/thumb/")) {
                        return mediaResponse(
                                path.substring("/thumb/".length()),
                                true
                        );
                    }

                    if (path != null && path.startsWith("/media/")) {
                        return mediaResponse(
                                path.substring("/media/".length()),
                                false
                        );
                    }
                }

                return super.shouldInterceptRequest(view, url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }

                fileCallback = callback;

                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, FILE_REQUEST);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(
                            MainActivity.this,
                            "Unable to open file picker",
                            Toast.LENGTH_SHORT
                    ).show();
                    return false;
                }

                return true;
            }
        });

        webView.setDownloadListener(
                new DownloadListener() {
                    @Override
                    public void onDownloadStart(
                            String url,
                            String userAgent,
                            String contentDisposition,
                            String mimeType,
                            long contentLength
                    ) {
                        DownloadManager.Request request =
                                new DownloadManager.Request(Uri.parse(url));

                        request.setMimeType(mimeType);
                        request.addRequestHeader("User-Agent", userAgent);
                        request.setNotificationVisibility(
                                DownloadManager.Request
                                        .VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        );
                        request.setDestinationInExternalPublicDir(
                                Environment.DIRECTORY_DOWNLOADS,
                                "Aperture_" + System.currentTimeMillis()
                        );

                        DownloadManager manager =
                                (DownloadManager) getSystemService(
                                        Context.DOWNLOAD_SERVICE);

                        manager.enqueue(request);

                        Toast.makeText(
                                MainActivity.this,
                                "Download started",
                                Toast.LENGTH_SHORT
                        ).show();
                    }
                }
        );

        if (savedInstanceState == null) {
            webView.loadUrl(HOME_URL);
        } else {
            webView.restoreState(savedInstanceState);
        }

        requestMediaPermissions();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            String[] permissions,
            int[] grantResults
    ) {
        super.onRequestPermissionsResult(
                requestCode, permissions, grantResults);

        if (requestCode == MEDIA_PERMISSION_REQUEST) {
            permissionDialogShown = false;
            mediaUris.clear();
            notifyGallery();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (webView != null) {
            notifyGallery();
        }
    }

    @Override
    protected void onActivityResult(
            int requestCode,
            int resultCode,
            Intent data
    ) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == FILE_REQUEST && fileCallback != null) {
            Uri[] results = null;

            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];

                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData()
                                .getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[] { data.getData() };
                }
            }

            fileCallback.onReceiveValue(results);
            fileCallback = null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);

        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }

        if (webView != null) {
            webView.destroy();
        }

        super.onDestroy();
    }
}
