package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The switch that makes a core update itself, and where that switch lives.
 *
 * <p>Off unless somebody asks for it. Remembered in the configuration file, so it survives the very update it
 * allowed, and overridable from the environment, so an operator can turn it on from the hosting panel's startup
 * variables rather than by editing a file inside the volume.
 */
class AutoUpdateSettingTest {

    private Path config(Path dir) throws Exception {
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        new CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(), "", "").save(file);
        return file;
    }

    @Test
    void automaticUpdatingIsOffUntilSomebodyTurnsItOn(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        assertFalse(CoreConfig.load(file, Map.of()).autoUpdate());
        assertFalse(CoreConfig.autoUpdateIn(file, Map.of()));
    }

    @Test
    void turningItOnIsWrittenDown(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        CoreConfig.load(file, Map.of()).withAutoUpdate(true).save(file);

        assertTrue(Files.readString(file, StandardCharsets.UTF_8).replaceAll("\\s+", "")
                .contains("\"autoUpdate\":true"), Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(CoreConfig.load(file, Map.of()).autoUpdate(), "it survives the restart that reads the file");
        assertTrue(CoreConfig.autoUpdateIn(file, Map.of()));
    }

    @Test
    void turningItOffAgainIsWrittenDownToo(@TempDir Path dir) throws Exception {
        Path file = config(dir);
        CoreConfig.load(file, Map.of()).withAutoUpdate(true).save(file);

        CoreConfig.load(file, Map.of()).withAutoUpdate(false).save(file);

        assertFalse(CoreConfig.autoUpdateIn(file, Map.of()));
    }

    @Test
    void theEnvironmentCanTurnItOnWhateverTheFileSays(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        assertTrue(CoreConfig.autoUpdateIn(file, Map.of("HYDRA_AUTO_UPDATE", "on")));
        assertTrue(CoreConfig.load(file, Map.of("HYDRA_AUTO_UPDATE", "true")).autoUpdate());
        assertFalse(CoreConfig.autoUpdateIn(file, Map.of("HYDRA_AUTO_UPDATE", "off")));
        assertFalse(CoreConfig.load(file, Map.of("HYDRA_AUTO_UPDATE", "no")).autoUpdate());
    }

    @Test
    void aSettingThatIsNotAYesOrANoIsRefusedRatherThanGuessedAt(@TempDir Path dir) throws Exception {
        Path file = config(dir);

        assertThrows(IllegalStateException.class,
                () -> CoreConfig.autoUpdateIn(file, Map.of("HYDRA_AUTO_UPDATE", "maybe")));
        assertThrows(IllegalStateException.class,
                () -> CoreConfig.load(file, Map.of("HYDRA_AUTO_UPDATE", "maybe")));
    }

    @Test
    void aConfigurationWrittenBeforeTheSwitchExistedReadsAsOff(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        Files.writeString(file, "{\"listenHost\":\"0.0.0.0\",\"listenPort\":8080,\"primaryPort\":25565,"
                + "\"memoryLimitMb\":0,\"ownedPorts\":[],\"panelUrl\":\"\",\"nodeToken\":\"\"}",
                StandardCharsets.UTF_8);

        assertFalse(CoreConfig.load(file, Map.of()).autoUpdate());
    }

    @Test
    void aCoreWithNoConfigurationFileAtAllHasItOff(@TempDir Path dir) {
        assertFalse(CoreConfig.autoUpdateIn(dir.resolve(CoreConfig.CONFIG_FILE_NAME), Map.of()));
    }
}