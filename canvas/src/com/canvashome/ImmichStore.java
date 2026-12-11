package com.canvashome;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.media.MediaScannerConnection;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Photos from your Immich server for Art Mode's photo collection, next to the paintings.
 *
 * The "pool" is the list of photos to choose from, fetched at most every POOL_TTL_MS: every photo
 * in one album (POST /api/search/metadata, paged), or a random 1000 from the whole library
 * (POST /api/search/random). The same requests as Frame's PhotoStore, including the v3.2 request
 * shape with a fallback to the flat one on older servers.
 *
 * With "people" on (./install.sh immich people on), only photos in which Immich found a face are
 * used, so receipts, screenshots and documents stay out. That needs the v3.2 filter's hasPeople.
 *
 * Photos are saved as "immich-*.jpg" in the photo folder ({@link Config#photoDir}), at 3840 x 2160
 * so Art Mode shows them as they were saved: a photo close to 16:9 fills the screen, anything else
 * (portrait, square, 4:3, 3:2) goes on the mat with its place and month as the label, like a
 * painting ({@link Mat}). {@link #photoMax} stay (40 unless set), and either a few new ones rotate in
 * each day, or, with {@link #rotateDays} set, the whole set is replaced every that many days (the
 * job fills a new set over a few runs). Files without the
 * prefix, and the paintings' "canvas-*" files, are never touched.
 *
 * Each sync also lists up to VIDEO_MAX videos (same album and people filter) for {@link VideoActivity},
 * the player behind the overlay's video icon. Only the list is kept; the videos are streamed from
 * /api/assets/{id}/video/playback, which needs asset.view only.
 *
 * Each photo is fetched at Immich's "fullsize" size first. That may be the original file, which
 * needs the API key's asset.download permission. If full size fails for any reason but a missing
 * photo (no permission, an old server, a file Android can't decode, too large to draw), the
 * "preview" size (about 1440 px) is used instead, which only needs asset.view.
 *
 * Network and disk except for the small getters: call it off the main thread.
 */
final class ImmichStore {
    static final String PREFIX = "immich-";

    private static final int PAGE_SIZE = 250;
    private static final int POOL_MAX = 2000;
    private static final int RANDOM_SIZE = 1000;
    private static final int VIDEO_MAX = 300;
    private static final int DEFAULT_MAX = 40;
    private static final int MAX_MAX = 500;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final long POOL_TTL_MS = 12L * 60 * 60 * 1000;
    private static final long ROTATE_MS = 24L * 60 * 60 * 1000;
    private static final int ROTATE_COUNT = 4;
    // Photos at least this wide for their height fill the screen; 16:9 is 1.78.
    private static final float FILL_ASPECT = 1.6f;

    static final class Photo {
        final String id;
        final String caption;

        Photo(String id, String caption) {
            this.id = id;
            this.caption = caption;
        }
    }

    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static ImmichStore instance;

    static synchronized ImmichStore get(Context context) {
        if (instance == null) instance = new ImmichStore(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final File poolFile;
    private final File videoFile;
    private volatile List<Photo> videos;
    private final File work;
    private final Random random = new Random();
    // Read without the lock by status(), so ./install.sh status never waits for a sync.
    private volatile List<Photo> pool;
    // Photos that couldn't be drawn even at preview size, skipped until the app restarts.
    private final Set<String> unreadable = new HashSet<String>();

    private ImmichStore(Context context) {
        this.context = context;
        prefs = Config.prefs(context);
        poolFile = new File(context.getFilesDir(), "immich.json");
        videoFile = new File(context.getFilesDir(), "immich-videos.json");
        work = new File(context.getCacheDir(), "immich");
    }

    // ---------------------------------------------------------------- configuration

    String url() {
        String u = prefs.getString("immich_url", "").trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/api")) u = u.substring(0, u.length() - 4);
        return u;
    }

    private String apiKey() {
        return prefs.getString("immich_key", "").trim();
    }

    String album() {
        return prefs.getString("immich_album", "").trim();
    }

    boolean configured() {
        return url().length() > 0 && apiKey().length() > 0;
    }

    /** How many photos stay in the folder: ./install.sh immich count N. */
    int photoMax() {
        return Math.max(1, Math.min(MAX_MAX, prefs.getInt("immich_count", DEFAULT_MAX)));
    }

    /**
     * 0: a few new photos a day replace the oldest (the default). N: every N days all of them are
     * replaced by a new set (./install.sh immich rotate N).
     */
    int rotateDays() {
        return Math.max(0, prefs.getInt("immich_rotate_days", 0));
    }

    /**
     * With whole-set rotation: the current set is complete and hasn't gone into Art Mode yet
     * ({@link ArtModeRefresh} does that, then calls {@link #markDelivered}).
     */
    boolean deliveryPending() {
        long batch = prefs.getLong("immich_batch_at", 0);
        return configured() && rotateDays() > 0 && batch > 0 && batch != prefs.getLong("immich_delivered_at", 0)
                && savedFiles().length >= photoMax();
    }

    void markDelivered() {
        prefs.edit().putLong("immich_delivered_at", prefs.getLong("immich_batch_at", 0)).commit();
    }

    /** Applies the non-negative values: a count, and rotation days (0 for daily). */
    synchronized void configureRotation(int count, int days) {
        SharedPreferences.Editor e = prefs.edit();
        if (count > 0) e.putInt("immich_count", Math.min(MAX_MAX, count));
        if (days >= 0) e.putInt("immich_rotate_days", days);
        e.commit();
        trim();
    }

    /** Only photos with people in them (Immich's face detection). Off by default. */
    boolean peopleOnly() {
        return prefs.getBoolean("immich_people", false);
    }

    /** Changing it drops the photo list and deletes the saved photos, which were chosen the other way. */
    synchronized void setPeopleOnly(boolean on) {
        if (on == peopleOnly()) return;
        prefs.edit().putBoolean("immich_people", on).remove("immich_pool_at").remove("immich_error").commit();
        poolFile.delete();
        pool = null;
        videoFile.delete();
        videos = null;
        clear();
    }

    /** Applies the non-null values; changing any of them drops the photo list. */
    synchronized void configure(String url, String key, String album) {
        if (url == null && key == null && album == null) return;
        SharedPreferences.Editor e = prefs.edit();
        if (url != null) e.putString("immich_url", url.trim());
        if (key != null) e.putString("immich_key", key.trim());
        if (album != null) e.putString("immich_album", album.trim());
        e.remove("immich_pool_at").remove("immich_error").commit();
        poolFile.delete();
        pool = null;
        videoFile.delete();
        videos = null;
    }

    /** Forgets the server and deletes the saved photos (./install.sh immich off). */
    synchronized void forget() {
        prefs.edit().remove("immich_url").remove("immich_key").remove("immich_album").remove("immich_pool_at")
                .remove("immich_error").remove("immich_rotated").remove("immich_people").remove("immich_batch_at")
                .commit();
        poolFile.delete();
        pool = null;
        videoFile.delete();
        videos = null;
        clear();
    }

    /** The listed videos, shuffled, for the player; empty if none (or not set up). */
    List<Photo> videosShuffled() {
        List<Photo> v = new ArrayList<Photo>(loadVideos());
        Collections.shuffle(v, random);
        return v;
    }

    /** Fetches the lists now if there are no videos listed yet. For the player, off the main thread. */
    synchronized void syncIfNoVideos() {
        if (!configured() || !loadVideos().isEmpty()) return;
        try {
            sync();
        } catch (Exception e) {
            recordError(e);
        }
    }

    String videoUrl(String id) {
        return url() + "/api/assets/" + id + "/video/playback";
    }

    java.util.Map<String, String> videoHeaders() {
        java.util.Map<String, String> h = new java.util.HashMap<String, String>();
        h.put("x-api-key", apiKey());
        return h;
    }

    /** Not synchronized: it only reads, and must answer while a refresh is running. */
    String status() {
        if (!configured()) return "Immich: not set up (./install.sh immich URL KEY [ALBUM]).";
        StringBuilder b = new StringBuilder("Immich: ").append(savedFiles().length).append(" of ").append(photoMax())
                .append(" photos saved");
        int days = rotateDays();
        long batch = prefs.getLong("immich_batch_at", 0);
        if (days > 0 && batch > 0) {
            b.append(", all replaced every ").append(days).append(" days (next ")
                    .append(new SimpleDateFormat("MMM d", Locale.US).format(new Date(batch + days * DAY_MS))).append(')');
        } else if (days > 0) {
            b.append(", all replaced every ").append(days).append(" days");
        } else {
            b.append(", four new a day");
        }
        b.append(", from ")
                .append(album().length() > 0 ? "album " + album() : "the whole library")
                .append(peopleOnly() ? ", photos with people only," : "").append(" at ").append(url())
                .append(" (").append(loadPool().size()).append(" photos and ").append(loadVideos().size())
                .append(" videos listed");
        long at = prefs.getLong("immich_pool_at", 0);
        if (at > 0) b.append(", synced ").append(ago(System.currentTimeMillis() - at));
        b.append(").");
        String error = prefs.getString("immich_error", "");
        if (error.length() > 0) b.append(" Last sync failed: ").append(error);
        return b.toString();
    }

    // ---------------------------------------------------------------- sync

    /**
     * Refreshes the photo list if it is missing or 12 hours old, then saves up to {@code count} new
     * photos: up to {@link #photoMax}, then only a few a day, or a whole new set every
     * {@link #rotateDays}. {@code force} refreshes the list now and, with daily rotation, saves photos
     * even if today's ran. Returns how many were saved. Never throws.
     */
    synchronized int refresh(int count, long budgetMs, boolean force) {
        if (!configured()) return 0;
        long deadline = SystemClock.uptimeMillis() + budgetMs;
        if (force || loadPool().isEmpty() || System.currentTimeMillis() - prefs.getLong("immich_pool_at", 0) > POOL_TTL_MS) {
            try {
                sync();
            } catch (Exception e) {
                recordError(e);
                if (loadPool().isEmpty()) return 0;
            }
        }
        int max = photoMax(), saved = savedFiles().length, days = rotateDays();
        long now = System.currentTimeMillis();
        if (days > 0) {
            // A whole new set: the folder only stages photos for Art Mode's upload, so emptying it
            // doesn't change what Art Mode shows.
            if (now - prefs.getLong("immich_batch_at", 0) > days * DAY_MS) {
                clear();
                forgetUploads();
                saved = 0;
                prefs.edit().putLong("immich_batch_at", now).apply();
                Log.i(Config.TAG, "Immich: starting a new set of " + max);
            }
            count = Math.min(count, max - saved);
            if (count <= 0) return 0;
        } else if (saved >= max && !force) {
            if (now - prefs.getLong("immich_rotated", 0) < ROTATE_MS) return 0;
            count = Math.min(count, ROTATE_COUNT);
        } else if (!force) {
            count = Math.min(count, max - saved);
        }
        List<Photo> todo = new ArrayList<Photo>(loadPool());
        Collections.shuffle(todo, random);
        int n = 0;
        work.mkdirs();
        for (Photo p : todo) {
            if (n >= count || SystemClock.uptimeMillis() > deadline) break;
            if (image(p.id).exists() || unreadable.contains(p.id)) continue;
            try {
                if (save(p)) n++;
                else unreadable.add(p.id);
            } catch (HttpError e) {
                if (e.code == 404) continue; // deleted on the server since the last sync
                recordError(e);
                break;
            } catch (IOException e) {
                recordError(e);
                break;
            } catch (OutOfMemoryError e) {
                // One huge photo must not take down the overlay service, which runs in this process.
                unreadable.add(p.id);
                Log.w(Config.TAG, "immich " + p.id + ": too large to draw");
            }
        }
        if (n > 0) prefs.edit().putLong("immich_rotated", System.currentTimeMillis()).apply();
        trim();
        if (n > 0) Log.i(Config.TAG, "saved " + n + " Immich photos");
        return n;
    }

    private void sync() throws IOException, JSONException {
        int[] version = serverVersion();
        boolean newShape = version[0] > 3 || (version[0] == 3 && version[1] >= 2);
        // The flat shape can't ask for "any person", and falling back would quietly use everything.
        if (peopleOnly() && !newShape) throw new IOException("Photos with people needs Immich 3.2 or newer.");
        List<Photo> fetched;
        try {
            fetched = fetchPool(newShape);
        } catch (HttpError e) {
            if (!newShape || e.code != 400 || peopleOnly()) throw e;
            Log.w(Config.TAG, "Immich v3 search shape rejected, retrying with the flat one: " + e.getMessage());
            fetched = fetchPool(false);
        }
        if (fetched.isEmpty()) {
            throw new IOException((album().length() > 0
                    ? "Album " + album() + " has no photos this API key can see."
                    : "Immich returned no photos for this API key.")
                    + (peopleOnly() ? " (Only photos with people: ./install.sh immich people off to use all.)" : ""));
        }
        savePool(fetched);
        prefs.edit().putLong("immich_pool_at", System.currentTimeMillis()).remove("immich_error").commit();
        // Videos are a bonus for the player: a failure keeps the last list and doesn't fail the sync.
        try {
            List<Photo> v = fetchList(newShape, "VIDEO", VIDEO_MAX);
            saveList(videoFile, v);
            videos = v;
        } catch (Exception e) {
            Log.w(Config.TAG, "Immich video list: " + e.getMessage());
        }
        // A photo taken out of the album (or deleted) leaves the folder too. A random pool from the
        // whole library changes on every sync, so there the saved ones just age out.
        if (album().length() > 0) {
            Set<String> ids = new HashSet<String>();
            for (Photo p : fetched) ids.add(p.id);
            for (File f : savedFiles()) if (!ids.contains(id(f))) delete(f);
        }
        Log.i(Config.TAG, "synced " + fetched.size() + " photos from Immich " + version[0] + "." + version[1]);
    }

    private void recordError(Exception e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        prefs.edit().putString("immich_error", message).commit();
        Log.w(Config.TAG, "Immich: " + message);
    }

    private List<Photo> fetchPool(boolean newShape) throws IOException, JSONException {
        return fetchList(newShape, "IMAGE", POOL_MAX);
    }

    /** Photos ("IMAGE") or videos ("VIDEO"): every one in the album, or a random sample of the library. */
    private List<Photo> fetchList(boolean newShape, String type, int max) throws IOException, JSONException {
        Map<String, Photo> found = new LinkedHashMap<String, Photo>();
        String album = album();
        if (album.length() > 0) {
            String cursor = null;
            int page = 1;
            while (found.size() < max) {
                JSONObject body = new JSONObject().put("size", PAGE_SIZE).put("withExif", true);
                if (newShape) {
                    body.put("filter", filter(album, peopleOnly(), type));
                    if (cursor != null) body.put("cursor", cursor);
                } else {
                    body.put("albumIds", new JSONArray().put(album)).put("type", type).put("page", page);
                }
                JSONObject assets = new JSONObject(post("/api/search/metadata", body)).getJSONObject("assets");
                collect(assets.getJSONArray("items"), found, type);
                String next = ArtStore.string(assets, newShape ? "nextCursor" : "nextPage");
                if (next == null || next.length() == 0) break;
                cursor = next;
                page++;
            }
        } else {
            JSONObject body = new JSONObject().put("size", Math.min(RANDOM_SIZE, max)).put("withExif", true);
            if (newShape) body.put("filter", filter(null, peopleOnly(), type));
            else body.put("type", type);
            collect(new JSONArray(post("/api/search/random", body)), found, type);
        }
        return new ArrayList<Photo>(found.values());
    }

    /**
     * The v3 filter. It has no default exclusions, so trashed photos and live-photo halves are
     * filtered out here. Archived photos are used only when they are in the chosen album.
     */
    private static JSONObject filter(String album, boolean people, String type) throws JSONException {
        JSONArray visibility = new JSONArray().put("timeline");
        if (album != null) visibility.put("archive");
        JSONObject f = new JSONObject()
                .put("type", new JSONObject().put("eq", type))
                .put("visibility", new JSONObject().put("in", visibility))
                .put("trashedAt", new JSONObject().put("eq", JSONObject.NULL));
        if (album != null) f.put("albumIds", new JSONObject().put("any", new JSONArray().put(album)));
        if (people) f.put("hasPeople", new JSONObject().put("eq", true));
        return f;
    }

    private static void collect(JSONArray items, Map<String, Photo> into, String want) throws JSONException {
        for (int i = 0; i < items.length(); i++) {
            JSONObject a = items.getJSONObject(i);
            String type = ArtStore.string(a, "type");
            if (type != null && !want.equals(type)) continue;
            String id = a.getString("id");
            into.put(id, new Photo(id, caption(a)));
        }
    }

    /** "Lisbon, May 2019", "May 2019" or "". */
    private static String caption(JSONObject asset) {
        String when = ArtStore.string(asset, "localDateTime");
        if (when == null) when = ArtStore.string(asset, "fileCreatedAt");
        String date = "";
        if (when != null && when.length() >= 10) {
            try {
                Date d = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(when.substring(0, 10));
                date = new SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(d);
            } catch (Exception ignored) {
                // no caption rather than a raw timestamp
            }
        }
        JSONObject exif = asset.optJSONObject("exifInfo");
        String city = exif == null ? null : ArtStore.string(exif, "city");
        if (city == null || city.length() == 0) return date;
        return date.length() == 0 ? city : city + ", " + date;
    }

    // ---------------------------------------------------------------- drawing

    /**
     * Downloads one photo, draws it for the 4K panel, and writes it to the photo folder. Returns
     * false if Android can't decode it even at preview size. Throws on network errors.
     */
    private boolean save(Photo p) throws IOException {
        File raw = new File(work, p.id + ".part");
        try {
            Bitmap out = null;
            try {
                download("/api/assets/" + p.id + "/thumbnail?size=fullsize", raw);
                out = render(raw, p.caption);
            } catch (HttpError e) {
                // 404: gone from the server, and the preview would be too. 401: a bad key. Anything
                // else (403 without asset.download, 400 before v1.120) is worth trying at preview.
                if (e.code == 404 || e.code == 401) throw e;
            } catch (OutOfMemoryError e) {
                Log.w(Config.TAG, "immich " + p.id + ": full size too large, using the preview");
            }
            if (out == null) {
                download("/api/assets/" + p.id + "/thumbnail?size=preview", raw);
                out = render(raw, p.caption);
                if (out == null) return false;
            }
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 92, jpeg);
            out.recycle();
            File f = image(p.id);
            writeAtomically(f, jpeg.toByteArray());
            scan(f);
            return true;
        } finally {
            raw.delete();
        }
    }

    /**
     * The photo drawn at 3840 x 2160, or null if it can't be decoded: filling the screen if it's
     * close to 16:9 (or the mat is off), else on the mat with its caption as the label.
     */
    private Bitmap render(File raw, String caption) {
        int[] size = uprightSize(raw);
        if (size == null) return null;
        Integer mat = Config.matColor(context);
        boolean fill = mat == null || (float) size[0] / size[1] >= FILL_ASPECT;
        // Decoded just large enough: covering the panel, or fitting the mat's picture area.
        Bitmap b = fill ? decode(raw, size, Mat.WIDTH, Mat.HEIGHT, true)
                : decode(raw, size, Math.round(Mat.WIDTH * Mat.MAX_W), Math.round(Mat.HEIGHT * Mat.MAX_H), false);
        if (b == null) return null;
        Bitmap out = fill ? fill(b) : Mat.draw(b, caption, "", mat);
        if (out != b) b.recycle();
        return out;
    }

    /** Scaled and centered to cover 3840 x 2160, cropping what's outside. */
    private static Bitmap fill(Bitmap b) {
        Bitmap out = Bitmap.createBitmap(Mat.WIDTH, Mat.HEIGHT, Bitmap.Config.ARGB_8888);
        float scale = Math.max((float) Mat.WIDTH / b.getWidth(), (float) Mat.HEIGHT / b.getHeight());
        int w = Math.round(Mat.WIDTH / scale), h = Math.round(Mat.HEIGHT / scale);
        int left = (b.getWidth() - w) / 2, top = (b.getHeight() - h) / 2;
        new Canvas(out).drawBitmap(b, new Rect(left, top, left + w, top + h), new Rect(0, 0, Mat.WIDTH, Mat.HEIGHT),
                new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        return out;
    }

    /** Width, height and EXIF rotation of the photo once upright, or null if it isn't an image. */
    private static int[] uprightSize(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        // An original file keeps the camera's EXIF orientation, which BitmapFactory ignores.
        // Immich's own sizes are already upright.
        int rotation = 0;
        try {
            int orientation = new ExifInterface(f.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
        } catch (IOException ignored) {
            // no EXIF: leave it as it is
        }
        return rotation % 180 == 0 ? new int[] {o.outWidth, o.outHeight, rotation}
                : new int[] {o.outHeight, o.outWidth, rotation};
    }

    /**
     * Decoded at the smallest power-of-two reduction that still covers ({@code cover}) or fits
     * {@code width} x {@code height}, and turned upright.
     */
    private static Bitmap decode(File f, int[] size, int width, int height, boolean cover) {
        float scale = cover ? Math.max((float) width / size[0], (float) height / size[1])
                : Math.min((float) width / size[0], (float) height / size[1]);
        int sample = 1;
        while (sample * 2 * scale <= 1f) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(f.getPath(), d);
        if (b == null || size[2] == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(size[2]);
        Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return r;
    }

    // ---------------------------------------------------------------- disk

    private File image(String id) {
        return new File(dir(), PREFIX + id + ".jpg");
    }

    private File dir() {
        File d = Config.photoDir(context);
        d.mkdirs();
        return d;
    }

    private static String id(File f) {
        return f.getName().substring(PREFIX.length(), f.getName().length() - 4);
    }

    /** Only this app's photos: the folder may hold the owner's own pictures too. */
    File[] savedFiles() {
        File[] files = dir().listFiles();
        if (files == null) return new File[0];
        List<File> out = new ArrayList<File>();
        for (File f : files) if (f.getName().startsWith(PREFIX) && f.getName().endsWith(".jpg")) out.add(f);
        return out.toArray(new File[0]);
    }

    private void delete(File f) {
        f.delete();
        scan(f);
    }

    /** Removes every saved photo (a new folder or mat, or immich off). Not the ones already in Art Mode. */
    synchronized int clear() {
        File[] files = savedFiles();
        for (File f : files) delete(f);
        return files.length;
    }

    /**
     * Drops the photos from the folder's ".uploaded" record (written by ./install.sh upload), so a
     * photo that comes back in a new set is sent to Art Mode again. The paintings' lines stay.
     */
    private void forgetUploads() {
        File record = new File(dir(), ".uploaded");
        if (!record.exists()) return;
        try {
            StringBuilder keep = new StringBuilder();
            for (String line : new String(ArtStore.readAll(new FileInputStream(record)), "UTF-8").split("\n")) {
                if (line.length() > 0 && !line.startsWith(PREFIX)) keep.append(line).append('\n');
            }
            OutputStream out = new FileOutputStream(record);
            try {
                out.write(keep.toString().getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (IOException e) {
            Log.w(Config.TAG, "couldn't update .uploaded: " + e.getMessage());
        }
    }

    private void trim() {
        File[] files = savedFiles();
        int max = photoMax();
        if (files.length <= max) return;
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        for (int i = 0; i < files.length - max; i++) delete(files[i]);
    }

    private void scan(File f) {
        MediaScannerConnection.scanFile(context, new String[] {f.getPath()}, null, null);
    }

    private List<Photo> loadPool() {
        List<Photo> p = pool;
        if (p != null) return p;
        // Filled before it's published, since status() reads it without the lock.
        List<Photo> loaded = new ArrayList<Photo>();
        if (poolFile.exists()) {
            try {
                JSONArray a = new JSONArray(new String(ArtStore.readAll(new FileInputStream(poolFile)), "UTF-8"));
                for (int i = 0; i < a.length(); i++) {
                    JSONArray item = a.getJSONArray(i);
                    loaded.add(new Photo(item.getString(0), item.optString(1, "")));
                }
            } catch (Exception e) {
                Log.w(Config.TAG, "Immich photo list unreadable, will sync again", e);
                loaded.clear();
            }
        }
        pool = loaded;
        return loaded;
    }

    private List<Photo> loadVideos() {
        List<Photo> v = videos;
        if (v != null) return v;
        List<Photo> loaded = new ArrayList<Photo>();
        if (videoFile.exists()) {
            try {
                JSONArray a = new JSONArray(new String(ArtStore.readAll(new FileInputStream(videoFile)), "UTF-8"));
                for (int i = 0; i < a.length(); i++) {
                    JSONArray item = a.getJSONArray(i);
                    loaded.add(new Photo(item.getString(0), item.optString(1, "")));
                }
            } catch (Exception e) {
                Log.w(Config.TAG, "Immich video list unreadable, will sync again", e);
                loaded.clear();
            }
        }
        videos = loaded;
        return loaded;
    }

    private static void saveList(File file, List<Photo> items) throws IOException {
        JSONArray a = new JSONArray();
        for (Photo p : items) a.put(new JSONArray().put(p.id).put(p.caption));
        File tmp = new File(file.getPath() + ".tmp");
        OutputStream out = new FileOutputStream(tmp);
        try {
            out.write(a.toString().getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(file)) throw new IOException("could not save " + file.getName());
    }

    private void savePool(List<Photo> photos) throws IOException {
        JSONArray a = new JSONArray();
        for (Photo p : photos) a.put(new JSONArray().put(p.id).put(p.caption));
        File tmp = new File(poolFile.getPath() + ".tmp");
        OutputStream out = new FileOutputStream(tmp);
        try {
            out.write(a.toString().getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(poolFile)) throw new IOException("could not save the Immich photo list");
        pool = photos;
    }

    private static void writeAtomically(File f, byte[] bytes) throws IOException {
        // Hidden while it's written, so a gallery scanning the folder never picks up half a file.
        File tmp = new File(f.getParentFile(), "." + f.getName() + ".tmp");
        OutputStream os = new FileOutputStream(tmp);
        try {
            os.write(bytes);
        } finally {
            os.close();
        }
        if (!tmp.renameTo(f)) throw new IOException("could not save " + f.getName());
    }

    // ---------------------------------------------------------------- HTTP

    private int[] serverVersion() throws IOException, JSONException {
        try {
            JSONObject v = new JSONObject(get("/api/server/version"));
            return new int[] {v.optInt("major"), v.optInt("minor")};
        } catch (HttpError e) {
            if (e.code == 404) return new int[] {1, 0}; // before v1.106 the route was /api/server-info/version
            throw e;
        }
    }

    private void download(String path, File into) throws IOException {
        HttpURLConnection c = open(path, "GET", 25000);
        try {
            check(c);
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(into);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
                in.close();
            }
        } finally {
            c.disconnect();
        }
    }

    private String get(String path) throws IOException {
        HttpURLConnection c = open(path, "GET", 20000);
        try {
            check(c);
            return new String(ArtStore.readAll(c.getInputStream()), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private String post(String path, JSONObject body) throws IOException {
        HttpURLConnection c = open(path, "POST", 30000);
        try {
            byte[] bytes = body.toString().getBytes("UTF-8");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = c.getOutputStream();
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
            check(c);
            return new String(ArtStore.readAll(c.getInputStream()), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String path, String method, int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url() + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(readTimeoutMs);
        c.setRequestProperty("x-api-key", apiKey());
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    private static void check(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code / 100 == 2) return;
        String path = c.getURL().getPath();
        String detail = "";
        InputStream err = c.getErrorStream();
        if (err != null) {
            try {
                detail = new String(ArtStore.readAll(err), "UTF-8").trim();
                if (detail.length() > 160) detail = detail.substring(0, 160);
            } catch (IOException ignored) {
                // the status code is enough
            }
        }
        String message;
        if (code == 401) message = "Immich rejected the API key (HTTP 401).";
        else if (code == 403) message = "The API key needs the asset.read and asset.view permissions (HTTP 403).";
        else message = path + " returned HTTP " + code + (detail.length() > 0 ? ": " + detail : ".");
        throw new HttpError(code, message);
    }

    private static String ago(long ms) {
        long min = ms / 60000;
        if (min < 1) return "just now";
        if (min < 60) return min + (min == 1 ? " minute ago" : " minutes ago");
        long h = min / 60;
        if (h < 48) return h + (h == 1 ? " hour ago" : " hours ago");
        return (h / 24) + " days ago";
    }
}
