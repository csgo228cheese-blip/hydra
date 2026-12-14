package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Who may do what where. The failure that matters is not "a grant was not saved" - it is "a grant
 * survived a deletion", because a re-created server with the same id would silently inherit access
 * to a stranger.
 */
class GrantStoreTest {

    private static GrantStore store(Path dir) {
        return new GrantStore(dir.resolve("runtime").resolve("grants.json"));
    }

    @Test
    void aGrantIsStoredAndReadBack(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);

        grants.grant("user-1", "survival", Set.of(Permission.CONSOLE_READ, Permission.FILES_READ));

        assertEquals(Set.of(Permission.CONSOLE_READ, Permission.FILES_READ),
                grants.permissionsFor("user-1", "survival"));
        assertEquals(Set.of(), grants.permissionsFor("user-2", "survival"));
        assertEquals(Set.of(), grants.permissionsFor("user-1", "lobby"));
    }

    @Test
    void grantingAgainReplacesTheSet(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);
        grants.grant("user-1", "survival", Set.of(Permission.POWER));

        grants.grant("user-1", "survival", Set.of(Permission.FILES_WRITE));

        assertEquals(Set.of(Permission.FILES_WRITE), grants.permissionsFor("user-1", "survival"));
    }

    @Test
    void anEmptySetIsARevoke(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);
        grants.grant("user-1", "survival", Set.of(Permission.POWER));

        grants.grant("user-1", "survival", Set.of());

        assertEquals(Set.of(), grants.permissionsFor("user-1", "survival"));
    }

    @Test
    void destroyingAServerRemovesEveryGrantForIt(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);
        grants.grant("user-1", "survival", Set.of(Permission.POWER));
        grants.grant("user-2", "survival", Set.of(Permission.FILES_READ));
        grants.grant("user-1", "lobby", Set.of(Permission.CONSOLE_READ));

        grants.revokeForInstance("survival");

        assertEquals(Set.of(), grants.permissionsFor("user-1", "survival"));
        assertEquals(Set.of(), grants.permissionsFor("user-2", "survival"));
        assertEquals(Set.of(Permission.CONSOLE_READ), grants.permissionsFor("user-1", "lobby"),
                "other servers are untouched");
        assertEquals(Set.of(), store(dir).permissionsFor("user-1", "survival"), "and the removal is persisted");
    }

    @Test
    void deletingAnAccountRemovesEveryGrantForIt(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);
        grants.grant("user-1", "survival", Set.of(Permission.POWER));
        grants.grant("user-1", "lobby", Set.of(Permission.POWER));
        grants.grant("user-2", "survival", Set.of(Permission.POWER));

        grants.revokeForUser("user-1");

        assertEquals(List.of(), grants.forUser("user-1"));
        assertEquals(1, grants.forUser("user-2").size());
    }

    @Test
    void permissionsSurviveAReload(@TempDir Path dir) throws IOException {
        GrantStore grants = store(dir);
        grants.grant("user-1", "survival", Set.of(Permission.STARTUP, Permission.BACKUPS));

        assertEquals(Set.of(Permission.STARTUP, Permission.BACKUPS),
                store(dir).permissionsFor("user-1", "survival"));
    }

    @Test
    void anUnknownPermissionNameIsIgnoredButKeepsTheRest(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("grants.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {"version":1,"grants":[
                  {"user":"u1","instance":"survival","permissions":["power","teleport","files_read"]}
                ]}""");

        GrantStore grants = store(dir);

        assertEquals(Set.of(Permission.POWER, Permission.FILES_READ), grants.permissionsFor("u1", "survival"));
        assertTrue(grants.recoveryReport().contains("unknown"), grants.recoveryReport());
    }

    @Test
    void aCorruptFileIsQuarantinedAndReported(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("grants.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "[ not an object");

        GrantStore grants = store(dir);

        assertEquals(Set.of(), grants.permissionsFor("u1", "survival"));
        assertTrue(Files.exists(file.resolveSibling("grants.json.corrupt")));
        assertTrue(grants.recoveryReport().contains("grants.json.corrupt"));
    }

    @Test
    void concurrentGrantsDoNotLoseEachOther(@TempDir Path dir) throws Exception {
        GrantStore grants = store(dir);
        int threads = 6;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new CopyOnWriteArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int worker = t;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 10; i++) {
                        grants.grant("user-" + worker + "-" + i, "survival", Set.of(Permission.POWER));
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            workers.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : workers) {
            thread.join();
        }

        assertEquals(List.of(), failures);
        assertEquals(threads * 10, store(dir).forInstance("survival").size());
    }

    @Test
    void aGrantNeedsBothASubjectAndAnObject(@TempDir Path dir) {
        GrantStore grants = store(dir);
        assertThrows(NullPointerException.class, () -> grants.grant(null, "survival", Set.of(Permission.POWER)));
        assertThrows(NullPointerException.class, () -> grants.grant("u1", null, Set.of(Permission.POWER)));
    }
}