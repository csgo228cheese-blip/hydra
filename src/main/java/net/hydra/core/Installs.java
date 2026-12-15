package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The note an install leaves behind, so that an install which never finished is not silent.
 *
 * <p>The progress an operator watches lives in the panel's memory, and that memory dies with the process. A
 * container killed in the middle of an install would therefore leave a server with no jar, no reason anywhere
 * and no sign that anything had been attempted at all. The next boot says it out loud instead, because the
 * first thing an operator does with a server that will not start is wonder whether it was ever installed.
 *
 * <p>It is a small hidden file in the server's own directory, next to the pid file the running core leaves.
 */
public final class Installs {

    /** Hidden, because it is ours and not part of the server's own files. */
    public static final String NAME = ".install";

    private Installs() {
    }

    /** The install of this software has begun and has not finished. */
    public static void started(Path directory, String software) {
        write(directory, "started " + software);
    }

    /** The install finished: there is nothing left to report. */
    public static void finished(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve(NAME));
        } catch (IOException e) {
            // A marker that cannot be removed is reported once, and the next install replaces it. It costs a
            // line in the log, never the server.
            System.out.println("[hydra] could not clear " + NAME + " in " + directory + ": " + e.getMessage());
        }
    }

    /** The install stopped with a reason the operator has to read. */
    public static void failed(Path directory, String reason) {
        write(directory, "failed " + (reason == null || reason.isBlank() ? "no reason was given" : reason));
    }

    /**
     * What the last install left behind: the software whose install was started and never finished, the reason
     * the last one failed, or nothing when the last install completed.
     */
    public static Optional<String> unfinished(Path directory) {
        Path file = directory.resolve(NAME);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String note = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (note.startsWith("started ")) {
                return Optional.of("the install of " + note.substring("started ".length())
                        + " was interrupted before it finished; install it again from the panel");
            }
            if (note.startsWith("failed ")) {
                return Optional.of("the last install failed: " + note.substring("failed ".length())
                        + "; install it again from the panel");
            }
            return Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static void write(Path directory, String note) {
        try {
            AtomicFile.write(directory.resolve(NAME), note);
        } catch (IOException e) {
            System.out.println("[hydra] could not write " + NAME + " in " + directory + ": " + e.getMessage());
        }
    }
}
