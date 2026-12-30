package app.midnight.queue;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Presentation;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns playback for the whole app: the embedded yout-ube.com WebView, the queue,
 * the media session and notification, and the wake locks that keep audio running
 * while the screen is off or another app is in front.
 */
public final class PlaybackService extends Service {
    interface Listener {
        /** Any playback, queue or status change. Always called on the main thread. */
        void onPlaybackChanged();
    }

    final class LocalBinder extends Binder {
        PlaybackService service() { return PlaybackService.this; }
    }

    /** Commands the visible activity can send after starting the service in the foreground. */
    enum Command { TOGGLE, PLAY, PAUSE, NEXT, PREVIOUS, STOP }

    static final String ACTION_PLAY = "app.midnight.queue.action.PLAY";
    static final String ACTION_PAUSE = "app.midnight.queue.action.PAUSE";
    static final String ACTION_TOGGLE = "app.midnight.queue.action.TOGGLE";
    static final String ACTION_NEXT = "app.midnight.queue.action.NEXT";
    static final String ACTION_PREV = "app.midnight.queue.action.PREV";
    static final String ACTION_STOP = "app.midnight.queue.action.STOP";

    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION_ID = 1042;
    private static final Set<String> ORIGINS = new HashSet<>();
    static {
        for (String h : PlaybackPolicy.PLAYER_HOSTS) ORIGINS.add("https://" + h);
        for (String h : PlaybackPolicy.EMBED_HOSTS) ORIGINS.add("https://" + h);
    }

    private final LocalBinder binder = new LocalBinder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<PlaylistImporter.Track> queue = new ArrayList<>();
    private final ExecutorService artLoader = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> artCache = new LruCache<String, Bitmap>(10 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };

    private Listener listener;
    private WebView player;
    private JavaScriptReplyProxy bridge;
    private String sourceHost = "", playlistTitle = "", activeHost = "", status = "";
    private int current = -1, version;
    private boolean playing, foreground, scriptSupported = true;
    /** What the user last asked for; survives Chromium pausing during a window move. */
    private boolean wantPlaying;
    private long positionMs, durationMs;
    private Bitmap art;
    private String artFor = "";

    // WebView hosting: inside the activity while it is visible, otherwise on a
    // private virtual display whose window stays "visible" after the screen turns off.
    private ViewGroup slot;
    private VirtualDisplay virtualDisplay;
    private Presentation stage;
    private FrameLayout stageContainer;
    private boolean offscreen;

    private MediaSession session;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    // Audio focus is deliberately NOT requested here. Android WebView (Chromium)
    // acquires audio focus for the embedded player by itself as soon as video
    // playback begins and pauses/resumes on focus changes. A second focus client
    // in the same app fights it: whichever requests last makes the other pause,
    // which stopped playback a fraction of a second after pressing Play.
    private boolean sessionPlaying, sessionActive, sessionHasState;
    private long sessionPositionMs, sessionDurationMs;

    private final Runnable startHint = new Runnable() {
        @Override public void run() {
            if (player != null && bridge == null) {
                status = "Still loading " + activeHost + " · Tap the video if it hasn’t started";
                notifyListener();
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Playback controls for the shuffled queue");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);

        PowerManager pm = getSystemService(PowerManager.class);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MidnightQueue:playback");
        wake.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MidnightQueue:stream");
            wifi.setReferenceCounted(false);
        }

        session = new MediaSession(this, "MidnightQueue");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { previous(); }
            @Override public void onStop() { stopPlayback(); }
            @Override public void onSeekTo(long pos) { seekMs(pos); }
        }, handler);
        session.setActive(false);
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService() requires startForeground() promptly; every path
        // below is reached from a visible activity or a notification action.
        String action = intent != null ? intent.getAction() : null;
        if (!foreground) enterForeground();
        if (ACTION_STOP.equals(action)) { stopPlayback(); return START_NOT_STICKY; }
        if (action != null) handleAction(action);
        updateNotification();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        disposePlayer();
        dismissStage();
        releaseLocks();
        if (session != null) { session.setActive(false); session.release(); session = null; }
        artLoader.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- activity API

    void setListener(Listener l) { listener = l; }

    void run(Command command) {
        switch (command) {
            case TOGGLE: toggle(); break;
            case PLAY: play(); break;
            case PAUSE: pause(); break;
            case NEXT: next(); break;
            case PREVIOUS: previous(); break;
            case STOP: stopPlayback(); break;
            default: break;
        }
    }

