package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Putting a new core where the container starts it from.
 *
 * <p>An update that only lives until the next restart is not an update, so the file this process was started
 * from is replaced. The core that was there is kept aside as a fallback, because a container whose core cannot
 * start is worse than one that keeps running an old core.
 */
class HotUpdateReplaceTest {

    @Test
    void theNewCoreIsLeftWhereTheContainerStartsIt(@TempDir Path dir) throws Exception {
        Path launchable = dir.resolve("server.jar");
        Files.writeString(launchable, "the old core", StandardCharsets.UTF_8);
        Path downloaded = dir.resolve("hydra-core-9.9.9.jar");
        Files.writeString(downloaded, "the new core", StandardCharsets.UTF_8);

        Path inPlace = HotUpdate.replace(downloaded, launchable);

        assertEquals(launchable, inPlace);
        assertEquals("the new core", Files.readString(launchable), "a restart starts the new core");
        assertEquals("the old core", Files.readString(dir.resolve("server.jar.previous")),
                "and the old one is there to go back to");
        assertFalse(Files.exists(downloaded), "the release name is free again after the move");
    }

    @Test
    void aCoreThatCannotBeMovedAsideIsLeftAlone(@TempDir Path dir) throws Exception {
        Path launchable = dir.resolve("server.jar");
        Files.writeString(launchable, "the old core", StandardCharsets.UTF_8);
        // Something in the way of the fallback name: the old core cannot be moved aside at all.
        Path inTheWay = dir.resolve("server.jar.previous");
        Files.createDirectories(inTheWay);
        Files.writeString(inTheWay.resolve("something"), "in the way", StandardCharsets.UTF_8);
        Path downloaded = dir.resolve("hydra-core-9.9.9.jar");
        Files.writeString(downloaded, "the new core", StandardCharsets.UTF_8);

        Path inPlace = HotUpdate.replace(downloaded, launchable);

        assertEquals(downloaded, inPlace, "the new core keeps its own name when the old one cannot be moved");
        assertEquals("the old core", Files.readString(launchable), "the core that was running is untouched");
        assertEquals("the new core", Files.readString(downloaded), "and the new one is still there to run");
    }

    @Test
    void aNewCoreThatCannotBePutInPlaceLeavesTheOldOneRestored(@TempDir Path dir) throws Exception {
        Path launchable = dir.resolve("server.jar");
        Files.writeString(launchable, "the old core", StandardCharsets.UTF_8);
        Path neverDownloaded = dir.resolve("hydra-core-9.9.9.jar");

        Path inPlace = HotUpdate.replace(neverDownloaded, launchable);

        assertEquals(neverDownloaded, inPlace);
        assertEquals("the old core", Files.readString(launchable), "a failed update never leaves a missing core");
        assertFalse(Files.exists(dir.resolve("server.jar.previous")),
                "and it leaves no half-swapped jar behind either");
    }
}