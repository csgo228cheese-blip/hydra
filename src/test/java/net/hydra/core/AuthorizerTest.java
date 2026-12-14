package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.core.UserStore.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The policy half of access control: administrators pass, everyone else gets exactly what was
 * granted for that one server, and a permission never implies another.
 */
class AuthorizerTest {

    private static PanelTokens.Session session(String userId, Role role) {
        return new PanelTokens.Session(userId, userId, role, Long.MAX_VALUE);
    }

    private static Authorizer authorizer(Path dir) {
        return new Authorizer(new GrantStore(dir.resolve("grants.json")));
    }

    /** One store shared by the grant and the check: a store caches what it loaded. */
    private static Authorizer authorizerFor(GrantStore grants) {
        return new Authorizer(grants);
    }

    @Test
    void anAdministratorCanDoEverythingOnEveryServer(@TempDir Path dir) {
        Authorizer authorizer = authorizer(dir);
        PanelTokens.Session admin = session("admin", Role.ADMIN);

        for (Permission permission : Permission.values()) {
            assertTrue(authorizer.can(admin, "survival", permission), permission.wire());
            assertTrue(authorizer.can(admin, "never-existed", permission), permission.wire());
        }
        assertEquals(Set.of(Permission.values()), authorizer.permissionsFor(admin, "survival"));
    }

    @Test
    void aUserGetsExactlyThePermissionsGranted(@TempDir Path dir) throws IOException {
        GrantStore grants = new GrantStore(dir.resolve("grants.json"));
        grants.grant("bob", "survival", Set.of(Permission.CONSOLE_READ, Permission.FILES_READ));
        Authorizer authorizer = authorizerFor(grants);
        PanelTokens.Session bob = session("bob", Role.USER);

        assertTrue(authorizer.can(bob, "survival", Permission.CONSOLE_READ));
        assertTrue(authorizer.can(bob, "survival", Permission.FILES_READ));
        assertFalse(authorizer.can(bob, "survival", Permission.POWER));
        assertFalse(authorizer.can(bob, "survival", Permission.FILES_WRITE));
    }

    @Test
    void readingTheConsoleDoesNotImplySendingCommands(@TempDir Path dir) throws IOException {
        GrantStore grants = new GrantStore(dir.resolve("grants.json"));
        grants.grant("bob", "survival", Set.of(Permission.CONSOLE_READ));
        Authorizer authorizer = authorizerFor(grants);
        PanelTokens.Session bob = session("bob", Role.USER);

        assertTrue(authorizer.can(bob, "survival", Permission.CONSOLE_READ));
        assertFalse(authorizer.can(bob, "survival", Permission.CONSOLE_WRITE),
                "a permission must never imply another one silently");
    }

    @Test
    void aUserCannotSeeOrTouchAServerTheyHaveNoGrantOn(@TempDir Path dir) throws IOException {
        GrantStore grants = new GrantStore(dir.resolve("grants.json"));
        grants.grant("bob", "survival", Set.of(Permission.POWER));
        Authorizer authorizer = authorizerFor(grants);
        PanelTokens.Session bob = session("bob", Role.USER);

        assertTrue(authorizer.canSee(bob, "survival"));
        assertFalse(authorizer.canSee(bob, "lobby"));
        assertFalse(authorizer.can(bob, "lobby", Permission.POWER));
        assertEquals(Set.of(), authorizer.permissionsFor(bob, "lobby"));
    }

    @Test
    void theVisibleServerListIsFilteredForUsersAndCompleteForAdministrators(@TempDir Path dir) throws IOException {
        GrantStore grants = new GrantStore(dir.resolve("grants.json"));
        grants.grant("bob", "survival", Set.of(Permission.CONSOLE_READ));
        Authorizer authorizer = authorizerFor(grants);
        List<Instance> all = List.of(Instance.server("survival", 25566), Instance.server("lobby", 25567));

        assertEquals(List.of("survival"),
                authorizer.visible(session("bob", Role.USER), all).stream().map(Instance::id).toList());
        assertEquals(List.of("survival", "lobby"),
                authorizer.visible(session("admin", Role.ADMIN), all).stream().map(Instance::id).toList());
        assertEquals(List.of(), authorizer.visible(session("stranger", Role.USER), all));
    }

    @Test
    void aRevokedGrantTakesEffectImmediately(@TempDir Path dir) throws IOException {
        GrantStore grants = new GrantStore(dir.resolve("grants.json"));
        grants.grant("bob", "survival", Set.of(Permission.POWER));
        Authorizer authorizer = new Authorizer(grants);
        PanelTokens.Session bob = session("bob", Role.USER);
        assertTrue(authorizer.can(bob, "survival", Permission.POWER));

        grants.revoke("bob", "survival");

        assertFalse(authorizer.can(bob, "survival", Permission.POWER));
    }

    @Test
    void noSessionCanDoNothing(@TempDir Path dir) {
        Authorizer authorizer = authorizer(dir);

        assertFalse(authorizer.can(null, "survival", Permission.CONSOLE_READ));
        assertFalse(authorizer.canSee(null, "survival"));
        assertEquals(List.of(), authorizer.visible(null, List.of(Instance.server("survival", 25566))));
    }
}