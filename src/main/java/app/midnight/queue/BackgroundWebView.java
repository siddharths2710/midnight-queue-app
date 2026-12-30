package app.midnight.queue;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.webkit.WebView;

/**
 * A WebView that never tells Chromium its window became invisible.
 *
 * <p>When the phone screen turns off, when the user presses Home, or when a parent
 * container detaches, Android delivers {@code onWindowVisibilityChanged(GONE)} (or
 * {@code INVISIBLE}) to the WebView. Android WebView forwards that to Chromium, which
 * marks the page hidden: it pauses HTML5 video, fires {@code visibilitychange}, and
 * throttles timers. Playback is owned by {@link PlaybackService} and is meant to keep
 * running, so this subclass keeps reporting {@link View#VISIBLE} to the WebView/Chromium
 * layer, as suggested in the Android WebView documentation for background media.
 */
public final class BackgroundWebView extends WebView {
    public BackgroundWebView(Context context) { super(context); }

    public BackgroundWebView(Context context, AttributeSet attrs) { super(context, attrs); }

    public BackgroundWebView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override public void onWindowVisibilityChanged(int visibility) {
        // Deliberately ignore GONE and turn INVISIBLE into VISIBLE: Chromium then keeps
        // the page visible and the <video> element keeps playing while the screen is off.
        if (visibility != View.GONE) super.onWindowVisibilityChanged(View.VISIBLE);
    }
}
