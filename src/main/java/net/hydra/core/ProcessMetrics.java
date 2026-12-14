package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What one server process is consuming, as the panel's graphs need it.
 *
 * <p>The reading is Linux-only, because that is where this core runs, but the two parsers are
 * pure functions: they take the text of `/proc/<pid>/status` and `/proc/<pid>/stat`, which keeps
 * the only interesting logic testable on any machine. Anything unreadable - a process that
 * exited between the power action and the poll, a kernel without these files - reports zero
 * rather than inventing a number.
 */
public final class ProcessMetrics {

    /** Linux counts CPU time in hundredths of a second. */
    private static final double TICKS_PER_SECOND = 100.0;

    private static final long BYTES_PER_MEGABYTE = 1024L * 1024L;

    /** {@code memoryLimitBytes} is what we enforce for the server, whether or not it is running. */
    public record Sample(long memoryBytes, long memoryLimitBytes, double cpuAbsolute) {
    }

    private ProcessMetrics() {
    }

    public static Sample read(long pid, int memoryLimitMb, int cpuCount, long uptimeMillis) {
        long limitByteCount = Math.max(0, memoryLimitMb) * BYTES_PER_MEGABYTE;
        if (pid <= 0) {
            return new Sample(0L, limitByteCount, 0.0);
        }
        Path process = Path.of("/proc").resolve(String.valueOf(pid));
        if (!Files.isDirectory(process)) {
            return new Sample(0L, limitByteCount, 0.0);
        }
        try {
            long memory = memoryBytesFromStatus(Files.readString(process.resolve("status"), StandardCharsets.UTF_8));
            double cpu = cpuAbsoluteFromStat(
                    Files.readString(process.resolve("stat"), StandardCharsets.UTF_8), uptimeMillis, cpuCount);
            return new Sample(memory, limitByteCount, cpu);
        } catch (IOException | RuntimeException e) {
            // The process is gone or the kernel does not expose it; zero is the honest answer.
            return new Sample(0L, limitByteCount, 0.0);
        }
    }

    /** Resident set size from {@code /proc/<pid>/status}, in bytes. */
    static long memoryBytesFromStatus(String status) {
        for (String line : status.split("\n")) {
            if (!line.startsWith("VmRSS:")) {
                continue;
            }
            String rest = line.substring("VmRSS:".length()).trim();
            int space = rest.indexOf(' ');
            String number = space < 0 ? rest : rest.substring(0, space);
            try {
                return Long.parseLong(number.trim()) * 1024L;
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
        return 0L;
    }

    /**
     * Average CPU usage since the process started, as a percentage of one core, capped by the
     * core count the server is allowed to use. {@code /proc/<pid>/stat} is read from the last
     * {@code ')'} because a command name may itself contain spaces and parentheses.
     */
    static double cpuAbsoluteFromStat(String stat, long uptimeMillis, int cpuCount) {
        int close = stat.lastIndexOf(')');
        if (close < 0) {
            return 0.0;
        }
        String[] fields = stat.substring(close + 1).trim().split("\\s+");
        if (fields.length < 13) {
            return 0.0;
        }
        long ticks;
        try {
            ticks = Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
        } catch (NumberFormatException e) {
            return 0.0;
        }
        double uptimeSeconds = uptimeMillis / 1000.0;
        if (uptimeSeconds <= 0.0) {
            return 0.0;
        }
        double percent = (ticks / TICKS_PER_SECOND) / uptimeSeconds * 100.0;
        double ceiling = 100.0 * Math.max(1, cpuCount);
        return Math.min(percent, ceiling);
    }
}