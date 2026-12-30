package app.midnight.queue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keyless importer for public YouTube playlist pages.
 *
 * YouTube currently serves playlist rows as lockupViewModel objects and has
 * started wrapping continuation pages in section/shelf view models. Older
 * playlistVideoRenderer pages are still understood as a fallback.
 */
final class PlaylistImporter {
    private static final String WEB = "https://www.youtube.com";
    private static final String UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String INITIAL_DATA = "(?:\\bvar\\s+ytInitialData|window\\s*\\[\\s*[\"']ytInitialData[\"']\\s*\\]|\\bytInitialData)\\s*=\\s*";
    private static final String INNERTUBE_CONTEXT = "[\"']INNERTUBE_CONTEXT[\"']\\s*:\\s*";
    private static final int MAX_PAGES = 60;
    private static final int MAX_BYTES = 12 * 1024 * 1024;

    private PlaylistImporter() {}

    static final class Track {
        final String id, title, artist, thumb;

        Track(String id, String title, String artist, String thumb) {
            this.id = id;
            this.title = title;
            this.artist = artist;
            this.thumb = thumb;
        }
    }

    static final class Playlist {
        final String title;
        final ArrayList<Track> tracks;
        final boolean partial;

        Playlist(String title, ArrayList<Track> tracks, boolean partial) {
            this.title = title;
            this.tracks = tracks;
            this.partial = partial;
        }
    }

    static final class ImportError extends IOException {
        ImportError(String message) {
            super(message);
        }
    }

    static Playlist fetch(String id) throws Exception {
        String url = WEB + "/playlist?list=" + id + "&hl=en";
        String html = download(url, null, null, null);
        JSONObject data = pageObject(html, INITIAL_DATA);
        if (data == null) {
            throw new ImportError("YouTube did not return a readable playlist page. It may be private, empty, or require sign-in.");
        }

        JSONArray items = playlistItems(data);
        if (items == null) {
            throw new ImportError("YouTube did not return a readable playlist page. It may be private, empty, or use a new layout.");
        }

        JSONObject meta = find(data, "playlistMetadataRenderer");
        String title = meta == null ? "Playlist" : meta.optString("title", "Playlist").trim();
        if (title.isEmpty()) title = "Playlist";

        ArrayList<Track> tracks = new ArrayList<>();
        String token = append(items, tracks);
        boolean partial = false;

        if (!token.isEmpty()) {
            JSONObject context = pageObject(html, INNERTUBE_CONTEXT);
            JSONObject client = context == null ? null : context.optJSONObject("client");
            HashSet<String> seen = new HashSet<>();

            while (!token.isEmpty()) {
                if (client == null || client.optString("clientVersion").isEmpty()
                        || seen.size() >= MAX_PAGES || !seen.add(token)) {
                    partial = true;
                    break;
                }
                try {
                    JSONObject body = new JSONObject().put("context", context).put("continuation", token);
                    JSONObject response = new JSONObject(download(WEB + "/youtubei/v1/browse?prettyPrint=false", body, client, url));
                    ArrayList<JSONArray> batches = new ArrayList<>();
                    findContinuationBatches(response, batches);
                    if (batches.isEmpty()) {
                        JSONArray fallback = playlistItems(response);
                        if (fallback != null) batches.add(fallback);
                    }

                    int before = tracks.size();
                    String next = "";
                    for (JSONArray batch : batches) {
                        String candidate = append(batch, tracks);
                        if (!candidate.isEmpty()) next = candidate;
                    }

                    // An empty continuation is how YouTube closes short playlists.
                    if (batches.isEmpty() || (tracks.size() == before && next.isEmpty())) break;
                    token = next;
                } catch (IOException | JSONException e) {
                    partial = true;
                    break;
                }
            }
        }

        if (tracks.isEmpty()) {
            throw new ImportError("No available videos were found. The playlist may be private, empty, or contain only unavailable videos.");
        }
        return new Playlist(title, tracks, partial);
    }

