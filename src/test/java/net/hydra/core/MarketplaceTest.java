package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The catalogue, checked against recorded answers from Modrinth.
 *
 * <p>What a marketplace has to get right is boring and load-bearing: the file it installs must be the one
 * that fits this server's loader and Minecraft version, it must be the primary file of that version (not
 * a sources jar), and its checksum must be checked. A jar in the wrong folder is a plugin that silently
 * does nothing.
 */
class MarketplaceTest {

    private static final String SEARCH_URL = "https://api.modrinth.com/v2/search?query=sodium&limit=2&offset=0"
            + "&index=relevance&facets=%5B%5B%22project_type%3Amod%22%5D%5D";
    private static final String VERSIONS_URL =
            "https://api.modrinth.com/v2/project/AANobbMI/version?loaders=%5B%22fabric%22%5D"
                    + "&game_versions=%5B%221.21.1%22%5D";

    private static final String SEARCH_ANSWER = """
            {"hits":[
              {"project_id":"AANobbMI","slug":"sodium","title":"Sodium","description":"Modern rendering engine",
               "author":"jellysquid3","icon_url":"https://cdn.modrinth.com/data/AANobbMI/icon.png",
               "downloads":40000000,"project_type":"mod","categories":["fabric","optimization"],
               "versions":["1.21.1","1.21"]}
            ],"total_hits":1}""";

    private static final String VERSIONS_ANSWER = """
            [
              {"id":"beta111","version_number":"0.9.0-beta","version_type":"beta","game_versions":["1.21.1"],
               "loaders":["fabric"],
               "files":[{"filename":"sodium-beta.jar","primary":true,"size":100,"url":"https://cdn.example/sodium-beta.jar",
                         "hashes":{"sha1":"aaaa","sha512":"bbbb"}}]},
              {"id":"rel222","version_number":"0.8.15","version_type":"release","game_versions":["1.21.1"],
               "loaders":["fabric"],
               "files":[{"filename":"sodium-0.8.15.jar","primary":false,"size":200,"url":"https://cdn.example/sources.jar",
                         "hashes":{"sha1":"cccc"}},
                        {"filename":"sodium-0.8.15.jar","primary":true,"size":300,"url":"https://cdn.example/sodium-0.8.15.jar",
                         "hashes":{"sha1":"dddd","sha512":"eeee"}}]}
            ]""";

    private static Marketplace catalog(String search, String versions) {
        return new Marketplace(url -> {
            if (url.startsWith("https://api.modrinth.com/v2/search")) {
                return search;
            }
            if (url.startsWith("https://api.modrinth.com/v2/project/")) {
                return versions;
            }
            throw new IOException("the test has no answer for " + url);
        });
    }

    @Test
    void aSearchCarriesTheLoaderAndVersionFacetsAndReadsTheHits() throws Exception {
        List<String> asked = new java.util.ArrayList<>();
        Marketplace marketplace = new Marketplace(url -> {
            asked.add(url);
            return SEARCH_ANSWER;
        });

        List<Marketplace.Project> projects = marketplace.search("sodium", "mod", "", "", 2, 0);

        assertEquals(1, projects.size());
        Marketplace.Project sodium = projects.get(0);
        assertEquals("AANobbMI", sodium.id());
        assertEquals("Sodium", sodium.title());
        assertEquals(40_000_000L, sodium.downloads());
        assertEquals(List.of("fabric", "optimization"), sodium.loaders());
        assertTrue(asked.get(0).contains("facets=%5B%5B%22project_type%3Amod%22%5D%5D"),
                "the type becomes a facet, and it is url-encoded: " + asked.get(0));
    }

    @Test
    void theLoaderAndVersionBecomeTheirOwnFacets() throws Exception {
        List<String> asked = new java.util.ArrayList<>();
        Marketplace marketplace = new Marketplace(url -> {
            asked.add(url);
            return "{\"hits\":[]}";
        });

        marketplace.search("", "plugin", "paper", "1.21.4", 10, 0);

        String url = asked.get(0);
        assertTrue(url.contains("%22categories%3Apaper%22"), url);
        assertTrue(url.contains("%22versions%3A1.21.4%22"), url);
    }

    @Test
    void aReleaseIsPreferredOverANewerBeta() throws Exception {
        Marketplace marketplace = catalog(SEARCH_ANSWER, VERSIONS_ANSWER);

        List<Marketplace.FileVersion> versions = marketplace.versions("AANobbMI", "fabric", "1.21.1");

        assertEquals(2, versions.size());
        assertEquals("rel222", versions.get(0).versionId(), "the release comes first even though the beta is newer");
        assertTrue(versions.get(0).release());
        assertEquals("0.9.0-beta", versions.get(1).versionNumber());
    }

