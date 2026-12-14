package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The panel draws memory and CPU graphs from these numbers. Zeros would be a lie the operator
 * cannot see, so the parsers are separated from the reading: everything that turns text into a
 * number is tested on every platform, and only the actual `/proc` read is Linux-only.
 */
class ProcessMetricsTest {

    private static final String STATUS = """
            Name:   java
            State:  S (sleeping)
            VmPeak:  4194304 kB
            VmSize:  2097152 kB
            VmLck:         0 kB
            VmRSS:    131072 kB
            VmData:   262144 kB
            """;

    private static final String STAT_ONE_SECOND = "4242 (java) S 1 4242 4242 0 -1 4194560 0 0 0 0 70 30 0 0 20 0 1 0 1000 0 0";

    @Test
    void residentMemoryIsReadFromStatusInBytes() {
        assertEquals(131072L * 1024, ProcessMetrics.memoryBytesFromStatus(STATUS));
    }

    @Test
    void memoryIsZeroWhenTheProcessHasNoResidentPages() {
        assertEquals(0, ProcessMetrics.memoryBytesFromStatus("Name: java\nVmSize: 10 kB\n"));
    }

    @Test
    void cpuIsTheAverageShareOfOneCoreSinceTheProcessStarted() {
        // 70 + 30 ticks == 1 second of CPU, over a 2 second lifetime.
        assertEquals(50.0, ProcessMetrics.cpuAbsoluteFromStat(STAT_ONE_SECOND, 2_000, 4), 0.001);
    }

    @Test
    void cpuIsCappedByTheNumberOfCoresTheServerMayUse() {
        String busy = "4242 (java) S 1 4242 4242 0 -1 0 0 0 0 0 100000 100000 0 0 20 0 1 0 1000 0 0";
        assertEquals(200.0, ProcessMetrics.cpuAbsoluteFromStat(busy, 1_000, 2), 0.001);
    }

    @Test
    void cpuIsZeroBeforeThereIsAnyUptimeToDivideBy() {
        assertEquals(0.0, ProcessMetrics.cpuAbsoluteFromStat(STAT_ONE_SECOND, 0, 4), 0.001);
    }

    @Test
    void aCommandNameFullOfSpacesAndParenthesesDoesNotShiftTheFields() {
        String awkward = "4242 (my server (test) ) S 1 4242 4242 0 -1 0 0 0 0 0 50 50 0 0 20 0 1 0 1000 0 0";
        assertEquals(50.0, ProcessMetrics.cpuAbsoluteFromStat(awkward, 2_000, 1), 0.001);
    }

    @Test
    void anUnreadableProcessReportsZeroRatherThanGuessing() {
        ProcessMetrics.Sample sample = ProcessMetrics.read(999_999_999L, 2048, 4, 1_000);

        assertEquals(0, sample.memoryBytes());
        assertEquals(0.0, sample.cpuAbsolute(), 0.001);
        assertEquals(2048L * 1024 * 1024, sample.memoryLimitBytes(),
                "the limit is what we enforce, so it is known even when usage is not");
    }

    @Test
    void aProcessThatIsNotRunningReportsNothing() {
        ProcessMetrics.Sample sample = ProcessMetrics.read(-1, 1024, 2, 0);
        assertEquals(0, sample.memoryBytes());
        assertEquals(0.0, sample.cpuAbsolute(), 0.001);
    }

    @Test
    void theCurrentJvmYieldsAPlausibleReadingWhereProcExists() {
        assumeTrue(Files.isDirectory(Path.of("/proc")), "not a Linux host");

        ProcessMetrics.Sample sample = ProcessMetrics.read(ProcessHandle.current().pid(), 2048, 4, 5_000);

        assertTrue(sample.memoryBytes() > 1024 * 1024, "a running JVM has megabytes resident: " + sample);
        assertTrue(sample.cpuAbsolute() >= 0.0);
    }
}
