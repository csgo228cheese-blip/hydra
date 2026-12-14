package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A {@code server.properties} document that survives being edited.
 *
 * <p>The file is shared with a running Minecraft server, with the panel's file manager and
 * with the operator's own editor, so it is treated as a document rather than a map: comments,
 * blank lines, key order and even the line-ending style come back out exactly as they went in.
 * Only the key that is actually set changes. That matters because the alternative - parsing
 * into a map and re-rendering - silently deletes every comment and reorders the file the first
 * time the core touches a port.
 *
 * <p>Keys are matched the way the Java loader matches them (surrounding whitespace ignored,
 * last duplicate wins, {@code #} and {@code !} start a comment), and a value may not contain a
 * newline, which would otherwise inject a second setting into the file.
 */
public final class ServerProperties {

    private static final String DEFAULT_SEPARATOR = "\n";
    private static final String BOM = "\uFEFF";

    private record Line(String text, String separator) {
    }

    private final List<Line> lines;
    private final String separator;
    private final boolean hasBom;

    private ServerProperties(List<Line> lines, String separator, boolean hasBom) {
        this.lines = lines;
        this.separator = separator;
        this.hasBom = hasBom;
    }

    /**
     * Reads a properties file. A missing file is an empty document rather than an error:
     * the core creates the file when the server is first started.
     */
    public static ServerProperties read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return new ServerProperties(new ArrayList<>(), DEFAULT_SEPARATOR, false);
        }
        return parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    private static ServerProperties parse(String content) {
        boolean hasBom = content.startsWith(BOM);
        String body = hasBom ? content.substring(1) : content;
        List<Line> lines = new ArrayList<>();
        int index = 0;
        while (index < body.length()) {
            int start = index;
            while (index < body.length() && body.charAt(index) != '\n' && body.charAt(index) != '\r') {
                index++;
            }
            String text = body.substring(start, index);
            String separator = "";
            if (index < body.length()) {
                if (body.charAt(index) == '\r' && index + 1 < body.length() && body.charAt(index + 1) == '\n') {
                    separator = "\r\n";
                    index += 2;
                } else {
                    separator = String.valueOf(body.charAt(index));
                    index++;
                }
            }
            lines.add(new Line(text, separator));
        }
        String detected = DEFAULT_SEPARATOR;
        for (Line line : lines) {
            if (!line.separator().isEmpty()) {
                detected = line.separator();
                break;
            }
        }
        return new ServerProperties(lines, detected, hasBom);
    }

    /** The value of {@code key}, or empty. A duplicate key resolves to its last occurrence. */
    public Optional<String> get(String key) {
        int index = lastIndexOfKey(cleanKey(key));
        return index < 0 ? Optional.empty() : Optional.of(valueOf(lines.get(index).text()));
    }

    /**
     * Sets {@code key}, keeping the file's shape: an existing key is changed in place, a new
     * key is appended with the file's own line ending.
     *
     * @throws IllegalArgumentException when the key is blank or contains a newline, or when the
     *                                  value contains a newline
     */
    public void set(String key, String value) {
        String cleanKey = cleanKey(key);
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("value must not contain a line break: <" + value + ">");
        }
        int index = lastIndexOfKey(cleanKey);
        if (index >= 0) {
            lines.set(index, new Line(cleanKey + "=" + value, lines.get(index).separator()));
            return;
        }
        if (!lines.isEmpty() && lines.get(lines.size() - 1).separator().isEmpty()) {
            Line last = lines.get(lines.size() - 1);
            lines.set(lines.size() - 1, new Line(last.text(), separator));
        }
        lines.add(new Line(cleanKey + "=" + value, separator));
    }

    /** The whole document as it would be written to disk. */
    public String render() {
        StringBuilder out = new StringBuilder();
        if (hasBom) {
            out.append(BOM);
        }
        for (Line line : lines) {
            out.append(line.text()).append(line.separator());
        }
        return out.toString();
    }

    public void write(Path file) throws IOException {
        AtomicFile.write(file, render());
    }

    private String cleanKey(String key) {
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("key must not contain a line break: <" + key + ">");
        }
        if (trimmed.indexOf('=') >= 0) {
            throw new IllegalArgumentException("key must not contain '=': <" + key + ">");
        }
        return trimmed;
    }

    private int lastIndexOfKey(String key) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String candidate = keyOf(lines.get(i).text());
            if (candidate != null && candidate.equals(key)) {
                return i;
            }
        }
        return -1;
    }

    /** The key of a property line, or null when the line is a comment, blank or junk. */
    private static String keyOf(String text) {
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.charAt(0) == '#' || trimmed.charAt(0) == '!') {
            return null;
        }
        int equals = text.indexOf('=');
        if (equals < 0) {
            return null;
        }
        String key = text.substring(0, equals).trim();
        return key.isEmpty() ? null : key;
    }

    /** The value of a property line, with the leading whitespace the Java loader skips removed. */
    private static String valueOf(String text) {
        int equals = text.indexOf('=');
        int start = equals + 1;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        return text.substring(start);
    }
}
