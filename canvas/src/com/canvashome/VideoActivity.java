package com.canvashome;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.VideoView;

import java.util.List;

/**
 * Your Immich videos, full screen and muted, one after another, opened from the overlay's video
 * icon over Art Mode. Right skips to the next one; Back returns to Art Mode. The place and month
 * are in the lower left. A video that won't start within 20 seconds, or stops moving, is skipped.
 */
public class VideoActivity extends Activity {
    private static final long START_MS = 20_000;
    private static final long CHECK_MS = 10_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private VideoView video;
    private TextView caption;
    private TextView message;
    private ImmichStore store;
    private List<ImmichStore.Photo> list;
    private int index = -1;
    private int failuresInARow;
    private int lastPosition = -1;
    private int stalled;
    private boolean resumed;

    private final Runnable stuck = new Runnable() {
        @Override
        public void run() {
            Log.w(Config.TAG, "video didn't start, skipping");
            failed();
        }
    };

    private final Runnable progress = new Runnable() {
        @Override
        public void run() {
            int pos = video.getCurrentPosition();
            stalled = pos == lastPosition ? stalled + 1 : 0;
            lastPosition = pos;
            if (stalled >= 2) {
                Log.w(Config.TAG, "video stalled at " + pos / 1000 + " s, skipping");
                failed();
                return;
            }
            main.postDelayed(this, CHECK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        store = ImmichStore.get(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new VideoView(this);
        if (android.os.Build.VERSION.SDK_INT >= 26) video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
        root.addView(video, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        int pad = dp(48);
        caption = text(15, Typeface.create("serif", Typeface.ITALIC), 0.8f);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
        cp.setMargins(pad, pad, pad, dp(27));
        root.addView(caption, cp);
        message = text(18, Typeface.create("sans-serif", Typeface.NORMAL), 0.75f);
        message.setText("Loading your videos…");
        root.addView(message, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        setContentView(root);

        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mp) {
                main.removeCallbacks(stuck);
                mp.setVolume(0f, 0f);
                mp.setLooping(false);
                failuresInARow = 0;
                message.setVisibility(View.GONE);
                video.start();
                lastPosition = -1;
                stalled = 0;
                main.removeCallbacks(progress);
                main.postDelayed(progress, CHECK_MS);
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                next();
            }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                Log.w(Config.TAG, "video player error " + what + "/" + extra);
                failed();
                return true; // no dialog
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (list != null) {
            next();
            return;
        }
        new Thread("canvas-videos") {
            @Override
            public void run() {
                store.syncIfNoVideos();
                final List<ImmichStore.Photo> v = store.videosShuffled();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        list = v;
                        if (!resumed) return;
                        if (list.isEmpty()) {
                            message.setText(store.configured()
                                    ? "No videos found in Immich for this TV.\nBack returns to Art Mode."
                                    : "Immich isn't set up: ./install.sh immich URL KEY.\nBack returns to Art Mode.");
                            return;
                        }
                        next();
                    }
                });
            }
        }.start();
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacksAndMessages(null);
        video.stopPlayback();
        super.onPause();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
            next();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /**
     * Back to Art Mode explicitly: the player runs in its own task, so finishing alone would land
     * on the Google TV home screen.
     */
    @Override
    public void onBackPressed() {
        android.content.ComponentName art = Config.artComponent(this);
        if (art != null) {
            try {
                startActivity(new android.content.Intent().setComponent(art)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                Log.w(Config.TAG, "couldn't reopen Art Mode: " + e.getMessage());
            }
        }
        finish();
    }

    private void failed() {
        // Several in a row: Immich is probably unreachable. Say so rather than spin.
        if (++failuresInARow >= 5) {
            main.removeCallbacksAndMessages(null);
            video.stopPlayback();
            message.setText("Immich isn't answering at " + store.url() + ".\nBack returns to Art Mode.");
            message.setVisibility(View.VISIBLE);
            caption.setText("");
            return;
        }
        next();
    }

    private void next() {
        if (!resumed || list == null || list.isEmpty()) return;
        main.removeCallbacks(stuck);
        main.removeCallbacks(progress);
        index = (index + 1) % list.size();
        ImmichStore.Photo p = list.get(index);
        caption.setText(p.caption);
        video.setVideoURI(Uri.parse(store.videoUrl(p.id)), store.videoHeaders());
        main.postDelayed(stuck, START_MS);
    }

    private TextView text(int sp, Typeface face, float alpha) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setAlpha(alpha);
        t.setTypeface(face);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setShadowLayer(dp(6), 0, dp(1), 0xB0000000);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
