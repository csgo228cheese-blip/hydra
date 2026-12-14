package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CurseForge, reached with the launchers' own key mechanism.
 *
 * <p>The answers below are what the live API returned when this was written (a search for a Forge mod on
 * 1.20.1), so the field names are not a guess. What the tests pin is the part that decides whether an
 * install can work at all: the key, the loader ids, and the download address.
 */
class CurseForgeTest {

    private static final String POLYMC = "https://cf.polymc.org/api";

    private static final String SEARCH_ANSWER = """
            {"data":[{"id":123456,"slug":"jei","name":"Just Enough Items","summary":"View items and recipes",
              "downloadCount":300000000,"authors":[{"name":"mezz","url":"https://example/mezz"}],
              "logo":{"thumbnailUrl":"https://media.forgecdn.net/avatars/jei.png"}}]}""";

    private static final String FILES_ANSWER = """
            {"data":[
              {"id":8920212,"displayName":"JEI 1.20.1","fileName":"jei-1.20.1-15.2.0.jar","releaseType":1,
               "fileLength":1234567,"gameVersions":["1.20.1","Forge"],
               "downloadUrl":"https://edge.forgecdn.net/files/8920/212/jei-1.20.1-15.2.0.jar",
               "hashes":[{"value":"130494fd5e5e8eb5ea8008f479a34672e658e653","algo":1},
                         {"value":"1b82bf047b7a1b2e19224d979a6135ea","algo":2}]},
              {"id":9999001,"displayName":"JEI beta","fileName":"jei-1.20.1-15.3.0-beta.jar","releaseType":2,
               "fileLength":999,"gameVersions":["1.20.1","Forge"],"downloadUrl":null,"hashes":[]}
            ]}""";

    /** A fetcher that records every call, so the URLs and the key can be asserted on. */
    private static final class Recorder implements CurseForge.Fetcher {
        private final List<String> urls = new ArrayList<>();
        private final List<String> keys = new ArrayList<>();
        private final Map<String, String> answers;

        Recorder(Map<String, String> answers) {
            this.answers = answers;
        }

        @Override
        public String get(String url, String apiKey) throws IOException {
            urls.add(url);
            keys.add(apiKey);
            String answer = answers.get(url.startsWith("https://api.curseforge.com/v1/mods/search") ? "search"
                    : url.startsWith("https://api.curseforge.com/v1/mods/") ? "files" : url);
            if (answer == null) {
                throw new IOException("the test has no answer for " + url);
            }
            return answer;
        }
    }

