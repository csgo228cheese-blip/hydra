package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The note an install leaves in the server's directory.
 *
 * <p>It exists for one moment: the container is killed while a jar is being fetched, and the next boot has to
 * say so instead of showing a server that quietly has no jar.
 */
class InstallsTest {

    @Test
    void anInstallThatNeverFinishedIsReported(@TempDir Path dir) {
        Installs.started(dir, "Paper 26.3");

        String note = Installs.unfinished(dir).orElseThrow();

        assertTrue(note.contains("Paper 26.3"), note);
        assertTrue(note.contains("interrupted"), note);
        assertTrue(note.contains("install it again"), "the note has to say what to do about it: " + note);
    }

    @Test
    void aFinishedInstallLeavesNothingToReport(@TempDir Path dir) {
        Installs.started(dir, "Vanilla 26.4");

        Installs.finished(dir);

        assertTrue(Installs.unfinished(dir).isEmpty());
    }

    @Test
    void aFailedInstallKeepsTheReason(@TempDir Path dir) {
        Installs.failed(dir, "the checksum did not match");

        String note = Installs.unfinished(dir).orElseThrow();

        assertTrue(note.contains("the checksum did not match"), note);
    }

    @Test
    void aServerThatWasNeverInstalledSaysNothing(@TempDir Path dir) {
        assertTrue(Installs.unfinished(dir).isEmpty());
    }
}