package com.canvashome;

import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Settings over ADB, so nothing has to be typed with the remote. Shell-only (DUMP permission).
 *
 *   am broadcast -n com.canvashome/.ConfigReceiver
 *       [--es art_component pkg/cls]       Art Mode's activity (./install.sh learn finds it)
 *       [--es photo_dir /sdcard/DIR]       the folder Art Mode's photo collection reads
 *       [--es art on|off] [--ez sync true] paintings in that folder; sync saves some now
 *       [--es immich_url http://HOST:2283 --es immich_key KEY [--es immich_album UUID]]
 *                                          your Immich photos in that folder too ('' album: whole library)
 *       [--es immich_people on|off]        only photos with people in them (redoes the saved ones)
 *       [--ei immich_count 200] [--ei immich_rotate_days 21|0]   how many stay; replace all every N days (0: four a day)
 *       [--ez immich_sync true] [--ez immich_off true]   fetch photos now; forget the server and delete them
 *       [--es mat off|#RRGGBB]             the mat around each painting (existing ones are redone)
 *       [--es schedule 18:00-20:00|off]
 *       [--es key DPAD_DOWN]               the key that moves focus onto the icons
 *       [--ez start true] [--ez sleep true] [--ez tick true]   try Art Mode on, off, or a schedule check
 *       [--es art_home on|off]             Art Mode as the landing screen: Home, power on, Google TV home
 *       [--ez play_videos true]            opens the Immich video player now (as the video icon does)
 *       [--ez adb_setup true]              connects to the TV's own debugging port, so the TV asks once
 *       [--ez art_refresh true]            Delete All in My Photos, then send the current set (minutes)
 *       [--ez art_delivered true]          the current set is already in Art Mode (sent by hand)
 *       [--ez unadmin true]                gives up the device admin, so the app can be uninstalled
 *
 * Changing the folder or the mat removes the paintings and photos saved so far (only Canvas's own
 * files), and art off removes the paintings. The API key is never printed. The result is printed by am as the broadcast's data.
 */
public class ConfigReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        final ArtStore art = ArtStore.get(app);
        final ImmichStore immich = ImmichStore.get(app);
        SharedPreferences.Editor e = Config.prefs(app).edit();
        String error = "";

        String component = intent.getStringExtra("art_component");
        if (component != null) {
            if (ComponentName.unflattenFromString(component.trim()) == null) error += "Not a component: " + component + ". ";
            else e.putString("art_component", component.trim());
        }
        boolean redo = false;
        String dir = intent.getStringExtra("photo_dir");
        if (dir != null && !dir.trim().equals(Config.photoDir(app).getPath())) {
            art.clear();
            immich.clear();
            e.putString("photo_dir", dir.trim());
            redo = true;
        }
        String mat = intent.getStringExtra("mat");
        if (mat != null) {
            art.clear();
            immich.clear();
            e.putString("mat", mat.trim());
            redo = true;
        }
        String key = intent.getStringExtra("key");
        if (key != null) e.putString("key", key.trim().toUpperCase(java.util.Locale.US).replace("KEYCODE_", ""));
        String schedule = intent.getStringExtra("schedule");
        if (schedule != null) {
            if ("off".equals(schedule.trim())) {
                e.putInt("start", -1);
            } else {
                String[] p = schedule.split("-");
                int start = p.length == 2 ? Config.parseMinute(p[0]) : -1;
                int end = p.length == 2 ? Config.parseMinute(p[1]) : -1;
                if (start < 0 || end < 0 || start == end) error += "Schedule should look like 18:00-20:00. ";
                else e.putInt("start", start).putInt("end", end).putString("woke", "");
            }
        }
        e.commit();

        boolean immichOff = intent.getBooleanExtra("immich_off", false);
        if (immichOff) immich.forget();
        String immichUrl = intent.getStringExtra("immich_url");
        if (immichUrl != null && !immichUrl.trim().matches("(?i)https?://.+")) {
            error += "The Immich address should start with http:// or https://. ";
            immichUrl = null;
        }
        if (immichUrl != null || intent.hasExtra("immich_key") || intent.hasExtra("immich_album")) {
            // Synchronized with a running refresh, so only when asked: this is the main thread.
            immich.configure(immichUrl, intent.getStringExtra("immich_key"), intent.getStringExtra("immich_album"));
        }
        int count = intent.getIntExtra("immich_count", -1), days = intent.getIntExtra("immich_rotate_days", -1);
        if (count > 0 || days >= 0) immich.configureRotation(count, days);
        String people = intent.getStringExtra("immich_people");
        if (people != null) immich.setPeopleOnly(!"off".equals(people.trim()));
        final boolean immichSync = !immichOff && (intent.getBooleanExtra("immich_sync", false) || redo || people != null
                || count > 0 || days >= 0
                || immichUrl != null || intent.hasExtra("immich_key") || intent.hasExtra("immich_album"));

        String artMode = intent.getStringExtra("art");
        if (artMode != null) {
            boolean on = !"off".equals(artMode.trim());
            art.setEnabled(on);
            if (!on) art.clear();
        }
        Schedule.arm(app);
        ArtJob.schedule(app);
        Overlay o = Overlay.get();
        if (o != null) o.update();
        if (intent.getBooleanExtra("start", false)) Schedule.wake(app, "asked over ADB");
        if (intent.getBooleanExtra("sleep", false)) Schedule.sleep(app, "asked over ADB");
        if (intent.getBooleanExtra("tick", false)) Schedule.tick(app);
        if (intent.getBooleanExtra("art_delivered", false)) immich.markDelivered();
        String artHome = intent.getStringExtra("art_home");
        if (artHome != null) Config.prefs(app).edit().putBoolean("art_home", !"off".equals(artHome.trim())).commit();
        if (intent.getBooleanExtra("art_refresh", false)) {
            new Thread("canvas-refresh") {
                @Override
                public void run() {
                    ArtModeRefresh.run(app);
                }
            }.start();
        }
        final boolean adbSetup = intent.getBooleanExtra("adb_setup", false);
        if (adbSetup) {
            // Waiting for someone to accept the TV's prompt can take longer than a broadcast may.
            new Thread("canvas-adb") {
                @Override
                public void run() {
                    Log.i(Config.TAG, ArtModeRefresh.setup(app));
                }
            }.start();
        }
        if (intent.getBooleanExtra("play_videos", false)) {
            // Allowed from the background because the overlay's accessibility service is on.
            app.startActivity(new Intent(app, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        if (intent.getBooleanExtra("unadmin", false)) {
            DevicePolicyManager dpm = (DevicePolicyManager) app.getSystemService(Context.DEVICE_POLICY_SERVICE);
            dpm.removeActiveAdmin(new ComponentName(app, Admin.class));
        }

        final boolean sync = intent.getBooleanExtra("sync", false) || redo || "on".equals(artMode);
        final String prefix = error;
        final PendingResult result = goAsync();
        new Thread("canvas-config") {
            @Override
            public void run() {
                String message = prefix;
                if (adbSetup) message += "On the TV, accept \"Allow USB debugging?\" for Canvas (tick Always allow). ";
                // Stay well inside the 60 s a background broadcast may take; the job saves the rest.
                if (immichSync && immich.configured()) {
                    int saved = immich.refresh(12, sync ? 20_000 : 30_000, true);
                    message += "Saved " + saved + " Immich photos now. ";
                }
                if (sync && art.enabled()) {
                    int saved = art.refresh(12, immichSync ? 15_000 : 40_000);
                    message += "Saved " + saved + " paintings now. ";
                }
                message += Status.describe(app);
                Log.i(Config.TAG, message.replace('\n', ' '));
                result.setResultData(message);
                result.finish();
            }
        }.start();
    }
}
