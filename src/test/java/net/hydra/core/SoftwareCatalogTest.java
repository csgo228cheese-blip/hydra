package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The catalogue, against answers recorded from the live providers.
 *
 * <p>The fixtures are the real shapes: Paper's {@code /versions} answer nests each Minecraft version
 * under {@code version} with its own Java requirement, which is exactly the kind of detail a
 * guessed API gets wrong - and a wrong guess here means an operator presses install and nothing
 * happens.
 */
class SoftwareCatalogTest {

    private static final String PAPER_VERSIONS = """
            {"project":{"id":"paper","name":"Paper"},"versions":[
              {"version":{"id":"1.21.5","support":{"status":"SUPPORTED"},
                "java":{"version":{"minimum":21}}},
               "builds":[271]},
              {"version":{"id":"1.21.4","support":{"status":"SUPPORTED"},
                "java":{"version":{"minimum":21},
                        "flags":{"recommended":["-XX:+UseG1GC","-XX:+ParallelRefProcEnabled"]}}},
               "builds":[200,231,232]},
              {"version":{"id":"1.21.3","support":{"status":"SUPPORTED"},"java":{"version":{"minimum":21}}},
               "builds":[100]}
            ]}""";

    private static final String PAPER_BUILDS = """
            [{"id":232,"time":"2025-06-09T10:18:55.778Z","channel":"STABLE","commits":[],
              "downloads":{"server:default":{"name":"paper-1.21.4-232.jar",
                "checksums":{"sha256":"5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc"},
                "size":51437498,
                "url":"https://fill-data.papermc.io/v1/objects/5ee4f5/paper-1.21.4-232.jar"}}},
             {"id":231,"time":"2025-06-01T10:18:55.778Z","channel":"STABLE","commits":[],
              "downloads":{"server:default":{"name":"paper-1.21.4-231.jar",
                "checksums":{"sha256":"aaaaa542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc"},
                "size":51437400,
                "url":"https://fill-data.papermc.io/v1/objects/aaaaa5/paper-1.21.4-231.jar"}}},
             {"id":233,"time":"2025-06-10T10:18:55.778Z","channel":"BETA","commits":[],"downloads":{}}]""";

    /**
     * A version Paper has published but not yet cut a stable build of, which is what an operator meets on the day
     * a Minecraft version comes out.
     */
    private static final String PAPER_EXPERIMENTAL_BUILDS = """
            [{"id":271,"time":"2026-12-16T10:18:55.778Z","channel":"EXPERIMENTAL","commits":[],
              "downloads":{"server:default":{"name":"paper-1.21.5-271.jar",
                "checksums":{"sha256":"bbbbb542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc"},
                "size":52000000,
                "url":"https://fill-data.papermc.io/v1/objects/bbbbb5/paper-1.21.5-271.jar"}}}]""";
    private static final String VANILLA_MANIFEST = """
            {"latest":{"release":"1.21.4","snapshot":"25w03a"},"versions":[
              {"id":"1.21.4","type":"release","url":"https://piston-meta.mojang.com/v1/packages/abc/1.21.4.json"},
              {"id":"25w03a","type":"snapshot","url":"https://piston-meta.mojang.com/v1/packages/def/25w03a.json"},
              {"id":"1.21.3","type":"release","url":"https://piston-meta.mojang.com/v1/packages/ghi/1.21.3.json"}
            ]}""";

    private static final String VANILLA_VERSION = """
            {"javaVersion":{"component":"java-runtime-delta","majorVersion":21},
             "downloads":{"server":{"sha1":"61082a6d523bb729ae1e775a0c3c74bdee576c27","size":64185881,
              "url":"https://piston-data.mojang.com/v1/objects/61082a6d/server.jar"}}}""";

    private static final String PURPUR_VERSIONS = "{\"project\":\"purpur\",\"versions\":[\"1.21.3\",\"1.21.4\"]}";
    private static final String PURPUR_LATEST = "{\"build\":\"2332\",\"md5\":\"4be6f63d384e206d3995deb814ee454b\"}";
    private static final String PURPUR_BUILD = "{\"build\":\"2332\",\"md5\":\"4be6f63d384e206d3995deb814ee454b\",\"md5\":\"4be6f63d384e206d3995deb814ee454b\"}";
    private static final String FABRIC_GAMES = "[{\"version\":\"1.21.4\",\"stable\":true},{\"version\":\"1.21.3\",\"stable\":true}]";
    private static final String FABRIC_LOADERS = "[{\"loader\":{\"version\":\"0.16.10\",\"stable\":true},"
            + "\"intermediary\":{\"version\":\"1.21.4\"}}]";
    private static final String FABRIC_INSTALLERS = "[{\"version\":\"1.0.1\",\"stable\":true}]";

    private static SoftwareCatalog catalog() {
        return catalog(answers());
    }

