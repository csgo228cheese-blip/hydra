package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import net.hydra.core.CoreConfig;
import net.hydra.core.Marketplace;
import net.hydra.core.Permission;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The marketplace as the panel offers it: a search that already knows this server's loader and version, and
 * an install that lands in the folder that loader reads.
 */
class MarketplacePanelTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private Marketplace catalogue(Path root) throws Exception {
        Path jar = root.resolve("sodium-0.8.15.jar");
        Files.writeString(jar, "the mod bytes");
        String sha1 = net.hydra.core.Downloader.digest(jar, "SHA-1");
        String versions = """
                [{"id":"rel222","version_number":"0.8.15","version_type":"release","game_versions":["1.21.1"],
                  "loaders":["fabric"],
                  "files":[{"filename":"sodium-0.8.15.jar","primary":true,"size":300,"url":"%URL%",
                            "hashes":{"sha1":"%SHA1%"}}]}]"""
                .replace("%URL%", jar.toUri().toString())
                .replace("%SHA1%", sha1);
        String search = """
                {"hits":[{"project_id":"AANobbMI","slug":"sodium","title":"Sodium","description":"Rendering engine",
                  "author":"jellysquid3","icon_url":"https://cdn.modrinth.com/data/AANobbMI/icon.png",
                  "downloads":40000000,"project_type":"mod","categories":["fabric"],"versions":["1.21.1"]}]}""";
        return new Marketplace(url -> {
            if (url.startsWith("https://api.modrinth.com/v2/search")) {
                return search;
            }
            return url.contains("does-not-exist") ? "[]" : versions;
        });
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        }, new SoftwareCatalog(url -> {
            throw new IOException("the tests have no network");
        }), false, CoreConfig.Smtp.NONE, "", catalogue(root));
    }

    @Test
    void aSearchAsksForThisServerLoaderAndVersion(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(
                net.hydra.core.Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.get("/api/client/servers/" + instance.id()
                + "/marketplace/search?q=sodium");

        assertEquals(200, answer.statusCode(), answer.body());
        assertEquals("Sodium", panel.json(answer).getAsJsonArray("data").get(0).getAsJsonObject()
                .get("title").getAsString());
    }

    @Test
    void installingAFabricModPutsItInModsAndSaysSo(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(
                net.hydra.core.Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.post("/api/client/servers/" + instance.id() + "/marketplace/install",
                "{\"projectId\":\"AANobbMI\"}");

        assertEquals(200, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).get("status").getAsString().contains("restart"), answer.body());
        Path installed = panel.core().instanceDirectory(instance.id()).resolve("mods").resolve("sodium-0.8.15.jar");
        assertTrue(Files.isRegularFile(installed), "a Fabric server reads mods/, not plugins/");
        assertTrue(panel.activity().recent("server:marketplace.install", 5).stream()
                        .anyMatch(entry -> entry.serverId().equals(instance.id())),
                "the install is in the audit log");
    }

    @Test
    void aPaperServerGetsPluginsInstead(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(
                net.hydra.core.Instance.server("survival", 25566).withSoftware("paper", "1.21.4"));
        panel.loginAsOwner();

        assertEquals(200, panel.post("/api/client/servers/" + instance.id() + "/marketplace/install",
                "{\"projectId\":\"AANobbMI\"}").statusCode());
        assertTrue(Files.isRegularFile(panel.core().instanceDirectory(instance.id())
                .resolve("plugins").resolve("sodium-0.8.15.jar")));
    }

    @Test
    void aProjectWithNothingForThisServerIsRefusedReadably(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(
                net.hydra.core.Instance.server("survival", 25566).withSoftware("forge", "1.20.1"));
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.post("/api/client/servers/" + instance.id() + "/marketplace/install",
                "{\"projectId\":\"does-not-exist\"}");

        assertEquals(422, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("no file for"), answer.body());
        assertFalse(Files.exists(panel.core().instanceDirectory(instance.id()).resolve("plugins")), "nothing was written");
    }

    @Test
    void installingNeedsThePermissionToWriteFiles(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(
                net.hydra.core.Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), instance.id(), Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        HttpResponse<String> answer = panel.post("/api/client/servers/" + instance.id() + "/marketplace/install",
                "{\"projectId\":\"AANobbMI\"}");

        assertEquals(403, answer.statusCode(), answer.body());
        assertFalse(Files.exists(panel.core().instanceDirectory(instance.id()).resolve("mods")));
    }

    @Test
    void anOldMarketplaceBookmarkLandsOnTheNewScreen(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("modded", 25566)
                .withSoftware("fabric", "1.21.1"));
        panel.loginAsOwner();

        HttpResponse<String> page = panel.get("/marketplace?server=" + instance.id());

        assertEquals(302, page.statusCode(), page.body());
        assertEquals("/server/modded/marketplace", page.headers().firstValue("Location").orElse(""),
                "the marketplace is a section of the server now, so an old link has to end up in it");
    }

    @Test
    void theMarketplacePageSendsASignedOutVisitorToSignIn(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> page = panel.get("/marketplace");

        assertEquals(302, page.statusCode(), page.body());
        assertTrue(page.headers().firstValue("Location").orElse("").contains("/auth/login"));
    }

    @Test
    void aCatalogueThatCannotBeReachedIsReportedAsTheProviderFault(@TempDir Path root) throws Exception {
        panel = PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        }, new SoftwareCatalog(url -> {
            throw new IOException("the tests have no network");
        }), false, CoreConfig.Smtp.NONE, "", new Marketplace(url -> {
            throw new IOException("Modrinth is unreachable from here");
        }));
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("modded", 25566));
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.get("/api/client/servers/" + instance.id() + "/marketplace/search?q=x");

        assertEquals(502, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("unreachable"), answer.body());
    }
}