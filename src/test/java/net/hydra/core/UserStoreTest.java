package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The panel's accounts. Two rules carry the weight: a password is never stored in a form that can
 * be read back, and the operator can never lock themselves out - the last administrator cannot be
 * deleted.
 */
class UserStoreTest {

    private static UserStore store(Path dir) {
        return new UserStore(dir.resolve("runtime").resolve("users.json"));
    }

    @Test
    void anAccountCanCarryAnAddressAndBeFoundByIt(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);

        UserStore.User bob = users.create("bob", "  Bob@Example.COM ", "another long password", UserStore.Role.USER);

        assertEquals("bob@example.com", bob.email());
        assertEquals(bob, users.byEmail("bob@example.com").orElseThrow());
        assertEquals(bob, users.byEmail("  BOB@example.com ").orElseThrow());
        assertTrue(users.byEmail("nobody@example.com").isEmpty());
        assertTrue(users.byEmail("").isEmpty());
    }

    @Test
    void twoAccountsCannotShareAnAddress(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("bob", "bob@example.com", "another long password", UserStore.Role.USER);

        assertThrows(IllegalArgumentException.class,
                () -> users.create("carol", "BOB@example.com", "another long password", UserStore.Role.USER));
        assertThrows(IllegalArgumentException.class,
                () -> users.create("carol", "not an address", "another long password", UserStore.Role.USER));
    }

    @Test
    void changingAPasswordKeepsTheAddress(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User bob = users.create("bob", "bob@example.com", "another long password", UserStore.Role.USER);

        users.changePassword(bob.id(), "a different password");
        users.ensureOwner("bob", "the configured password");

        assertEquals("bob@example.com", users.byId(bob.id()).orElseThrow().email());
    }

    @Test
    void anUnusableAddressInTheFileCostsTheAddressAndNotTheAccount(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime/users.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {"version":1,"users":[
                  {"id":"u1","username":"bob","passwordHash":"pbkdf2$sha256$1000$c2FsdA==$aGFzaA==",
                   "role":"USER","createdAt":1,"owner":false,"email":"not-an-address"}
                ]}""");

        UserStore users = store(dir);

        assertEquals(1, users.all().size(), "a hand-edited file must not cost the account");
        assertEquals("", users.byUsername("bob").orElseThrow().email());
    }

    @Test
    void aCreatedUserCanBeFoundAndVerified(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);

        UserStore.User created = users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        assertEquals("admin", created.username());
        assertEquals(UserStore.Role.ADMIN, created.role());
        assertEquals(created, users.byUsername("admin").orElseThrow());
        assertEquals(created, users.byId(created.id()).orElseThrow());
        assertTrue(users.verifyCredentials("admin", "correct horse battery"));
    }

    @Test
    void thePlaintextPasswordNeverReachesTheFile(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        String raw = Files.readString(dir.resolve("runtime").resolve("users.json"));

        assertFalse(raw.contains("correct horse battery"), raw);
        assertFalse(raw.contains("correct"), raw);
    }

    @Test
    void aDuplicateUsernameIsRejected(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        assertThrows(IllegalArgumentException.class,
                () -> users.create("admin", "another password", UserStore.Role.USER));
        assertEquals(1, users.all().size());
    }

    @Test
    void usernamesAreTrimmedLowercasedAndValidated(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);

        assertEquals("alice", users.create("  Alice ", "correct horse battery", UserStore.Role.USER).username());
        assertTrue(users.verifyCredentials("ALICE", "correct horse battery"),
                "the login form is not case sensitive about the account name");

        for (String bad : List.of("", " ", "ab", "with space", "bad!", "a".repeat(33), "../etc", "null\u0000byte")) {
            assertThrows(IllegalArgumentException.class,
                    () -> users.create(bad, "correct horse battery", UserStore.Role.USER),
                    "username must be rejected: <" + bad + ">");
        }
    }

    @Test
    void aShortPasswordIsRejected(@TempDir Path dir) {
        UserStore users = store(dir);
        assertThrows(IllegalArgumentException.class, () -> users.create("admin", "short", UserStore.Role.ADMIN));
        assertThrows(IllegalArgumentException.class, () -> users.create("admin", "", UserStore.Role.ADMIN));
    }

    @Test
    void theWrongPasswordAndAnUnknownUserBothFailToVerify(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        assertFalse(users.verifyCredentials("admin", "wrong password"));
        assertFalse(users.verifyCredentials("nobody", "correct horse battery"));
    }

    @Test
    void changingThePasswordInvalidatesTheOldOne(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User admin = users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        users.changePassword(admin.id(), "a different password");

        assertFalse(users.verifyCredentials("admin", "correct horse battery"));
        assertTrue(users.verifyCredentials("admin", "a different password"));
    }

    @Test
    void deletingAUserRemovesIt(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("admin", "correct horse battery", UserStore.Role.ADMIN);
        UserStore.User extra = users.create("bob", "another long password", UserStore.Role.USER);

        users.delete(extra.id());

        assertTrue(users.byUsername("bob").isEmpty());
        assertEquals(1, users.all().size());
    }

    @Test
    void theLastAdministratorCannotBeDeleted(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User admin = users.create("admin", "correct horse battery", UserStore.Role.ADMIN);
        UserStore.User other = users.create("bob", "another long password", UserStore.Role.ADMIN);

        users.delete(other.id());
        assertThrows(IllegalStateException.class, () -> users.delete(admin.id()),
                "deleting the last admin would lock the operator out of their own panel permanently");
        assertEquals(1, users.all().size());
    }

    @Test
    void theOwnerNamedInTheConfigurationIsCreatedAsAnAdministrator(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);

        UserStore.User owner = users.ensureOwner("operator", "a password from the config");

        assertEquals("operator", owner.username());
        assertEquals(UserStore.Role.ADMIN, owner.role());
        assertTrue(owner.owner());
        assertTrue(users.verifyCredentials("operator", "a password from the config"));
    }

    @Test
    void ensureOwnerIsIdempotentAndDoesNotRewriteTheHash(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        String firstHash = users.ensureOwner("operator", "a password from the config").passwordHash();

        UserStore.User second = users.ensureOwner("operator", "a password from the config");

        assertEquals(firstHash, second.passwordHash(),
                "a restart must not churn the file, because the config password is still in place");
        assertEquals(1, users.all().size());
    }

    @Test
    void aPasswordChosenInThePanelSurvivesARestartWithTheConfigurationUnchanged(@TempDir Path dir)
            throws IOException {
        UserStore users = store(dir);
        UserStore.User owner = users.ensureOwner("operator", "a password from the config");

        users.changePassword(owner.id(), "chosen in the panel");

        users.ensureOwner("operator", "a password from the config");
        assertTrue(users.verifyCredentials("operator", "chosen in the panel"),
                "a restart must not undo the password change: that is the action somebody takes when they"
                        + " think their password has leaked");
        assertFalse(users.verifyCredentials("operator", "a password from the config"),
                "and the value left in the configuration is not a way back in");
    }

    @Test
    void anExistingAccountNamedInTheConfigurationIsPromotedRatherThanDuplicated(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("operator", "registered myself", UserStore.Role.USER);

        UserStore.User owner = users.ensureOwner("operator", "the configured password");

        assertEquals(1, users.all().size());
        assertEquals(UserStore.Role.ADMIN, owner.role());
        assertTrue(owner.owner());
        assertTrue(users.verifyCredentials("operator", "the configured password"));
    }

    @Test
    void theOwnerAccountCannotBeDeletedEvenByAnotherAdministrator(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User owner = users.ensureOwner("operator", "a password from the config");
        users.create("second", "another long password", UserStore.Role.ADMIN);

        assertThrows(IllegalStateException.class, () -> users.delete(owner.id()));
        assertEquals(2, users.all().size());
    }

    @Test
    void theOwnerFlagSurvivesAReload(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.ensureOwner("operator", "a password from the config");

        assertTrue(store(dir).byUsername("operator").orElseThrow().owner());
    }

    @Test
    void bootstrapCreatesOneAdministratorWhoseGeneratedPasswordWorks(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);

        String password = users.bootstrapAdminIfEmpty().orElseThrow();

        assertTrue(password.length() >= 16);
        assertEquals(UserStore.Role.ADMIN, users.byUsername("admin").orElseThrow().role());
        assertTrue(users.verifyCredentials("admin", password));
        assertFalse(users.all().get(0).passwordHash().contains(password));
    }

    @Test
    void aSecondBootstrapDoesNothing(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.bootstrapAdminIfEmpty();

        assertTrue(users.bootstrapAdminIfEmpty().isEmpty(), "bootstrapping twice must not add a second way in");
        assertEquals(1, users.all().size());
    }

    @Test
    void usersSurviveAReload(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        UserStore reloaded = store(dir);

        assertTrue(reloaded.verifyCredentials("admin", "correct horse battery"));
        assertEquals(1, reloaded.all().size());
    }

    @Test
    void aCorruptUserFileIsMovedAsideAndReported(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("users.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ not json");

        UserStore users = store(dir);

        assertEquals(List.of(), users.all());
        assertTrue(Files.exists(dir.resolve("runtime").resolve("users.json.corrupt")));
        assertTrue(users.recoveryReport().contains("users.json.corrupt"));
    }

    @Test
    void aResetPasswordIsReturnedOnceAndReplacesTheOldOne(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User admin = users.create("admin", "correct horse battery", UserStore.Role.ADMIN);

        String generated = users.resetPassword(admin.id());

        assertTrue(users.verifyCredentials("admin", generated));
        assertFalse(users.verifyCredentials("admin", "correct horse battery"));

        UserStore reloaded = store(dir);
        assertTrue(reloaded.verifyCredentials("admin", generated), "the reset must be persisted");
    }

    @Test
    void everyUserGetsADistinctIdAndAnAccountIsNotShared(@TempDir Path dir) throws IOException {
        UserStore users = store(dir);
        UserStore.User first = users.create("admin", "correct horse battery", UserStore.Role.ADMIN);
        UserStore.User second = users.create("bob", "another long password", UserStore.Role.USER);

        assertNotEquals(first.id(), second.id());
        assertTrue(first.createdAt() > 0);
    }
}
