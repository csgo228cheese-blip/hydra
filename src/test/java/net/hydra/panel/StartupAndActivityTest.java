package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.Launcher;
import net.hydra.core.Instance;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The startup screen and the audit trail. The first decides how a server runs; the second answers
 * "who changed it".
 */
class StartupAndActivityTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        });
    }

    private List<String> variableKeys(HttpResponse<String> response) {
        return panel.json(response).getAsJsonArray("data").asList().stream()
                .map(element -> element.getAsJsonObject().getAsJsonObject("attributes")
                        .get("env_variable").getAsString())
                .toList();
    }

    @Test
    void theStartupScreenDescribesEverythingThatDecidesHowAServerRuns(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.get("/api/client/servers/survival/startup");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("SERVER_JARFILE", "SERVER_JAVA", "SERVER_JVM_ARGS", "SERVER_APP_ARGS",
                        "SERVER_MEMORY", "SERVER_CPU_LIMIT", "SERVER_DISK_LIMIT", "AUTOSTART"),
                variableKeys(response));
        String command = panel.json(response).getAsJsonObject("meta").get("startup_command").getAsString();
        assertTrue(command.contains("server.jar"), command);
        assertTrue(command.contains("-Xmx1024M"),
                "the line the panel shows has to be the one that runs, heap ceiling included: " + command);
        assertTrue(command.contains("-XX:ActiveProcessorCount=1"), command);
    }

    @Test
    void theServerDetailCarriesTheVariablesSoThePageCanRender(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject relationships = panel.json(panel.get("/api/client/servers/survival"))
                .getAsJsonObject("attributes").getAsJsonObject("relationships");

        assertEquals(8, relationships.getAsJsonObject("variables").getAsJsonArray("data").size());
    }

    @Test
    void changingAVariableChangesHowTheServerWouldRun(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_JARFILE\",\"value\":\"server.jar\"}");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        assertEquals("server.jar", body.getAsJsonObject("attributes").get("server_value").getAsString());
        assertTrue(body.getAsJsonObject("meta").get("startup_command").getAsString().contains("server.jar"));
        assertEquals("server.jar", panel.core().instances().get(0).jar(), "and it is persisted");
        assertEquals(200, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_APP_ARGS\",\"value\":\"nogui\"}").statusCode());
        assertEquals("nogui", panel.core().instances().get(0).appArgs());
    }

    @Test
    void memoryCpuAndDiskAreChosenFromTheStartupScreen(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        assertEquals(200, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_MEMORY\",\"value\":\"6144\"}").statusCode());
        assertEquals(200, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_CPU_LIMIT\",\"value\":\"4\"}").statusCode());
        assertEquals(200, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_DISK_LIMIT\",\"value\":\"20480\"}").statusCode());

        Instance saved = panel.core().instances().get(0);
        assertEquals(6144, saved.memoryMb());
        assertEquals(4, saved.cpus());
        assertEquals(20480, saved.diskMb());

        JsonObject limits = panel.json(panel.get("/api/client/servers/survival"))
                .getAsJsonObject("attributes").getAsJsonObject("limits");
        assertEquals(6144, limits.get("memory").getAsInt(), "the panel shows the limit it was given");
        assertEquals(20480, limits.get("disk").getAsInt(),
                "a disk limit that is not reported is a limit the dashboard calls unlimited");
        assertEquals(400, limits.get("cpu").getAsInt(), "four cores, in the percent Pterodactyl uses");

        String command = panel.json(panel.get("/api/client/servers/survival/startup"))
                .getAsJsonObject("meta").get("startup_command").getAsString();
        assertTrue(command.contains("-Xmx6144M"), command);
        assertTrue(command.contains("-XX:ActiveProcessorCount=4"), command);
    }

    @Test
    void aNumberThatIsNotANumberIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_MEMORY\",\"value\":\"lots\"}").statusCode());
        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_MEMORY\",\"value\":\"16\"}").statusCode(),
                "below the floor a JVM cannot load a world");
        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_CPU_LIMIT\",\"value\":\"0\"}").statusCode());
        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_DISK_LIMIT\",\"value\":\"-1\"}").statusCode());

        Instance saved = panel.core().instances().get(0);
        assertEquals(1024, saved.memoryMb(), "a refused value changes nothing");
    }

    @Test
    void aValueTheCoreCannotAcceptIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_JARFILE\",\"value\":\"../escape.jar\"}").statusCode());
        assertEquals(422, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"NO_SUCH_VARIABLE\",\"value\":\"x\"}").statusCode());
        assertEquals("server.jar", panel.core().instances().get(0).jar(), "nothing was changed");
    }

    @Test
    void aJavaVersionThisCoreCannotProvisionIsRefusedWhereItIsTyped(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        for (String notOurs : new String[]{"24", "22", "26", "banana"}) {
            HttpResponse<String> response = panel.put("/api/client/servers/survival/startup/variable",
                    "{\"key\":\"SERVER_JAVA\",\"value\":\"" + notOurs + "\"}");

            assertEquals(422, response.statusCode(), notOurs + ": " + response.body());
            assertTrue(response.body().contains("provisions"), response.body());
        }

        assertEquals("21", panel.core().instances().get(0).javaVersion(),
                "a refused value changes nothing; the alternative would be a server running on a Java"
                        + " nobody chose while the panel says otherwise");
        assertEquals(200, panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_JAVA\",\"value\":\"17\"}").statusCode());
        assertEquals("17", panel.core().instances().get(0).javaVersion());
    }

    @Test
    void theServersLogRecordsWhoChangedWhat(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/settings/rename",
                "{\"name\":\"Survival World\",\"description\":\"\"}");

        HttpResponse<String> response = panel.get("/api/client/servers/survival/activity");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        JsonObject entry = body.getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("activity_log", entry.get("object").getAsString());
        JsonObject attributes = entry.getAsJsonObject("attributes");
        assertEquals("server:settings.rename", attributes.get("event").getAsString());
        assertTrue(attributes.get("description").getAsString().contains("Survival World"));
        assertTrue(attributes.has("timestamp"));
        assertEquals("operator", attributes.getAsJsonObject("relationships").getAsJsonObject("actor")
                .getAsJsonObject("attributes").get("username").getAsString());
        assertTrue(body.getAsJsonObject("meta").getAsJsonObject("pagination").get("total").getAsInt() >= 1);
    }

    @Test
    void aSignInIsRecordedToo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject body = panel.json(panel.get("/api/client/account/activity"));

        List<String> events = body.getAsJsonArray("data").asList().stream()
                .map(element -> element.getAsJsonObject().getAsJsonObject("attributes").get("event").getAsString())
                .toList();
        assertTrue(events.contains("user:auth.login"), events.toString());
    }

    @Test
    void aSubuserCannotReadTheServersLogWithoutThePermission(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/survival/activity").statusCode());

        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ, Permission.ACTIVITY));
        assertEquals(200, panel.get("/api/client/servers/survival/activity").statusCode());
    }

    @Test
    void theAccountLogOnlyShowsThatPersonsOwnActions(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.createServer("lobby");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.STARTUP));
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/settings/rename", "{\"name\":\"Owner's server\",\"description\":\"\"}");
        panel.login("bob", "another long password");
        panel.post("/api/client/servers/survival/settings/rename", "{\"name\":\"Bob's server\",\"description\":\"\"}");

        List<String> descriptions = panel.json(panel.get("/api/client/account/activity"))
                .getAsJsonArray("data").asList().stream()
                .map(element -> element.getAsJsonObject().getAsJsonObject("attributes").get("description")
                        .getAsString())
                .toList();

        assertTrue(descriptions.stream().anyMatch(text -> text.contains("Bob's server")), descriptions.toString());
        assertFalse(descriptions.stream().anyMatch(text -> text.contains("Owner's server")),
                "a subuser must not read the owner's actions from their own log: " + descriptions);
    }

    /**
     * Choosing a Java version is where the JVM for it is fetched, in the background: fifty megabytes do not
     * belong in the request that saves a setting, because the interface gives up on that request long before
     * the download would finish. The console says which way it went, so a server that cannot start for want of
     * a JVM is never a mystery.
     */
    @Test
    void choosingAJavaVersionFetchesTheJvmInTheBackgroundAndSaysSo(@TempDir Path root) throws Exception {
        // A factory that can actually make a runtime: the point of this test is the console line, and a runtime
        // that cannot exist has no console to write it into. Nothing is started.
        panel = PanelTestKit.start(root, (instance, directory) ->
                new net.hydra.core.SubprocessRuntime(instance, directory, () -> List.of("unused"), 500));
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> saved = panel.put("/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_JAVA\",\"value\":\"8\"}");

        assertEquals(200, saved.statusCode(), saved.body());
        String console = awaitConsole(root, "Java 8 could not be fetched");
        assertTrue(console.contains("Java 8 is not on this host; fetching it now"), console);
        assertTrue(console.contains("Java 8 could not be fetched"),
                "and the reason, which in this stand is that it has no JVM resolver: " + console);
    }

    /** The console this server streamed, waiting for the background work that writes into it. */
    private String awaitConsole(Path root, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        String console = "";
        while (System.currentTimeMillis() < deadline) {
            console = panel.json(panel.get("/api/client/servers/survival/logs?size=200")).get("data").getAsString();
            if (console.contains(expected)) {
                return console;
            }
            Thread.sleep(50L);
        }
        return console;
    }
    /**
     * Whether a server comes back by itself when the core starts is one of the startup variables, so it is set the
     * way every other one is, shows up in the panel's own Startup screen, and refuses a value that is not a yes or
     * a no instead of guessing at it.
     */
    @Test
    void startOnBootIsAStartupVariableAndRefusesAnythingThatIsNotAYesOrANo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> set = panel.post("/api/client/servers/survival/startup/variable",
                "{\"key\":\"AUTOSTART\",\"value\":\"true\"}");

        assertEquals(200, set.statusCode(), set.body());
        assertTrue(panel.core().instances().stream().filter(server -> server.id().equals("survival"))
                .findFirst().orElseThrow().autostart(), "the core starts it with itself from now on");

        HttpResponse<String> listed = panel.get("/api/client/servers/survival/startup");
        assertTrue(listed.statusCode() == 200 && listed.body().contains("AUTOSTART"), listed.body());

        HttpResponse<String> refused = panel.post("/api/client/servers/survival/startup/variable",
                "{\"key\":\"AUTOSTART\",\"value\":\"sometimes\"}");

        assertEquals(422, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("not a yes or a no"), refused.body());
    }


    /**
     * The administration section is part of the panel application, so it asks the core for everything it shows in
     * one call, and only an administrator gets an answer.
     */
    @Test
    void theAdministrationOverviewCarriesWhatTheSectionShows(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.get("/api/client/admin");

        assertEquals(200, answer.statusCode(), answer.body());
        JsonObject data = panel.json(answer);
        assertEquals(Launcher.VERSION, data.get("version").getAsString(),
                "the overview names the version it runs, because the licence notice it draws names it too");
        assertEquals(1, data.get("servers_total").getAsInt());
        assertTrue(data.has("accounts") && data.has("invites") && data.has("activity"), answer.body());
        assertEquals("survival", data.getAsJsonArray("servers").get(0).getAsJsonObject().get("id").getAsString());
        assertTrue(data.getAsJsonArray("accounts").get(0).getAsJsonObject().get("owner").getAsBoolean(),
                "the first account is the owner's");
    }
}