    private static SoftwareCatalog catalog(Map<String, String> answers) {
        return new SoftwareCatalog(url -> {
            String answer = answers.get(url);
            if (answer == null) {
                throw new IOException("the test has no recorded answer for " + url);
            }
            return answer;
        });
    }

    private static Map<String, String> answers() {
        Map<String, String> answers = new HashMap<>();
        answers.put("https://fill.papermc.io/v3/projects/paper/versions", PAPER_VERSIONS);
        answers.put("https://fill.papermc.io/v3/projects/paper/versions/1.21.5/builds?channel=STABLE", "[]");
        answers.put("https://fill.papermc.io/v3/projects/paper/versions/1.21.4/builds?channel=STABLE",
                PAPER_BUILDS);
        answers.put("https://fill.papermc.io/v3/projects/paper/versions/1.21.3/builds?channel=STABLE", "[]");
        answers.put("https://fill.papermc.io/v3/projects/paper/versions/1.21.5/builds", PAPER_EXPERIMENTAL_BUILDS);
        answers.put("https://fill.papermc.io/v3/projects/paper/versions/1.21.4/builds", PAPER_BUILDS);
        answers.put("https://fill.papermc.io/v3/projects/folia/versions", PAPER_VERSIONS.replace("[100]", "[]"));
        answers.put("https://fill.papermc.io/v3/projects/folia/versions/1.21.5/builds?channel=STABLE", "[]");
        answers.put("https://fill.papermc.io/v3/projects/folia/versions/1.21.4/builds?channel=STABLE",
                PAPER_BUILDS);
        answers.put("https://fill.papermc.io/v3/projects/folia/versions/1.21.3/builds?channel=STABLE", "[]");
        answers.put("https://fill.papermc.io/v3/projects/folia/versions/1.21.4/builds", PAPER_BUILDS);
        answers.put("https://fill.papermc.io/v3/projects/folia/versions/1.21.3/builds", "[]");
        answers.put("https://launchermeta.mojang.com/mc/game/version_manifest_v2.json", VANILLA_MANIFEST);
        answers.put("https://piston-meta.mojang.com/v1/packages/abc/1.21.4.json", VANILLA_VERSION);
        answers.put("https://api.purpurmc.org/v2/purpur", PURPUR_VERSIONS);
        answers.put("https://api.purpurmc.org/v2/purpur/1.21.4/latest", PURPUR_LATEST);
        answers.put("https://api.purpurmc.org/v2/purpur/1.21.4/2332", PURPUR_BUILD);
        answers.put("https://meta.fabricmc.net/v2/versions/game", FABRIC_GAMES);
        answers.put("https://meta.fabricmc.net/v2/versions/loader/1.21.4", FABRIC_LOADERS);
        answers.put("https://meta.fabricmc.net/v2/versions/installer", FABRIC_INSTALLERS);
        return answers;
    }

    @Test
    void theCatalogueOffersTheCoresPeopleActuallyAskFor() {
        List<String> ids = SoftwareCatalog.choices().stream().map(SoftwareCatalog.Choice::id).toList();

        assertTrue(ids.containsAll(List.of("paper", "purpur", "vanilla", "fabric", "velocity", "folia")));
        assertTrue(SoftwareCatalog.knows("paper"));
        assertTrue(SoftwareCatalog.knows("PAPER"));
        assertFalse(SoftwareCatalog.knows("minecraft-forge-2"));
        assertFalse(SoftwareCatalog.knows(null));
    }

    @Test
    void paperResolvesToTheNewestStableBuildWithItsChecksumAndJavaRequirement() throws Exception {
        Software software = catalog().resolve("paper", "1.21.4", null);

        assertEquals("paper", software.provider());
        assertEquals("Paper", software.providerName());
        assertEquals("1.21.4", software.version());
        assertEquals("232", software.buildId(), "the beta build published after it must not be chosen");
        assertEquals("paper-1.21.4-232.jar", software.fileName());
        assertEquals("5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc", software.checksum());
        assertEquals(Software.Checksum.SHA256, software.checksumAlgorithm());
        assertEquals(51_437_498L, software.size());
        assertEquals(21, software.minimumJava());
        assertEquals(List.of("-XX:+UseG1GC", "-XX:+ParallelRefProcEnabled"), software.recommendedFlags());
        assertTrue(software.isVerifiable());
        assertFalse(software.installerRequired());
    }

    @Test
    void paperCanBeAskedForOneParticularBuild() throws Exception {
        Software software = catalog().resolve("paper", "1.21.4", "231");

        assertEquals("231", software.buildId());
        assertEquals("paper-1.21.4-231.jar", software.fileName());
        assertEquals(51_437_400L, software.size());
    }

