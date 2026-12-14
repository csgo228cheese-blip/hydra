package net.hydra.panel;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The panel's own web assets, shipped inside the jar.
 *
 * <p>These are the built files of the Pterodactyl panel's interface (MIT licensed, see
 * {@code web/pterodactyl-LICENSE.md}), taken from the official release archive because the source
 * repository does not contain them: they are produced by a webpack build at install time. Serving
 * the interface someone already knows, instead of inventing a new one, is the whole point.
 *
 * <p>The manifest maps a logical name ({@code main.js}) to the hashed file and its subresource
 * integrity; the tags are emitted exactly the way the panel's {@code AssetHashService} emits them,
 * so the browser enforces the same integrity checks the original does.
 */
public final class WebAssets {

    private static final String ROOT = "/web/";
    private static final String MANIFEST = ROOT + "assets/manifest.json";

    private final Map<String, Object> manifest;

    public WebAssets() {
        this.manifest = loadManifest();
    }

    /** The URL of a logical asset name, or the name itself when the manifest does not know it. */
    public String url(String name) {
        Object entry = manifest.get(name);
        if (entry instanceof Map<?, ?> map && map.get("src") instanceof String src) {
            return src;
        }
        return "/assets/" + name;
    }

    /**
     * A short content hash of a file we ship, for cache-busting a script that is not in the manifest.
     *
     * <p>The panel's assets are immutable and content-hashed by their build; ours changes whenever we ship a
     * new jar, and a CDN in front of the panel will happily hand out the old one until its TTL expires. The
     * query is the same content, so the URL changes exactly when the file does.
     */
    public String versionOf(String path) {
        byte[] content = read(path);
        if (content == null) {
            return "";
        }
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(content);
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6 && i < hashed.length; i++) {
                hex.append(String.format("%02x", hashed[i]));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return "";
        }
    }

    private String integrity(String name) {
        Object entry = manifest.get(name);
        if (entry instanceof Map<?, ?> map && map.get("integrity") instanceof String value && !value.isBlank()) {
            return value;
        }
        return "";
    }

    /** The {@code <script>} tag for a logical name, with the integrity the manifest pins. */
    public String scriptTag(String name) {
        // defer, not a plain script in the head: the bundle mounts React into a container that the parser has
        // not created yet when a head script runs, which is React error #200 and a blank page.
        StringBuilder tag = new StringBuilder("<script defer src=\"").append(url(name))
                .append("\" crossorigin=\"anonymous\"");
        String integrity = integrity(name);
        if (!integrity.isEmpty()) {
            tag.append(" integrity=\"").append(integrity).append("\"");
        }
        return tag.append("></script>").toString();
    }

    /** Reads a file below {@code web/}, or null when there is none. */
    public byte[] read(String path) {
        String clean = normalise(path);
        if (clean == null) {
            return null;
        }
        try (InputStream stream = WebAssets.class.getResourceAsStream(ROOT + clean)) {
            return stream == null ? null : stream.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Resolves a request path to a classpath entry, refusing anything that would climb out of the
     * asset tree. A request path is attacker-controlled, so it never reaches a resource lookup
     * unexamined.
     */
    static String normalise(String path) {
        if (path == null) {
            return null;
        }
        String candidate = path.startsWith("/") ? path.substring(1) : path;
        if (candidate.isEmpty() || candidate.contains("..") || candidate.contains("\\")
                || candidate.indexOf('\u0000') >= 0) {
            return null;
        }
        return candidate;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadManifest() {
        try (InputStream stream = WebAssets.class.getResourceAsStream(MANIFEST)) {
            if (stream == null) {
                return Map.of();
            }
            String json = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            return new com.google.gson.Gson().fromJson(parsed, Map.class);
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }
}