    private static JSONArray playlistItems(JSONObject data) {
        JSONObject legacy = find(data, "playlistVideoListRenderer");
        if (legacy != null) {
            JSONArray contents = legacy.optJSONArray("contents");
            if (contents != null) return contents;
        }

        ArrayList<JSONObject> sections = new ArrayList<>();
        collectNamed(data, "sectionListRenderer", sections);
        for (JSONObject section : sections) {
            JSONArray rows = section.optJSONArray("contents");
            if (rows == null) continue;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject item = rows.optJSONObject(i);
                JSONObject list = item == null ? null : item.optJSONObject("itemSectionRenderer");
                JSONArray contents = list == null ? null : list.optJSONArray("contents");
                if (contents != null && hasVideoLockup(contents)) return contents;
            }
        }
        return null;
    }

    private static boolean hasVideoLockup(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (isVideoLockup(o.optJSONObject("lockupViewModel"))) return true;
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                if (hasVideoLockup(o.opt(it.next()))) return true;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                if (hasVideoLockup(a.opt(i))) return true;
            }
        }
        return false;
    }

    private static boolean isVideoLockup(JSONObject lockup) {
        if (lockup == null) return false;
        String type = lockup.optString("contentType", "");
        if (!type.isEmpty() && !"LOCKUP_CONTENT_TYPE_VIDEO".equals(type)) return false;
        return lockup.optString("contentId", "").matches("[A-Za-z0-9_-]{11}");
    }

    private static void findContinuationBatches(Object node, List<JSONArray> batches) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String key = it.next();
                Object child = o.opt(key);
                if (child instanceof JSONObject && (
                        "appendContinuationItemsAction".equals(key)
                                || "reloadContinuationItemsCommand".equals(key)
                                || "playlistVideoListContinuation".equals(key)
                                || "sectionListContinuation".equals(key))) {
                    JSONObject action = (JSONObject) child;
                    JSONArray rows = action.optJSONArray("continuationItems");
                    if (rows == null) rows = action.optJSONArray("contents");
                    if (rows != null) batches.add(rows);
                }
                findContinuationBatches(child, batches);
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) findContinuationBatches(a.opt(i), batches);
        }
    }

    private static String append(JSONArray items, ArrayList<Track> tracks) {
        String token = "";
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            collectVideos(row, tracks);
            String candidate = findContinuationToken(row);
            if (!candidate.isEmpty()) token = candidate;
        }
        return token;
    }

    private static void collectVideos(Object node, ArrayList<Track> tracks) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject lockup = o.optJSONObject("lockupViewModel");
            if (lockup != null) {
                Track track = lockupTrack(lockup);
                if (track != null) tracks.add(track);
                return;
            }
            JSONObject legacy = o.optJSONObject("playlistVideoRenderer");
            if (legacy != null) {
                Track track = legacyTrack(legacy);
                if (track != null) tracks.add(track);
                return;
            }
            for (Iterator<String> it = o.keys(); it.hasNext(); ) collectVideos(o.opt(it.next()), tracks);
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collectVideos(a.opt(i), tracks);
        }
    }

    private static String findContinuationToken(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject direct = o.optJSONObject("continuationCommand");
            if (direct != null) {
                String token = direct.optString("token", "");
                if (!token.isEmpty()) return token;
            }
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String token = findContinuationToken(o.opt(it.next()));
                if (!token.isEmpty()) return token;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                String token = findContinuationToken(a.opt(i));
                if (!token.isEmpty()) return token;
            }
        }
        return "";
    }

    private static Track lockupTrack(JSONObject lockup) {
        if (!isVideoLockup(lockup)) return null;
        String id = lockup.optString("contentId", "");
        JSONObject metadata = lockup.optJSONObject("metadata");
        JSONObject meta = metadata == null ? null : metadata.optJSONObject("lockupMetadataViewModel");
        if (meta == null) return null;

        String title = contentText(meta.optJSONObject("title"));
        if (title.isEmpty() || unavailable(title)) return null;
        String artist = artist(meta);

        String image = "";
        int bestArea = -1;
        JSONObject contentImage = lockup.optJSONObject("contentImage");
        JSONObject thumb = contentImage == null ? null : find(contentImage, "thumbnailViewModel");
        JSONObject picture = thumb == null ? null : thumb.optJSONObject("image");
        JSONArray sources = picture == null ? null : picture.optJSONArray("sources");
        if (sources != null) {
            for (int i = 0; i < sources.length(); i++) {
                JSONObject source = sources.optJSONObject(i);
                if (source == null) continue;
                String url = source.optString("url", "");
                if (url.startsWith("//")) url = "https:" + url;
                if (!url.startsWith("https://")) continue;
                int area = source.optInt("width", 1) * source.optInt("height", 1);
                if (area >= bestArea) {
                    bestArea = area;
                    image = url;
                }
            }
        }
        return new Track(id, title, artist, image.isEmpty() ? fallbackThumb(id) : image);
    }

    private static String artist(JSONObject meta) {
        JSONObject metadata = meta.optJSONObject("metadata");
        JSONObject content = metadata == null ? null : metadata.optJSONObject("contentMetadataViewModel");
        JSONArray rows = content == null ? null : content.optJSONArray("metadataRows");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                JSONArray parts = row == null ? null : row.optJSONArray("metadataParts");
                if (parts == null) continue;
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject part = parts.optJSONObject(j);
                    String value = part == null ? "" : contentText(part.optJSONObject("text"));
                    if (!value.isEmpty()) return value;
                }
            }
        }
        JSONObject avatar = find(meta, "decoratedAvatarViewModel");
        String label = avatar == null ? "" : avatar.optString("a11yLabel", "");
        if (label.startsWith("Go to channel ")) label = label.substring("Go to channel ".length());
        return label.isEmpty() ? "YouTube" : label;
    }

    private static Track legacyTrack(JSONObject renderer) {
        String id = renderer.optString("videoId", "");
        String title = text(renderer.optJSONObject("title"));
        if (!id.matches("[A-Za-z0-9_-]{11}") || !renderer.optBoolean("isPlayable", true) || unavailable(title)) return null;
        String artist = text(renderer.optJSONObject("shortBylineText"));
        String image = "";
        JSONObject media = renderer.optJSONObject("thumbnail");
        JSONArray thumbs = media == null ? null : media.optJSONArray("thumbnails");
        if (thumbs != null) {
            for (int i = thumbs.length() - 1; i >= 0; i--) {
                JSONObject thumb = thumbs.optJSONObject(i);
                if (thumb != null && !thumb.optString("url", "").isEmpty()) {
                    image = thumb.optString("url");
                    break;
                }
            }
        }
        if (image.startsWith("//")) image = "https:" + image;
        if (!image.startsWith("https://")) image = fallbackThumb(id);
        return new Track(id, title.isEmpty() ? "Untitled video" : title, artist.isEmpty() ? "YouTube" : artist, image);
    }

    private static boolean unavailable(String title) {
        String value = title == null ? "" : title.trim().toLowerCase(java.util.Locale.ROOT);
        return value.equals("private video") || value.equals("deleted video")
                || value.startsWith("[private") || value.startsWith("[deleted")
                || value.startsWith("[unavailable");
    }

    private static String fallbackThumb(String id) {
        return "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg";
    }

    private static String contentText(JSONObject value) {
        if (value == null) return "";
        String content = value.optString("content", "");
        if (!content.isEmpty()) return content;
        return text(value);
    }

    private static String text(JSONObject value) {
        if (value == null) return "";
        String simple = value.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        StringBuilder result = new StringBuilder();
        JSONArray runs = value.optJSONArray("runs");
        if (runs != null) {
            for (int i = 0; i < runs.length(); i++) {
                JSONObject run = runs.optJSONObject(i);
                if (run != null) result.append(run.optString("text", ""));
            }
        }
        return result.toString().trim();
    }

    private static JSONObject pageObject(String html, String pattern) {
        Matcher marker = Pattern.compile(pattern + "(?=\\{)").matcher(html);
        while (marker.find()) {
            try {
                Object value = new JSONTokener(html.substring(marker.end())).nextValue();
                if (value instanceof JSONObject) return (JSONObject) value;
            } catch (JSONException ignored) {
            }
        }
        return null;
    }

    private static void collectNamed(Object node, String name, List<JSONObject> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject exact = o.optJSONObject(name);
            if (exact != null) out.add(exact);
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                Object child = o.opt(it.next());
                if (child instanceof JSONObject || child instanceof JSONArray) collectNamed(child, name, out);
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collectNamed(a.opt(i), name, out);
        }
    }

    private static JSONObject find(Object node, String name) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject exact = o.optJSONObject(name);
            if (exact != null) return exact;
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                JSONObject child = find(o.opt(it.next()), name);
                if (child != null) return child;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                JSONObject child = find(a.opt(i), name);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static String download(String url, JSONObject body, JSONObject client, String referer) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("User-Agent", UA);
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.8");
        try {
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Origin", WEB);
                connection.setRequestProperty("Referer", referer);
                connection.setRequestProperty("X-YouTube-Client-Name", "1");
                connection.setRequestProperty("X-YouTube-Client-Version", client.optString("clientVersion"));
                String visitor = client.optString("visitorData", "");
                if (!visitor.isEmpty()) connection.setRequestProperty("X-Goog-Visitor-Id", visitor);
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(payload);
                }
            }
            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                throw new ImportError("YouTube redirected the public request, possibly to a consent or sign-in page.");
            }
            if (code == 404) throw new ImportError("Playlist not found. Check that the link is public and still exists.");
            if (code == 429) throw new ImportError("YouTube is rate-limiting playlist imports right now. Try again in a little while.");
            if (code != 200) throw new ImportError("YouTube returned HTTP " + code + " for the playlist.");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) != -1; ) {
                    if (out.size() + n > MAX_BYTES) throw new ImportError("The playlist page is too large.");
                    out.write(chunk, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally {
            connection.disconnect();
        }
    }
}