    @Test
    void aVersionTheProviderDoesNotServeIsRefused() {
        IOException error = assertThrows(IOException.class, () -> catalog().resolve("paper", "1.7.10", null));
        assertTrue(error.getMessage().contains("1.7.10"), error.getMessage());
    }

    @Test
    void aProviderThisCoreDoesNotKnowIsRefused() {
        IOException error = assertThrows(IOException.class, () -> catalog().resolve("bedrock", "1.21", null));
        assertTrue(error.getMessage().contains("does not know"), error.getMessage());
    }

    @Test
    void theVersionsListOffersEveryVersionThatHasABuildAtAll() throws Exception {
        assertEquals(List.of("1.21.5", "1.21.4", "1.21.3"), catalog().minecraftVersions("paper"),
                "1.21.5 has only experimental builds so far: worth offering, and not the one chosen by default");
        assertEquals(List.of("1.21.5", "1.21.4"), catalog().minecraftVersions("folia"));
        assertEquals(List.of("1.21.4", "1.21.3"), catalog().minecraftVersions("vanilla"),
                "snapshots are not what an operator wants in the list");
        assertEquals(List.of("1.21.4", "1.21.3"), catalog().minecraftVersions("purpur"));
        assertEquals(List.of("1.21.4", "1.21.3"), catalog().minecraftVersions("fabric"));
    }

    @Test
    void openingThePickerDoesNotDownloadEveryBuildHistory() throws Exception {
        List<String> requests = new java.util.ArrayList<>();
        SoftwareCatalog catalog = new SoftwareCatalog(url -> {
            requests.add(url);
            return answers().get(url);
        });
        List<String> versions = catalog.minecraftVersions(" Paper ");
        assertEquals(1, requests.size());
        assertEquals("1.21.4", catalog.defaultVersion("paper", versions));
        assertEquals(3, requests.size(), "only the two latest candidates need a channel check");
        assertEquals("1.21.4", catalog.defaultVersion("paper", catalog.minecraftVersions("paper")));
        assertEquals(3, requests.size(), "reuse both the index and channel checks");
    }

    @Test
    void theDefaultVersionIsTheNewestOneThatCanActuallyBeInstalled() throws Exception {
        Software software = catalog().resolve("paper", null, null);

        assertEquals("1.21.4", software.version(),
                "the newest version Paper lists had no stable build: taking it leaves a server with no core");
        assertEquals("232", software.buildId());
    }

    @Test
    void aVersionWithNoStableBuildIsInstalledFromItsNewestBuild() throws Exception {
        Software software = catalog().resolve("paper", "1.21.5", null);

        assertEquals("1.21.5", software.version());
        assertEquals("271", software.buildId(), "the newest build there is, which is the experimental one");
        assertTrue(!catalog().stableBuild("paper", "1.21.5"), "and the panel says it is not a stable build");
        assertTrue(catalog().stableBuild("paper", "1.21.4"), "which is not the same as a version that has one");
    }

    @Test
    void vanillaResolvesWithTheShaMojangPublishes() throws Exception {
        Software software = catalog().resolve("vanilla", "1.21.4", null);

        assertEquals("server.jar", software.fileName());
        assertEquals("61082a6d523bb729ae1e775a0c3c74bdee576c27", software.checksum());
        assertEquals(Software.Checksum.SHA1, software.checksumAlgorithm());
        assertEquals(64_185_881L, software.size());
        assertEquals(21, software.minimumJava(), "from the version's own document");
        assertTrue(software.isVerifiable());
    }

    @Test
    void vanillaWithoutAVersionTakesTheCurrentRelease() throws Exception {
        assertEquals("1.21.4", catalog().resolve("vanilla", null, null).version());
    }

    /**
     * The Java requirement comes from the version's own metadata, not from a table.
     *
     * <p>A table cannot keep up: this one answered 21 for everything from 1.20.5 on, so the first version that
     * moved on - it is 25 now - was installed on a JVM it cannot run on, and died at start with
     * {@code UnsupportedClassVersionError} while the panel said the install was fine. Mojang names the major
     * version in the version's document, and every core that serves that version asks for it there.
     */
    @Test
    void theJavaRequirementComesFromTheVersionsOwnMetadata() throws Exception {
        Map<String, String> answers = answers();
        answers.put("https://launchermeta.mojang.com/mc/game/version_manifest_v2.json", """
                {"latest":{"release":"27.1","snapshot":"27.1-a"},"versions":[
                  {"id":"27.1","type":"release","url":"https://piston-meta.mojang.com/v1/packages/zzz/27.1.json"}]}""");
        answers.put("https://piston-meta.mojang.com/v1/packages/zzz/27.1.json", """
                {"javaVersion":{"component":"java-runtime-zeta","majorVersion":25},
                 "downloads":{"server":{"sha1":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","size":1,
                   "url":"https://piston-data.mojang.com/v1/objects/aa/server.jar"}}}""");
        answers.put("https://meta.fabricmc.net/v2/versions/loader/27.1", FABRIC_LOADERS);

        assertEquals(25, catalog(answers).resolve("vanilla", "27.1", null).minimumJava(),
                "the table would have said 21, and the server would not have started");
        assertEquals(25, catalog(answers).resolve("fabric", "27.1", null).minimumJava(),
                "a loader runs on the Minecraft version's Java, so it is asked for in the same place");
    }

