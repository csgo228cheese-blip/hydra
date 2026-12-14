package net.hydra.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A bounded, thread-safe console for one server.
 *
 * <p>Two different readers have two different problems, and this class solves them
 * separately. Someone who asks for the tail (the panel opening a console) needs the newest
 * lines in order and must not be able to grow the core's heap. Someone who is streaming
 * (a websocket) must never be allowed to slow the server down: if they cannot keep up, the
 * <em>oldest</em> lines are dropped for them alone, and they can see how many they missed.
 *
 * <p>Appending is never blocked by a subscriber, and one subscriber's slowness has no effect
 * on another's.
 */
public final class ConsoleBuffer implements AutoCloseable {

    private final int capacity;
    private final Object lock = new Object();
    private final ArrayDeque<String> lines;
    private final List<Subscription> subscribers = new ArrayList<>();
    private long totalAppended;
    private boolean closed;

    /**
     * @param capacity how many of the newest lines to keep for {@link #tail(int)}; zero keeps none
     */
    public ConsoleBuffer(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must not be negative, was " + capacity);
        }
        this.capacity = capacity;
        this.lines = new ArrayDeque<>(Math.max(1, capacity));
    }

    /** Appends one line. Safe to call from several threads; a closed buffer ignores it. */
    public void append(String line) {
        Objects.requireNonNull(line, "line");
        List<Subscription> snapshot;
        synchronized (lock) {
            if (closed) {
                return;
            }
            totalAppended++;
            if (capacity > 0) {
                if (lines.size() == capacity) {
                    lines.removeFirst();
                }
                lines.addLast(line);
            }
            snapshot = List.copyOf(subscribers);
        }
        for (Subscription subscription : snapshot) {
            subscription.offer(line);
        }
    }

    /** The newest {@code max} lines, oldest first. */
    public List<String> tail(int max) {
        if (max <= 0) {
            return List.of();
        }
        synchronized (lock) {
            int skip = Math.max(0, lines.size() - max);
            List<String> out = new ArrayList<>(Math.min(max, lines.size()));
            int index = 0;
            for (String line : lines) {
                if (index++ >= skip) {
                    out.add(line);
                }
            }
            return out;
        }
    }

    public int size() {
        synchronized (lock) {
            return lines.size();
        }
    }

    public long totalAppended() {
        synchronized (lock) {
            return totalAppended;
        }
    }

    public int subscriberCount() {
        synchronized (lock) {
            return subscribers.size();
        }
    }

    /**
     * Starts streaming lines appended from now on.
     *
     * @param queueCapacity how many lines this subscriber may fall behind before its oldest
     *                      lines are dropped
     */
    public Subscription subscribe(int queueCapacity) {
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be at least 1, was " + queueCapacity);
        }
        synchronized (lock) {
            if (closed) {
                return Subscription.none();
            }
            Subscription subscription = new Subscription(this, queueCapacity);
            subscribers.add(subscription);
            return subscription;
        }
    }

    @Override
    public void close() {
        List<Subscription> snapshot;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            snapshot = List.copyOf(subscribers);
            subscribers.clear();
        }
        for (Subscription subscription : snapshot) {
            subscription.close();
        }
    }

    private void remove(Subscription subscription) {
        synchronized (lock) {
            subscribers.remove(subscription);
        }
    }

    /**
     * One reader's private queue. Closing is idempotent and only stops future delivery;
     * what was already queued stays readable, so a console closing mid-shutdown still shows
     * the last lines.
     */
    public static final class Subscription implements AutoCloseable {

        private final ConsoleBuffer owner;
        private final ArrayBlockingQueue<String> queue;
        private final AtomicInteger dropped = new AtomicInteger();
        private volatile boolean closed;

        private Subscription(ConsoleBuffer owner, int queueCapacity) {
            this.owner = owner;
            this.queue = new ArrayBlockingQueue<>(queueCapacity);
        }

        private static Subscription none() {
            Subscription subscription = new Subscription(null, 1);
            subscription.closed = true;
            return subscription;
        }

        /** The next line, or null when nothing arrived within {@code timeoutMs}. */
        public String poll(long timeoutMs) throws InterruptedException {
            if (timeoutMs < 0) {
                throw new IllegalArgumentException("timeoutMs must not be negative, was " + timeoutMs);
            }
            return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        /** How many of this reader's oldest lines were dropped because it fell behind. */
        public int droppedLines() {
            return dropped.get();
        }

        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (owner != null) {
                owner.remove(this);
            }
        }

        private void offer(String line) {
            if (closed) {
                return;
            }
            while (!queue.offer(line)) {
                if (queue.poll() == null) {
                    continue;
                }
                dropped.incrementAndGet();
            }
        }
    }
}