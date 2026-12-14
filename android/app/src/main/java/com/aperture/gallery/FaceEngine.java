package com.aperture.gallery;

import android.app.Activity;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.exifinterface.media.ExifInterface;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tensorflow.lite.Interpreter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FaceEngine {

    public interface Callback { void onPeopleUpdated(); }

    private static final float THRESHOLD = 0.56f;
    private static final int DIM = 192;

    private final Activity activity;
    private final Callback callback;
    private final Db db;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    private FaceDetector detector;
    private Interpreter interpreter;
    private volatile boolean scanning = false;
    private volatile boolean stop = false;

    public FaceEngine(Activity activity, Callback callback) {
        this.activity = activity;
        this.callback = callback;
        this.db = new Db(activity);
    }

    static class Db extends SQLiteOpenHelper {
        Db(Context c) { super(c, "faces.db", null, 1); }
        @Override public void onCreate(SQLiteDatabase d) {
            d.execSQL("CREATE TABLE IF NOT EXISTS people(id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT, centroid BLOB, n INTEGER DEFAULT 0)");
            d.execSQL("CREATE TABLE IF NOT EXISTS faces(id INTEGER PRIMARY KEY AUTOINCREMENT, item_key TEXT, person_id INTEGER, emb BLOB, thumb TEXT)");
            d.execSQL("CREATE TABLE IF NOT EXISTS scans(item_key TEXT PRIMARY KEY, n_faces INTEGER, ts INTEGER)");
            d.execSQL("CREATE INDEX IF NOT EXISTS ix_faces_person ON faces(person_id)");
            d.execSQL("CREATE INDEX IF NOT EXISTS ix_faces_item ON faces(item_key)");
        }
        @Override public void onUpgrade(SQLiteDatabase d, int a, int b) {}
    }

    private final Object dbLock = new Object();
    private volatile ByteBuffer scanModel;
    private final java.util.List<Interpreter> scanInterps =
            java.util.Collections.synchronizedList(new java.util.ArrayList<Interpreter>());

    private synchronized ByteBuffer scanModelBuf() throws Exception {
        if (scanModel == null) {
            InputStream in = activity.getAssets().open("ml/mobilefacenet.tflite");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            in.close();
            ByteBuffer buf = ByteBuffer.allocateDirect(out.size()).order(ByteOrder.nativeOrder());
            buf.put(out.toByteArray()); buf.rewind();
            scanModel = buf;
        }
        return scanModel;
    }

    private final ThreadLocal<Interpreter> tlInterpreter = new ThreadLocal<Interpreter>() {
        @Override protected Interpreter initialValue() {
            try {
                Interpreter.Options opt = new Interpreter.Options();
                opt.setNumThreads(1);
                Interpreter it = new Interpreter(scanModelBuf(), opt);
                scanInterps.add(it);
                return it;
            } catch (Exception e) { return null; }
        }
    };

    private synchronized FaceDetector detector() {
        if (detector == null) {
            FaceDetectorOptions o = new FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                    .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                    .build();
            detector = FaceDetection.getClient(o);
        }
        return detector;
    }

    private synchronized Interpreter interpreter() throws Exception {
        if (interpreter == null) {
            InputStream in = activity.getAssets().open("ml/mobilefacenet.tflite");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            in.close();
            ByteBuffer buf = ByteBuffer.allocateDirect(out.size()).order(ByteOrder.nativeOrder());
            buf.put(out.toByteArray()); buf.rewind();
            Interpreter.Options opt = new Interpreter.Options();
            opt.setNumThreads(2);
            interpreter = new Interpreter(buf, opt);
        }
        return interpreter;
    }

    private static byte[] toBytes(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.nativeOrder());
        for (float x : v) b.putFloat(x);
        return b.array();
    }
    private static float[] toFloats(byte[] b) {
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.nativeOrder());
        float[] v = new float[b.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = bb.getFloat();
        return v;
    }
    private static void normalize(float[] v) {
        double s = 0; for (float x : v) s += x * x;
        s = Math.sqrt(s); if (s < 1e-9) s = 1;
        for (int i = 0; i < v.length; i++) v[i] /= (float) s;
    }
    private static float dot(float[] a, float[] b) {
        float s = 0; int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) s += a[i] * b[i];
        return s;
    }

    private float[] embed(Bitmap sq) throws Exception {
        int[] px = new int[112 * 112];
        sq.getPixels(px, 0, 112, 0, 0, 112, 112);
        FloatBuffer in = ByteBuffer.allocateDirect(112 * 112 * 3 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int p : px) {
            in.put((((p >> 16) & 255) - 128) / 128f);
            in.put((((p >> 8) & 255) - 128) / 128f);
            in.put(((p & 255) - 128) / 128f);
        }
        in.rewind();
        float[][] out = new float[1][DIM];
            Interpreter it = tlInterpreter.get();
            if (it == null) throw new Exception("interpreter unavailable");
            it.run(in, out);
        float[] e = out[0];
        normalize(e);
        return e;
    }

    private Bitmap decode(Uri uri, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            InputStream in = activity.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, o); in.close();
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / sample > max * 2) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            InputStream in2 = activity.getContentResolver().openInputStream(uri);
            if (in2 == null) return null;
            Bitmap b = BitmapFactory.decodeStream(in2, null, o2); in2.close();
            if (b == null) return null;
            int deg = 0;
            try {
                InputStream ei = activity.getContentResolver().openInputStream(uri);
                if (ei != null) {
                    ExifInterface exif = new ExifInterface(ei); ei.close();
                    int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                    if (orient == ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
                    else if (orient == ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
                    else if (orient == ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
                }
            } catch (Exception ignored) {}
            if (deg != 0) {
                Matrix m = new Matrix(); m.postRotate(deg);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                b.recycle(); b = r;
            }
            return b;
        } catch (Exception e) { return null; }
    }

    private static class Det { float[] emb; Bitmap thumb; }

    private List<Det> detect(Bitmap bmp) throws Exception {
        List<Det> res = new ArrayList<>();
        InputImage img = InputImage.fromBitmap(bmp, 0);
        List<Face> faces = Tasks.await(detector().process(img));
        for (Face f : faces) {
            Rect box = f.getBoundingBox();
            int margin = (int) (box.width() * 0.2f);
            int l = Math.max(0, box.left - margin);
            int t = Math.max(0, box.top - margin);
            int r = Math.min(bmp.getWidth(), box.right + margin);
            int b = Math.min(bmp.getHeight(), box.bottom + margin);
            if (r - l < 20 || b - t < 20) continue;
            Bitmap crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t);
            FaceLandmark le = f.getLandmark(FaceLandmark.LEFT_EYE);
            FaceLandmark re = f.getLandmark(FaceLandmark.RIGHT_EYE);
            if (le != null && re != null) {
                PointF lp = le.getPosition(), rp = re.getPosition();
                float angle = (float) Math.toDegrees(Math.atan2(rp.y - lp.y, rp.x - lp.x));
                if (Math.abs(angle) > 2) {
                    Matrix m = new Matrix();
                    m.postRotate(angle, crop.getWidth() / 2f, crop.getHeight() / 2f);
                    Bitmap rot = Bitmap.createBitmap(crop, 0, 0, crop.getWidth(), crop.getHeight(), m, true);
                    crop.recycle(); crop = rot;
                }
            }
            Bitmap sq = Bitmap.createScaledBitmap(crop, 112, 112, true);
            float[] emb = embed(sq);
            Bitmap thumb = Bitmap.createScaledBitmap(crop, 160, 160, true);
            if (sq != crop) sq.recycle();
            crop.recycle();
            Det d = new Det(); d.emb = emb; d.thumb = thumb;
            res.add(d);
        }
        return res;
    }

    private int assignPerson(float[] emb) {
        SQLiteDatabase d = db.getWritableDatabase();
        int bestId = -1; float bestSim = -1f;
        Cursor c = d.rawQuery("SELECT id, centroid FROM people", null);
        while (c.moveToNext()) {
            byte[] cb = c.getBlob(1);
            if (cb == null) continue;
            float sim = dot(emb, toFloats(cb));
            float need = thresholdOf(d, c.getInt(0));
            if (sim > need && sim > bestSim) { bestSim = sim; bestId = c.getInt(0); }
        }
        c.close();
        if (bestId < 0) {
            ContentValues v = new ContentValues();
            v.put("centroid", toBytes(emb)); v.put("n", 1);
            bestId = (int) d.insert("people", null, v);
        } else {
            Cursor c2 = d.rawQuery("SELECT centroid, n FROM people WHERE id=" + bestId, null);
            if (c2.moveToFirst()) {
                float[] cen = toFloats(c2.getBlob(0));
                int n = c2.getInt(1);
                float[] nc = new float[DIM];
                for (int i = 0; i < DIM; i++) nc[i] = cen[i] * n + emb[i];
                normalize(nc);
                ContentValues v = new ContentValues();
                v.put("centroid", toBytes(nc)); v.put("n", n + 1);
                d.update("people", v, "id=" + bestId, null);
            }
            c2.close();
        }
        return bestId;
    }

    private void saveFace(String key, int personId, float[] emb, Bitmap thumb) {
        SQLiteDatabase d = db.getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("item_key", key); v.put("person_id", personId);
        v.put("emb", toBytes(emb)); v.put("thumb", "");
        long fid = d.insert("faces", null, v);
        try {
            File dir = new File(activity.getFilesDir(), "faces");
            dir.mkdirs();
            File f = new File(dir, fid + ".jpg");
            FileOutputStream out = new FileOutputStream(f);
            thumb.compress(Bitmap.CompressFormat.JPEG, 85, out);
            out.close();
            ContentValues u = new ContentValues();
            u.put("thumb", "faces/" + fid + ".jpg");
            d.update("faces", u, "id=" + fid, null);
        } catch (Exception ignored) {}
        thumb.recycle();
    }

    public void startScan() {
        if (scanning) return;
        scanning = true; stop = false;
        exec.submit(() -> {
            List<Long> pending = new ArrayList<>();
            try {
                SQLiteDatabase d = db.getWritableDatabase();
                List<Long> ids = new ArrayList<>();
                Cursor c = activity.getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Images.Media._ID}, null, null, null);
                if (c != null) { while (c.moveToNext()) ids.add(c.getLong(0)); c.close(); }
                for (Long id : ids) {
                    String key = "image_" + id;
                    Cursor sc = d.rawQuery("SELECT 1 FROM scans WHERE item_key=?", new String[]{key});
                    boolean done = sc.moveToFirst(); sc.close();
                    if (!done) pending.add(id);
                }
            } catch (Exception ignored) {}
            if (pending.isEmpty()) { callback.onPeopleUpdated(); scanning = false; return; }
            int workers = Math.max(3, Math.min(6, Runtime.getRuntime().availableProcessors()));
            if (workers > pending.size()) workers = pending.size();
            java.util.List<java.util.List<Long>> chunks = new ArrayList<>();
            for (int w = 0; w < workers; w++) chunks.add(new ArrayList<Long>());
            for (int i = 0; i < pending.size(); i++) chunks.get(i % workers).add(pending.get(i));
            final java.util.concurrent.atomic.AtomicInteger processed = new java.util.concurrent.atomic.AtomicInteger(0);
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            for (java.util.List<Long> chunk : chunks) {
                pool.submit(() -> {
                    for (Long id : chunk) {
                        if (stop) break;
                        String key = "image_" + id;
                        int nf = 0;
                        List<Det> dets = null;
                        try {
                            Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                            Bitmap bmp = decode(uri, 1280);
                            if (bmp != null) { dets = detect(bmp); bmp.recycle(); }
                        } catch (Exception ignored) {}
                        synchronized (dbLock) {
                            try {
                                SQLiteDatabase dd = db.getWritableDatabase();
                                if (dets != null) {
                                    for (Det det : dets) {
                                        int pid = assignPerson(det.emb);
                                        saveFace(key, pid, det.emb, det.thumb);
                                        nf++;
                                    }
                                }
                                ContentValues sv = new ContentValues();
                                sv.put("item_key", key); sv.put("n_faces", nf);
                                sv.put("ts", System.currentTimeMillis() / 1000);
                                dd.insertWithOnConflict("scans", null, sv, SQLiteDatabase.CONFLICT_REPLACE);
                            } catch (Exception ignored) {}
                        }
                        int p = processed.incrementAndGet();
                        if (p % 25 == 0) callback.onPeopleUpdated();
                    }
                });
            }
            pool.shutdown();
            try { pool.awaitTermination(365, java.util.concurrent.TimeUnit.DAYS); } catch (InterruptedException ignored) {}
            callback.onPeopleUpdated();
            scanning = false;
        });
    }

    public void stopScan() { stop = true; }

    private static int count(SQLiteDatabase d, String q) {
        Cursor c = d.rawQuery(q, null); int n = 0;
        if (c.moveToFirst()) n = c.getInt(0); c.close(); return n;
    }

    public String status() {
        JSONObject o = new JSONObject();
        try {
            SQLiteDatabase d = db.getReadableDatabase();
            int total = 0;
            Cursor c = activity.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID}, null, null, null);
            if (c != null) { total = c.getCount(); c.close(); }
            o.put("running", scanning);
            o.put("total", total);
            o.put("processed", count(d, "SELECT COUNT(*) FROM scans"));
            o.put("faces", count(d, "SELECT COUNT(*) FROM faces"));
            o.put("people", count(d, "SELECT COUNT(*) FROM people"));
        } catch (Exception ignored) {}
        return o.toString();
    }

    public String getPeople() {
        JSONArray arr = new JSONArray();
        try {
            SQLiteDatabase d = db.getReadableDatabase();
            Cursor c = d.rawQuery("SELECT p.id, p.label, p.n, (SELECT f.id FROM faces f WHERE f.person_id=p.id ORDER BY f.id LIMIT 1) FROM people p ORDER BY p.n DESC", null);
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getInt(0));
                o.put("label", c.isNull(1) ? "" : c.getString(1));
                o.put("n", c.getInt(2));
                int fid = c.getInt(3);
                o.put("cover", fid > 0 ? "https://aperture.local/face/" + fid : "");
                o.put("thr", thresholdOf(d, c.getInt(0)));
                arr.put(o);
            }
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    public String getPersonMedia(int personId) {
        JSONArray arr = new JSONArray();
        try {
            SQLiteDatabase d = db.getReadableDatabase();
            Cursor c = d.rawQuery("SELECT DISTINCT item_key FROM faces WHERE person_id=?", new String[]{String.valueOf(personId)});
            while (c.moveToNext()) arr.put("phone_" + c.getString(0));
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    public void renamePerson(int id, String label) {
        try {
            SQLiteDatabase d = db.getWritableDatabase();
            ContentValues v = new ContentValues();
            v.put("label", label == null ? "" : label.trim());
            d.update("people", v, "id=" + id, null);
        } catch (Exception ignored) {}
    }

    public String getPersonFaces(int personId) {
        JSONArray arr = new JSONArray();
        try {
            SQLiteDatabase d = db.getReadableDatabase();
            Cursor c = d.rawQuery("SELECT id, item_key FROM faces WHERE person_id=? ORDER BY id",
                    new String[]{String.valueOf(personId)});
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getInt(0));
                o.put("key", c.getString(1));
                arr.put(o);
            }
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    private void recompute(int personId) {
        SQLiteDatabase d = db.getWritableDatabase();
        Cursor c = d.rawQuery("SELECT emb FROM faces WHERE person_id=" + personId, null);
        float[] sum = new float[DIM]; int n = 0;
        while (c.moveToNext()) {
            float[] e = toFloats(c.getBlob(0));
            for (int i = 0; i < DIM; i++) sum[i] += e[i];
            n++;
        }
        c.close();
        if (n == 0) { d.delete("people", "id=" + personId, null); return; }
        normalize(sum);
        ContentValues v = new ContentValues();
        v.put("centroid", toBytes(sum)); v.put("n", n);
        d.update("people", v, "id=" + personId, null);
    }

    public void mergePeople(int src, int dst) {
        if (src == dst) return;
        SQLiteDatabase d = db.getWritableDatabase();
        d.execSQL("UPDATE faces SET person_id=" + dst + " WHERE person_id=" + src);
        d.delete("people", "id=" + src, null);
        recompute(dst);
    }

    public void splitFace(int faceId) {
        SQLiteDatabase d = db.getWritableDatabase();
        Cursor c = d.rawQuery("SELECT emb, person_id FROM faces WHERE id=" + faceId, null);
        if (!c.moveToFirst()) { c.close(); return; }
        float[] e = toFloats(c.getBlob(0)); int old = c.getInt(1); c.close();
        ContentValues v = new ContentValues();
        v.put("centroid", toBytes(e)); v.put("n", 1);
        int pid = (int) d.insert("people", null, v);
        ContentValues u = new ContentValues();
        u.put("person_id", pid);
        d.update("faces", u, "id=" + faceId, null);
        recompute(old);
    }

    public void reassignFace(int faceId, int personId) {
        SQLiteDatabase d = db.getWritableDatabase();
        Cursor c = d.rawQuery("SELECT person_id FROM faces WHERE id=" + faceId, null);
        int old = -1; if (c.moveToFirst()) old = c.getInt(0); c.close();
        ContentValues u = new ContentValues();
        u.put("person_id", personId);
        d.update("faces", u, "id=" + faceId, null);
        if (old >= 0 && old != personId) recompute(old);
        recompute(personId);
    }

    private final java.util.Map<Integer, Float> thrCache = new java.util.concurrent.ConcurrentHashMap<>();

    private float thresholdOf(SQLiteDatabase d, int id) {
        Float hit = thrCache.get(id);
        if (hit != null) return hit;
        try {
            Cursor c = d.rawQuery("SELECT thr FROM person_prefs WHERE id=" + id, null);
            float t = THRESHOLD;
            if (c.moveToFirst() && !c.isNull(0)) t = (float) c.getDouble(0);
            c.close();
            thrCache.put(id, t);
            return t;
        } catch (Exception e) { return THRESHOLD; }
    }

    public double getPersonThreshold(int id) {
        try { return thresholdOf(db.getReadableDatabase(), id); } catch (Exception e) { return THRESHOLD; }
    }

    public void setPersonThreshold(int id, double t) {
        final float thr = (float) Math.max(0.40, Math.min(0.75, t));
        exec.execute(() -> {
            try {
                SQLiteDatabase d = db.getWritableDatabase();
                d.execSQL("CREATE TABLE IF NOT EXISTS person_prefs(id INTEGER PRIMARY KEY, thr REAL)");
                ContentValues pv = new ContentValues();
                pv.put("thr", thr);
                d.insertWithOnConflict("person_prefs", null, pv, SQLiteDatabase.CONFLICT_REPLACE);
                thrCache.put(id, thr);
                java.util.List<Integer> ids = new java.util.ArrayList<>();
                java.util.List<float[]> embs = new java.util.ArrayList<>();
                Cursor c = d.rawQuery("SELECT id, emb FROM faces WHERE person_id=" + id, null);
                while (c.moveToNext()) { ids.add(c.getInt(0)); embs.add(toFloats(c.getBlob(1))); }
                c.close();
                if (embs.isEmpty()) { callback.onPeopleUpdated(); return; }
                float[] cen = new float[DIM];
                for (float[] e : embs) for (int i = 0; i < DIM; i++) cen[i] += e[i];
                normalize(cen);
                java.util.List<Integer> out = new java.util.ArrayList<>();
                for (int i = 0; i < embs.size(); i++)
                    if (dot(embs.get(i), cen) < thr) out.add(ids.get(i));
                for (int fid : out) {
                    ContentValues u = new ContentValues();
                    u.put("person_id", -1);
                    d.update("faces", u, "id=" + fid, null);
                }
                recompute(id);
                for (int i = 0; i < embs.size(); i++) {
                    if (!out.contains(ids.get(i))) continue;
                    int pid = assignPerson(embs.get(i));
                    ContentValues u = new ContentValues();
                    u.put("person_id", pid);
                    d.update("faces", u, "id=" + ids.get(i), null);
                }
                callback.onPeopleUpdated();
            } catch (Exception ignored) {}
        });
    }

    public void clearAll() {
        SQLiteDatabase d = db.getWritableDatabase();
        d.delete("faces", null, null);
        d.delete("people", null, null);
        d.delete("scans", null, null);
    }

    public String getPersonMediaAlone(int personId) {
        JSONArray arr = new JSONArray();
        try {
            SQLiteDatabase d = db.getReadableDatabase();
            Cursor c = d.rawQuery("SELECT f.item_key FROM faces f JOIN (SELECT item_key, COUNT(*) c FROM faces GROUP BY item_key) t ON t.item_key=f.item_key WHERE f.person_id=? AND t.c=1",
                    new String[]{String.valueOf(personId)});
            while (c.moveToNext()) arr.put("phone_" + c.getString(0));
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    public String getPeopleMediaExact(String csv) {
        JSONArray arr = new JSONArray();
        try {
            String[] parts = csv.split(",");
            StringBuilder inList = new StringBuilder();
            int n = 0;
            for (String p : parts) {
                String t = p.trim();
                if (t.isEmpty()) continue;
                if (n > 0) inList.append(",");
                inList.append(Integer.parseInt(t));
                n++;
            }
            if (n == 0) return arr.toString();
            SQLiteDatabase d = db.getReadableDatabase();
            Cursor c = d.rawQuery("SELECT item_key FROM faces GROUP BY item_key HAVING COUNT(DISTINCT person_id)=" + n
                    + " AND COUNT(DISTINCT CASE WHEN person_id IN (" + inList + ") THEN person_id END)=" + n, null);
            while (c.moveToNext()) arr.put("phone_" + c.getString(0));
            c.close();
        } catch (Exception ignored) {}
        return arr.toString();
    }

    public File faceFile(int id) {
        return new File(activity.getFilesDir(), "faces/" + id + ".jpg");
    }

    public void shutdown() {
        stop = true;
        exec.shutdownNow();
        try { if (interpreter != null) interpreter.close(); } catch (Exception ignored) {}
        synchronized (scanInterps) { for (Interpreter it : scanInterps) { try { it.close(); } catch (Exception ignored) {} } scanInterps.clear(); }
        try { if (detector != null) detector.close(); } catch (Exception ignored) {}
        try { db.close(); } catch (Exception ignored) {}
    }
}
