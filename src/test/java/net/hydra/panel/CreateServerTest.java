package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.hydra.core.Instance;
import net.hydra.core.Permission;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Creating a server and pressing install, end to end: the page, the catalogue, the background
 * install, and what happens to access when the server goes away.
 *
 * <p>The provider answers and the download are local files, so the test proves the wiring rather
 * than the internet's mood.
 */
class CreateServerTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    /** A catalogue whose "download" is a local file standing in for a Paper jar. */
    private SoftwareCatalog catalogue(Path root) throws Exception {
        return catalogue(root, true);
    }

    /** The same, with Mojang reachable or not: the vanilla fetch is best effort and must never fail an install. */
    private SoftwareCatalog catalogue(Path root, boolean mojangReachable) throws Exception {
        Path jar = root.resolve("fixture-paper.jar");
        Files.writeString(jar, "the paper bytes");
        String sha256 = net.hydra.core.Downloader.digest(jar, "SHA-256");
        String versions = """
                {"project":{"id":"paper","name":"Paper"},"versions":[
                  {"version":{"id":"1.21.4","java":{"version":{"minimum":21},"flags":{"recommended":["-XX:+UseG1GC"]}}},
                   "builds":[232]}]}""";
        String builds = "[{\"id\":232,\"channel\":\"STABLE\",\"downloads\":{\"server:default\":{\"name\":\"paper.jar\","
                + "\"checksums\":{\"sha256\":\"" + sha256 + "\"},\"size\":15,\"url\":\"" + jar.toUri() + "\"}}}]";
        // The vanilla jar the Paper launcher fetches for itself on the first start: the install fetches it now, so
        // the fixture has to serve it the way Mojang would.
        java.nio.file.Path vanillaJar = root.resolve("fixture-vanilla.jar");
        java.nio.file.Files.writeString(vanillaJar, "the vanilla bytes");
        String vanillaSha1 = net.hydra.core.Downloader.digest(vanillaJar, "SHA-1");
        String vanillaManifest = """
                {"latest":{"release":"1.21.4","snapshot":"25w03a"},"versions":[
                  {"id":"1.21.4","type":"release","url":"https://piston-meta.mojang.com/v1/packages/abc/1.21.4.json"}]}""";
        String vanillaVersion = "{\"downloads\":{\"server\":{\"sha1\":\"" + vanillaSha1 + "\",\"size\":18,"
                + "\"url\":\"" + vanillaJar.toUri() + "\"}}}";
        return new SoftwareCatalog(url -> {
            if (url.endsWith("/projects/paper/versions")) {
                return versions;
            }
            if (url.endsWith("/versions/1.21.4/builds")) {
                return builds;
            }
            if (url.endsWith("version_manifest_v2.json")) {
                if (!mojangReachable) {
                    throw new java.io.IOException("HTTP connect timed out");
                }
                return vanillaManifest;
            }
            if (url.equals("https://piston-meta.mojang.com/v1/packages/abc/1.21.4.json")) {
                return vanillaVersion;
            }
            throw new java.io.IOException("the test has no answer for " + url);
        });
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> new net.hydra.core.SubprocessRuntime(instance,
                directory, CreateServerTest::standInProcess, 500), catalogue(root));
    }

    /**
     * An install that cannot reach Mojang still installs.
     *
     * <p>The vanilla server jar is fetched during the install so that a Paper server's first start needs no network
     * at all, but it is best effort: the launcher fetches it for itself too, and a version manifest that answered
     * slowly must not turn a working install into a failed one. What the operator gets instead is the reason in the
     * console, and the same warning again if they start the server with the jar still missing.
     */
    @Test
    void anInstallThatCannotReachMojangStillInstalls(@TempDir Path root) throws Exception {
        PanelTestKit panel = PanelTestKit.start(root, (instance, directory) -> new net.hydra.core.SubprocessRuntime(
                instance, directory, CreateServerTest::standInProcess, 500), catalogue(root, false));
        try {
            panel.createServer("survival");
            panel.loginAsOwner();

            panel.post("/api/client/servers", "{\"id\":\"probe\",\"name\":\"Probe\",\"provider\":\"paper\","
                    + "\"version\":\"1.21.4\",\"port\":25996,\"memory\":512,\"cpus\":1,\"disk\":0}");

            long deadline = System.currentTimeMillis() + 30_000;
            String activity = "";
            while (System.currentTimeMillis() < deadline) {
                activity = panel.get("/api/client/account/activity?page=1").body();
                if (activity.contains("server:install")) {
                    break;
                }
                Thread.sleep(200);
            }
            assertTrue(activity.contains("server:install"), activity);
            assertTrue(!activity.contains("server:install.failed"),
                    "the vanilla jar is best effort: " + activity);
        } finally {
            panel.close();
        }
    }
    /** A runtime that exists but is never started, the way a freshly created server looks. */
    @Test
    void closingThePanelStopsAnInstallThatIsStillRunning(@TempDir Path root) throws Exception {
        java.util.concurrent.CountDownLatch resolving = new java.util.concurrent.CountDownLatch(1);
        SoftwareCatalog blocking = new SoftwareCatalog(url -> {
            resolving.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("the provider call was interrupted", e);
            }
            throw new java.io.IOException("unreachable");
        });
        panel = PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        }, blocking);

        panel.createServer("survival");
        panel.loginAsOwner();
        HttpResponse<String> created = panel.post("/api/client/servers",
                "{\"id\":\"installing\",\"provider\":\"paper\",\"version\":\"1.21.4\",\"memoryMb\":1024}");
        assertEquals(201, created.statusCode(), created.body());
        assertTrue(resolving.await(15, java.util.concurrent.TimeUnit.SECONDS), "the install must have begun");

        long started = System.currentTimeMillis();
        panel.close();
        panel = null;

        assertTrue(System.currentTimeMillis() - started < 30_000, "closing must not hang on a stuck install");
        assertEquals(0, liveInstallThreads(),
                "an install outlived the panel and would write into a server directory that is going away");
    }

    private static int liveInstallThreads() {
        return (int) Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("hydra-install-") && thread.isAlive())
                .count();
    }

    private static List<String> standInProcess() {
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        return List.of(java, "-version");
    }

    private void awaitInstallFinished(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            JsonObject attributes = panel.json(panel.get("/api/client/servers/" + id)).getAsJsonObject("attributes");
            if (!attributes.get("is_installing").getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the install never finished for " + id);
    }

    @Test
    void theNewServerScreenIsADialogOnTheServerListNow(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> anonymous = panel.get("/new-server");
        assertEquals(302, anonymous.statusCode(), "an old link is answered even when signed out");
        assertEquals("/?new-server=1", anonymous.headers().firstValue("Location").orElse(""));

        panel.loginAsOwner();
        HttpResponse<String> dashboard = panel.get("/?new-server=1");

        assertEquals(200, dashboard.statusCode());
        assertEquals("no-cache", dashboard.headers().firstValue("Cache-Control").orElse(""),
                "the shell names the script's version, so it must not be kept after an update");
        assertTrue(dashboard.body().contains("/assets/hydra-modals.js"),
                "the dialog that button opens comes with the list: " + dashboard.body().length() + " bytes");
        // The button is drawn by that script, and only while the address is the list of servers. It used to be
        // written into the list's own HTML, and because the interface is one document it then followed an
        // operator onto every server screen - a floating create button over a console or a file browser.
        HttpResponse<String> script = panel.get("/assets/hydra-modals.js");
        assertEquals(200, script.statusCode());
        assertTrue(script.body().contains("id = 'hydra-new-server'"), "the list's button is drawn by the script");
        assertTrue(script.body().contains("window.location.pathname !== '/'"),
                "and only while the address is the list of servers");
        assertTrue(script.body().contains("hydra-encoding-select"),
                "the file editor's encoding selector is drawn by the script too");
        assertTrue(script.body().contains("items.indexOf(preferred) >= 0"),
                "a version from the previous provider's list is not kept when the provider changes");
        assertTrue(script.body().contains("provider.value !== asked"),
                "a late answer for the previous core's version list does not overwrite the one picked last");
        assertTrue(script.body().contains("Loading versions..."),
                "the old core's version is cleared while the new core's list is on its way");
        assertTrue(script.body().contains("function notice("),
                "the error banner the dialogs append exists: notice() used to be called without ever being defined,"
                        + " which left a failed create silently stuck");
        assertTrue(script.body().contains("watchInstalling"),
                "an installer screen refreshes itself once the install is over");
        assertTrue(script.body().contains("data-hydra-port-edit")
                        && script.body().contains("Change Port") && script.body().contains("method: 'PUT'"),
                "the Network screen's rows offer a port change backed by the PUT allocation endpoint");
    }

    @Test
    void theCatalogueIsOnlyOfferedToAdministrators(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/software").statusCode());
        assertEquals(403, panel.get("/api/client/software/paper/versions").statusCode());
    }

    @Test
    void theCatalogueListsWhatCanBeInstalledAndItsVersions(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        JsonObject choices = panel.json(panel.get("/api/client/software"));
        List<String> ids = choices.getAsJsonArray("data").asList().stream()
                .map(element -> element.getAsJsonObject().get("id").getAsString()).toList();
        assertTrue(ids.containsAll(List.of("paper", "purpur", "vanilla", "fabric", "velocity", "folia")));

        JsonObject versions = panel.json(panel.get("/api/client/software/paper/versions"));
        assertEquals("1.21.4", versions.get("default_version").getAsString());
        assertEquals(25565, choices.getAsJsonArray("data").asList().stream().map(e -> e.getAsJsonObject())
                .filter(e -> e.get("id").getAsString().equals("velocity")).findFirst().orElseThrow()
                .get("port").getAsInt());
        assertEquals(List.of("1.21.4"), versions.getAsJsonArray("data").asList().stream()
                .map(com.google.gson.JsonElement::getAsString).toList());
    }

    @Test
    void aServerIsCreatedAndItsCoreIsInstalledInTheBackground(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        HttpResponse<String> created = panel.post("/api/client/servers",
                "{\"id\":\"survival\",\"name\":\"Survival\",\"provider\":\"paper\",\"version\":\"1.21.4\","
                        + "\"memoryMb\":2048,\"cpus\":2}");

        assertEquals(201, created.statusCode(), created.body());
        JsonObject attributes = panel.json(created).getAsJsonObject("attributes");
        assertEquals("survival", attributes.get("identifier").getAsString());
        assertTrue(attributes.get("is_installing").getAsBoolean(), "the install must be visible while it runs");

        awaitInstallFinished("survival");

        Instance instance = panel.core().instances().stream().filter(i -> i.id().equals("survival"))
                .findFirst().orElseThrow();
        assertEquals("paper", instance.software());
        assertEquals("1.21.4", instance.softwareVersion());
        assertEquals("21", instance.javaVersion());
        assertTrue(Files.exists(panel.core().instanceDirectory("survival").resolve(instance.jar())));
        List<String> console = panel.core().runtimeFor("survival").console().tail(20);
        assertTrue(console.stream().anyMatch(line -> line.contains("Downloading Paper 1.21.4")), console.toString());
        assertTrue(console.stream().anyMatch(line -> line.contains("Ready")), console.toString());
        List<String> events = panel.json(panel.get("/api/client/account/activity")).getAsJsonArray("data").asList()
                .stream().map(element -> element.getAsJsonObject().getAsJsonObject("attributes").get("event")
                        .getAsString()).toList();
        assertTrue(events.contains("server:install"),
                "the finished install must be recorded even though the request that started it is long gone: "
                        + events);
    }

    @Test
    void aServerCreatedThroughThePageGetsTheNextFreePort(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("lobby");
        panel.loginAsOwner();

        assertEquals(201, panel.post("/api/client/servers",
                "{\"id\":\"survival\",\"name\":\"Survival\",\"provider\":\"paper\",\"version\":\"1.21.4\"}")
                .statusCode());

        Set<Integer> ports = new HashSet<>();
        panel.core().instances().forEach(instance -> ports.add(instance.port()));
        assertEquals(2, ports.size(), "two servers must not listen on the same port: " + ports);
    }

    @Test
    void aProxyTakesThePublicPortAndThereCanOnlyBeOne(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        HttpResponse<String> created = panel.post("/api/client/servers",
                "{\"id\":\"gateway\",\"name\":\"Gateway\",\"provider\":\"velocity\",\"version\":\"1.21.4\","
                        + "\"memoryMb\":512,\"cpus\":1}");

        assertEquals(201, created.statusCode(), created.body());
        Instance proxy = panel.core().instances().stream().filter(i -> i.id().equals("gateway"))
                .findFirst().orElseThrow();
        assertEquals(Instance.Role.PROXY, proxy.role());
        assertEquals(25565, proxy.port(), "the proxy owns the port the host publishes");
        assertEquals(Instance.Bind.ALL, proxy.bind(), "and it must be reachable");

        HttpResponse<String> second = panel.post("/api/client/servers",
                "{\"id\":\"gateway2\",\"name\":\"Gateway 2\",\"provider\":\"velocity\",\"version\":\"1.21.4\"}");
        assertEquals(409, second.statusCode(), second.body());
        assertTrue(panel.json(second).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("already has a proxy"));
    }

    @Test
    void aProxyNamesTheServerOnThePublicPortAndMovingThatServerFreesIt(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("justchill");
        panel.loginAsOwner();
        Instance existing = panel.core().instances().stream().filter(i -> i.id().equals("justchill"))
                .findFirst().orElseThrow();
        int ownPort = existing.port();

        // An old Hydra server keeps the port it always had - the public one - so the proxy has nowhere to go.
        HttpResponse<String> moved = panel.put("/api/client/servers/justchill/network/allocations/" + ownPort,
                "{\"port\":25565}");
        assertEquals(200, moved.statusCode(), moved.body());

        HttpResponse<String> refused = panel.post("/api/client/servers",
                "{\"id\":\"gateway\",\"name\":\"Gateway\",\"provider\":\"velocity\",\"version\":\"1.21.4\","
                        + "\"memoryMb\":512,\"cpus\":1}");
        assertEquals(409, refused.statusCode(), refused.body());
        String detail = panel.json(refused).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString();
        assertTrue(detail.contains("justchill"), "the refusal names the server holding the port: " + detail);
        assertTrue(detail.contains("Network"), "and the screen that moves it: " + detail);

        // Moving that server out of the way frees the public port for the proxy.
        HttpResponse<String> freed = panel.put("/api/client/servers/justchill/network/allocations/25565",
                "{\"port\":" + ownPort + "}");
        assertEquals(200, freed.statusCode(), freed.body());
        HttpResponse<String> created = panel.post("/api/client/servers",
                "{\"id\":\"gateway\",\"name\":\"Gateway\",\"provider\":\"velocity\",\"version\":\"1.21.4\","
                        + "\"memoryMb\":512,\"cpus\":1}");
        assertEquals(201, created.statusCode(), created.body());
        assertEquals(25565, panel.core().instances().stream().filter(i -> i.id().equals("gateway"))
                .findFirst().orElseThrow().port(), "the proxy takes the public port");
    }

    @Test
    void anIdentifierThatIsTakenOrUnusableIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        assertEquals(409, panel.post("/api/client/servers",
                "{\"id\":\"survival\",\"name\":\"Again\",\"provider\":\"paper\",\"version\":\"1.21.4\"}").statusCode());
        assertEquals(422, panel.post("/api/client/servers",
                "{\"id\":\"../escape\",\"name\":\"Bad\",\"provider\":\"paper\",\"version\":\"1.21.4\"}").statusCode());
        assertEquals(422, panel.post("/api/client/servers",
                "{\"id\":\"tiny\",\"name\":\"Tiny\",\"provider\":\"paper\",\"version\":\"1.21.4\",\"memoryMb\":16}")
                .statusCode());
        assertEquals(1, panel.core().instances().size());
    }

    @Test
    void aForgeServerStartsThroughThePanelWithoutAServerJar(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        Instance server = Instance.server("modded", 25566)
                .withSoftware("forge", "1.21.4")
                .withLaunch(net.hydra.core.LaunchMode.ARGS_FILE, "unix_args.txt");
        panel.core().create(server);
        Files.writeString(panel.core().instanceDirectory("modded").resolve("unix_args.txt"), "-version");
        HttpResponse<String> response = panel.post("/api/client/servers/modded/power", "{\"signal\":\"start\"}");
        assertEquals(204, response.statusCode(), response.body());
    }

    @Test
    void invalidChoicesLeaveNoServerBehind(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        for (String fields : List.of("\"provider\":\"bedrock\"", "\"provider\":\"neoforge\"",
                "\"port\":25566.9", "\"port\":\"abc\"", "\"memoryMb\":2048.9", "\"cpus\":1.5")) {
            HttpResponse<String> response = panel.post("/api/client/servers", "{\"id\":\"bad\"," + fields + "}");
            assertEquals(422, response.statusCode(), response.body());
        }
        assertTrue(panel.core().instances().isEmpty());
    }

    @Test
    void autoPortSkipsExtraAllocationsAndCustomIsReadyForUpload(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        panel.core().create(Instance.server("first", 25568).withAllocation(25566, "voice"));
        HttpResponse<String> response = panel.post("/api/client/servers",
                "{\"id\":\"second\",\"provider\":\"custom\"}");
        assertEquals(201, response.statusCode(), response.body());
        assertFalse(panel.json(response).getAsJsonObject("attributes").get("is_installing").getAsBoolean());
        assertEquals(25567, panel.core().instances().stream().filter(i -> i.id().equals("second"))
                .findFirst().orElseThrow().port());
    }

    @Test
    void failedInitialInstallKeepsTheTargetForRetry(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        assertEquals(201, panel.post("/api/client/servers",
                "{\"id\":\"survival\",\"provider\":\"paper\",\"version\":\"1.20.1\"}").statusCode());
        awaitInstallFinished("survival");
        Instance instance = panel.core().instances().get(0);
        assertEquals("paper", instance.software());
        assertEquals("1.20.1", instance.softwareVersion());
        List<String> console = panel.core().runtimeFor("survival").console().tail(20);
        assertTrue(console.stream().anyMatch(line -> line.contains("install failed")), console.toString());
    }

    @Test
    void aSubuserCannotCreateOrDeleteServers(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER, Permission.USERS));
        panel.login("bob", "another long password");

        assertEquals(403, panel.post("/api/client/servers",
                "{\"id\":\"other\",\"name\":\"Other\",\"provider\":\"paper\",\"version\":\"1.21.4\"}").statusCode());
        assertEquals(403, panel.send("DELETE", "/api/client/servers/survival", "", "application/json").statusCode());
        assertTrue(Files.exists(panel.core().instanceDirectory("survival")));
    }

    @Test
    void deletingAServerTakesItsAccessGrantsWithIt(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.loginAsOwner();

        assertEquals(204, panel.send("DELETE", "/api/client/servers/survival", "", "application/json").statusCode());

        assertFalse(Files.exists(panel.core().instanceDirectory("survival")));
        assertEquals(Set.of(), panel.grants().permissionsFor(bob.id(), "survival"),
                "a grant must not outlive the server it pointed at");
        assertEquals(0, panel.json(panel.get("/api/client")).getAsJsonArray("data").size());
    }

    @Test
    void reinstallFetchesTheSameSoftwareAgain(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        panel.post("/api/client/servers",
                "{\"id\":\"survival\",\"name\":\"Survival\",\"provider\":\"paper\",\"version\":\"1.21.4\"}");
        awaitInstallFinished("survival");
        Instance installed = panel.core().instances().get(0);
        Path jar = panel.core().instanceDirectory("survival").resolve(installed.jar());
        Files.writeString(jar, "corrupted by hand");
        Files.writeString(jar, "still corrupted");

        assertEquals(204, panel.post("/api/client/servers/survival/settings/reinstall", "{}").statusCode());
        awaitInstallFinished("survival");

        assertEquals("the paper bytes", Files.readString(jar), "the reinstall must replace the damaged jar");
    }

    @Test
    void reinstallingAServerTheCoreDidNotInstallIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.post("/api/client/servers/survival/settings/reinstall", "{}");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("detail").getAsString().contains("catalogue"), response.body());
    }
}