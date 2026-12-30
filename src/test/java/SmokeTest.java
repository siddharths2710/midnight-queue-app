package app.midnight.queue;

/** Off-device checks for the pure-Java playback rules and the live playlist importer. */
public final class SmokeTest {
    public static void main(String[] args) throws Exception {
        check("www.yout-ube.com".equals(PlaybackPolicy.playbackHost("youtu.be")));
        check("www.yout-ube.com".equals(PlaybackPolicy.playbackHost("www.youtube.com")));
        check("m.yout-ube.com".equals(PlaybackPolicy.playbackHost("m.youtube.com")));
        check("music.yout-ube.com".equals(PlaybackPolicy.playbackHost("music.youtube.com")));
        check("yout-ube.com".equals(PlaybackPolicy.playbackHost("youtube.com")));
        for (String input : new String[]{"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be"}) {
            check(!PlaybackPolicy.playbackHost(input).contains("youtube.com"));
        }

        String id = "dQw4w9WgXcQ";
        check(PlaybackPolicy.isAllowed("https", "www.yout-ube.com", "/watch", id));
        check(PlaybackPolicy.isAllowed("https", "www.yout-ube.com", "/z0f76a1d14fd21a8fb5fd0d03e0fdc3d3cedae52f", id));
        check(PlaybackPolicy.isAllowed("https", "www.youtube-nocookie.com", "/embed/" + id, id));
        check(!PlaybackPolicy.isAllowed("https", "www.youtube.com", "/watch", id));
        check(!PlaybackPolicy.isAllowed("https", "www.youtube.com", "/embed/otherVideo", id));
        check(!PlaybackPolicy.isAllowed("http", "www.yout-ube.com", "/watch", id));
        check(!PlaybackPolicy.isAllowed("https", "yout-ube.com.evil.example", "/watch", id));

        String embed = PlaybackPolicy.cleanEmbedUrl("www.youtube-nocookie.com", id);
        check(embed.startsWith("https://www.youtube-nocookie.com/embed/" + id + "?"));
        check(embed.contains("autoplay=1"));
        check(!embed.contains("loop="));
        String script = PlayerScript.observer(id);
        check(script.contains("\"" + id + "\""));
        check(script.contains("post('end')"));
        check(script.contains("state|"));
        check(!script.contains("loop"));
        check(script.contains("'hidden',false") && script.contains("'visibilityState','visible'"));
        check(script.contains("visibilitychange"));
        System.out.println("Playback rules: OK");

        String[][] playlists = {
                {"PLBCF2DAC6FFB574DE", "short playlist"},
                {"OLAK5uy_kEG0iq936FDRRoBvV-_enV7VUy1LfgMYA", "YouTube Music album via www.youtube.com"},
                {"PL4fGSI1pDJn6O1LS0XSdF3RyO0Rq_LDeI", "100-song playlist"},
                {"PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI", "paginated playlist"},
        };
        for (String[] entry : playlists) {
            PlaylistImporter.Playlist playlist = PlaylistImporter.fetch(entry[0]);
            check(!playlist.tracks.isEmpty() && !playlist.title.isEmpty());
            check(!playlist.partial);
            for (PlaylistImporter.Track track : playlist.tracks) {
                check(track.id.matches("[A-Za-z0-9_-]{11}"));
                check(track.thumb.startsWith("https://"));
                check(!track.title.isEmpty() && !track.artist.isEmpty());
            }
            System.out.printf("Import OK: %-28s tracks=%d title=%s%n", entry[1], playlist.tracks.size(), playlist.title);
        }

        try {
            PlaylistImporter.fetch("PL0000000000000000000000000000000000");
            throw new AssertionError("Invalid playlist should fail");
        } catch (PlaylistImporter.ImportError expected) {
            System.out.println("Invalid playlist: " + expected.getMessage());
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Smoke check failed");
    }
}