    /** Shuffled queue handed over by the activity. Starts playing the first track. */
    void setQueue(List<PlaylistImporter.Track> tracks, String host, String title) {
        queue.clear();
        queue.addAll(tracks);
        sourceHost = host;
        playlistTitle = title;
        current = -1;
        version++;
        open(0);
    }

    /** Bumped whenever the queue contents or order change, so the list can rebind. */
    int version() { return version; }

    List<PlaylistImporter.Track> queue() { return queue; }
    String playlistTitle() { return playlistTitle; }
    int currentIndex() { return current; }
    boolean isPlaying() { return playing; }
    long positionMs() { return positionMs; }
    long durationMs() { return durationMs; }
    String status() { return status; }
    boolean hasPlayer() { return player != null; }
    boolean hasBridge() { return bridge != null; }
    boolean scriptSupported() { return scriptSupported; }
    boolean isOffscreen() { return offscreen; }

    /** Shows the live player inside the visible activity. */
    void attachTo(ViewGroup container) {
        slot = container;
        if (player != null) placePlayer();
    }

    /**
     * The activity is being destroyed: keep audio running from the off-screen host.
     * This is deliberately NOT called when the activity merely stops (Home, screen off),
     * because moving the WebView between windows makes Chromium pause the video. While
     * stopped, the player stays in the activity and BackgroundWebView hides the window
     * visibility change from Chromium instead.
     */
    void detachFrom(ViewGroup container) {
        if (slot != container) return;
        slot = null;
        if (player == null) return;
        if (!moveToStage()) {
            // Could not create the off-screen display; leaving the WebView attached
            // to the stopped activity is the least-bad option.
            offscreen = false;
            notifyListener();
        }
    }

    boolean reshuffleUpcoming() {
        if (current < 0 || current + 2 > queue.size()) return false;
        Collections.shuffle(queue.subList(current + 1, queue.size()));
        version++;
        notifyListener();
        return true;
    }

    void open(int i) {
        if (i < 0 || i >= queue.size()) return;
        handler.removeCallbacks(startHint);
        disposePlayer();
        current = i;
        playing = false;
        wantPlaying = true;
        positionMs = 0;
        durationMs = 0;
        art = null;
        artFor = "";
        PlaylistImporter.Track t = queue.get(i);
        Uri url = Uri.parse(PlaybackPolicy.watchUrl(sourceHost, t.id));
        activeHost = url.getHost();
        status = "Playback host: " + activeHost;
        if (!ensurePlayer(t.id)) { refreshSession(true); updateNotification(); notifyListener(); return; }
        placePlayer();
        player.loadUrl(url.toString());
        handler.postDelayed(startHint, 14000);
        refreshSession(true);
        updateNotification();
        notifyListener();
    }

    void toggle() {
        if (current < 0 || current >= queue.size()) return;
        if (player == null) { open(current); return; }
        if (bridge == null) {
            status = "Waiting for " + activeHost + " to finish loading…";
            notifyListener();
            return;
        }
        if (playing) { wantPlaying = false; command("pause"); }
        else { wantPlaying = true; command("play"); }
    }

    void play() {
        if (current < 0 || current >= queue.size()) return;
        if (player == null) { open(current); return; }
        wantPlaying = true;
        if (bridge == null) return;
        command("play");
    }

    void pause() {
        wantPlaying = false;
        if (bridge != null && playing) command("pause");
    }

    void next() {
        if (current + 1 < queue.size()) open(current + 1);
    }

    void previous() {
        if (current > 0) open(current - 1);
    }

    void seekTo(int permille) {
        if (bridge != null) command("seek:" + Math.max(0, Math.min(1000, permille)));
    }

    void seekMs(long ms) {
        if (durationMs > 0) seekTo((int) (1000L * Math.max(0, Math.min(ms, durationMs)) / durationMs));
    }

    /** Ends the listening session: frees the player, locks, notification and session. */
    void stopPlayback() {
        handler.removeCallbacks(startHint);
        disposePlayer();
        playing = false;
        wantPlaying = false;
        current = -1;
        positionMs = 0;
        durationMs = 0;
        status = "";
        releaseLocks();
        if (session != null) session.setActive(false);
        sessionActive = false;
        sessionHasState = false;
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
        notifyListener();
        stopSelf();
    }

    // ---------------------------------------------------------------- actions

    private void handleAction(String action) {
        switch (action) {
            case ACTION_PLAY: play(); break;
            case ACTION_PAUSE: pause(); break;
            case ACTION_TOGGLE: toggle(); break;
            case ACTION_NEXT: next(); break;
            case ACTION_PREV: previous(); break;
            case ACTION_STOP: stopPlayback(); break;
            default: break;
        }
    }