    @Test
    void thePrimaryFileIsTheOneThatGetsInstalled() throws Exception {
        Marketplace marketplace = catalog(SEARCH_ANSWER, VERSIONS_ANSWER);

        Marketplace.FileVersion best = marketplace.best("AANobbMI", "fabric", "1.21.1").orElseThrow();

        assertEquals("sodium-0.8.15.jar", best.fileName());
        assertEquals("https://cdn.example/sodium-0.8.15.jar", best.url());
        assertEquals("dddd", best.sha1(), "the checksum comes from the published hashes");
        assertEquals(300L, best.size());
    }

    @Test
    void aProjectWithNothingForThisServerIsEmptyRatherThanAWrongFile() throws Exception {
        Marketplace marketplace = catalog(SEARCH_ANSWER, "[]");

        assertEquals(Optional.empty(), marketplace.best("AANobbMI", "forge", "1.21.1"));
    }

    @Test
    void aProviderAnswerThatIsNotJsonIsReportedAsSuch() {
        Marketplace marketplace = catalog("<html>not json</html>", "[]");

        IOException error = assertThrows(IOException.class, () -> marketplace.search("x", "", "", "", 5, 0));
        assertTrue(error.getMessage().contains("could not be read"), error.getMessage());
    }

    @Test
    void aPluginGoesWhereTheServerLooksForIt() {
        assertEquals("plugins", ServerLayout.contentDirectory("paper"));
        assertEquals("plugins", ServerLayout.contentDirectory("purpur"));
        assertEquals("plugins", ServerLayout.contentDirectory("velocity"));
        assertEquals("mods", ServerLayout.contentDirectory("fabric"));
        assertEquals("mods", ServerLayout.contentDirectory("forge"));
        assertEquals("mods", ServerLayout.contentDirectory("neoforge"));
        assertEquals("plugins", ServerLayout.contentDirectory(""), "a plain server reads plugins");
        assertEquals("world/datapacks", ServerLayout.datapackDirectory());
    }

    @Test
    void installingContentLandsInTheRightFolderAndIsVerified(@TempDir Path root) throws Exception {
        Path jar = root.resolve("fixture-mod.jar");
        Files.writeString(jar, "the mod bytes");
        String sha1 = Downloader.digest(jar, "SHA-1");
        try (Core core = new Core(root.resolve("panel"), new CoreConfig("127.0.0.1", 8080, 25565, 0,
                List.of(), "", ""), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of("unused"), 100))) {
            core.create(Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));

            Path installed = core.installContent("modded", "some-mod.jar", jar.toUri().toString(), sha1,
                    ServerLayout.contentDirectory("fabric"));

            assertEquals("some-mod.jar", installed.getFileName().toString());
            assertEquals("mods", installed.getParent().getFileName().toString());
            assertEquals("the mod bytes", Files.readString(installed));
        }
    }

    @Test
    void aWrongChecksumLeavesNothingBehind(@TempDir Path root) throws Exception {
        Path jar = root.resolve("fixture-mod.jar");
        Files.writeString(jar, "the mod bytes");
        try (Core core = new Core(root.resolve("panel"), new CoreConfig("127.0.0.1", 8080, 25565, 0,
                List.of(), "", ""), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of("unused"), 100))) {
            core.create(Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));

            CoreException error = assertThrows(CoreException.class, () -> core.installContent("modded",
                    "some-mod.jar", jar.toUri().toString(), "0000000000000000000000000000000000000000", "mods"));

            assertEquals(CoreException.Kind.FAILED, error.kind());
            assertTrue(!Files.exists(core.instanceDirectory("modded").resolve("mods").resolve("some-mod.jar")),
                    "a file that failed its checksum must not be left where the server would load it");
        }
    }

    @Test
    void installingOutsideTheKnownContentDirectoriesIsRefused(@TempDir Path root) throws Exception {
        try (Core core = new Core(root.resolve("panel"), new CoreConfig("127.0.0.1", 8080, 25565, 0,
                List.of(), "", ""), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of("unused"), 100))) {
            core.create(Instance.server("survival", 25566));

            CoreException error = assertThrows(CoreException.class,
                    () -> core.installContent("survival", "x.jar", "https://example/x.jar", "", "../lib"));

            assertEquals(CoreException.Kind.INVALID, error.kind());
        }
    }
}