    @Test
    void theKeyComesFromPolyMCsServiceWhenTheOperatorHasNotSetOne() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"$2a$10$fromPolymc\"}",
                "search", SEARCH_ANSWER));

        CurseForge.Key key = new CurseForge(recorder).key();

        assertEquals("$2a$10$fromPolymc", key.value());
        assertTrue(key.origin().contains("PolyMC"), key.origin());
    }

    @Test
    void anOperatorsOwnKeyIsPreferredOverTheLaunchers() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"$2a$10$fromPolymc\"}",
                "search", SEARCH_ANSWER));

        CurseForge.Key key = new CurseForge(recorder).withOperatorKey("$2a$10$mine").key();

        assertEquals("$2a$10$mine", key.value());
        assertTrue(recorder.urls.isEmpty(), "no service is asked when the operator already has a key");
    }

    @Test
    void whenTheKeyServiceIsDownThePublishedKeyIsUsed() throws Exception {
        Recorder recorder = new Recorder(Map.of("search", SEARCH_ANSWER));

        CurseForge.Key key = new CurseForge(recorder).key();

        assertTrue(key.origin().contains("PrismLauncher"), key.origin());
        assertEquals("$2a$10$wuAJuNZuted3NORVmpgUC.m8sI.pv1tOPKZyBgLFGjxFp/br0lZCC", key.value());
    }

    @Test
    void aSearchForAModAsksForModsAndCarriesTheKey() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"the-key\"}",
                "search", SEARCH_ANSWER));

        List<CurseForge.Project> projects = new CurseForge(recorder).search("jei", false, "1.20.1", "forge", 10, 0);

        String url = recorder.urls.get(recorder.urls.size() - 1);
        assertTrue(url.contains("classId=6"), "mods are class 6: " + url);
        assertTrue(url.contains("modLoaderType=1"), "Forge is loader 1: " + url);
        assertTrue(url.contains("gameVersion=1.20.1"), url);
        assertEquals("the-key", recorder.keys.get(recorder.keys.size() - 1), "the resolved key authenticates the call");
        assertEquals(1, projects.size());
        CurseForge.Project jei = projects.get(0);
        assertEquals(123456L, jei.id());
        assertEquals("Just Enough Items", jei.name());
        assertEquals("mezz", jei.author());
        assertEquals("mod", jei.projectType());
    }

    @Test
    void aSearchForAPluginAsksForPluginsAndSendsNoLoader() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"k\"}", "search", SEARCH_ANSWER));

        new CurseForge(recorder).search("essentials", true, "1.20.1", "paper", 10, 0);

        String url = recorder.urls.get(recorder.urls.size() - 1);
        assertTrue(url.contains("classId=5"), "plugins are class 5: " + url);
        assertFalse(url.contains("modLoaderType"), "a plugin server has no CurseForge loader: " + url);
    }

    @Test
    void aFileWithADirectDownloadUsesItAndItsSha1() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"k\"}", "files",
                FILES_ANSWER));

        CurseForge.FileVersion file = new CurseForge(recorder).best(123456, "1.20.1", "forge").orElseThrow();

        assertEquals("jei-1.20.1-15.2.0.jar", file.fileName());
        assertEquals("https://edge.forgecdn.net/files/8920/212/jei-1.20.1-15.2.0.jar", file.url());
        assertEquals("130494fd5e5e8eb5ea8008f479a34672e658e653", file.sha1(),
                "algo 1 is sha1, and it is what we verify");
        assertTrue(file.release(), "releaseType 1 is a release, and comes before the beta");
        assertEquals(1234567L, file.size());
    }

    @Test
    void aFileWithNoDirectDownloadFallsBackToThePublishedCdnAddress() {
        assertEquals("https://edge.forgecdn.net/files/8920/212/jei-1.20.1-15.2.0.jar",
                CurseForge.cdnUrl(8920212L, "jei-1.20.1-15.2.0.jar"));
    }

    @Test
    void everyLoaderMinecraftServersUseHasItsCurseForgeNumber() {
        assertEquals(1, CurseForge.loaderType("forge"));
        assertEquals(4, CurseForge.loaderType("fabric"));
        assertEquals(5, CurseForge.loaderType("quilt"));
        assertEquals(6, CurseForge.loaderType("neoforge"));
        assertEquals(null, CurseForge.loaderType("paper"), "a plugin server has no mod loader");
        assertEquals(null, CurseForge.loaderType(""));
    }

    @Test
    void theFacadeRoutesToTheSourceItIsGiven() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"k\"}", "search", SEARCH_ANSWER,
                "files", FILES_ANSWER));
        Marketplace marketplace = new Marketplace(url -> {
            throw new IOException("Modrinth is not part of this test");
        }, new CurseForge(recorder));

        List<Marketplace.Project> projects = marketplace.search(Marketplace.Source.CURSEFORGE, "jei", "mod",
                "forge", "1.20.1", 10, 0);
        Marketplace.FileVersion file = marketplace.best(Marketplace.Source.CURSEFORGE, "123456", "forge", "1.20.1")
                .orElseThrow();

        assertEquals("Just Enough Items", projects.get(0).title());
        assertEquals("123456", projects.get(0).id());
        assertEquals("jei-1.20.1-15.2.0.jar", file.fileName());
        assertTrue(marketplace.hasCurseForge());
    }

    @Test
    void aPanelWithoutTheCurseForgeCatalogueSaysSoInsteadOfFailingOddly() {
        Marketplace marketplace = new Marketplace(url -> "");

        IOException error = assertThrows(IOException.class,
                () -> marketplace.search(Marketplace.Source.CURSEFORGE, "x", "mod", "forge", "", 5, 0));

        assertTrue(error.getMessage().contains("CurseForge"), error.getMessage());
        assertFalse(marketplace.hasCurseForge());
    }

    @Test
    void aProjectIdentifierThatIsNotANumberIsRefusedForCurseForge() throws Exception {
        Recorder recorder = new Recorder(Map.of(POLYMC, "{\"ok\":true,\"token\":\"k\"}", "files", FILES_ANSWER));
        Marketplace marketplace = new Marketplace(url -> "", new CurseForge(recorder));

        IOException error = assertThrows(IOException.class,
                () -> marketplace.best(Marketplace.Source.CURSEFORGE, "sodium", "fabric", "1.21.1"));

        assertTrue(error.getMessage().contains("number"), error.getMessage());
    }
}