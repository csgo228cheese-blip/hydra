package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The three settings that decide what this core does about newer releases.
 *
 * <p>A stock configuration checks once at startup and says what it found; it does not update itself and it does not
 * check again later. Both of those are decisions an operator makes in the configuration file (or in the host's
 * environment, which wins), because an unattended update costs a few seconds of panel time and a check is a request
 * to GitHub.
 */
class UpdateSettingsTest {

    private Path config(Path dir) throws Exception {
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        new CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(), "", "").save(file);
        return file;
    }

    @Test
    void aStockConfigurationChecksOnceAndNeverUpdatesItself(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        assertTrue(CoreConfig.updateCheckIn(file, Map.of()), "the one startup check is on by default");
        assertFalse(CoreConfig.autoUpdateIn(file, Map.of()), "updating itself is off by default");
        assertEquals(0, CoreConfig.updateIntervalIn(file, Map.of()), "and no background interval either");
    }

    @Test
    void theFileDecidesWhenItSaysSo(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        CoreConfig.load(file, Map.of()).withUpdates(false, 60).withAutoUpdate(true).save(file);

        assertFalse(CoreConfig.updateCheckIn(file, Map.of()));
        assertTrue(CoreConfig.autoUpdateIn(file, Map.of()));
        assertEquals(60, CoreConfig.updateIntervalIn(file, Map.of()));
        String written = Files.readString(file, StandardCharsets.UTF_8).replaceAll("\\s+", "");
        assertTrue(written.contains("\"updateCheck\":false"), written);
        assertTrue(written.contains("\"updateIntervalMinutes\":60"), written);
    }

    @Test
    void aNegativeIntervalIsNoIntervalRatherThanAThousandChecks(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        CoreConfig.load(file, Map.of()).withUpdates(true, -5).save(file);

        assertEquals(0, CoreConfig.updateIntervalIn(file, Map.of()));
    }

    @Test
    void theHostsEnvironmentWinsOverTheFile(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        assertFalse(CoreConfig.updateCheckIn(file, Map.of("HYDRA_UPDATE_CHECK", "off")));
        assertEquals(15, CoreConfig.updateIntervalIn(file, Map.of("HYDRA_UPDATE_INTERVAL_MINUTES", "15")));
        assertEquals(0, CoreConfig.updateIntervalIn(file, Map.of("HYDRA_UPDATE_INTERVAL_MINUTES", "0")));
    }

    @Test
    void anIntervalThatIsNotANumberIsRefusedRatherThanGuessedAt(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> CoreConfig.updateIntervalIn(file, Map.of("HYDRA_UPDATE_INTERVAL_MINUTES", "soon")));
    }

    @Test
    void aConfigurationWrittenBeforeTheseSettingsExistedStillChecksAtStartup(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        Files.writeString(file, "{\"listenHost\":\"0.0.0.0\",\"listenPort\":8080,\"primaryPort\":25565,"
                + "\"memoryLimitMb\":0,\"ownedPorts\":[],\"panelUrl\":\"\",\"nodeToken\":\"\"}",
                StandardCharsets.UTF_8);

        // GSON leaves a missing boolean at false, which would silently mean "never check": the file's own keys decide.
        assertTrue(CoreConfig.updateCheckIn(file, Map.of()));
        assertEquals(0, CoreConfig.updateIntervalIn(file, Map.of()));
    }
}