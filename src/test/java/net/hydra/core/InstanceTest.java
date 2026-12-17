package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class InstanceTest {

    private static Instance withName(String name) {
        return new Instance("survival", name, "paper.jar", "21", 1024, 1, 25566, "", "",
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);
    }

    @Test
    void nameIsStrippedOfControlCharactersAndSurroundingSpace() {
        assertEquals("BadName", withName("  Bad\nName\u0007  ").name(),
                "a name lands in console output and in generated files, so control characters cannot survive");
    }

    @Test
    void aLongNameIsTruncatedRatherThanRefused() {
        assertEquals("n".repeat(64), withName("n".repeat(200)).name());
    }

    @Test
    void blankNameFallsBackToTheInstanceId() {
        assertEquals("survival", withName("   ").name());
        assertEquals("survival", withName(null).name());
    }

    @Test
    void nullArgumentStringsBecomeEmptyStrings() {
        Instance instance = new Instance("survival", "S", "paper.jar", "21", 1024, 1, 25566, null, null,
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);
        assertEquals("", instance.jvmArgs());
        assertEquals("", instance.appArgs());
    }

    @Test
    void memoryCpuAndPortAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> serverWith(127, 1, 25566));
        assertThrows(IllegalArgumentException.class, () -> serverWith(1024, 0, 25566));
        assertThrows(IllegalArgumentException.class, () -> serverWith(1024, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> serverWith(1024, 1, 65536));
    }

    @Test
    void aPortAndItsNotesAreAllocationsOfThisServerOnly() {
        Instance server = serverWith(1024, 1, 25565);

        Instance withExtra = server.withAllocation(25570, "  voice  ");
        assertEquals(25570, withExtra.allocations().get(0).port());
        assertEquals("voice", withExtra.allocations().get(0).notes(), "the note is trimmed like every other field");

        // Repeating a port is an update of its note, not a second copy of it.
        Instance updated = withExtra.withAllocation(25570, "changed");
        assertEquals(1, updated.allocations().size());
        assertEquals("changed", updated.allocations().get(0).notes());
        assertEquals("changed", withExtra.withAllocationNotes(25570, "changed").allocations().get(0).notes());

        // The primary's note is its own; it is not an extra allocation.
        Instance noted = server.withAllocationNotes(25565, "game");
        assertEquals("game", noted.portNotes());
        assertEquals(0, noted.allocations().size());

        assertThrows(IllegalArgumentException.class, () -> server.withAllocation(70000, ""));
        assertThrows(IllegalArgumentException.class, () -> server.withAllocationNotes(25599, "nope"));
        // Asking for the port that is already the primary is a note update, not a second allocation.
        Instance samePort = server.withAllocation(25565, "game");
        assertEquals(0, samePort.allocations().size());
        assertEquals("game", samePort.portNotes());
    }

    @Test
    void promotingAnAllocationKeepsTheOldPrimaryAsOneOfTheServersPorts() {
        Instance server = serverWith(1024, 1, 25565).withAllocationNotes(25565, "game").withAllocation(25570, "voice");

        Instance promoted = server.withPrimaryAllocation(25570);
        assertEquals(25570, promoted.port());
        assertEquals("voice", promoted.portNotes());
        assertEquals(1, promoted.allocations().size());
        assertEquals(25565, promoted.allocations().get(0).port());
        assertEquals("game", promoted.allocations().get(0).notes());

        assertEquals(promoted, promoted.withPrimaryAllocation(25570), "promoting the primary is a no-op");
        assertThrows(IllegalArgumentException.class, () -> server.withPrimaryAllocation(25599));
    }

    @Test
    void anAllocationRecordWithAStrayEntryDropsOnlyTheStrayEntry() {
        Instance server = serverWith(1024, 1, 25565);

        Instance tidied = server.withAllocations("note", java.util.List.of(
                new Instance.Allocation(25570, "kept"),
                new Instance.Allocation(25570, "duplicate"),
                new Instance.Allocation(25565, "the primary is not an extra")));
        assertEquals(1, tidied.allocations().size(), "a duplicate and the primary are not extra ports");
        assertEquals("kept", tidied.allocations().get(0).notes(), "the first statement of a port wins");
    }

    @Test
    void thePrimaryPortCannotBeReleasedAndTheExtrasCan() {
        Instance server = serverWith(1024, 1, 25565).withAllocation(25570, "");

        assertThrows(IllegalArgumentException.class, () -> server.withoutAllocation(25565));
        assertEquals(0, server.withoutAllocation(25570).allocations().size());
        assertThrows(IllegalArgumentException.class, () -> server.withoutAllocation(25599));
    }

    @Test
    void changingThePrimaryToAnAllocatedPortMakesItThePrimaryAndNotAnExtra() {
        Instance server = serverWith(1024, 1, 25565).withAllocation(25570, "voice");

        Instance moved = server.withPort(25570);
        assertEquals(25570, moved.port());
        assertEquals(0, moved.allocations().size(), "a port cannot be both the primary and an extra allocation");
    }

    @Test
    void recordingHowAServerStartsKeepsItsDiskLimit() {
        Instance limited = serverWith(1024, 1, 25565).withDiskMb(4096);

        assertEquals(4096, limited.withLaunch(LaunchMode.JAR, "").diskMb(),
                "an install that records the launch mode must not forget the server's disk limit");
    }

    private static Instance serverWith(int memoryMb, int cpus, int port) {
        return new Instance("s", "s", "paper.jar", "21", memoryMb, cpus, port, "", "",
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);
    }

    @Test
    void theJarNameCannotEscapeTheServerDirectory() {
        assertThrows(IllegalArgumentException.class,
                () -> new Instance("s", "s", "../../etc/passwd", "21", 1024, 1, 25566, "", "",
                        Instance.Role.SERVER, Instance.Bind.LOOPBACK, false));
        assertThrows(IllegalArgumentException.class,
                () -> new Instance("s", "s", "sub/paper.jar", "21", 1024, 1, 25566, "", "",
                        Instance.Role.SERVER, Instance.Bind.LOOPBACK, false));
        assertEquals("paper-1.21.4.jar", new Instance("s", "s", "paper-1.21.4.jar", "21", 1024, 1, 25566, "", "",
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false).jar());
    }

    @Test
    void aServerDefaultsToLoopbackAndAProxyDefaultsToEveryInterface() {
        Instance server = new Instance("s", "s", "paper.jar", "21", 1024, 1, 25566, "", "", null, null, false);
        assertEquals(Instance.Role.SERVER, server.role());
        assertEquals(Instance.Bind.LOOPBACK, server.bind());

        Instance proxy = new Instance("p", "p", "velocity.jar", "21", 512, 1, 25565, "", "",
                Instance.Role.PROXY, null, true);
        assertEquals(Instance.Bind.ALL, proxy.bind());
        assertEquals("0.0.0.0", Instance.Bind.ALL.address());
        assertEquals("127.0.0.1", Instance.Bind.LOOPBACK.address());
    }

    @Test
    void blankJavaVersionFallsBackToTwentyOne() {
        assertEquals("21", new Instance("s", "s", "paper.jar", "  ", 1024, 1, 25566, "", "",
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false).javaVersion());
    }
}
