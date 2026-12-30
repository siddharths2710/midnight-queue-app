package app.midnight.queue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Pure-Java playback URL rules, kept separate so they can be smoke-tested off-device. */
final class PlaybackPolicy {
    static final Set<String> PLAYER_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "yout-ube.com", "www.yout-ube.com", "m.yout-ube.com", "music.yout-ube.com")));
    static final Set<String> EMBED_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "www.youtube-nocookie.com", "youtube-nocookie.com", "www.youtube.com", "youtube.com")));

    private PlaybackPolicy() {}

    /** Never returns youtube.com: every source host maps to the hyphenated player host. */
    static String playbackHost(String sourceHost) {
        String host = sourceHost == null ? "" : sourceHost.toLowerCase(Locale.ROOT);
        if (host.equals("youtu.be")) return "www.yout-ube.com";
        if (host.equals("youtube.com")) return "yout-ube.com";
        if (host.startsWith("www.")) return "www.yout-ube.com";
        if (host.startsWith("m.")) return "m.yout-ube.com";
        if (host.startsWith("music.")) return "music.yout-ube.com";
        return "www.yout-ube.com";
    }

    static String watchUrl(String sourceHost, String videoId) {
        return "https://" + playbackHost(sourceHost) + "/watch?v=" + videoId;
    }

    static boolean isPlayerHost(String host) {
        return host != null && PLAYER_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    }

    /**
     * Top-level navigation stays on player hosts, or on the single-video embed
     * that the player redirects to. Ordinary youtube.com watch pages are denied.
     */
    static boolean isAllowed(String scheme, String host, String path, String videoId) {
        if (!"https".equalsIgnoreCase(scheme) || host == null || videoId == null) return false;
        String normalized = host.toLowerCase(Locale.ROOT);
        if (PLAYER_HOSTS.contains(normalized)) return true;
        return EMBED_HOSTS.contains(normalized) && ("/embed/" + videoId).equals(path);
    }

    /**
     * The third-party site adds loop=1 to its embed redirect. Dropping it lets
     * the HTML5 video fire "ended" so the app can advance its shuffled queue.
     */
    static String cleanEmbedUrl(String embedHost, String videoId) {
        return "https://" + embedHost + "/embed/" + videoId
                + "?autoplay=1&iv_load_policy=3&rel=0";
    }
}
