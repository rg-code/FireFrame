package com.canvashome;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends a new photo set into Art Mode with nobody at the TV: "Delete All" in My Photos, then the
 * add-from-phone screen, then Canvas uploads its photos and paintings to the address that screen
 * logs. Art Mode's menus only answer remote keys, so the keys are pressed through the TV's own
 * debugging port ({@link AdbClient}); every step reads the screen first (through the overlay's
 * accessibility service) and stops if
 * it isn't what was expected, so a Hisense update that moves things around makes it give up, not
 * press OK on the wrong thing.
 *
 * Mapped on a 55S7N (Google TV 12): Art Mode's gallery (OK over a picture), Photo Collections >
 * My Photos, Down twice to the grid, Edit (top right) > Delete All > Confirm; then back in the
 * gallery, the "+" tile at the start of the row (then "Upload from mobile", when it asks) opens
 * "Scan and upload photos", whose address
 * (http://IP:PORT/CODE) Art Mode writes to the log.
 *
 * Run by {@link Overlay} when a new set is ready, Art Mode is on screen and nobody has pressed a
 * key for a while, or now with ./install.sh refresh.
 */
final class ArtModeRefresh {
    private static volatile boolean running;

    private ArtModeRefresh() {
    }

    static boolean running() {
        return running;
    }

    static SharedPreferences prefs(Context c) {
        return Config.prefs(c);
    }

    /** For status. */
    static String describe(Context c) {
        SharedPreferences p = prefs(c);
        StringBuilder b = new StringBuilder("Art Mode refresh: ");
        if (!p.getBoolean("adb_ok", false)) b.append("off until ./install.sh adb is done; ");
        b.append(ImmichStore.get(c).deliveryPending() ? "a new set is waiting to go in." : "nothing waiting.");
        long at = p.getLong("refresh_at", 0);
        if (at > 0) {
            b.append(" Last run ").append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(at)))
                    .append(": ").append(p.getString("refresh_result", ""));
        }
        return b.toString();
    }

    /** Runs the whole refresh on the calling (background) thread. Returns what happened. */
    static String run(Context c) {
        synchronized (ArtModeRefresh.class) {
            if (running) return "already running";
            running = true;
        }
        Overlay.setAutomating(true);
        String result;
        AdbClient adb = null;
        try {
            adb = AdbClient.connect(c, "127.0.0.1", 5555, 60_000);
            Session s = new Session(c, adb);
            try {
                result = s.go();
            } catch (IOException e) {
                result = "failed: " + e.getMessage();
                Log.w(Config.TAG, "Art Mode refresh stopped; on screen: " + s.lastScreen);
                s.tidy();
            }
        } catch (IOException e) {
            result = "failed: " + e.getMessage();
        } finally {
            if (adb != null) adb.close();
            Overlay.setAutomating(false);
            running = false;
        }
        prefs(c).edit().putLong("refresh_at", System.currentTimeMillis()).putString("refresh_result", result).commit();
        Log.i(Config.TAG, "Art Mode refresh: " + result);
        return result;
    }

    /** Connects once, so the TV asks "Allow debugging?" now (./install.sh, with someone at the TV). */
    static String setup(Context c) {
        try {
            AdbClient adb = AdbClient.connect(c, "127.0.0.1", 5555, 90_000);
            String who = adb.shell("id").trim();
            adb.close();
            prefs(c).edit().putBoolean("adb_ok", true).commit();
            return "Canvas can use the TV's debugging port (" + who.split(" ")[0] + ").";
        } catch (IOException e) {
            prefs(c).edit().putBoolean("adb_ok", false).commit();
            return "Canvas couldn't use the TV's debugging port: " + e.getMessage();
        }
    }

    // ---------------------------------------------------------------- one run

    private static final class Node {
        String text = "", id = "";
        boolean focused, selected;
        Rect bounds = new Rect();
    }

    private static final class Stop extends IOException {
        Stop(String message) {
            super(message);
        }
    }


    private static final class Session {
        private final Context c;
        private final AdbClient adb;
        String lastScreen = "";

        Session(Context c, AdbClient adb) {
            this.c = c;
            this.adb = adb;
        }

        String go() throws IOException {
            String art = Config.artPackage(c);
            if (art.length() == 0) throw new Stop("Art Mode isn't learned yet");
            if (!adb.shell("dumpsys power | grep -m1 mWakefulness=").contains("Awake")) throw new Stop("the TV is asleep");
            if (!adb.shell("dumpsys activity activities | grep -m1 mResumedActivity").contains(art + "/")) {
                throw new Stop("Art Mode isn't on screen");
            }
            openGallery();
            int before = myPhotos();
            if (before > 0) deleteAll(before);
            String url = openUpload(myPhotos());
            int sent = upload(url);
            key("BACK"); // closes "Import completed"
            ImmichStore.get(c).markDelivered();
            return "deleted " + before + ", sent " + sent + " pictures";
        }

        /** Art Mode's gallery, on Photo Collections > My Photos, focus on that tab. */
        private void openGallery() throws IOException {
            // From wherever Art Mode is: the picture (OK opens the gallery), or something left open
            // (a menu, the photo grid, a dialog; Back closes it).
            List<Node> ui = ui();
            for (int i = 0; i < 6; i++) {
                if (somethingOpen(ui)) {
                    key("BACK", 1500); // a menu, the grid or a dialog: even over the gallery
                } else if (byText(ui, "Photo Collections") != null) {
                    break;
                } else if (focused(ui) == null) {
                    key("DPAD_CENTER", 1800);
                } else {
                    throw new Stop("Art Mode shows something unexpected");
                }
                ui = ui();
            }
            if (byText(ui, "Photo Collections") == null) throw new Stop("Art Mode's gallery didn't open");
            for (int i = 0; i < 8; i++) {
                ui = ui();
                Node pc = byText(ui, "Photo Collections");
                Node f = focused(ui);
                if (pc == null || f == null) throw new Stop("lost track of the gallery");
                Log.i(Config.TAG, "refresh: tab focus " + f.bounds.toShortString() + ", Photo Collections "
                        + pc.bounds.toShortString() + (pc.selected ? " selected" : ""));
                // On the tab itself (focused), or already chosen with focus further down.
                if (f.bounds.contains(pc.bounds)) {
                    key("DPAD_DOWN", 1800);
                    break;
                }
                if (pc.selected && f.bounds.top > pc.bounds.bottom + 20) break;
                if (f.bounds.top > pc.bounds.bottom + 20) key("DPAD_UP");
                else key(f.bounds.centerX() < pc.bounds.centerX() ? "DPAD_RIGHT" : "DPAD_LEFT");
            }
            for (int i = 0; i < 6; i++) {
                ui = ui();
                Node mp = byPrefix(ui, "My Photos");
                Node f = focused(ui);
                if (mp == null || f == null) {
                    // The row can take a moment to fill after switching tabs.
                    if (i < 3) {
                        pause(1500);
                        continue;
                    }
                    throw new Stop("no My Photos in Photo Collections");
                }
                if (f.bounds.contains(mp.bounds)) return;
                key("DPAD_LEFT");
            }
            throw new Stop("couldn't get to My Photos");
        }

        /** A menu, dialog or Art Mode's photo grid: things Back closes. */
        private static boolean somethingOpen(List<Node> ui) {
            return byPrefix(ui, "Do you want to exit") != null || byId(ui, "lv_popup_menu_list") != null
                    || byId(ui, "tv_spinner_select_text") != null || byId(ui, "dialog_title") != null
                    || byId(ui, "qr_image_card_view") != null || byId(ui, "phone_input_title") != null
                    || byId(ui, "title_usb_select") != null;
        }

        /** After a failed run: close whatever it left open, so nobody finds a menu on the TV. */
        void tidy() {
            try {
                for (int i = 0; i < 3; i++) {
                    List<Node> ui = ui();
                    if (!somethingOpen(ui)) return;
                    key("BACK", 1500);
                }
            } catch (IOException ignored) {
                // nothing more to do
            }
        }

        private int myPhotos() throws IOException {
            Node mp = byPrefix(ui(), "My Photos");
            Matcher m = mp == null ? null : Pattern.compile("\\((\\d+)\\)").matcher(mp.text);
            if (m == null || !m.find()) throw new Stop("can't read the My Photos count");
            return Integer.parseInt(m.group(1));
        }

        /** Edit > Delete All > Confirm, from the My Photos tab; back on the tab afterwards. */
        private void deleteAll(int before) throws IOException {
            key("DPAD_DOWN");
            key("DPAD_DOWN", 2000);
            List<Node> ui = ui();
            if (byId(ui, "tv_spinner_select_text") == null) throw new Stop("My Photos' grid didn't open");
            key("DPAD_UP");
            key("DPAD_RIGHT");
            Node f = focused(ui());
            if (f == null || !"cl_spinner_root".equals(f.id)) throw new Stop("couldn't reach Edit");
            key("DPAD_CENTER");
            for (int i = 0; ; i++) {
                ui = ui();
                Node sel = null;
                for (Node n : ui) if ("item_spinner_text".equals(n.id) && n.selected) sel = n;
                if (sel != null && "Delete All".equals(sel.text)) break;
                if (i >= 6 || byText(ui, "Delete All") == null) throw new Stop("no Delete All in Edit");
                key("DPAD_DOWN");
            }
            key("DPAD_CENTER", 1800);
            ui = ui();
            f = focused(ui);
            if (byId(ui, "dialog_title") == null || f == null || !"button_conform".equals(f.id)) {
                key("BACK");
                throw new Stop("Delete All didn't ask to confirm as expected");
            }
            key("DPAD_CENTER", 4000); // Confirm
            for (int i = 0; i < 10 && myPhotosOrMinus() >= before; i++) pause(2000);
            int after = myPhotosOrMinus();
            if (after < 0 || after >= before) throw new Stop("Delete All didn't delete (" + before + " still there)");
            // Back from the grid to the gallery's rows.
            if (byId(ui(), "tv_spinner_select_text") != null) key("BACK", 1500);
            openGallery();
        }

        private int myPhotosOrMinus() {
            try {
                return myPhotos();
            } catch (IOException e) {
                return -1;
            }
        }

        /** The "+" tile, then "Scan and upload photos"; returns the address Art Mode logged. */
        private String openUpload(int inRow) throws IOException {
            key("DPAD_DOWN");
            for (int i = 0; i < 4; i++) {
                List<Node> ui = ui();
                Node add = byId(ui, "add_photo");
                Node f = focused(ui);
                if (add != null && f != null && f.bounds.contains(add.bounds)) break;
                // With My Photos empty the row holds only the + tile, at its start.
                if (add == null && inRow == 0 && f != null && f.bounds.left < 120 && f.bounds.top > 800) break;
                if (i == 3) throw new Stop("couldn't reach the + tile");
                // The + is the row's first tile; one run of Left presses gets there.
                adb.shell("for i in $(seq 1 " + (inRow + 3) + "); do input keyevent 21; done");
            }
            key("DPAD_CENTER", 2500);
            List<Node> ui = ui();
            // On some states "+" first asks where from: Upload from mobile / Upload from USB.
            Node mobile = byText(ui, "Upload from mobile");
            if (mobile != null) {
                for (int i = 0; i < 3; i++) {
                    Node f = focused(ui);
                    if (f != null && f.bounds.contains(mobile.bounds)) break;
                    key("DPAD_LEFT");
                    ui = ui();
                }
                Node f = focused(ui);
                if (f == null || !f.bounds.contains(mobile.bounds)) throw new Stop("couldn't choose Upload from mobile");
                key("DPAD_CENTER", 2500);
                ui = ui();
            }
            if (byText(ui, "Scan and upload photos") == null && byId(ui, "qr_image_card_view") == null) {
                throw new Stop("the add-from-phone screen didn't open");
            }
            String url = adb.shell("logcat -d -t 3000 | grep -oE 'http://[0-9.]+:[0-9]+/[0-9A-Za-z]+' | tail -1").trim();
            if (!url.startsWith("http://")) throw new Stop("Art Mode's upload address isn't in the log");
            return url;
        }

        // ------------------------------------------------------------ screen and keys

        private void key(String name) throws IOException {
            key(name, 1300);
        }

        private void key(String name, long waitMs) throws IOException {
            String out = adb.shell("input keyevent KEYCODE_" + name).trim();
            Log.i(Config.TAG, "refresh: " + name + (out.length() > 0 ? " -> " + out : ""));
            pause(waitMs);
        }

        private List<Node> ui() throws IOException {
            for (int attempt = 0; ; attempt++) {
                try {
                    return readScreen();
                } catch (Stop e) {
                    // A read can come back empty while the screen is changing.
                    if (attempt >= 3) throw e;
                    pause(1500);
                }
            }
        }

        /**
         * Art Mode's screen through Canvas's own accessibility service (the overlay), in-process.
         * uiautomator would do the same, but each of its dumps suspends other accessibility
         * services, which unbinds the overlay mid-step and disturbs Art Mode's gallery.
         */
        private List<Node> readScreen() throws IOException {
            Overlay o = Overlay.get();
            if (o == null) throw new Stop("the overlay service is off");
            String art = Config.artPackage(c);
            android.view.accessibility.AccessibilityNodeInfo root = null;
            for (android.view.accessibility.AccessibilityWindowInfo w : o.getWindows()) {
                android.view.accessibility.AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null && art.equals(r.getPackageName().toString())) {
                    if (root == null || w.isActive()) root = r;
                }
            }
            if (root == null) throw new Stop("couldn't read the screen");
            List<Node> out = new ArrayList<Node>();
            List<android.view.accessibility.AccessibilityNodeInfo> todo = new ArrayList<android.view.accessibility.AccessibilityNodeInfo>();
            todo.add(root);
            while (!todo.isEmpty()) {
                android.view.accessibility.AccessibilityNodeInfo n = todo.remove(0);
                Node x = new Node();
                CharSequence t = n.getText();
                x.text = t == null ? "" : t.toString();
                String id = n.getViewIdResourceName();
                x.id = id == null ? "" : id.substring(id.indexOf('/') + 1);
                x.focused = n.isFocused();
                x.selected = n.isSelected();
                n.getBoundsInScreen(x.bounds);
                if (n.isVisibleToUser()) out.add(x);
                for (int i = 0; i < n.getChildCount(); i++) {
                    android.view.accessibility.AccessibilityNodeInfo ch = n.getChild(i);
                    if (ch != null) todo.add(ch);
                }
            }
            if (out.isEmpty()) throw new Stop("couldn't read the screen");
            StringBuilder b = new StringBuilder();
            for (Node x : out) {
                if (x.text.length() > 0 || x.focused || x.selected) {
                    b.append('[').append(x.id).append(':').append(x.text).append(x.focused ? " F" : "")
                            .append(x.selected ? " S" : "").append(' ').append(x.bounds.toShortString()).append("] ");
                }
            }
            lastScreen = b.toString();
            return out;
        }

        private static Node byText(List<Node> ui, String text) {
            for (Node n : ui) if (text.equals(n.text)) return n;
            return null;
        }

        private static Node byPrefix(List<Node> ui, String prefix) {
            for (Node n : ui) if (n.text.startsWith(prefix)) return n;
            return null;
        }

        private static Node byId(List<Node> ui, String id) {
            for (Node n : ui) if (id.equals(n.id)) return n;
            return null;
        }

        private static Node focused(List<Node> ui) {
            for (Node n : ui) if (n.focused) return n;
            return null;
        }

        private static void pause(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // ------------------------------------------------------------ upload

        /**
         * Photos first, then paintings, in batches of 50 (the page's limit), like ./install.sh upload.
         * Rewrites the folder's ".uploaded" record, since Art Mode now holds exactly these.
         */
        private int upload(String url) throws IOException {
            String base = url.endsWith("/") ? url : url + "/";
            File dir = Config.photoDir(c);
            File[] all = dir.listFiles();
            List<File> files = new ArrayList<File>();
            if (all != null) {
                Arrays.sort(all);
                for (File f : all) if (f.getName().startsWith(ImmichStore.PREFIX) && f.getName().endsWith(".jpg")) files.add(f);
                for (File f : all) if (f.getName().startsWith("canvas-") && f.getName().endsWith(".jpg")) files.add(f);
            }
            StringBuilder record = new StringBuilder();
            int sent = 0;
            for (int b = 0; b < files.size(); b += 50) {
                List<File> batch = files.subList(b, Math.min(files.size(), b + 50));
                post(base + "start", "fileCount", String.valueOf(batch.size()), null);
                for (File f : batch) {
                    if ("success.".equals(post(base + "upload", "data", null, f))) {
                        record.append(f.getName()).append('\n');
                        sent++;
                    }
                }
            }
            OutputStream o = new FileOutputStream(new File(dir, ".uploaded"));
            try {
                o.write(record.toString().getBytes("UTF-8"));
            } finally {
                o.close();
            }
            if (sent == 0 && !files.isEmpty()) throw new Stop("Art Mode took none of the pictures");
            return sent;
        }

        /** A multipart/form-data POST of one text field or one JPEG, as the phone page sends. */
        private static String post(String url, String field, String value, File file) throws IOException {
            String boundary = "----canvas" + System.nanoTime();
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(8000);
            h.setReadTimeout(90_000);
            h.setDoOutput(true);
            h.setRequestMethod("POST");
            h.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field + "\""
                    + (file != null ? "; filename=\"" + file.getName() + "\"\r\nContent-Type: image/jpeg" : "") + "\r\n\r\n";
            byte[] body = file != null ? ArtStore.readAll(new java.io.FileInputStream(file)) : value.getBytes("UTF-8");
            byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes("UTF-8");
            byte[] headBytes = head.getBytes("UTF-8");
            h.setFixedLengthStreamingMode(headBytes.length + body.length + tail.length);
            OutputStream o = h.getOutputStream();
            try {
                o.write(headBytes);
                o.write(body);
                o.write(tail);
            } finally {
                o.close();
            }
            try {
                if (h.getResponseCode() / 100 != 2) throw new IOException(url + " returned HTTP " + h.getResponseCode());
                return new String(ArtStore.readAll(h.getInputStream()), "UTF-8").trim();
            } finally {
                h.disconnect();
            }
        }
    }
}
