package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The catalogue against the real Modrinth: a search, a file that fits, and the bytes on disk with the
 * published checksum.
 *
 * <p>Tagged {@code live}: it is here to be run on purpose after changing anything about the catalogue,
 * because the shapes it depends on are somebody else's to change.
 */
@Tag("live")
class LiveMarketplaceTest {

    @Test
    void aFabricModIsFoundAndInstalledIntoMods(@TempDir Path root) throws Exception {
        Marketplace marketplace = Marketplace.overHttp();

        List<Marketplace.Project> projects = marketplace.search("sodium", "mod", "fabric", "1.21.1", 5, 0);
        System.out.println("[live] " + projects.size() + " results, first: "
                + (projects.isEmpty() ? "-" : projects.get(0).slug() + " (" + projects.get(0).downloads() + ")"));
        assertFalse(projects.isEmpty(), "Modrinth must answer a search for sodium on fabric 1.21.1");
        Marketplace.Project sodium = projects.stream().filter(project -> project.slug().equals("sodium"))
                .findFirst().orElse(projects.get(0));

        Marketplace.FileVersion file = marketplace.best(sodium.id(), "fabric", "1.21.1").orElseThrow();
        System.out.println("[live] installing " + file.fileName() + " (" + file.size() + " bytes, sha1 "
                + file.sha1() + ") from " + file.url());
        assertTrue(file.fileName().endsWith(".jar"));
        assertTrue(file.sha1().length() >= 32, "Modrinth publishes a sha1, and it is what we verify");

        Path panel = root.resolve("panel");
        try (Core core = new Core(panel, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, () -> List.of("unused"), 100))) {
            core.create(Instance.server("modded", 25566).withSoftware("fabric", "1.21.1"));

            Path installed = core.installContent("modded", file.fileName(), file.url(), file.sha1(),
                    ServerLayout.contentDirectory("fabric"));

            assertTrue(Files.isRegularFile(installed));
            assertEquals(file.size(), Files.size(installed), "the bytes on disk are the bytes that were published");
            assertEquals("mods", installed.getParent().getFileName().toString());
            System.out.println("[live] installed to " + installed + " (" + Files.size(installed) + " bytes)");
        }
    }

    @Test
    void aPaperPluginIsFoundForAPaperServer(@TempDir Path root) throws Exception {
        Marketplace marketplace = Marketplace.overHttp();

        List<Marketplace.Project> projects = marketplace.search("essentials", "plugin", "paper", "1.21.4", 5, 0);
        System.out.println("[live] " + projects.size() + " plugin results for paper 1.21.4");
        assertFalse(projects.isEmpty(), "a plugin search on paper must answer");

        Marketplace.Project first = projects.get(0);
        var file = marketplace.best(first.id(), "paper", "1.21.4");
        System.out.println("[live] " + first.slug() + " → " + file.map(f -> f.fileName() + " " + f.size() + " bytes")
                .orElse("no file for paper 1.21.4"));
        assertTrue(file.isPresent(), "and the top result must have something installable for that server");
    }
}