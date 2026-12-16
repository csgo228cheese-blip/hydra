package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The state file is the only durable record of what the operator asked for. Every
 * test here pins a way it could silently lie about that record.
 */
class InstanceStoreTest {

    private static Instance instance(String id) {
        return Instance.server(id, 25566);
    }

    @Test
    void missingFileReadsAsEmptyStore(@TempDir Path dir) {
        InstanceStore store = new InstanceStore(dir.resolve("state.json"));
        assertEquals(List.of(), store.all());
        assertEquals("", store.recoveryReport());
    }

    @Test
    void putThenReloadReturnsTheSameInstance(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(file);
        store.put(instance("survival"));

        InstanceStore reloaded = new InstanceStore(file);
        assertEquals(List.of(instance("survival")), reloaded.all());
        assertEquals(instance("survival"), reloaded.get("survival").orElseThrow());
    }

    @Test
    void putReplacesAnInstanceWithTheSameIdInsteadOfDuplicatingIt(@TempDir Path dir) throws IOException {
        InstanceStore store = new InstanceStore(dir.resolve("state.json"));
        store.put(instance("survival"));
        store.put(instance("survival").withMemoryMb(4096));

        assertEquals(1, store.all().size());
        assertEquals(4096, store.get("survival").orElseThrow().memoryMb());
    }

    @Test
    void removeDeletesOnlyTheRequestedInstance(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(file);
        store.put(instance("lobby"));
        store.put(instance("survival"));

        store.remove("lobby");

        assertEquals(List.of("survival"), store.all().stream().map(Instance::id).toList());
        assertEquals(List.of("survival"), new InstanceStore(file).all().stream().map(Instance::id).toList());
    }

    @Test
    void removeOfAnUnknownIdIsANoOp(@TempDir Path dir) throws IOException {
        InstanceStore store = new InstanceStore(dir.resolve("state.json"));
        store.put(instance("lobby"));

        store.remove("nope");

        assertEquals(1, store.all().size());
    }

    @Test
    void idsThatWouldEscapeTheServersDirectoryAreRejected() {
        for (String bad : List.of("", " ", "../etc", "a/b", "a\\b", "..", ".hidden", "UPPER", "with space",
                "a".repeat(37), "semi;colon", "null\u0000byte")) {
            assertTrue(!InstanceStore.isValidId(bad), "id must be rejected: <" + bad + ">");
        }
        for (String good : List.of("a", "survival", "server-2", "hub_1", "a".repeat(36))) {
            assertTrue(InstanceStore.isValidId(good), "id must be accepted: <" + good + ">");
        }
    }

    @Test
    void aPterodactylServerUuidIsAUsableId() {
        assertTrue(InstanceStore.isValidId("1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d"),
                "the panel creates servers by uuid, so an id the core rejects would break create "
                        + "for every real server");
    }

    @Test
    void storeRefusesToPersistAnInstanceWithAnUnsafeId(@TempDir Path dir) {
        InstanceStore store = new InstanceStore(dir.resolve("state.json"));
        assertThrows(IllegalArgumentException.class, () -> store.put(instance("../escape")));
    }

