package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Modpacks: a whole server described by somebody else's manifest.
 *
 * <p>The things worth proving are the ones that decide whether the thing can run at all: the loader and its
 * version come from inside the pack, the files that are not for a server are left out, a pack with no server
 * side is not installed without the operator being told, and what is installed lands where the loader reads
 * it.
 */
class ModpacksTest {

    /** Serves prepared JSON and nothing else; every URL the test did not plan for is a failure. */
    private static Modpacks.Fetcher answers(java.util.Map<String, String> byUrl) {
        return url -> {
            for (var entry : byUrl.entrySet()) {
                if (url.contains(entry.getKey())) {
                    return entry.getValue();
                }
            }
            throw new IOException("the test did not expect a request for " + url);
        };
    }

    /** A .mrpack: an index, one server mod, one client-only mod and an override. */
    private static Path mrpack(Path directory, String minecraft, String loaderKey, String loaderVersion,
                               boolean onlyClientMods) throws IOException {
        Path serverJar = directory.resolve("server-mod.jar");
        Path clientJar = directory.resolve("client-mod.jar");
        Files.writeString(serverJar, "the server mod");
        Files.writeString(clientJar, "the client mod");
        Path archive = directory.resolve("pack.mrpack");
        String index = """
                {
                  "formatVersion": 1,
                  "name": "A Pack",
                  "versionId": "1.0",
                  "dependencies": {"minecraft": "%MC%", "%LOADER_KEY%": "%LOADER%"},
                  "files": [
                    {"path": "mods/server-mod.jar", "hashes": {"sha1": "%SERVER_SHA%"}, "env": {"client": "optional",
                     "server": "required"}, "downloads": ["%SERVER_URL%"], "fileSize": 14},
                    {"path": "mods/client-mod.jar", "hashes": {"sha1": "%CLIENT_SHA%"}, "env": {"client": "required",
                     "server": "unsupported"}, "downloads": ["%CLIENT_URL%"], "fileSize": 14}
                  ]
                }
                """
                .replace("%MC%", minecraft)
                .replace("%LOADER_KEY%", loaderKey)
                .replace("%LOADER%", loaderVersion)
                .replace("%SERVER_SHA%", Downloader.digest(serverJar, "SHA-1"))
                .replace("%CLIENT_SHA%", Downloader.digest(clientJar, "SHA-1"))
                .replace("%SERVER_URL%", serverJar.toUri().toString())
                .replace("%CLIENT_URL%", clientJar.toUri().toString());
        if (onlyClientMods) {
            index = index.replace("\"server\": \"required\"", "\"server\": \"unsupported\"");
        }
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("modrinth.index.json"));
            zip.write(index.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("overrides/config/pack.properties"));
            zip.write("from the pack".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("server-overrides/server.properties"));
            zip.write("motd=from the pack\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
    }

    /** A CurseForge pack: a manifest, a mod, and an override. */
    private static Path cursePack(Path directory) throws IOException {
        Path archive = directory.resolve("cf-pack.zip");
        String manifest = """
                {
                  "minecraft": {"version": "1.20.1", "modLoaders": [{"id": "forge-47.2.0", "primary": true}]},
                  "manifestType": "minecraftModpack",
                  "manifestVersion": 1,
                  "name": "A CurseForge Pack",
                  "version": "2.1",
                  "files": [{"projectID": 238222, "fileID": 4693477, "required": true},
                            {"projectID": 999999, "fileID": 1, "required": false}],
                  "overrides": "overrides"
                }
                """;
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifest.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("overrides/config/cf.properties"));
            zip.write("from the pack".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
    }

    private static Modpacks modpacks(Path root, Modpacks.Fetcher fetcher, CurseForge curseForge) {
        return new Modpacks(fetcher, new Marketplace(url -> {
            throw new IOException("Modrinth is not used in this test");
        }), curseForge, root.resolve("runtime").resolve("modpacks"));
    }

    private static String modrinthVersion(Path archive) throws IOException {
        return """
                {"id": "ver1", "version_number": "1.0", "version_type": "release",
                 "game_versions": ["1.21.4"], "loaders": ["fabric"],
                 "files": [{"filename": "pack.mrpack", "primary": true, "size": %SIZE%,
                            "hashes": {"sha1": "%SHA1%"}, "url": "%URL%"}]}
                """
                .replace("%SIZE%", String.valueOf(Files.size(archive)))
                .replace("%SHA1%", Downloader.digest(archive, "SHA-1"))
                .replace("%URL%", archive.toUri().toString());
    }

