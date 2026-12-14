package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An API key is the same power as the person who owns it, handed to a script. Everything that keeps
 * a leaked key from being the end of the story lives in this class, so this is where it is proven:
 * the secret is not on disk, the key dies on revocation, an address outside its list is refused, and
 * the list never leaks a secret back out.
 */
class ApiKeysTest {

    private static final String USER = "u1";

    private static ApiKeys store(Path dir) {
        return new ApiKeys(dir.resolve("runtime").resolve("api-keys.json"));
    }

    @Test
    void aNewKeyVerifiesAndCarriesItsAccount(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);

        ApiKeys.Created created = keys.create(USER, "a script that restarts things", List.of(), 1_000L);

        assertEquals("ptlc_", created.token().substring(0, 5));
        assertEquals(48, created.token().length(), "16 characters of identifier and 32 of secret");
        assertTrue(created.token().startsWith(created.key().identifier()));

        ApiKeys.Check check = keys.verify(created.token(), "203.0.113.7", 2_000L).orElseThrow();
        assertEquals(USER, check.key().userId());
        assertTrue(check.addressAllowed());
        assertEquals("a script that restarts things", check.key().description());
    }

    @Test
    void theWrongSecretIsRefusedAndSoIsEverythingElse(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        String token = keys.create(USER, "a key", List.of(), 1_000L).token();

        char last = token.charAt(token.length() - 1);
        String tampered = token.substring(0, token.length() - 1) + (last == 'a' ? 'b' : 'a');
        assertTrue(keys.verify(tampered, "127.0.0.1", 2_000L).isEmpty(),
                "changing one character of the secret must not verify");

        String otherIdentifier = "ptlc_" + "z".repeat(11) + token.substring(16);
        assertTrue(keys.verify(otherIdentifier, "127.0.0.1", 2_000L).isEmpty(),
                "another identifier with a valid-looking secret is not a key");

        for (String broken : new String[]{"", " ", "garbage", "Bearer", "ptlc_", "ptlc_short",
                "ptlc_" + "a".repeat(42), null}) {
            assertTrue(keys.verify(broken, "127.0.0.1", 2_000L).isEmpty());
        }
    }

    @Test
    void onlyADigestOfTheSecretIsStored(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        String token = keys.create(USER, "a key", List.of(), 1_000L).token();

        String file = Files.readString(keys.file(), StandardCharsets.UTF_8);

        assertFalse(file.contains(token), "the file must not contain the token");
        assertFalse(file.contains(token.substring(16)), "nor the secret on its own");
        assertTrue(file.contains(ApiKeys.hash(token.substring(16))), "but it must contain the digest");
    }

    @Test
    void revokingStopsTheKeyImmediately(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        ApiKeys.Created created = keys.create(USER, "a key", List.of(), 1_000L);

        assertTrue(keys.revoke(USER, created.key().identifier()));

        assertTrue(keys.verify(created.token(), "127.0.0.1", 2_000L).isEmpty(),
                "a revoked key must not work, and must not need a restart to stop working");
        assertEquals(0, keys.size());
        assertFalse(keys.revoke(USER, created.key().identifier()), "revoking twice is not an error");
    }

    @Test
    void oneAccountCannotRevokeAnotherAccountsKey(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        ApiKeys.Created created = keys.create(USER, "a key", List.of(), 1_000L);

        assertFalse(keys.revoke("u2", created.key().identifier()));
        assertTrue(keys.verify(created.token(), "127.0.0.1", 2_000L).isPresent());
    }

    @Test
    void aKeyWithAnAddressListOnlyWorksFromThoseAddresses(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        ApiKeys.Created created = keys.create(USER, "a key", List.of("203.0.113.0/24", "198.51.100.7"), 1_000L);

        assertTrue(keys.verify(created.token(), "203.0.113.99", 2_000L).orElseThrow().addressAllowed());
        assertTrue(keys.verify(created.token(), "198.51.100.7", 4_000L).orElseThrow().addressAllowed());

        ApiKeys.Check refused = keys.verify(created.token(), "192.0.2.1", 9_000L).orElseThrow();
        assertFalse(refused.addressAllowed(), "an address outside the list is refused");
        assertEquals(created.key().identifier(), refused.key().identifier(), "and is named, so it can be logged");
        assertEquals(4_000L, keys.list(USER).get(0).lastUsedAtMillis(), "a refused use is not a use");
    }

    @Test
    void ipv6RangesAreUnderstoodToo(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        ApiKeys.Created created = keys.create(USER, "a key", List.of("2001:db8::/32"), 1_000L);

        assertTrue(keys.verify(created.token(), "2001:db8::1", 2_000L).orElseThrow().addressAllowed());
        assertFalse(keys.verify(created.token(), "2001:db9::1", 2_000L).orElseThrow().addressAllowed());
    }

    @Test
    void anAddressThatIsNotAnAddressIsRefusedAtCreation(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);

        for (String bad : new String[]{"not-an-ip", "300.1.1.1", "example.com", "10.0.0.0/33", "10.0.0.0/"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> keys.create(USER, "a key", List.of(bad), 1_000L), "must refuse: <" + bad + ">");
        }
        assertEquals(0, keys.size());
    }

    @Test
    void aDescriptionIsRequired(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);

        assertThrows(IllegalArgumentException.class, () -> keys.create(USER, " ", List.of(), 1_000L));
        assertThrows(IllegalArgumentException.class, () -> keys.create(USER, "abc", List.of(), 1_000L));
        assertThrows(IllegalArgumentException.class,
                () -> keys.create(USER, "x".repeat(251), List.of(), 1_000L));
        assertEquals(4, keys.create(USER, "abcd", List.of(), 1_000L).key().description().length());
    }

    @Test
    void anAccountCannotHaveMoreKeysThanTheInterfaceAllows(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        for (int i = 0; i < ApiKeys.MAX_PER_USER; i++) {
            keys.create(USER, "key " + i, List.of(), 1_000L);
        }

        assertThrows(IllegalArgumentException.class, () -> keys.create(USER, "one too many", List.of(), 1_000L));
        assertEquals(ApiKeys.MAX_PER_USER, keys.list(USER).size());
        assertEquals(16, keys.create("u2", "another account is not affected", List.of(), 1_000L)
                .key().identifier().length());
    }

    @Test
    void keysSurviveARestart(@TempDir Path dir) throws IOException {
        ApiKeys first = store(dir);
        String token = first.create(USER, "a key", List.of("10.0.0.0/8"), 1_000L).token();

        ApiKeys second = store(dir);

        assertTrue(second.verify(token, "10.1.2.3", 2_000L).isPresent(),
                "a key that dies on restart is a key nobody can use");
        assertEquals(1, second.size());
        assertEquals("a key", second.list(USER).get(0).description());
        assertEquals(List.of("10.0.0.0/8"), second.list(USER).get(0).allowedIps());
    }

    @Test
    void theListNeverContainsASecret(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        ApiKeys.Created created = keys.create(USER, "a key", List.of(), 1_000L);
        String file = Files.readString(keys.file(), StandardCharsets.UTF_8);

        String rendered = keys.list(USER).toString();

        assertFalse(rendered.contains(created.token()));
        assertFalse(rendered.contains(ApiKeys.hash(created.token().substring(16))));
        assertFalse(file.contains("\"secret\""));
    }

    @Test
    void aUseIsRecordedAndPersisted(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        String token = keys.create(USER, "a key", List.of(), 1_000L).token();

        keys.verify(token, "127.0.0.1", 120_000L);

        assertTrue(keys.list(USER).get(0).lastUsedAtMillis() > 0L, "the screen has to be able to show a use");
        ApiKeys afterRestart = store(dir);
        assertTrue(afterRestart.list(USER).get(0).lastUsedAtMillis() > 0L,
                "and the fact has to survive a restart, or 'never used' means nothing");
    }

    @Test
    void theFirstUseIsWrittenAtOnce(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        String token = keys.create(USER, "a key", List.of(), 1_000L).token();

        keys.verify(token, "127.0.0.1", 2_000L);

        ApiKeys afterRestart = store(dir);
        assertEquals(2_000L, afterRestart.list(USER).get(0).lastUsedAtMillis(),
                "a key used a second after it was made must not still say 'never used' after a restart");
    }

    @Test
    void revokingEveryKeyOfAnAccount(@TempDir Path dir) throws IOException {
        ApiKeys keys = store(dir);
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tokens.add(keys.create(USER, "key " + i, List.of(), 1_000L).token());
        }
        String other = keys.create("u2", "not this account", List.of(), 1_000L).token();

        assertEquals(3, keys.revokeAll(USER));

        for (String token : tokens) {
            assertTrue(keys.verify(token, "127.0.0.1", 2_000L).isEmpty());
        }
        assertTrue(keys.verify(other, "127.0.0.1", 2_000L).isPresent());
    }

    @Test
    void anUnreadableFileIsMovedAsideRatherThanFailingTheBoot(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("api-keys.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ this is not json", StandardCharsets.UTF_8);

        ApiKeys keys = new ApiKeys(file);

        assertTrue(keys.recoveryReport().contains("api-keys.json"), "the operator is told, in the banner");
        assertTrue(Files.isRegularFile(file.resolveSibling("api-keys.json.corrupt")),
                "the bytes may be the only record of valid keys");
        assertEquals(0, keys.size());
        assertTrue(keys.create(USER, "a fresh key still works", List.of(), 1_000L).token().length() == 48);
    }

    @Test
    void addressesAreComparedAsNetworksNotStrings(@TempDir Path dir) {
        assertTrue(ApiKeys.addressMatches("10.0.0.0/8", "10.255.255.254"));
        assertFalse(ApiKeys.addressMatches("10.0.0.0/8", "11.0.0.1"));
        assertTrue(ApiKeys.addressMatches("192.168.1.1", "192.168.1.1"));
        assertFalse(ApiKeys.addressMatches("192.168.1.1", "192.168.1.2"));
        assertFalse(ApiKeys.addressMatches("10.0.0.0/8", "2001:db8::1"), "families do not mix");
        assertFalse(ApiKeys.addressMatches("nonsense", "10.0.0.1"));
        assertFalse(ApiKeys.addressMatches("10.0.0.0/8", null));
    }
}