    @Test
    void writesAreAtomicAndLeaveNoTemporaryFilesBehind(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(file);
        store.put(instance("lobby"));
        store.put(instance("survival"));

        try (Stream<Path> entries = Files.list(dir)) {
            assertEquals(List.of("state.json"), entries.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertEquals(2, new InstanceStore(file).all().size());
    }

    @Test
    void aCorruptStateFileIsMovedAsideInsteadOfBeingOverwritten(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        Files.writeString(file, "{ this is not json");

        InstanceStore store = new InstanceStore(file);

        assertEquals(List.of(), store.all());
        assertEquals("{ this is not json", Files.readString(dir.resolve("state.json.corrupt")),
                "the unreadable bytes must survive for forensics");
        assertTrue(store.recoveryReport().contains("state.json.corrupt"),
                "the operator has to be told where the bad file went");
    }

    @Test
    void instancesWithAnUnsafeIdInAHandEditedFileAreDroppedAndReported(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        Files.writeString(file, """
                {"version":1,"instances":[
                  {"id":"../escape","name":"evil","jar":"paper.jar","javaVersion":"21","memoryMb":1024,"cpus":1,"port":25566},
                  {"id":"good","name":"Server good","jar":"paper.jar","javaVersion":"21","memoryMb":1024,"cpus":1,"port":25567}
                ]}""");

        InstanceStore store = new InstanceStore(file);

        assertEquals(List.of("good"), store.all().stream().map(Instance::id).toList());
        assertTrue(store.recoveryReport().contains("../escape"),
                "a dropped entry must be named in the recovery report");
    }

    @Test
    void anEntryMissingRequiredConfigurationIsDroppedWithoutTakingTheOthersWithIt(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        Files.writeString(file, """
                {"version":1,"instances":[
                  {"id":"noports","name":"No ports","jar":"paper.jar","javaVersion":"21","memoryMb":1024,"cpus":1},
                  {"id":"good","name":"Server good","jar":"paper.jar","javaVersion":"21","memoryMb":1024,"cpus":1,"port":25567}
                ]}""");

        InstanceStore store = new InstanceStore(file);

        assertEquals(List.of("good"), store.all().stream().map(Instance::id).toList());
        assertTrue(store.recoveryReport().contains("noports"), "the dropped entry must be named");
    }

    @Test
    void unknownFieldsFromANewerCoreAreIgnoredRatherThanFatal(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        Files.writeString(file, """
                {"version":1,"futureTopLevel":42,"instances":[
                  {"id":"survival","name":"Server survival","jar":"server.jar","javaVersion":"21","memoryMb":1024,
                   "cpus":1,"port":25566,"role":"SERVER","bind":"LOOPBACK",
                   "somethingNew":["a","b"]}
                ]}""");

        InstanceStore store = new InstanceStore(file);

        assertEquals(List.of(instance("survival")), store.all());
        assertEquals("", store.recoveryReport());
    }

    @Test
    void aFailedWriteLeavesMemoryAndDiskAgreeing(@TempDir Path dir) throws IOException {
        // "blocked" is a regular file, so the store can never create a directory for its state.
        Path blocked = dir.resolve("blocked");
        Files.writeString(blocked, "not a directory");
        InstanceStore store = new InstanceStore(blocked.resolve("state.json"));

        assertThrows(IOException.class, () -> store.put(instance("survival")));

        assertEquals(List.of(), store.all(), "a put that could not be persisted must not appear in memory");
    }

    @Test
    void aFailedReplaceKeepsThePreviousInstance(@TempDir Path dir) throws IOException {
        Path state = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(state);
        store.put(instance("survival"));

        Files.delete(state);
        Files.delete(dir);
        Files.writeString(dir, "now a file, not a directory");

        assertThrows(IOException.class, () -> store.put(instance("survival").withMemoryMb(4096)));

        assertEquals(1024, store.get("survival").orElseThrow().memoryMb(),
                "a failed replace must roll back to the value that is still on disk");
    }

    @Test
    void concurrentPutsNeverLoseAnInstance(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(file);
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int worker = t;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 25; i++) {
                        store.put(instance("srv-" + worker + "-" + i));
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

        assertEquals(List.of(), failures, "a worker died instead of writing its instance");
        assertEquals(threads * 25, store.all().size());
        assertEquals(threads * 25, new InstanceStore(file).all().size(),
                "what is in memory must be exactly what landed on disk");
    }

    @Test
    void anInstanceSurvivesAFullRoundTripUnchangedIncludingRoleAndBind(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("state.json");
        InstanceStore store = new InstanceStore(file);
        Instance proxy = Instance.proxy("proxy", 25565);
        store.put(proxy);

        assertEquals(proxy, new InstanceStore(file).get("proxy").orElseThrow());
    }
}
