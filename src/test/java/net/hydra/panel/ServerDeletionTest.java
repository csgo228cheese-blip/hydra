package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.core.Permission;
import net.hydra.core.ServerRuntime;
import net.hydra.core.SubprocessRuntime;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Removing a server: the API, the screen that asks for the name, and what is left afterwards.
 *
 * <p>The bundled interface has no delete screen at all, so the only way to remove a server was to call the API
 * by hand - which is exactly the complaint this answers. What matters is that the removal is complete: the
 * process, the folder, the backups, the schedules and the access grants all go, or the next install lands on
 * top of a world somebody still has.
 */
class ServerDeletionTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
        }
    }

    private static List<String> standInCommand() {
        String java = System.getProperty("java.home") + (System.getProperty("os.name").toLowerCase().contains("win")
                ? "\\bin\\java.exe" : "/bin/java");
        return List.of(java, "-cp", System.getProperty("java.class.path"),
                net.hydra.testing.TestProcess.class.getName(), "echo");
    }

    /** Real child processes, so "delete a running server" is tested against something that is really running. */
    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> new SubprocessRuntime(instance, directory,
                ServerDeletionTest::standInCommand, 500));
    }

    private static void waitForRunning(PanelTestKit panel, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            if (panel.core().runtime(id).map(ServerRuntime::isAlive).orElse(false)) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("the stand-in server never started");
    }

    @Test
    void theServersScreenListsWhatTheCoreRuns(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.createServer("creative");
        panel.loginAsOwner();

        HttpResponse<String> page = panel.get("/servers");

        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.body().contains("survival"), page.body());
        assertTrue(page.body().contains("creative"));
        assertTrue(page.body().contains("Backups"), "what each server is using, including its backups");
        assertTrue(page.body().contains("href=\"/?new-server=1\""),
                "the list of servers is where somebody decides there should be another one, so the way in is"
                        + " here as well as on the dashboard");
        assertFalse(page.body().contains("/delete-server/"),
                "but no way to delete anything: the dialog for that lives in the panel, on the server's own"
                        + " Settings screen");
    }

    @Test
    void theScreensTheseDialogsReplacedStillKnowWhereToSendSomebody(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> creation = panel.get("/new-server");
        assertEquals(302, creation.statusCode());
        assertEquals("/?new-server=1", creation.headers().firstValue("Location").orElse(""),
                "an old link lands on the list of servers, which opens the dialog");

        HttpResponse<String> deletion = panel.get("/delete-server/survival");
        assertEquals(302, deletion.statusCode());
        assertEquals("/server/survival/settings", deletion.headers().firstValue("Location").orElse(""),
                "and a link to delete lands on the screen where the delete card is");

        HttpResponse<String> absent = panel.get("/delete-server/no-such-server");
        assertEquals(302, absent.statusCode());
        assertEquals("/servers", absent.headers().firstValue("Location").orElse(""),
                "there is nothing to point at for a server that does not exist");
    }

    @Test
    void deletingAServerStopsItAndRemovesEverythingOfIt(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path directory = panel.core().instanceDirectory("survival");
        Files.writeString(directory.resolve("server.properties"), "motd=hi");
        panel.loginAsOwner();
        assertEquals(204, panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}")
                .statusCode());
        waitForRunning(panel, "survival");
        long pid = panel.core().runtime("survival").orElseThrow().pid();
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));

        HttpResponse<String> deletion = panel.delete("/api/client/servers/survival");

        assertEquals(204, deletion.statusCode(), deletion.body());
        assertTrue(panel.core().instances().isEmpty(), "the core must not remember a server it deleted");
        assertFalse(Files.exists(directory), "the folder and everything in it goes");
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline
                && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            Thread.sleep(100L);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "a deleted server must not keep running with the files it no longer has");
        assertTrue(panel.activity().recent("server:delete", 50).stream()
                        .anyMatch(entry -> "server:delete".equals(entry.event())),
                "the activity log says who deleted what");
    }

    @Test
    void deletingSomethingThatIsNotThereIsAnHonestAnswer(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        HttpResponse<String> deletion = panel.delete("/api/client/servers/absent");

        assertEquals(404, deletion.statusCode(), deletion.body());
        assertTrue(deletion.body().contains("NotFoundHttpException"), deletion.body());
    }

    @Test
    void aUserWithoutTheRightCannotDeleteAnything(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.delete("/api/client/servers/survival").statusCode(),
                "a subuser may restart what they were given; not delete it");
        assertTrue(panel.get("/servers").body().contains("Not yours to manage"));
        HttpResponse<String> pointed = panel.get("/delete-server/survival");
        assertEquals(302, pointed.statusCode());
        assertEquals("/servers", pointed.headers().firstValue("Location").orElse(""),
                "and the old link sends them somewhere they may actually look, not to a card they cannot use");
        assertFalse(panel.core().instances().isEmpty(), "and the server is still there");
    }

    @Test
    void aDeletedServerKeepsItsBackupsUnlessTheOperatorSaysOtherwise(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path directory = panel.core().instanceDirectory("survival");
        Files.writeString(directory.resolve("world.dat"), "a world");
        net.hydra.core.Backups backups = new net.hydra.core.Backups(root.resolve("runtime/backups"));
        backups.create("survival", directory, "nightly", "", false);
        panel.loginAsOwner();

        assertEquals(204, panel.delete("/api/client/servers/survival").statusCode());

        assertEquals(1, backups.list("survival").size(),
                "a backup is a copy of somebody's world; deleting the server is not a reason to delete it");
        assertEquals(0, panel.core().instances().size());
        assertTrue(panel.activity().recent("server:delete", 10).stream()
                        .anyMatch(entry -> entry.description().contains("were kept")),
                "and the log says what happened to them");
    }

    @Test
    void deletingWithTheFlagTakesTheBackupsToo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path directory = panel.core().instanceDirectory("survival");
        Files.writeString(directory.resolve("world.dat"), "a world");
        net.hydra.core.Backups backups = new net.hydra.core.Backups(root.resolve("runtime/backups"));
        backups.create("survival", directory, "nightly", "", false);
        panel.loginAsOwner();

        assertEquals(204, panel.delete("/api/client/servers/survival?delete_backups=1").statusCode());

        assertEquals(0, backups.list("survival").size(), "asked for, so they go with the server");
        assertFalse(Files.exists(backups.root().resolve("survival")));
    }

    @Test
    void theServersScreenOffersToFinishOffBackupsOfDeletedServers(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path directory = panel.core().instanceDirectory("survival");
        Files.writeString(directory.resolve("world.dat"), "a world");
        net.hydra.core.Backups backups = new net.hydra.core.Backups(root.resolve("runtime/backups"));
        backups.create("survival", directory, "nightly", "", false);
        panel.loginAsOwner();
        assertEquals(204, panel.delete("/api/client/servers/survival").statusCode());

        HttpResponse<String> page = panel.get("/servers");

        assertTrue(page.body().contains("Backups of servers that no longer exist"), page.body());
        assertTrue(page.body().contains("<td>survival</td>"), page.body());

        HttpResponse<String> cleared = panel.delete("/api/client/backups/orphans");

        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals(1, panel.json(cleared).get("deleted").getAsInt());
        assertEquals(0, backups.list("survival").size());
        assertFalse(panel.get("/servers").body().contains("Backups of servers that no longer exist"),
                "with nothing orphaned there is nothing to offer");
    }

    @Test
    void theDialogsAreOfferedWhereTheirDecisionIsMadeAndNowhereElse(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> dashboard = panel.get("/");
        assertTrue(dashboard.body().contains("/assets/hydra-modals.js"),
                "the dialogs come with every page: the interface is one document, and any screen can become the"
                        + " list or a server's settings without a page being loaded");

        // No page carries the button in its markup. A button baked into the list's HTML stayed on screen after
        // the interface re-rendered itself into a server - the create button floated over every screen.
        for (String path : new String[]{"/", "/server/survival/settings", "/account", "/server/survival",
                "/server/survival/files"}) {
            assertFalse(panel.get(path).body().contains("hydra-new-server"),
                    "no create button written into the markup of " + path);
        }
        HttpResponse<String> script = panel.get("/assets/hydra-modals.js");
        assertEquals(200, script.statusCode());
        assertTrue(script.body().contains("id = 'hydra-new-server'"), "the script draws the button itself");
        assertTrue(script.body().contains("window.location.pathname !== '/'"),
                "and only while the address is the list of servers");

        assertTrue(panel.get("/server/survival/settings").body().contains("/assets/hydra-modals.js"),
                "on a server's own screen the delete dialog is available");
    }

    @Test
    void theScriptIsOnTheSignInScreenForTheInvitationLinkAndNoPageBakesInTheButton(@TempDir Path root)
            throws Exception {
        panel = start(root);
        panel.createServer("survival");

        // The sign-in screen carries the script for the invitation link, which is how somebody with a code
        // reaches the registration form; what every dialog behind it can do is decided by the API, and that is
        // where a visitor is refused.
        HttpResponse<String> login = panel.get("/auth/login");
        assertEquals(200, login.statusCode(), login.body());
        assertTrue(login.body().contains("/assets/hydra-modals.js"), "the invitation link travels with sign-in");
        assertFalse(panel.get("/").body().contains("hydra-new-server"));

        HttpResponse<String> pointed = panel.get("/delete-server/survival");
        assertEquals(302, pointed.statusCode());
        assertEquals("/auth/login", pointed.headers().firstValue("Location").orElse(""),
                "and the old link does not answer whether that server exists");
    }
}