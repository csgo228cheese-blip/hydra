package net.hydra.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The address the panel can actually be reached on.
 *
 * <p>Inside the container the core binds {@code 0.0.0.0}, and {@code http://0.0.0.0:20040/} is not an
 * address anybody can type into a browser: the host forwards one allocated port from outside, and the
 * address on the outside is the node's, which the container cannot read from any file. The previous
 * orchestrator solved this by asking the internet what our address is and printing the answer, and the
 * console without that line is a console with no way in.
 *
 * <p>So it is found, in the order that costs least: what the operator configured, what the host put in the
 * environment, then what a public address service says. A service that is unreachable, slow, or answers
 * with something that is not a public address is skipped, and the whole search has a budget, because a
 * boot that waits on somebody else's server is worse than a boot without that line.
 */
public final class PublicAddress {

    /** Answering "what is my address" is their whole job; all four are plain text, no key, no API. */
    private static final List<String> SERVICES = List.of(
            "https://api.ipify.org",
            "https://checkip.amazonaws.com",
            "https://ipv4.icanhazip.com",
            "https://ifconfig.me/ip");

    /** What the host may have told us, under any of the names hosting panels use. */
    private static final List<String> ENVIRONMENT_KEYS = List.of(
            "HYDRA_PUBLIC_ADDRESS", "SERVER_IP", "PUBLIC_IP");

    private static final Duration PER_REQUEST = Duration.ofSeconds(3);

    /** The whole search, however many services are tried. They are asked at the same time. */
    private static final Duration BUDGET = Duration.ofSeconds(6);

    /** Asked once per process: the answer cannot change while the container runs, and a boot is not a poll. */
    private static volatile String remembered = null;

    private PublicAddress() {
    }

    /**
     * The outward address, worked out once and remembered.
     *
     * <p>Asked at boot, so that no request ever waits on somebody else's server to render a page.
     *
     * @param configured what the operator wrote down, which wins over detection
     * @param environment what the host set
     */
    public static String resolved(String configured, Map<String, String> environment) {
        if (configured != null && !configured.isBlank()) {
            remembered = configured.trim();
            return remembered;
        }
        String known = remembered;
        if (known == null) {
            known = detect(environment).orElse("");
            remembered = known;
        }
        return known;
    }

    /** What {@link #resolved} found earlier, or empty when nothing asked yet. */
    public static String known() {
        return remembered == null ? "" : remembered;
    }

    /** Forgets the answer; only a test should need this. */
    static void forget() {
        remembered = null;
    }

    /**
     * The outward address, or empty when nothing knows it.
     *
     * @param fetch       one GET, by URL, returning the body or throwing
     * @param environment what the host set
     */
    public static Optional<String> detect(java.util.function.Function<String, String> fetch,
                                          Map<String, String> environment) {
        if (environment != null) {
            for (String key : ENVIRONMENT_KEYS) {
                String value = environment.get(key);
                if (value != null && isPublicIpv4(value.trim())) {
                    return Optional.of(value.trim());
                }
            }
        }
        // All of them at once: the answer is the same from any of them, so waiting for a slow one in turn
        // only makes the boot slower to print a line the operator is waiting for.
        java.util.concurrent.atomic.AtomicReference<String> found = new java.util.concurrent.atomic.AtomicReference<>();
        List<Thread> askers = new java.util.ArrayList<>();
        for (String service : SERVICES) {
            Thread asker = new Thread(() -> {
                try {
                    String answer = fetch.apply(service);
                    String candidate = answer == null ? "" : answer.trim();
                    if (isPublicIpv4(candidate)) {
                        found.compareAndSet(null, candidate);
                    }
                } catch (RuntimeException e) {
                    // Another service may still answer.
                }
            }, "hydra-public-address");
            asker.setDaemon(true);
            askers.add(asker);
            asker.start();
        }
        long deadline = System.nanoTime() + BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            String answer = found.get();
            if (answer != null) {
                return Optional.of(answer);
            }
            if (askers.stream().noneMatch(Thread::isAlive)) {
                // Every one of them is done and none had an answer: waiting out the rest of the budget would
                // only make the boot slower to say nothing.
                break;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Optional.ofNullable(found.get());
    }

    /** The same, over the network, with the timeouts this needs. */
    public static Optional<String> detect(Map<String, String> environment) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(PER_REQUEST)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        return detect(url -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(PER_REQUEST)
                        .header("User-Agent", "hydra-core")
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2) {
                    throw new IOException("answered " + response.statusCode());
                }
                return response.body();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }, environment);
    }

    /**
     * True for an address that is somebody's own, routable one: the private ranges, loopback, link-local,
     * carrier-grade NAT, multicast and the reserved first octet are all rejected, because printing one of
     * those is printing an address that does not work from where the operator is sitting.
     */
    public static boolean isPublicIpv4(String value) {
        if (value == null || !value.matches("(\\d{1,3})(\\.\\d{1,3}){3}")) {
            return false;
        }
        String[] pieces = value.split("\\.");
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                octets[i] = Integer.parseInt(pieces[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (octets[i] < 0 || octets[i] > 255) {
                return false;
            }
        }
        int first = octets[0];
        int second = octets[1];
        if (first == 0 || first == 10 || first == 127 || first >= 224) {
            return false;
        }
        if (first == 172 && second >= 16 && second <= 31) {
            return false;
        }
        if (first == 192 && second == 168) {
            return false;
        }
        if (first == 169 && second == 254) {
            return false;
        }
        return first != 100 || second < 64 || second > 127;
    }

    /** The address as a URL, adding the scheme when only a host and port were configured. */
    public static String asUrl(String configuredOrDetected, int port) {
        String value = configuredOrDetected == null ? "" : configuredOrDetected.trim();
        if (value.isEmpty()) {
            return "";
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return value;
        }
        return "http://" + value + (value.contains(":") ? "" : ":" + port);
    }
}