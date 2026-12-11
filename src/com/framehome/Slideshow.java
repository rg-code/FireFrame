package com.framehome;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.Date;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen photos from {@link PhotoStore}, alternating with paintings from {@link ArtStore} when
 * both are available. Each one crossfades in. Photos drift slowly (landscape ones fill the screen,
 * portrait ones sit centred on black) with the place in the lower left and the date they were taken
 * in small type under the clock; paintings are
 * shown still, covering at least three quarters of the screen (whole when that's enough, else
 * enlarged and trimmed: see {@link ArtStore#displayScale}), with their title, artist and one
 * sentence about them. Photos, paintings and (with videos on) Immich videos take strict turns while
 * they're available: photo, painting, video. Videos play muted and full screen to the end, under
 * the clock and caption, and the next picture fades in over their last frame. The time and the
 * weather are in the lower right. The next picture is fetched while the current one is on screen.
 * Used by the screensaver and by its preview.
 */
final class Slideshow {
    /** Lets the screensaver react when there is nothing to show (see {@link ImmichDream}). */
    interface Host {
        /** Called once, if the first photo can't be shown. Return true if the host takes over. */
        boolean onNothingToShow(String why);
    }

    private static volatile int runningCount;

    static boolean isRunning() {
        return runningCount > 0;
    }

    private static final long FADE_MS = 1600;
    // A video that hasn't started by then is skipped.
    private static final long VIDEO_START_MS = 20_000;
    private static final int PHOTO = 0, ART = 1, VIDEO = 2;
    private static final long RETRY_MS = 60_000;
    private static final int PAPER = 0xFFF2F2F0;

    private final Context context;
    private final PhotoStore store;
    private final ArtStore art;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Random random = new Random();

    private final FrameLayout root;
    private final FrameLayout stage;
    private final ImageView[] layers = new ImageView[2];
    private final FitTextureView video;
    private MediaPlayer player;

    /**
     * Where videos play: a TextureView, so Android draws each frame itself, applying the video's
     * rotation and scaling it to this view. A SurfaceView (VideoView) hands the frames to Fire OS's
     * hardware video layer, which drew some phone videos (Immich's re-encoded copies, with a
     * rotation flag) sideways and stretched over the whole screen. The view is sized from the
     * video's shape as Immich reports it until the player opens the file, then from the player's
 * size, which is the shape its frames are drawn in.
     */
    private static final class FitTextureView extends TextureView implements TextureView.SurfaceTextureListener {
        private int aspectW, aspectH;
        Surface surface;

        FitTextureView(Context c) {
            super(c);
            setOpaque(false);
            setSurfaceTextureListener(this);
        }

        void setAspect(int w, int h) {
            aspectW = w;
            aspectH = h;
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
            if (aspectW > 0 && aspectH > 0) {
                if ((long) w * aspectH > (long) h * aspectW) w = (int) ((long) h * aspectW / aspectH);
                else h = (int) ((long) w * aspectH / aspectW);
            }
            setMeasuredDimension(w, h);
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
            surface = new Surface(st);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            if (surface != null) surface.release();
            surface = null;
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
        }
    }

    private void releasePlayer() {
        MediaPlayer p = player;
        player = null;
        if (p == null) return;
        try {
            p.reset();
        } catch (RuntimeException ignored) {
            // releasing anyway
        }
        p.release();
    }
    private final Animator[] drifts = new Animator[2];
    private final TextView caption;
    private final LinearLayout card;
    private final TextView cardTitle;
    private final TextView cardArtist;
    private final TextView cardCaption;
    private final TextView clock;
    private final TextView weather;
    private final TextView taken;  // a photo's or video's date, small, under the weather
    private final TextView message;

    private final Host host;
    private ExecutorService io;
    private boolean running;
    private boolean shownAny;
    private boolean askedHost;
    private int front;
    private long nextDue;
    private int lastKind = VIDEO; // so the first is a photo
    // Alternation with Aerial Views' videos (see Alternator): whose turn it is, and until when.
    private boolean aerialTurn;
    private long turnEnds;
    private Runnable pending;     // shows the next picture once nextDue has passed
    private boolean videoActive;  // a video is on screen or starting
    private boolean videoDone;
    private String videoId;

    private final Runnable videoStuck = new Runnable() {
        @Override
        public void run() {
            final String id = videoId;
            finishVideo();
            reportVideoFailure(id, "didn't start within " + VIDEO_START_MS / 1000 + " s");
        }
    };

    // Playing but not moving (a stalled stream without an error): skip it rather than leave a
    // frozen frame on screen.
    private int lastPosition = -1;
    private int stalledChecks;
    private final Runnable videoProgress = new Runnable() {
        @Override
        public void run() {
            if (!videoActive || videoDone) return;
            int pos;
            try {
                pos = player == null ? -1 : player.getCurrentPosition();
            } catch (RuntimeException e) {
                pos = -1;
            }
            stalledChecks = pos == lastPosition ? stalledChecks + 1 : 0;
            lastPosition = pos;
            if (stalledChecks >= 2) {
                final String id = videoId;
                finishVideo();
                reportVideoFailure(id, "stalled at " + pos / 1000 + " s");
                return;
            }
            main.postDelayed(this, 10_000);
        }
    };

    private final Runnable stopVideo = new Runnable() {
        @Override
        public void run() {
            releasePlayer();
            video.setAlpha(0f);
            videoActive = false;
        }
    };

    private final Runnable fetch = new Runnable() {
        @Override
        public void run() {
            fetchNext();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            clock.setText(DateFormat.getTimeFormat(context).format(new Date()));
            refreshWeather();
            long now = System.currentTimeMillis();
            main.postDelayed(this, 60_000 - now % 60_000 + 50);
        }
    };

    Slideshow(Context context) {
        this(context, null);
    }

    Slideshow(Context context, Host host) {
        this.context = context;
        this.host = host;
        this.store = PhotoStore.get(context);
        this.art = ArtStore.get(context);

        root = new FrameLayout(context);
        root.setBackgroundColor(Color.BLACK);

        stage = new FrameLayout(context);
        root.addView(stage, match());

        // Beneath the picture layers: a picture fading out reveals the video, and fading in covers it.
        video = new FitTextureView(context);
        video.setAlpha(0f);
        FrameLayout.LayoutParams vp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        stage.addView(video, vp);
        for (int i = 0; i < 2; i++) {
            ImageView v = new ImageView(context);
            v.setAlpha(0f);
            layers[i] = v;
            stage.addView(v, match());
        }

        // A low gradient so the caption and clock stay legible on bright photos.
        View scrim = new View(context);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[] {0x99000000, 0x00000000}));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(160));
        sp.gravity = Gravity.BOTTOM;
        root.addView(scrim, sp);

        caption = text(15, Typeface.create("serif", Typeface.ITALIC), 0.8f);
        root.addView(caption, corner(Gravity.BOTTOM | Gravity.START));

        card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setVisibility(View.GONE);
        cardTitle = text(20, Typeface.create("serif", Typeface.NORMAL), 0.95f);
        cardArtist = text(13, Typeface.create("sans-serif", Typeface.NORMAL), 0.75f);
        cardArtist.setPadding(0, dp(4), 0, 0);
        cardCaption = text(13, Typeface.create("sans-serif-light", Typeface.NORMAL), 0.7f);
        cardCaption.setPadding(0, dp(6), 0, 0);
        cardCaption.setMaxLines(2);
        cardCaption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        for (TextView t : new TextView[] {cardTitle, cardArtist, cardCaption}) {
            t.setMaxWidth(dp(560));
            card.addView(t);
        }
        root.addView(card, corner(Gravity.BOTTOM | Gravity.START));

        // The time, with the weather just below it in a smaller size.
        LinearLayout time = new LinearLayout(context);
        time.setOrientation(LinearLayout.VERTICAL);
        time.setGravity(Gravity.END);
        clock = text(22, Typeface.create("sans-serif-light", Typeface.NORMAL), 0.8f);
        time.addView(clock);
        weather = text(15, Typeface.create("sans-serif-light", Typeface.NORMAL), 0.8f);
        weather.setGravity(Gravity.CENTER_VERTICAL);
        time.addView(weather);
        taken = text(12, Typeface.create("sans-serif-light", Typeface.NORMAL), 0.6f);
        taken.setPadding(0, dp(4), 0, 0);
        time.addView(taken);
        root.addView(time, corner(Gravity.BOTTOM | Gravity.END));

        message = text(18, Typeface.create("sans-serif", Typeface.NORMAL), 0.75f);
        message.setLineSpacing(0, 1.3f);
        message.setVisibility(View.GONE);
        FrameLayout.LayoutParams mp = corner(Gravity.CENTER_VERTICAL | Gravity.START);
        mp.rightMargin = dp(240);
        root.addView(message, mp);
    }

    View view() {
        return root;
    }

    void start() {
        if (running) return;
        running = true;
        runningCount++;
        io = Executors.newSingleThreadExecutor();
        main.post(tick);
        io.execute(new Runnable() {
            @Override
            public void run() {
                store.syncIfStale();
            }
        });
        nextDue = SystemClock.uptimeMillis();
        aerialTurn = false;
        turnEnds = 0;
        fetchNext();
    }

    void stop() {
        if (!running) return;
        running = false;
        runningCount--;
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        pending = null;
        releasePlayer();
        video.setAlpha(0f);
        videoActive = false;
        for (int i = 0; i < 2; i++) {
            if (drifts[i] != null) drifts[i].cancel();
            layers[i].animate().cancel();
            release(layers[i]);
        }
    }

    private void fetchNext() {
        final int w = root.getWidth() > 0 ? root.getWidth() : 1920;
        final int h = root.getHeight() > 0 ? root.getHeight() : 1080;
        final ExecutorService exec = io;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final PhotoStore.Shown shown = pick(w, h);
                final String empty = shown == null ? store.emptyMessage() : null;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!running) {
                            if (shown != null) shown.recycle();
                            return;
                        }
                        // Checks nextDue when it runs, so a video that ends early (or late) moves it.
                        pending = new Runnable() {
                            @Override
                            public void run() {
                                if (!running) {
                                    if (shown != null) shown.recycle();
                                    return;
                                }
                                long wait = nextDue - SystemClock.uptimeMillis();
                                if (wait > 0) {
                                    main.postDelayed(this, wait);
                                    return;
                                }
                                pending = null;
                                if (shown == null) showEmpty(empty);
                                else show(shown);
                            }
                        };
                        main.post(pending);
                    }
                });
            }
        });
    }

    /** Photos, paintings and videos in turn while they can be shown; otherwise whichever can. */
    private PhotoStore.Shown pick(int w, int h) {
        PhotoStore.Shown s = null;
        int minutes = Alternator.minutes(context);
        if (minutes > 0) {
            // Picked when the one before starts, so a turn ends with the item that crosses the line.
            long now = SystemClock.uptimeMillis();
            if (turnEnds == 0) turnEnds = now + minutes * 60_000L;
            if (now >= turnEnds) {
                aerialTurn = !aerialTurn;
                turnEnds = now + minutes * 60_000L;
            }
            if (aerialTurn) {
                Alternator.Aerial a = Alternator.next(context);
                if (a != null) return PhotoStore.Shown.aerial(a.url, a.name);
                aerialTurn = false; // no aerial videos: Frame carries on
            }
        }
        // Photo, painting, video, in turn. The kind after the one actually picked last, so one that
        // can't be shown right now doesn't put two of another kind in a row; then the others.
        for (int i = 1; i <= 3 && s == null; i++) {
            int kind = (lastKind + i) % 3;
            if (kind == PHOTO) s = store.next(w, h);
            else if (kind == ART) s = art.next(w, h);
            else s = store.nextVideo();
            if (s != null) lastKind = kind;
        }
        return s;
    }

    private void refreshWeather() {
        final ExecutorService exec = io;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                Weather.refreshIfStale(context);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Weather.show(context, weather);
                    }
                });
            }
        });
    }

    private void showEmpty(String text) {
        if (host != null && !shownAny && !askedHost) {
            askedHost = true;
            if (host.onNothingToShow(text)) return;
        }
        message.setText(text);
        message.setVisibility(View.VISIBLE);
        // Nudge the text a little on every retry so a long outage doesn't leave a static image.
        message.setTranslationX(dp(random.nextInt(40)));
        message.setTranslationY(dp(random.nextInt(60) - 30));
        caption.setText("");
        taken.setText("");
        card.setVisibility(View.GONE);
        nextDue = SystemClock.uptimeMillis() + RETRY_MS;
        main.postDelayed(fetch, RETRY_MS);
    }

    private void show(PhotoStore.Shown shown) {
        if (shown.videoId != null) {
            showVideo(shown);
            return;
        }
        shownAny = true;
        message.setVisibility(View.GONE);
        // Coming from a video: its last frame stays under the fade, then it stops.
        main.removeCallbacks(videoStuck);
        if (videoActive) {
            videoDone = true;
            main.removeCallbacks(stopVideo);
            main.postDelayed(stopVideo, FADE_MS + 100);
        }
        final int back = 1 - front;
        final ImageView in = layers[back];
        final ImageView out = layers[front];
        long interval = store.intervalSeconds() * 1000L;

        if (drifts[back] != null) drifts[back].cancel();
        in.animate().cancel();
        release(in);
        boolean portrait = shown.art || shown.bitmap.getHeight() > shown.bitmap.getWidth();
        in.setPadding(0, 0, 0, 0);
        if (shown.art) {
            // At least three quarters of the screen; a trimmed painting keeps more of its top.
            int sw = root.getWidth(), sh = root.getHeight();
            int bw = shown.bitmap.getWidth(), bh = shown.bitmap.getHeight();
            float s = ArtStore.displayScale(bw, bh, sw, sh);
            float dx = (sw - bw * s) / 2f;
            float dy = bh * s > sh ? (sh - bh * s) * 0.35f : (sh - bh * s) / 2f;
            Matrix m = new Matrix();
            m.setScale(s, s);
            m.postTranslate(dx, dy);
            in.setScaleType(ImageView.ScaleType.MATRIX);
            in.setImageBitmap(shown.bitmap);
            in.setImageMatrix(m);
        } else {
            in.setScaleType(portrait ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
            in.setImageBitmap(shown.bitmap);
        }
        in.setScaleX(1f);
        in.setScaleY(1f);
        in.setTranslationX(0f);
        in.setTranslationY(0f);
        in.setAlpha(0f);
        in.bringToFront();
        in.animate().setListener(null).alpha(1f).setDuration(FADE_MS).start();

        if (!portrait && motionAllowed()) {
            float dx = (random.nextFloat() - 0.5f) * 0.05f * root.getWidth();
            float dy = (random.nextFloat() - 0.5f) * 0.05f * root.getHeight();
            AnimatorSet drift = new AnimatorSet();
            drift.playTogether(
                    ObjectAnimator.ofFloat(in, View.SCALE_X, 1f, 1.08f),
                    ObjectAnimator.ofFloat(in, View.SCALE_Y, 1f, 1.08f),
                    ObjectAnimator.ofFloat(in, View.TRANSLATION_X, 0f, dx),
                    ObjectAnimator.ofFloat(in, View.TRANSLATION_Y, 0f, dy));
            drift.setDuration(interval + 2 * FADE_MS);
            drift.setInterpolator(new LinearInterpolator());
            drift.start();
            drifts[back] = drift;
        }

        out.animate().cancel();
        out.animate().alpha(0f).setDuration(FADE_MS).setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                out.animate().setListener(null);
                if (drifts[1 - back] != null) drifts[1 - back].cancel();
                if (running && layers[front] != out) release(out);
            }
        }).start();

        taken.setText(shown.art ? "" : shown.date);
        if (shown.art) {
            caption.setText("");
            cardTitle.setText(shown.title);
            cardArtist.setText(shown.artist);
            cardCaption.setText(shown.caption);
            cardCaption.setVisibility(shown.caption.length() > 0 ? View.VISIBLE : View.GONE);
            fitCard(shown.bitmap.getWidth(), shown.bitmap.getHeight());
            card.setVisibility(View.VISIBLE);
            card.setAlpha(0f);
            card.animate().alpha(1f).setDuration(FADE_MS).start();
        } else {
            card.setVisibility(View.GONE);
            caption.setText(shown.caption);
            caption.setAlpha(0f);
            caption.animate().alpha(0.8f).setDuration(FADE_MS).start();
        }

        front = back;
        nextDue = SystemClock.uptimeMillis() + interval;
        fetchNext();
    }

    /**
     * Streams an Immich video, muted, under the current picture, which fades out once the video
     * starts. Its end (or a failure) shows the next picture at once.
     */
    private void showVideo(final PhotoStore.Shown shown) {
        main.removeCallbacks(stopVideo);
        main.removeCallbacks(videoStuck);
        videoActive = true;
        videoDone = false;
        videoId = shown.videoId;
        final String id = shown.videoId;
        releasePlayer();
        video.setAspect(shown.videoWidth, shown.videoHeight);
        // The next picture waits for the video's end; fetch it meanwhile.
        nextDue = SystemClock.uptimeMillis() + 24L * 60 * 60 * 1000;
        fetchNext();
        if (video.surface == null) {
            finishVideo();
            reportVideoFailure(id, "no video surface yet");
            return;
        }
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer p) {
                if (!running || videoDone || player != mp) return;
                String note = (shown.aerial ? "aerial " + shown.caption : id) + " " + shown.date + ": immich "
                        + shown.videoWidth + "x" + shown.videoHeight + ", player " + p.getVideoWidth() + "x" + p.getVideoHeight();
                Log.i(PhotoStore.TAG, "video " + note);
                store.noteVideo(note);
                // The player's size is the shape its frames will be drawn in (rotation applied), for
                // the file actually served (Immich may serve a re-encoded copy): it wins.
                if (p.getVideoWidth() > 0 && p.getVideoHeight() > 0) video.setAspect(p.getVideoWidth(), p.getVideoHeight());
                main.removeCallbacks(videoStuck);
                lastPosition = -1;
                stalledChecks = 0;
                main.removeCallbacks(videoProgress);
                main.postDelayed(videoProgress, 10_000);
                p.setVolume(0f, 0f);
                p.setLooping(false);
                p.start();
                video.setAlpha(1f);
                shownAny = true;
                message.setVisibility(View.GONE);
                final ImageView out = layers[front];
                if (drifts[front] != null) drifts[front].cancel();
                out.animate().cancel();
                out.animate().alpha(0f).setDuration(FADE_MS).setListener(null).start();
                card.setVisibility(View.GONE);
                caption.setText(shown.caption);
                caption.setAlpha(0f);
                caption.animate().alpha(0.8f).setDuration(FADE_MS).start();
                taken.setText(shown.date);
            }
        });
        mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
            @Override
            public void onVideoSizeChanged(MediaPlayer p, int w, int h) {
                // The player reports the size with rotation applied; it wins over Immich's figure.
                if (player == mp && w > 0 && h > 0) video.setAspect(w, h);
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer p) {
                if (player == mp) finishVideo();
            }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer p, int what, int extra) {
                if (player == mp) {
                    finishVideo();
                    reportVideoFailure(id, "player error " + what + "/" + extra);
                }
                return true;
            }
        });
        try {
            if (shown.aerial) mp.setDataSource(context, Uri.parse(id));
            else mp.setDataSource(context, Uri.parse(store.videoUrl(id)), store.videoHeaders());
            mp.setSurface(video.surface);
            mp.prepareAsync();
        } catch (IOException | RuntimeException e) {
            finishVideo();
            reportVideoFailure(id, "couldn't open: " + e.getMessage());
            return;
        }
        main.postDelayed(videoStuck, VIDEO_START_MS);
    }

    /** The video ended or failed: the next picture now. Stays on its last frame until that fades in. */
    private void finishVideo() {
        if (!videoActive || videoDone) return;
        videoDone = true;
        main.removeCallbacks(videoStuck);
        main.removeCallbacks(videoProgress);
        nextDue = SystemClock.uptimeMillis();
        if (pending != null) {
            main.removeCallbacks(pending);
            main.post(pending);
        }
    }

    private void reportVideoFailure(final String id, final String why) {
        final ExecutorService exec = io;
        if (exec == null || exec.isShutdown() || id == null) return;
        if (id.startsWith("https://")) {
            // An aerial: nothing to do with Immich being reachable.
            Log.w(PhotoStore.TAG, "aerial video didn't play: " + why);
            return;
        }
        exec.execute(new Runnable() {
            @Override
            public void run() {
                store.videoFailed(id, why);
            }
        });
    }

    /**
     * Narrow paintings leave black space at the sides: the card goes there, as wide as that space,
     * so it doesn't cover the painting. Wide ones leave none, and the card sits over the lower left.
     */
    private void fitCard(int bw, int bh) {
        int sw = root.getWidth(), sh = root.getHeight();
        if (sw <= 0 || sh <= 0) return;
        int shownW = Math.min(sw, Math.round(bw * ArtStore.displayScale(bw, bh, sw, sh)));
        int side = (root.getWidth() - shownW) / 2 - dp(48) - dp(24);
        int max = side >= dp(220) ? side : dp(560);
        for (TextView t : new TextView[] {cardTitle, cardArtist, cardCaption}) t.setMaxWidth(max);
        cardCaption.setMaxLines(side >= dp(220) ? 4 : 2);
    }

    private boolean motionAllowed() {
        return Settings.Global.getFloat(context.getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
    }

    private static void release(ImageView v) {
        Drawable d = v.getDrawable();
        v.setImageDrawable(null);
        if (d instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) d).getBitmap();
            if (b != null && !b.isRecycled()) b.recycle();
        }
    }

    private TextView text(int sp, Typeface face, float alpha) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(face);
        t.setTextColor(PAPER);
        t.setAlpha(alpha);
        t.setShadowLayer(dp(6), 0, dp(1), 0xAA000000);
        return t;
    }

    /** Fire TV's title-safe area is 5% in from each edge: 48 x 27 dp on a 960 x 540 dp screen. */
    private FrameLayout.LayoutParams corner(int gravity) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        p.gravity = gravity;
        p.leftMargin = p.rightMargin = dp(48);
        p.topMargin = p.bottomMargin = dp(30);
        return p;
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private int dp(float v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }
}
