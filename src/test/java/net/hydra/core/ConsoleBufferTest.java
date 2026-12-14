package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/**
 * The console is the only window into a running server, and it is fed by a process that will
 * happily print faster than anything can consume it. Every test here pins one half of that
 * bargain: the reader sees the newest lines and in order, and a slow reader can never slow
 * the server down or grow the core's heap without bound.
 */
class ConsoleBufferTest {

    @Test
    void theBufferKeepsTheNewestLinesAndDropsTheOldestBeyondCapacity() {
        ConsoleBuffer buffer = new ConsoleBuffer(3);
        buffer.append("one");
        buffer.append("two");
        buffer.append("three");
        buffer.append("four");

        assertEquals(List.of("two", "three", "four"), buffer.tail(10));
        assertEquals(3, buffer.size());
    }

    @Test
    void tailReturnsTheLastLinesInOrderAndHandlesEveryBoundary() {
        ConsoleBuffer buffer = new ConsoleBuffer(10);
        buffer.append("a");
        buffer.append("b");
        buffer.append("c");

        assertEquals(List.of(), buffer.tail(0));
        assertEquals(List.of(), buffer.tail(-5));
        assertEquals(List.of("c"), buffer.tail(1));
        assertEquals(List.of("b", "c"), buffer.tail(2));
        assertEquals(List.of("a", "b", "c"), buffer.tail(3));
        assertEquals(List.of("a", "b", "c"), buffer.tail(99));
    }

    @Test
    void aZeroCapacityBufferStillAcceptsLinesWithoutKeepingThem() {
        ConsoleBuffer buffer = new ConsoleBuffer(0);
        buffer.append("a");
        assertEquals(List.of(), buffer.tail(5));
    }

    @Test
    void aSubscriptionOnlySeesLinesAppendedAfterItWasCreated() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(10);
        buffer.append("before");

        try (ConsoleBuffer.Subscription subscription = buffer.subscribe(10)) {
            buffer.append("after");

            assertEquals("after", subscription.poll(1_000));
            assertNull(subscription.poll(1), "nothing else was appended");
        }
    }

    @Test
    void aSlowSubscriberDropsItsOldestLinesInsteadOfStallingTheWriter() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(10);

        try (ConsoleBuffer.Subscription subscription = buffer.subscribe(2)) {
            for (int i = 0; i < 5; i++) {
                buffer.append("line-" + i);
            }

            assertEquals(3, subscription.droppedLines());
            assertEquals("line-3", subscription.poll(1_000));
            assertEquals("line-4", subscription.poll(1_000));
        }
    }

    @Test
    void everySubscriberGetsEveryLineIndependently() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(10);

        try (ConsoleBuffer.Subscription first = buffer.subscribe(10);
             ConsoleBuffer.Subscription second = buffer.subscribe(10)) {
            buffer.append("x");
            buffer.append("y");

            assertEquals(List.of("x", "y"), drain(first, 2));
            assertEquals(List.of("x", "y"), drain(second, 2));
        }
    }

    @Test
    void closingASubscriptionTwiceIsSafeAndStopsDelivery() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(10);
        ConsoleBuffer.Subscription subscription = buffer.subscribe(10);
        buffer.append("kept");
        subscription.close();
        subscription.close();

        buffer.append("dropped");

        assertEquals(0, buffer.subscriberCount(), "a closed subscription is no longer a subscriber");
        assertEquals("kept", subscription.poll(1_000), "lines queued before the close are still readable");
        assertNull(subscription.poll(1), "nothing appended after the close is delivered");
    }

    @Test
    void concurrentAppendsLoseNothing() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(50_000);
        int threads = 8;
        int perThread = 500;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int worker = t;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        buffer.append(worker + ":" + i);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            workers.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : workers) {
            thread.join();
        }

        assertEquals(threads * perThread, buffer.size());
        assertEquals(threads * perThread, buffer.totalAppended());
    }

    @Test
    void aNullLineIsRefusedRatherThanStoredAsText() {
        ConsoleBuffer buffer = new ConsoleBuffer(5);
        assertThrows(NullPointerException.class, () -> buffer.append(null));
        assertEquals(0, buffer.size());
    }

    @Test
    void capacityIsValidated() {
        assertThrows(IllegalArgumentException.class, () -> new ConsoleBuffer(-1));
        assertThrows(IllegalArgumentException.class, () -> new ConsoleBuffer(5).subscribe(0));
    }

    @Test
    void aClosedBufferReleasesItsSubscribers() throws Exception {
        ConsoleBuffer buffer = new ConsoleBuffer(5);
        ConsoleBuffer.Subscription subscription = buffer.subscribe(5);
        buffer.close();

        assertTrue(subscription.isClosed());
        assertEquals(0, buffer.subscriberCount());
    }

    private static List<String> drain(ConsoleBuffer.Subscription subscription, int count) throws InterruptedException {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            lines.add(subscription.poll(1_000));
        }
        return lines;
    }
}