    // ---------------------------------------------------------------- WebView

    private boolean ensurePlayer(String videoId) {
        if (player != null) return true;
        final WebView w;
        try {
            Context themed = new ContextThemeWrapper(this, android.R.style.Theme_Material_NoActionBar);
            w = new BackgroundWebView(themed);
        } catch (RuntimeException | LinkageError e) {
            status = "Android System WebView is unavailable. Update it and try again.";
            return false;
        }
        player = w;
        w.setBackgroundColor(0xff0b0b0c);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, false);
        w.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView view, String pageTitle) {
                if (view != player || pageTitle == null) return;
                String lower = pageTitle.toLowerCase(Locale.ROOT);
                if (lower.contains("one moment") || lower.contains("just a moment")) {
                    status = "Verifying " + activeHost + "…";
                } else if (status.startsWith("Verifying ")) {
                    status = "Playback host: " + activeHost;
                } else return;
                notifyListener();
            }
        });
        w.setWebViewClient(new WebViewClient() {
            private boolean identifiedEmbed;
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                if (v != player || !r.isForMainFrame()) return false;
                Uri target = r.getUrl();
                if (!topAllowed(target, videoId)) return true;
                if ("/embed/".concat(videoId).equals(target.getPath()) && !identifiedEmbed) {
                    identifiedEmbed = true;
                    // The third-party site adds loop=1. Remove it so the HTML5 player
                    // reports the real end of the track and the shuffled queue advances.
                    String referer = "https://" + getPackageName() + "/";
                    v.loadUrl(PlaybackPolicy.cleanEmbedUrl(target.getHost(), videoId), Collections.singletonMap("Referer", referer));
                    return true;
                }
                return false;
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (v != player || !r.isForMainFrame()) return;
                status = "Could not load " + activeHost + ". Retry or choose Next.";
                notifyListener();
            }
            @Override public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse e) {
                if (v != player || !r.isForMainFrame()) return;
                status = "Playback host returned HTTP " + e.getStatusCode() + ". Try Next.";
                notifyListener();
            }
        });
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addWebMessageListener(w, "MidnightBridge", ORIGINS, (v, msg, origin, main, reply) -> {
                if (v == player && ORIGINS.contains(origin.toString())) event(msg.getData(), reply);
            });
            WebViewCompat.addDocumentStartJavaScript(w, PlayerScript.observer(videoId), ORIGINS);
            scriptSupported = true;
        } else {
            scriptSupported = false;
        }
        return true;
    }

    private static boolean topAllowed(Uri u, String videoId) {
        return "https".equalsIgnoreCase(u.getScheme())
                && (u.getPort() == -1 || u.getPort() == 443)
                && u.getUserInfo() == null
                && PlaybackPolicy.isAllowed(u.getScheme(), u.getHost(), u.getPath(), videoId);
    }

    private void disposePlayer() {
        handler.removeCallbacks(startHint);
        bridge = null;
        playing = false;
        // The next WebView is placed again by placePlayer(); a reused off-screen
        // stage is still showing, so the replacement goes straight back into it.
        offscreen = false;
        WebView old = player;
        player = null;
        if (old == null) return;
        detach(old);
        try { old.stopLoading(); old.destroy(); } catch (RuntimeException ignored) {}
    }

    private static void detach(View v) {
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    /** Puts the live player in the activity when visible, otherwise on the off-screen stage. */
    private void placePlayer() {
        if (player == null) return;
        if (slot != null) {
            if (player.getParent() == slot && !offscreen) {
                // Already live in the activity: never remove and re-add it, because a
                // window change makes Chromium pause the video.
                notifyListener();
                return;
            }
            final boolean wasPlaying = playing && wantPlaying;
            ViewGroup oldParent = player.getParent() instanceof ViewGroup ? (ViewGroup) player.getParent() : null;
            if (oldParent != null) oldParent.removeView(player);
            dismissStage();
            slot.removeAllViews();
            slot.addView(player, new FrameLayout.LayoutParams(-1, -1));
            offscreen = false;
            // Chromium pauses media while a WebView changes windows. If this track
            // was playing, nudge it back to playing once it is in the activity window.
            if (wasPlaying) handler.postDelayed(() -> { if (bridge != null && player != null && !offscreen && wantPlaying) command("play"); }, 450);
        } else if (!offscreen) {
            moveToStage();
        }
        notifyListener();
    }

    /**
     * Hosts the WebView in a Presentation on a private virtual display. Its window
     * stays visible when the phone's screen turns off, so Chromium keeps decoding
     * audio even though the activity and its window are gone.
     */
    private boolean moveToStage() {
        if (player == null) return false;
        final boolean wasPlaying = playing && wantPlaying;
        ViewGroup oldParent = player.getParent() instanceof ViewGroup ? (ViewGroup) player.getParent() : null;
        try {
            if (stage == null) {
                DisplayManager dm = getSystemService(DisplayManager.class);
                int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
                VirtualDisplay display = dm.createVirtualDisplay("MidnightQueuePlayer", 640, 360, 160, null, flags);
                if (display == null || display.getDisplay() == null) return false;
                Context themed = new ContextThemeWrapper(this, android.R.style.Theme_Material_NoActionBar);
                Presentation created = new Presentation(themed, display.getDisplay());
                FrameLayout container = new FrameLayout(themed);
                created.setContentView(container, new ViewGroup.LayoutParams(-1, -1));
                virtualDisplay = display;
                stage = created;
                stageContainer = container;
            }
            if (!stage.isShowing()) stage.show();
            if (player.getParent() != stageContainer) {
                if (oldParent != null) oldParent.removeView(player);
                stageContainer.addView(player, new FrameLayout.LayoutParams(-1, -1));
            }
            offscreen = true;
            // Chromium may pause the video the moment its old window goes away.
            // Ask the page to resume if this track was playing a moment ago.
            if (wasPlaying) handler.postDelayed(() -> { if (bridge != null && player != null && offscreen && wantPlaying) command("play"); }, 450);
            return true;
        } catch (RuntimeException | LinkageError e) {
            // Put the WebView back where it was so it is never left detached.
            if (player.getParent() == null) {
                try {
                    if (oldParent != null && oldParent != stageContainer) oldParent.addView(player, new FrameLayout.LayoutParams(-1, -1));
                    else if (slot != null) slot.addView(player, new FrameLayout.LayoutParams(-1, -1));
                } catch (RuntimeException ignored) {}
            }
            if (player.getParent() != stageContainer) dismissStage();
            offscreen = player.getParent() == stageContainer;
            return false;
        }
    }

    /** Dismisses the off-screen host. The caller must have taken the player out first. */
    private void dismissStage() {
        if (stageContainer != null) stageContainer.removeAllViews();
        if (stage != null) {
            try { stage.dismiss(); } catch (RuntimeException ignored) {}
        }
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (RuntimeException ignored) {}
        }
        virtualDisplay = null;
        stage = null;
        stageContainer = null;
        offscreen = false;
    }

    private void command(String s) {
        if (bridge == null) return;
        try { bridge.postMessage(s); }
        catch (RuntimeException e) { bridge = null; }
    }

    // ---------------------------------------------------------------- player events

    private void event(String data, JavaScriptReplyProxy reply) {
        if (data == null || data.length() > 120 || reply == null) return;
        if ("end".equals(data)) {
            if (bridge == null || !bridge.equals(reply)) return;
            endOfTrack();
            return;
        }
        String[] a = data.split("\\|");
        if (a.length != 4 || !"state".equals(a[0])) return;
        try {
            double at = Double.parseDouble(a[2]), total = Double.parseDouble(a[3]);
            if (!Double.isFinite(at) || !Double.isFinite(total) || total <= 0) return;
            boolean first = bridge == null;
            bridge = reply;
            handler.removeCallbacks(startHint);
            positionMs = (long) (at * 1000);
            durationMs = (long) (total * 1000);
            boolean nowPlaying = "1".equals(a[1]);
            if (nowPlaying) wantPlaying = true;
            if (nowPlaying != playing) {
                playing = nowPlaying;
                if (playing) { onPlaybackStarted(); }
                else { onPlaybackPaused(); }
            }
            if (first && status.startsWith("Playback host: ") && !status.contains(" · ")) status = "Playback host: " + activeHost;
            if (playing || first) refreshSession(false);
            notifyListener();
        } catch (NumberFormatException ignored) {}
    }

    private void endOfTrack() {
        if (current + 1 < queue.size()) { open(current + 1); return; }
        playing = false;
        wantPlaying = false;
        status = "End of the queue.";
        releaseLocks();
        refreshSession(true);
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
        if (session != null) session.setActive(false);
        sessionActive = false;
        sessionHasState = false;
        notifyListener();
        stopSelf();
    }

    private void onPlaybackStarted() {
        acquireLocks();
        if (session != null) session.setActive(true);
        refreshSession(true);
        updateNotification();
    }

    private void onPlaybackPaused() {
        releaseLocks();
        refreshSession(true);
        updateNotification();
    }

    // ---------------------------------------------------------------- wake locks

    private void acquireLocks() {
        try { if (wake != null && !wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L); } catch (RuntimeException ignored) {}
        try { if (wifi != null && !wifi.isHeld()) wifi.acquire(); } catch (RuntimeException ignored) {}
    }

    private void releaseLocks() {
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (RuntimeException ignored) {}
    }

    // ---------------------------------------------------------------- session + notification

    private PlaylistImporter.Track currentTrack() {
        return current >= 0 && current < queue.size() ? queue.get(current) : null;
    }

    private void refreshSession(boolean force) {
        if (session == null) return;
        if (current < 0 || current >= queue.size()) return;
        long now = SystemClock.elapsedRealtime();
        boolean moved = Math.abs(positionMs - sessionPositionMs) >= 1000 || durationMs != sessionDurationMs;
        if (force || playing != sessionPlaying || moved || !sessionHasState) {
            int state = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP;
            PlaybackState.Builder b = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, positionMs, playing ? 1f : 0f, now);
            session.setPlaybackState(b.build());
            sessionPlaying = playing;
            sessionPositionMs = positionMs;
            sessionDurationMs = durationMs;
            sessionHasState = true;
        }
        PlaylistImporter.Track t = currentTrack();
        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, playlistTitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        session.setMetadata(m.build());
        if (!sessionActive) { session.setActive(true); sessionActive = true; }
        if (force) loadArt(t);
    }

    private void loadArt(PlaylistImporter.Track t) {
        String url = t.thumb;
        if (url == null || url.isEmpty()) { art = null; return; }
        Bitmap cached = artCache.get(url);
        if (cached != null) { art = cached; applyArt(t); return; }
        if (url.equals(artFor)) return;
        artFor = url;
        art = null;
        Uri uri = Uri.parse(url);
        String h = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || h == null
                || !(h.equals("i.ytimg.com") || h.matches("i[1-9]\\.ytimg\\.com"))) return;
        artLoader.execute(() -> {
            Bitmap bmp = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(6500);
                c.setReadTimeout(6500);
                if (c.getResponseCode() == 200) {
                    try (InputStream in = c.getInputStream()) {
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = 2;
                        bmp = BitmapFactory.decodeStream(in, null, opts);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            if (bmp == null) return;
            artCache.put(url, bmp);
            final Bitmap done = bmp;
            handler.post(() -> {
                PlaylistImporter.Track now = currentTrack();
                if (now != null && url.equals(now.thumb)) { art = done; applyArt(now); }
            });
        });
    }

    private void applyArt(PlaylistImporter.Track t) {
        if (session != null && t == currentTrack()) {
            MediaMetadata.Builder m = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, playlistTitle)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
            if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
            session.setMetadata(m.build());
        }
        updateNotification();
    }

    private PendingIntent serviceIntent(String action, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getForegroundService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        PlaylistImporter.Track t = currentTrack();
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_note)
                .setContentTitle(t != null ? t.title : "Midnight Queue")
                .setContentText(t != null ? t.artist : "Shuffled playlist playback")
                .setContentIntent(openAppIntent())
                .setDeleteIntent(serviceIntent(ACTION_STOP, 6))
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT);
        if (art != null) b.setLargeIcon(art);

        Notification.Action prev = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_prev), "Previous", serviceIntent(ACTION_PREV, 1)).build();
        Notification.Action toggle = new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? R.drawable.ic_pause : R.drawable.ic_play),
                playing ? "Pause" : "Play", serviceIntent(ACTION_TOGGLE, 2)).build();
        Notification.Action next = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_next), "Next", serviceIntent(ACTION_NEXT, 3)).build();
        b.addAction(prev).addAction(toggle).addAction(next);
        Notification.MediaStyle style = new Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2);
        if (session != null) style.setMediaSession(session.getSessionToken());
        b.setStyle(style);
        return b.build();
    }

    private void enterForeground() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIFICATION_ID, n);
            foreground = true;
        } catch (RuntimeException ignored) {}
    }

    private void updateNotification() {
        if (!foreground) return;
        try { getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification()); }
        catch (RuntimeException ignored) {}
    }

    private void notifyListener() {
        if (listener != null) listener.onPlaybackChanged();
    }
}
