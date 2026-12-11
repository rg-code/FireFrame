package com.framehome;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Turns of Frame and of Aerial Views' videos inside Frame's own screensaver
 * (./install.sh alternate 10): Frame's photos, paintings and Immich videos for the set minutes,
 * then aerial videos for as long, and so on until a key or the stick's sleep timer ends it.
 *
 * It all stays inside Frame's screensaver because Fire OS force-stops a third-party screensaver's
 * app as soon as its screensaver ends, so Frame can't hand over to Aerial Views and come back.
 *
 * The videos are the ones Aerial Views itself plays: its app carries the lists as JSON files
 * (res/raw: Apple's tvOS aerials, Amazon's Fire TV aerials and community ones), each with direct
 * video URLs. They are read from the installed Aerial Views app, so nothing is copied into Frame
 * and an Aerial Views update brings its new lists. Without Aerial Views installed there are no
 * aerial turns. The 1080p SDR versions are streamed, muted, with the place's name.
 */
final class Alternator {
    static final String AERIAL_PKG = ScreensaverRouter.AERIAL_PKG;

    static final class Aerial {
        final String url;
        final String name;

        Aerial(String url, String name) {
            this.url = url;
            this.name = name;
        }
    }

    private static List<Aerial> aerials;
    private static String aerialsFrom = "";
    private static final Random random = new Random();
    private static final List<Aerial> queue = new ArrayList<Aerial>();
    private static int pos;

    private Alternator() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("frame", Context.MODE_PRIVATE);
    }

    /** Minutes of each turn; 0 when alternation is off. */
    static int minutes(Context c) {
        return Math.max(0, prefs(c).getInt("alt_minutes", 0));
    }

    static void setMinutes(Context c, int minutes) {
        prefs(c).edit().putInt("alt_minutes", Math.max(0, Math.min(120, minutes))).commit();
    }

    static boolean enabled(Context c) {
        return minutes(c) > 0 && !aerials(c).isEmpty();
    }

    static String describe(Context c) {
        int m = minutes(c);
        if (m <= 0) return "";
        int n = aerials(c).size();
        if (n == 0) return "Alternation is on, but no Aerial Views videos were found (is Aerial Views installed?).";
        return "The screensaver alternates " + m + " min of Frame with " + m + " min of Aerial Views' videos (" + n + ").";
    }

    /** The next aerial video, shuffled, or null if there are none. */
    static synchronized Aerial next(Context c) {
        List<Aerial> all = aerials(c);
        if (all.isEmpty()) return null;
        if (queue.isEmpty() || pos >= queue.size()) {
            queue.clear();
            queue.addAll(all);
            Collections.shuffle(queue, random);
            pos = 0;
        }
        return queue.get(pos++);
    }

    /** Aerial Views' videos, read once per installed version of Aerial Views. */
    static synchronized List<Aerial> aerials(Context c) {
        String from;
        ApplicationInfo ai;
        try {
            PackageManager pm = c.getPackageManager();
            ai = pm.getApplicationInfo(AERIAL_PKG, 0);
            from = ai.sourceDir + "@" + pm.getPackageInfo(AERIAL_PKG, 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            return Collections.emptyList();
        }
        if (aerials != null && from.equals(aerialsFrom)) return aerials;
        List<Aerial> out = new ArrayList<Aerial>();
        ZipFile zip = null;
        try {
            zip = new ZipFile(ai.sourceDir);
            // Names for Apple's videos are in a separate *_strings.json, keyed by localizedNameKey.
            Map<String, String> names = new HashMap<String, String>();
            List<ZipEntry> lists = new ArrayList<ZipEntry>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.startsWith("res/raw/") || !n.endsWith(".json")) continue;
                if (n.endsWith("_strings.json")) {
                    JSONObject s = new JSONObject(read(zip.getInputStream(e)));
                    for (java.util.Iterator<String> k = s.keys(); k.hasNext(); ) {
                        String key = k.next();
                        names.put(key, s.optString(key, ""));
                    }
                } else {
                    lists.add(e);
                }
            }
            for (ZipEntry e : lists) {
                Object root = new org.json.JSONTokener(read(zip.getInputStream(e))).nextValue();
                if (!(root instanceof JSONObject)) continue;
                JSONArray assets = ((JSONObject) root).optJSONArray("assets");
                if (assets == null) continue;
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String url = a.optString("url-1080-SDR", "");
                    if (url.length() == 0) url = a.optString("url-1080-H264", "");
                    if (url.length() == 0) url = a.optString("url-4K-SDR", "");
                    if (!url.startsWith("https://")) continue;
                    String name = a.optString("title", "");
                    if (name.length() == 0) name = a.optString("accessibilityLabel", "");
                    if (name.length() == 0) name = names.containsKey(a.optString("localizedNameKey"))
                            ? names.get(a.optString("localizedNameKey")) : "";
                    out.add(new Aerial(url, name));
                }
            }
        } catch (Exception e) {
            Log.w(PhotoStore.TAG, "couldn't read Aerial Views' video lists: " + e);
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // read-only
                }
            }
        }
        Log.i(PhotoStore.TAG, out.size() + " aerial videos from Aerial Views");
        aerials = out;
        aerialsFrom = from;
        queue.clear();
        return out;
    }

    private static String read(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            in.close();
        }
    }
}
