package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Forge and NeoForge, whose shapes were read off the live services: Forge answers with a promotions
 * file, NeoForge with a Maven version list, and both publish the installer's digest next to it.
 *
 * <p>These parsers are the difference between an operator getting a server and getting "installed
 * successfully" followed by a server that cannot start.
 */
class ForgeAndNeoForgeCatalogTest {

    private static final String PROMOS = "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json";
    private static final String NEOFORGE_VERSIONS =
            "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/neoforge";
    private static final String NEOFORGE_COMPAT_VERSIONS =
            "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/forge";
    private static final String FORGE_INSTALLER =
            "https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.0/forge-1.20.1-47.4.0-installer.jar";
    private static final String NEOFORGE_INSTALLER =
            "https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.72/neoforge-21.1.72-installer.jar";

    /** A fetcher that answers exactly the URLs a test describes and refuses everything else. */
    private static SoftwareCatalog catalog(Map<String, String> answers) {
        return new SoftwareCatalog(url -> {
            String body = answers.get(url);
            if (body == null) {
                throw new IOException("the test has no answer for " + url);
            }
            return body;
        });
    }

    private static Map<String, String> promos(String... pairs) {
        StringBuilder json = new StringBuilder("{\"promos\":{");
        for (int i = 0; i < pairs.length; i += 2) {
            json.append(i == 0 ? "" : ",").append('"').append(pairs[i]).append("\":\"").append(pairs[i + 1]).append('"');
        }
        json.append("}}");
        Map<String, String> answers = new LinkedHashMap<>();
        answers.put(PROMOS, json.toString());
        return answers;
    }

    @Test
    void forgeTakesTheRecommendedBuildAndVerifiesTheInstaller() throws Exception {
        Map<String, String> answers = promos("1.20.1-recommended", "47.4.0", "1.20.1-latest", "47.4.0");
        answers.put(FORGE_INSTALLER + ".sha1", "b73203963ea70aee0c38dc58de1f6d16a766605b");

        Software software = catalog(answers).resolve("forge", "1.20.1", null);

        assertEquals("forge", software.provider());
        assertEquals("1.20.1", software.version());
        assertEquals("47.4.0", software.buildId());
        assertEquals(FORGE_INSTALLER, software.url());
        assertTrue(software.installerRequired(), "Forge is installed by a program, not unpacked");
        assertTrue(software.isVerifiable(), "the digest published next to the installer must be used");
        assertEquals(Software.Checksum.SHA1, software.checksumAlgorithm());
        assertEquals(17, software.minimumJava(), "1.20.1 runs on Java 17");
    }

    @Test
    void forgeWithoutAChosenMinecraftTakesTheNewestRelease() throws Exception {
        Map<String, String> answers = promos(
                "1.9.4-latest", "12.17.0", "1.20.1-latest", "47.4.0", "1.21.1-latest", "52.1.0");

        Software software = catalog(answers).resolve("forge", "", null);

        assertEquals("1.21.1", software.version(), "21 sorts above 9 numerically, not as text");
    }

    @Test
    void forgeVersionsIgnoreTheSuffixedKeysAndComeBackNewestFirst() throws Exception {
        Map<String, String> answers = promos(
                "1.9.4-latest", "12.17.0", "1.9.4-recommended", "12.17.0", "1.21.1-latest", "52.1.0");

        assertEquals(List.of("1.21.1", "1.9.4"), catalog(answers).minecraftVersions("forge"));
    }

    @Test
    void forgeWithoutAnyPromotionForTheVersionSaysSoInsteadOfGuessing() {
        Map<String, String> answers = promos("1.20.1-latest", "47.4.0");

        IOException error = assertThrows(IOException.class,
                () -> catalog(answers).resolve("forge", "1.19.2", null));

        assertTrue(error.getMessage().contains("1.19.2"), error.getMessage());
    }

