package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Registration is closed unless a code says otherwise, so the interesting failures are the ones
 * where a code that should be dead still lets someone in.
 */
class InviteStoreTest {

    private static final long NOW = 1_700_000_000_000L;

    private static InviteStore store(Path dir) {
        return new InviteStore(dir.resolve("runtime").resolve("invites.json"));
    }

    private static InviteStore.Invite singleUse(InviteStore invites) throws IOException {
        return invites.create("admin", 1, Duration.ZERO, List.of(), Set.of());
    }

    @Test
    void aCreatedInviteCanBeFoundByItsCode(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);

        InviteStore.Invite created = singleUse(invites);

        assertTrue(InviteStore.isValidCodeFormat(created.code()));
        assertEquals(created, invites.byCode(created.code()).orElseThrow());
        assertEquals(0, created.uses());
        assertTrue(created.isUsable(NOW));
    }

    @Test
    void codesAreLongUnambiguousAndNeverRepeat(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite first = singleUse(invites);
        InviteStore.Invite second = singleUse(invites);

        assertNotEquals(first.code(), second.code());
        assertEquals(20, first.code().length());
        assertTrue(first.code().equals(first.code().toLowerCase(java.util.Locale.ROOT)));
        for (char c : first.code().toCharArray()) {
            assertTrue("abcdefghijkmnpqrstuvwxyz23456789".indexOf(c) >= 0, "unexpected character: " + c);
        }
    }

    @Test
    void aCodeIsForgivingAboutCaseAndSurroundingSpace(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        String code = singleUse(invites).code();

        assertTrue(invites.byCode("  " + code.toUpperCase(java.util.Locale.ROOT) + "  ").isPresent());
        invites.consume(" " + code.toUpperCase(java.util.Locale.ROOT) + " ", NOW);
        assertEquals(1, invites.byCode(code).orElseThrow().uses());
    }

    @Test
    void anUnknownOrMalformedCodeCannotBeUsed(@TempDir Path dir) {
        InviteStore invites = store(dir);
        for (String code : new String[]{null, "", " ", "short", "a".repeat(21), "aaaaaaaaaaaaaaaaaaaa", "!!!!!!!!!!!!!!!!!!!!"}) {
            assertThrows(IllegalArgumentException.class, () -> invites.consume(code, NOW), "code: " + code);
        }
    }

    @Test
    void aRevokedInviteCannotBeUsed(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite created = singleUse(invites);

        invites.revoke(created.code());

        assertThrows(IllegalArgumentException.class, () -> invites.consume(created.code(), NOW));
        assertTrue(invites.byCode(created.code()).orElseThrow().revoked());
    }

    @Test
    void revokingTwiceAndRevokingSomethingUnknownIsNotAnError(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite created = singleUse(invites);

        invites.revoke(created.code());
        invites.revoke(created.code());
        invites.revoke("zzzzzzzzzzzzzzzzzzzz");
        invites.revoke(null);
    }

    @Test
    void anExpiredInviteCannotBeUsed(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite created = invites.create("admin", 0, Duration.ofMinutes(30), List.of(), Set.of());

        assertEquals(1, invites.consume(created.code(), created.createdAt()).uses(),
                "before the expiry it works as often as an unlimited code does");
        assertThrows(IllegalArgumentException.class,
                () -> invites.consume(created.code(), created.expiresAtMillis()),
                "at its own expiry instant the code must be dead");
    }

    @Test
    void aSingleUseInviteIsConsumedExactlyOnce(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite created = singleUse(invites);

        InviteStore.Invite used = invites.consume(created.code(), NOW);

        assertEquals(1, used.uses());
        assertFalse(used.isUsable(NOW));
        assertThrows(IllegalArgumentException.class, () -> invites.consume(created.code(), NOW));
        assertEquals(1, store(dir).byCode(created.code()).orElseThrow().uses(), "the use is persisted");
    }

    @Test
    void aReusableInviteRunsOutAfterItsLimitAndAnUnlimitedOneNeverDoes(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite limited = invites.create("admin", 2, Duration.ZERO, List.of(), Set.of());
        InviteStore.Invite unlimited = invites.create("admin", 0, Duration.ZERO, List.of(), Set.of());

        invites.consume(limited.code(), NOW);
        invites.consume(limited.code(), NOW);
        assertThrows(IllegalArgumentException.class, () -> invites.consume(limited.code(), NOW));

        for (int i = 0; i < 5; i++) {
            invites.consume(unlimited.code(), NOW);
        }
        assertEquals(5, invites.byCode(unlimited.code()).orElseThrow().uses());
    }

    @Test
    void concurrentConsumptionOfASingleUseCodeAdmitsExactlyOnePerson(@TempDir Path dir) throws Exception {
        InviteStore invites = store(dir);
        String code = singleUse(invites).code();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new CopyOnWriteArrayList<>();
        List<String> outcomes = new CopyOnWriteArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    invites.consume(code, NOW);
                    outcomes.add("admitted");
                } catch (IllegalArgumentException e) {
                    outcomes.add("refused");
                } catch (Exception e) {
                    outcomes.add("error:" + e);
                }
            });
            workers.add(worker);
            worker.start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }

        assertEquals(1, outcomes.stream().filter("admitted"::equals).count(),
                "a race must not turn a single-use code into an open door: " + outcomes);
        assertEquals(threads - 1, outcomes.stream().filter("refused"::equals).count());
    }

    @Test
    void everyRefusalReportsTheSameMessage(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);
        InviteStore.Invite revoked = singleUse(invites);
        invites.revoke(revoked.code());
        InviteStore.Invite expired = invites.create("admin", 1, Duration.ofMinutes(30), List.of(), Set.of());
        InviteStore.Invite exhausted = singleUse(invites);
        invites.consume(exhausted.code(), exhausted.createdAt());

        List<String> messages = List.of(
                refusalMessage(invites, revoked.code(), revoked.createdAt() + 1_000),
                refusalMessage(invites, expired.code(), expired.expiresAtMillis()),
                refusalMessage(invites, exhausted.code(), exhausted.createdAt() + 1_000),
                refusalMessage(invites, "zzzzzzzzzzzzzzzzzzzz", NOW));

        assertEquals(4, messages.size());
        assertEquals(Set.of(InviteStore.UNUSABLE), Set.copyOf(messages),
                "different messages would let a stranger tell which codes exist");
    }

    private static String refusalMessage(InviteStore invites, String code, long now) {
        try {
            invites.consume(code, now);
            return "ADMITTED";
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        } catch (IOException e) {
            return "io:" + e;
        }
    }

    @Test
    void anInviteCarriesTheServersAndPermissionsItGrants(@TempDir Path dir) throws IOException {
        InviteStore invites = store(dir);

        InviteStore.Invite created = invites.create("admin", 1, Duration.ofDays(7),
                List.of("survival", "lobby"), Set.of(Permission.CONSOLE_READ, Permission.POWER));

        InviteStore.Invite reloaded = store(dir).byCode(created.code()).orElseThrow();
        assertEquals(List.of("survival", "lobby"), reloaded.instanceIds());
        assertEquals(Set.of(Permission.CONSOLE_READ, Permission.POWER), reloaded.permissions());
        assertEquals(created.createdAt(), reloaded.createdAt());
        assertTrue(reloaded.expiresAtMillis() > created.createdAt());
    }

    @Test
    void aCodeWithAnUnusableDurationIsRefused(@TempDir Path dir) {
        InviteStore invites = store(dir);
        assertThrows(NullPointerException.class,
                () -> invites.create("admin", 1, null, List.of(), Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> invites.create("admin", -1, Duration.ZERO, List.of(), Set.of()));
    }

    @Test
    void aCorruptFileIsQuarantinedAndReported(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("invites.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "not json at all");

        InviteStore invites = store(dir);

        assertEquals(List.of(), invites.all());
        assertTrue(Files.exists(file.resolveSibling("invites.json.corrupt")));
        assertTrue(invites.recoveryReport().contains("invites.json.corrupt"));
    }

    @Test
    void unknownPermissionsOnACodeAreDroppedButTheCodeSurvives(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("invites.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {"version":1,"invites":[
                  {"code":"abcdefghijkmnpqrstuv","createdBy":"admin","createdAt":1,"expiresAt":0,
                   "maxUses":1,"uses":0,"revoked":false,"instances":["survival"],
                   "permissions":["power","teleport"]}
                ]}""");

        InviteStore invites = store(dir);

        InviteStore.Invite invite = invites.byCode("abcdefghijkmnpqrstuv").orElseThrow();
        assertEquals(Set.of(Permission.POWER), invite.permissions());
        assertTrue(invites.recoveryReport().contains("unknown"));
    }
}