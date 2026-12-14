package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The address an operator can actually type.
 *
 * <p>Inside the container the core binds {@code 0.0.0.0}; the previous orchestrator printed the outward
 * address and the console without it is a console with no way in. This class is the part that decides
 * what that line says, and the rules that matter are: never print an address that does not work from
 * outside, never wait forever for one, and ask at most once.
 */
class PublicAddressTest {

    @AfterEach
    void forget() {
        PublicAddress.forget();
    }

    @Test
    void aConfiguredAddressWinsOverEverything() {
        String address = PublicAddress.resolved("panel.example.com", Map.of("SERVER_IP", "203.0.113.9"));

        assertEquals("panel.example.com", address);
        assertEquals("panel.example.com", PublicAddress.known(),
                "and the panel uses the same value for the addresses it shows");
        assertEquals("http://panel.example.com:20040", PublicAddress.asUrl(address, 20040));
    }

    @Test
    void whatTheHostSaidBeatsAskingTheInternet() {
        List<String> asked = new ArrayList<>();

        Optional<String> address = PublicAddress.detect(url -> {
            asked.add(url);
            return "198.51.100.7";
        }, Map.of("SERVER_IP", "203.0.113.9"));

        assertEquals(Optional.of("203.0.113.9"), address);
        assertTrue(asked.isEmpty(), "the host already answered: " + asked);
    }

    @Test
    void aPrivateAddressFromTheHostIsNotAnAddressAnyoneCanReach() {
        Optional<String> address = PublicAddress.detect(url -> "198.51.100.7", Map.of("SERVER_IP", "10.0.0.5"));

        assertEquals(Optional.of("198.51.100.7"), address,
                "a private address is not an address the operator can reach, so the services are asked");
    }

    @Test
    void anUnusableAnswerFromOneServiceIsSkippedForAnother() {
        Optional<String> address = PublicAddress.detect(url -> switch (url) {
            case "https://api.ipify.org" -> "<html>rate limited</html>";
            case "https://checkip.amazonaws.com" -> "10.1.2.3";
            case "https://ipv4.icanhazip.com" -> "198.51.100.7";
            default -> "203.0.113.9";
        }, Map.of());

        assertTrue(address.isPresent());
        assertTrue(List.of("198.51.100.7", "203.0.113.9").contains(address.orElseThrow()),
                "an unusable answer must not become the address: " + address);
    }

    @Test
    void aServiceThatThrowsIsSkippedRatherThanFatal() {
        Optional<String> address = PublicAddress.detect(url -> {
            if (url.contains("ipify") || url.contains("amazonaws") || url.contains("icanhazip")) {
                throw new java.io.UncheckedIOException(new java.io.IOException("no route"));
            }
            return "203.0.113.9";
        }, Map.of());

        assertEquals(Optional.of("203.0.113.9"), address);
    }

    @Test
    void nothingKnowingTheAnswerIsAnEmptyResultAndNotAnAddress() {
        assertEquals(Optional.empty(), PublicAddress.detect(url -> "not an address", Map.of()));
        assertEquals(Optional.empty(), PublicAddress.detect(url -> "", Map.of()));
        assertEquals("", PublicAddress.detect(url -> null, Map.of()).orElse(""));
        assertEquals("", PublicAddress.known(),
                "nothing detected means nothing remembered, and the panel falls back to the bind address"
                        + " rather than a guess");
    }

    @Test
    void aUrlIsNotBuiltOutOfNothing() {
        assertEquals("", PublicAddress.asUrl("", 8080));
        assertEquals("http://1.2.3.4:8080", PublicAddress.asUrl("1.2.3.4", 8080));
        assertEquals("http://1.2.3.4:20040", PublicAddress.asUrl("1.2.3.4:20040", 8080),
                "a port that is already in the value is not added twice");
        assertEquals("https://panel.example.com", PublicAddress.asUrl("https://panel.example.com", 8080));
    }

    @Test
    void onlyAddressesThatWorkFromOutsideCount() {
        for (String good : new String[]{"8.8.8.8", "203.0.113.9", "1.1.1.1", "172.32.0.1", "100.63.0.1"}) {
            assertTrue(PublicAddress.isPublicIpv4(good), "must accept " + good);
        }
        for (String bad : new String[]{"0.0.0.0", "10.0.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1",
                "172.31.255.255", "192.168.1.10", "100.64.0.1", "100.127.255.255", "224.0.0.1",
                "255.255.255.255", "256.1.1.1", "1.2.3", "1.2.3.4.5", "abc", "", "1.2.3.4\n"}) {
            assertFalse(PublicAddress.isPublicIpv4(bad), "must reject <" + bad + ">");
        }
        assertFalse(PublicAddress.isPublicIpv4(null));
    }
}