package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AtomicFileTest {

    @Test
    void writingOverAnExistingFileReplacesItsContentAndLeavesNoDebris(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("state.json");
        Files.writeString(target, "old");
        AtomicFile.write(target, "new");

        assertEquals("new", Files.readString(target));
        try (var entries = Files.list(dir)) {
            assertEquals(List.of("state.json"), entries.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void theParentDirectoryIsCreatedIfMissing(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("a").resolve("b").resolve("state.json");
        AtomicFile.write(target, "x");
        assertEquals("x", Files.readString(target));
    }

    @Test
    void theBytesWrittenAreExactlyTheBytesGiven(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("state.json");
        String content = "\uFEFF{\"name\":\"Гидра\"}\n";
        AtomicFile.write(target, content);
        assertEquals(content, new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
    }

    @Test
    void concurrentWritersNeverProduceAMixedFile(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("state.json");
        String payloadA = "A".repeat(200_000);
        String payloadB = "B".repeat(200_000);
        int writers = 4;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            String payload = i % 2 == 0 ? payloadA : payloadB;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 20; round++) {
                        AtomicFile.write(target, payload);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            threads.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        String result = Files.readString(target);
        assertTrue(result.equals(payloadA) || result.equals(payloadB),
                "a shared temporary name would have let two writers interleave into a mixed file (length was "
                        + result.length() + ")");
    }
}