    @Test
    void theLoaderAndItsVersionComeOutOfThePack(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "fabric-loader", "0.15.11", false);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-1", "{\"title\": \"A Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-1", "ver1");

        assertEquals("1.21.4", plan.minecraft());
        assertEquals("fabric", plan.loader());
        assertEquals("0.15.11", plan.loaderVersion(), "the exact loader the pack was built against");
        assertEquals(1, plan.mods(), "one file is for a server");
        assertEquals(1, plan.clientOnly(), "and one is not");
        assertTrue(plan.serverSide());
        assertFalse(plan.needsConfirmation());
        assertEquals("mrpack", plan.format());
    }

    @Test
    void aPackThatIsOnlyForClientsNeedsConfirming(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "fabric-loader", "0.15.11", true);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-2", "{\"title\": \"A Client Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-2", "ver1");

        assertFalse(plan.serverSide());
        assertTrue(plan.needsConfirmation(),
                "every file is marked as not for a server, which is the one thing the operator must be told");
        assertTrue(plan.note().contains("not for a server"), plan.note());
    }

    @Test
    void anInstallWithoutTheConfirmationIsRefused(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "fabric-loader", "0.15.11", true);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-3", "{\"title\": \"A Client Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));
        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-3", "ver1");
        List<String> progress = new ArrayList<>();

        CoreException error = assertThrows(CoreException.class, () -> modpacks.install(null, null, plan, null,
                progress::add));

        assertTrue(error.getMessage().contains("confirmed"), error.getMessage());
        assertEquals(List.of(), progress, "nothing is downloaded before the operator agrees");

        try (Core core = new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 8192, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, List::of))) {
            Instance server = core.create(Instance.server("confirmed", 25570));
            modpacks.install(core, server, plan, (provider, game, build) -> progress.add(provider),
                    true, true, progress::add);
            assertTrue(progress.contains("fabric"));
            assertFalse(plan.serverSide(), "confirmation does not change the pack metadata");
        }
    }

    @Test
    void aPackWithNoLoaderIsRefused(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "something-else", "1.0", false);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-4", "{\"title\": \"An Odd Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-4", "ver1");

        assertEquals("", plan.loader(), "the pack names no loader this core knows");
        CoreException error = assertThrows(CoreException.class, () -> modpacks.install(null, null, plan, null, line -> { }));
        assertTrue(error.getMessage().contains("which loader"), error.getMessage());
    }

    @Test
    void quiltPacksAreRefusedWithTheReason(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "quilt-loader", "0.20.0", false);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-5", "{\"title\": \"A Quilt Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-5", "ver1");

        assertEquals("quilt", plan.loader());
        CoreException error = assertThrows(CoreException.class, () -> modpacks.install(null, null, plan, null, line -> { }));
        assertTrue(error.getMessage().contains("Quilt"), error.getMessage());
    }

    @Test
    void curseForgePacksAreInstalledFromTheServerPackTheAuthorPublished(@TempDir Path root) throws Exception {
        Path archive = cursePack(root);
        // The client file points at a server pack file; that is the one that must be installed.
        String clientFile = """
                {"data": {"id": 100, "modId": 1234, "displayName": "A Pack 2.1", "fileName": "client.zip",
                          "downloadUrl": "%URL%", "fileLength": %SIZE%, "serverPackFileId": 200,
                          "hashes": [{"value": "%SHA1%", "algo": 1}], "gameVersions": ["1.20.1", "Forge"]}}
                """.replace("%URL%", archive.toUri().toString())
                .replace("%SIZE%", String.valueOf(Files.size(archive)))
                .replace("%SHA1%", Downloader.digest(archive, "SHA-1"));
        String serverFile = clientFile.replace("\"id\": 100", "\"id\": 200")
                .replace("\"fileName\": \"client.zip\"", "\"fileName\": \"server.zip\"")
                .replace("\"serverPackFileId\": 200", "\"serverPackFileId\": 0")
                .replace("\"displayName\": \"A Pack 2.1\"", "\"displayName\": \"A Pack 2.1 server\"")
                .replace("\"gameVersions\": [\"1.20.1\", \"Forge\"]}",
                        "\"gameVersions\": [\"1.20.1\", \"Forge\"], \"isServerPack\": true}");
        CurseForge curseForge = new CurseForge((url, key) -> {
            if (url.contains("/mods/1234/files/100")) {
                return clientFile;
            }
            if (url.contains("/mods/1234/files/200")) {
                return serverFile.replace("\"isServerPack\": false", "\"isServerPack\": true");
            }
            if (url.contains("/mods/1234")) {
                return "{\"data\": {\"id\": 1234, \"slug\": \"a-pack\", \"name\": \"A CurseForge Pack\","
                        + " \"summary\": \"\", \"downloadCount\": 10, \"allowModDistribution\": true}}";
            }
            throw new IOException("unexpected CurseForge request " + url);
        });
        Modpacks modpacks = modpacks(root, url -> {
            throw new IOException("Modrinth is not used in this test");
        }, curseForge);

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.CURSEFORGE, "1234", "100");

        assertEquals("200", plan.versionId(), "the server pack file is installed, not the client one");
        assertEquals("1.20.1", plan.minecraft());
        assertEquals("forge", plan.loader());
        assertEquals("47.2.0", plan.loaderVersion());
        assertTrue(plan.serverSide());
        assertFalse(plan.needsConfirmation());
        assertTrue(plan.note().contains("server pack"), plan.note());
        assertEquals(1, plan.mods(), "the required mod, not the optional one");
        assertEquals(1, plan.optional());
    }

    @Test
    void aCurseForgePackWithNoServerFileNeedsConfirming(@TempDir Path root) throws Exception {
        Path archive = cursePack(root);
        String file = """
                {"data": {"id": 300, "modId": 1234, "displayName": "A Pack 2.2", "fileName": "client.zip",
                          "downloadUrl": "%URL%", "fileLength": %SIZE%, "serverPackFileId": 0,
                          "isServerPack": false, "hashes": [{"value": "%SHA1%", "algo": 1}],
                          "gameVersions": ["1.20.1", "Forge"]}}
                """.replace("%URL%", archive.toUri().toString())
                .replace("%SIZE%", String.valueOf(Files.size(archive)))
                .replace("%SHA1%", Downloader.digest(archive, "SHA-1"));
        CurseForge curseForge = new CurseForge((url, key) -> {
            if (url.contains("/files/300")) {
                return file;
            }
            if (url.contains("/mods/1234")) {
                return "{\"data\": {\"id\": 1234, \"slug\": \"a-pack\", \"name\": \"A Pack\", \"summary\": \"\"}}";
            }
            throw new IOException("unexpected CurseForge request " + url);
        });
        Modpacks modpacks = modpacks(root, url -> {
            throw new IOException("Modrinth is not used in this test");
        }, curseForge);

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.CURSEFORGE, "1234", "300");

        assertFalse(plan.serverSide());
        assertTrue(plan.needsConfirmation());
        assertTrue(plan.note().contains("no server pack"), plan.note());
    }

    @Test
    void aReadyMadeServerPackIsNotDownloadedToBeReadAndIsUnpackedAsItIs(@TempDir Path root) throws Exception {
        // Some authors publish a complete server as their server pack: a directory, not a manifest.
        Path archive = root.resolve("ServerFiles.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("server.jar"));
            zip.write("the server".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("mods/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("mods/mega-mod.jar"));
            zip.write("the mod".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("user_jvm_args.txt"));
            zip.write("-Xmx8G\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        String serverFile = """
                {"data": {"id": 500, "modId": 1234, "displayName": "ATM10 ServerFiles", "fileName": "ServerFiles.zip",
                          "downloadUrl": "%URL%", "fileLength": %SIZE%, "serverPackFileId": 0, "isServerPack": true,
                          "hashes": [{"value": "%SHA1%", "algo": 1}],
                          "modules": [{"name": "mods"}, {"name": "user_jvm_args.txt"}],
                          "gameVersions": ["1.21.1", "NeoForge"]}}
                """.replace("%URL%", archive.toUri().toString())
                .replace("%SIZE%", String.valueOf(Files.size(archive)))
                .replace("%SHA1%", Downloader.digest(archive, "SHA-1"));
        CurseForge curseForge = new CurseForge((url, key) -> {
            if (url.contains("/files/500")) {
                return serverFile;
            }
            if (url.contains("/mods/1234")) {
                return "{\"data\": {\"id\": 1234, \"slug\": \"atm10\", \"name\": \"All the Mods 10\","
                        + " \"summary\": \"\"}}";
            }
            throw new IOException("unexpected CurseForge request " + url);
        });
        Modpacks modpacks = modpacks(root, url -> {
            throw new IOException("Modrinth is not used in this test");
        }, curseForge);

        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.CURSEFORGE, "1234", "500");

        assertEquals("curseforge-files", plan.format());
        assertEquals("1.21.1", plan.minecraft());
        assertEquals("neoforge", plan.loader(),
                "the loader name comes from the file's own game versions");
        assertTrue(plan.serverSide());
        assertFalse(plan.needsConfirmation());
        assertNull(plan.archive(), "the plan does not download a gigabyte to look for a manifest it has not got");
        assertTrue(plan.note().contains("ready-made server"), plan.note());

        Core core = new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 8192, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, List::of));
        Instance instance = core.create(Instance.server("atm10", 25571));

        modpacks.install(core, instance, plan, null, true, line -> { });

        Path server = core.instanceDirectory("atm10");
        assertTrue(Files.isRegularFile(server.resolve("server.jar")), "everything in the archive is unpacked");
        assertTrue(Files.isRegularFile(server.resolve("mods/mega-mod.jar")));
        assertTrue(Files.isRegularFile(server.resolve("user_jvm_args.txt")));
        assertEquals("server.jar", core.instances().get(0).jar(),
                "and the launch shape is read from what landed on disk");
    }

    @Test
    void installingPutsTheModsWhereTheLoaderReadsThemAndAppliesTheOverrides(@TempDir Path root) throws Exception {
        Path pack = mrpack(root, "1.21.4", "fabric-loader", "0.15.11", false);
        Modpacks modpacks = modpacks(root, answers(java.util.Map.of(
                "/project/pack-6", "{\"title\": \"A Pack\"}",
                "/version/ver1", modrinthVersion(pack))), new CurseForge((url, key) -> {
            throw new IOException("no CurseForge here");
        }));
        Modpacks.Plan plan = modpacks.plan(Modpacks.Source.MODRINTH, "pack-6", "ver1");

        // A loader jar next to the pack, so the install needs no network at all.
        Path loaderJar = root.resolve("fabric-server-launch.jar");
        Files.writeString(loaderJar, "the loader");
        Software loader = new Software("fabric", "Fabric", "1.21.4", "0.15.11", "fabric.jar",
                loaderJar.toUri().toString(), Downloader.digest(loaderJar, "SHA-1"), Software.Checksum.SHA1,
                Files.size(loaderJar), 17, List.of(), false);
        Core core = new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 8192, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, List::of));
        Instance instance = core.create(Instance.server("packed", 25570));
        List<String> progress = new ArrayList<>();

        Modpacks.LoaderInstaller installer = (provider, minecraft, loaderVersion) -> {
            assertEquals("fabric", provider);
            assertEquals("1.21.4", minecraft);
            assertEquals("0.15.11", loaderVersion, "the version the pack named, not the newest");
            core.install(instance.id(), loader, progress::add);
        };

        modpacks.install(core, instance, plan, installer, true, progress::add);

        Path server = core.instanceDirectory("packed");
        assertTrue(Files.isRegularFile(server.resolve("mods/server-mod.jar")),
                "the mod the pack says a server needs is in mods/");
        assertFalse(Files.exists(server.resolve("mods/client-mod.jar")),
                "the client-only one is not");
        assertEquals("from the pack", Files.readString(server.resolve("config/pack.properties")),
                "the pack's overrides are applied");
        assertEquals("motd=from the pack\n", Files.readString(server.resolve("server.properties")),
                "and its server-specific ones last");
        assertEquals("fabric.jar", core.instances().get(0).jar(), "the loader the pack asked for is installed");
        assertTrue(progress.stream().anyMatch(line -> line.contains("Restart the server")), progress.toString());
    }
}