    @Test
    void purpurResolvesWithItsMd5() throws Exception {
        Software software = catalog().resolve("purpur", "1.21.4", null);

        assertEquals("2332", software.buildId());
        assertEquals("4be6f63d384e206d3995deb814ee454b", software.checksum());
        assertEquals(Software.Checksum.MD5, software.checksumAlgorithm());
        assertEquals("purpur-1.21.4-2332.jar", software.fileName());
    }

    @Test
    void fabricResolvesToTheLoaderInstallerUrlAndSaysItCannotBeVerified() throws Exception {
        Software software = catalog().resolve("fabric", "1.21.4", null);

        assertEquals("fabric-server-mc.1.21.4-loader.0.16.10-launcher.1.0.1.jar", software.fileName());
        assertTrue(software.url().endsWith("/versions/loader/1.21.4/0.16.10/1.0.1/server/jar"));
        assertFalse(software.isVerifiable(), "Fabric publishes no checksum for the server jar");
        assertEquals(Software.Checksum.NONE, software.checksumAlgorithm());
    }

    @Test
    void aProviderThatCannotBeReachedSurfacesAsAnErrorRatherThanAnEmptyInstall() {
        SoftwareCatalog broken = new SoftwareCatalog(url -> {
            throw new IOException("connection reset");
        });

        IOException error = assertThrows(IOException.class, () -> broken.resolve("paper", "1.21.4", null));
        assertTrue(error.getMessage().contains("connection reset"), error.getMessage());
    }

    @Test
    void anAnswerThatIsNotJsonIsReportedAsSuch() {
        SoftwareCatalog broken = new SoftwareCatalog(url -> "<html>maintenance</html>");

        IOException error = assertThrows(IOException.class, () -> broken.minecraftVersions("paper"));
        assertTrue(error.getMessage().contains("could not be read"), error.getMessage());
    }

    @Test
    void aSoftwareWithoutAUsableFileNameIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Software("paper", "Paper", "1.21", "", "../escape.jar",
                "https://example.com/x", "", Software.Checksum.NONE, 0, 21, List.of(), false));
        assertThrows(IllegalArgumentException.class, () -> new Software("paper", "Paper", "1.21", "", "",
                "https://example.com/x", "", Software.Checksum.NONE, 0, 21, List.of(), false));
    }

    @Test
    void prereleasesAreNotOfferedAsVersions() {
        assertEquals(java.util.List.of("1.21.4", "1.21.3"), SoftwareCatalog.stableOnly(
                java.util.List.of("1.21.4", "1.21.4-rc1", "1.21.3", "24w45a", "1.21.3-pre2")));
        assertEquals(java.util.List.of("26.4", "26.1.1"), SoftwareCatalog.stableOnly(
                java.util.List.of("26.4", "26.1.1")), "a year-based release is a release");
        assertEquals(java.util.List.of("1.21-pre1"),
                SoftwareCatalog.stableOnly(java.util.List.of("1.21-pre1")),
                "when there is nothing but prereleases, they are still offered: an empty list is worse");
    }

    @Test
    void bungeeCordReplacesWaterfallInTheCatalogue() {
        java.util.List<String> ids = SoftwareCatalog.choices().stream().map(SoftwareCatalog.Choice::id).toList();

        assertTrue(ids.contains("bungeecord"), ids.toString());
        assertFalse(ids.contains("waterfall"), "Waterfall is end of life and is not offered: " + ids);
        assertTrue(SoftwareCatalog.knows("bungeecord"));
    }

    @Test
    void bungeeCordResolvesToItsOwnJarAndSaysThereIsNoChecksum() throws Exception {
        SoftwareCatalog catalogue = new SoftwareCatalog(url -> {
            throw new IOException("no network call is needed for BungeeCord");
        });

        Software bungee = catalogue.resolve("bungeecord", null, null);

        assertEquals("BungeeCord.jar", bungee.fileName());
        assertTrue(bungee.url().contains("BungeeCord.jar"), bungee.url());
        assertEquals(Software.Checksum.NONE, bungee.checksumAlgorithm());
        assertEquals("", bungee.checksum(), "and no invented digest to verify it against");
        assertFalse(bungee.installerRequired(), "it starts from the jar, like any other server");
        assertEquals(java.util.List.of("latest"), catalogue.minecraftVersions("bungeecord"));
    }
}