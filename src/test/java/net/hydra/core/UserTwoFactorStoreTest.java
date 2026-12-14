package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stored side of two-factor: what is kept, what is spent, and - the trap that a record with more
 * fields invites - that changing a password or an address does not quietly turn two-factor off.
 */
class UserTwoFactorStoreTest {

    private static List<String> hashesOf(List<String> codes) {
        return codes.stream().map(RecoveryCodes::hash).toList();
    }

    @Test
    void aNewAccountHasNoTwoFactorSecret(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));

        UserStore.User user = users.create("carol", "a good long password", UserStore.Role.USER);

        assertFalse(user.hasTwoFactor());
        assertEquals("", user.twoFactorSecret());
        assertEquals(List.of(), user.recoveryCodeHashes());
    }

    @Test
    void aSecretAndItsCodesSurviveARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("users.json");
        UserStore users = new UserStore(file);
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        List<String> codes = RecoveryCodes.generate();

        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(codes));

        UserStore reloaded = new UserStore(file);
        UserStore.User after = reloaded.byUsername("carol").orElseThrow();
        assertTrue(after.hasTwoFactor());
        assertEquals("sealed-secret", after.twoFactorSecret());
        assertEquals(RecoveryCodes.hash(codes.get(0)), after.recoveryCodeHashes().get(0));
    }

    @Test
    void aRecoveryCodeIsSpentWhenItIsUsed(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        List<String> codes = RecoveryCodes.generate();
        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(codes));

        assertTrue(users.consumeRecoveryCode(carol.id(), codes.get(3)));
        assertFalse(users.consumeRecoveryCode(carol.id(), codes.get(3)), "a spent code stays spent");
        assertTrue(users.consumeRecoveryCode(carol.id(), codes.get(4)), "the others still work");
        assertEquals(RecoveryCodes.COUNT - 2, users.byUsername("carol").orElseThrow().recoveryCodeHashes().size());
    }

    @Test
    void aCodeThatIsNotOursIsRefused(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(RecoveryCodes.generate()));

        assertFalse(users.consumeRecoveryCode(carol.id(), "AAAAAAAAAA"));
        assertEquals(RecoveryCodes.COUNT, users.byUsername("carol").orElseThrow().recoveryCodeHashes().size(),
                "a wrong guess must not spend anything");
    }

    @Test
    void anAccountWithoutTwoFactorCannotSpendACode(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);

        assertFalse(users.consumeRecoveryCode(carol.id(), "AAAAAAAAAA"));
    }

    @Test
    void aSecretWithoutRecoveryCodesIsRefused(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);

        assertThrows(IllegalArgumentException.class, () -> users.setTwoFactor(carol.id(), "sealed", List.of()));
        assertThrows(IllegalArgumentException.class, () -> users.setTwoFactor(carol.id(), "  ", hashesOf(
                RecoveryCodes.generate())));
        assertFalse(users.byUsername("carol").orElseThrow().hasTwoFactor());
    }

    @Test
    void turningItOffForgetsTheSecretAndTheCodes(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        List<String> codes = RecoveryCodes.generate();
        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(codes));

        users.clearTwoFactor(carol.id());

        UserStore.User after = users.byUsername("carol").orElseThrow();
        assertFalse(after.hasTwoFactor());
        assertEquals(List.of(), after.recoveryCodeHashes());
        assertFalse(users.consumeRecoveryCode(carol.id(), codes.get(0)), "and the old codes are worthless");
    }

    @Test
    void changingThePasswordKeepsTwoFactorOn(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(RecoveryCodes.generate()));

        users.changePassword(carol.id(), "a different long password");

        assertTrue(users.byUsername("carol").orElseThrow().hasTwoFactor(),
                "a password change must not be a way to strip the second factor off an account");
        assertEquals("sealed-secret", users.byUsername("carol").orElseThrow().twoFactorSecret());
    }

    @Test
    void changingTheAddressKeepsTwoFactorOn(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User carol = users.create("carol", "a good long password", UserStore.Role.USER);
        users.setTwoFactor(carol.id(), "sealed-secret", hashesOf(RecoveryCodes.generate()));

        users.updateEmail(carol.id(), "carol@example.com");

        assertTrue(users.byUsername("carol").orElseThrow().hasTwoFactor());
        assertEquals("carol@example.com", users.byUsername("carol").orElseThrow().email());
    }

    @Test
    void theConfiguredOwnerKeepsTwoFactorWhenTheirPasswordComesFromTheConfiguration(@TempDir Path dir) throws Exception {
        UserStore users = new UserStore(dir.resolve("users.json"));
        UserStore.User owner = users.ensureOwner("operator", "", "a password from the config");
        users.setTwoFactor(owner.id(), "sealed-secret", hashesOf(RecoveryCodes.generate()));

        users.ensureOwner("operator", "", "a changed password in the config");

        assertTrue(users.byUsername("operator").orElseThrow().hasTwoFactor(),
                "changing the configured password must not disable the owner's second factor");
    }
}