    @Test
    void neoForgeListsGamesAndResolvesOnlyBuildsForThatExactGame() throws Exception {
        SoftwareCatalog catalog = catalog(Map.of(NEOFORGE_VERSIONS, """
                {"versions":["21.1.72","21.1.80-beta","21.0.2","26.1.0.3-beta","26.1.2.6","26.1.2.11",
                             "0.25w14craftmine.3-beta","26.4.0.0-alpha.1+snapshot-1"]}
                """, NEOFORGE_COMPAT_VERSIONS, "{\"versions\":[\"1.20.1-47.1.106\"]}"));
        assertEquals(List.of("26.1.2", "26.1", "1.21.1", "1.21", "1.20.1"), catalog.minecraftVersions("neoforge"));
        assertEquals("21.0.2", catalog.resolve("neoforge", "1.21", "").buildId());
        assertEquals("26.1.0.3-beta", catalog.resolve("neoforge", "26.1", "").buildId());
        assertEquals("26.1.2.11", catalog.resolve("neoforge", "26.1.2", "").buildId());
        assertThrows(IOException.class, () -> catalog.resolve("neoforge", "1.21", "21.1.72"));
    }

    @Test
    void neoforgePicksAStableBuildThatBelongsToTheMinecraftVersion() throws Exception {
        Map<String, String> answers = new LinkedHashMap<>();
        answers.put(NEOFORGE_VERSIONS, "{\"versions\":[\"20.4.237\",\"21.1.72\",\"21.1.80-beta\"]}");
        answers.put(NEOFORGE_INSTALLER + ".sha1", "46c2be97d472fa13e2c16301dc07d51622f67edb");

        Software software = catalog(answers).resolve("neoforge", "1.21.1", null);

        assertEquals("21.1.72", software.buildId(), "a beta is not chosen for someone who did not ask");
        assertEquals(NEOFORGE_INSTALLER, software.url());
        assertEquals("1.21.1", software.version());
        assertTrue(software.installerRequired());
        assertEquals(21, software.minimumJava(), "1.21.1 runs on Java 21");
    }

    @Test
    void neoforgeRefusesAMinecraftVersionItDoesNotPublishFor() {
        Map<String, String> answers = new LinkedHashMap<>();
        answers.put(NEOFORGE_VERSIONS, "{\"versions\":[\"21.1.72\"]}");

        IOException error = assertThrows(IOException.class,
                () -> catalog(answers).resolve("neoforge", "1.20.6", null));

        assertTrue(error.getMessage().contains("1.20.2"), "the message must say where the line starts: "
                + error.getMessage());
    }

    @Test
    void neoforgeForOneTwentyOneUsesTheForgeCompatibleCoordinate() throws Exception {
        Map<String, String> answers = new LinkedHashMap<>();
        answers.put(NEOFORGE_COMPAT_VERSIONS, "{\"versions\":[\"1.20.1-47.1.105\",\"1.20.1-47.1.106\"]}");

        Software software = catalog(answers).resolve("neoforge", "1.20.1", null);

        assertEquals("1.20.1-47.1.106", software.buildId());
        assertEquals("https://maven.neoforged.net/releases/net/neoforged/forge/1.20.1-47.1.106/"
                + "forge-1.20.1-47.1.106-installer.jar", software.url());
        assertFalse(software.isVerifiable(), "no digest was published here, and that is reported honestly");
        assertEquals(17, software.minimumJava());
    }

    @Test
    void aMissingSiblingDigestIsReportedRatherThanFaked() throws Exception {
        Map<String, String> answers = promos("1.20.1-latest", "47.4.0");

        Software software = catalog(answers).resolve("forge", "1.20.1", null);

        assertEquals(Software.Checksum.NONE, software.checksumAlgorithm());
        assertEquals("", software.checksum());
        assertFalse(software.isVerifiable());
    }

    @Test
    void aCustomCoreIsOfferedButNeverDownloaded() throws Exception {
        SoftwareCatalog catalog = catalog(Map.of());

        assertTrue(SoftwareCatalog.knows("custom"));
        assertEquals(List.of(), catalog.minecraftVersions("custom"),
                "there is no list of versions for a jar the operator brings");

        IOException error = assertThrows(IOException.class, () -> catalog.resolve("custom", "", ""));
        assertTrue(error.getMessage().contains("upload"), error.getMessage());
    }

    @Test
    void theCreatePageIsOfferedEveryLoaderSomeoneWouldAskFor() {
        List<String> ids = SoftwareCatalog.choices().stream().map(SoftwareCatalog.Choice::id).toList();

        assertTrue(ids.containsAll(List.of("paper", "purpur", "vanilla", "fabric", "forge", "neoforge",
                "velocity", "bungeecord", "custom")), ids.toString());
    }
}