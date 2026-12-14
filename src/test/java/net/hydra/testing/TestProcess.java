package net.hydra.testing;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * A stand-in for a Minecraft server, used by the process tests.
 *
 * <p>It does the three things the supervisor must cope with: it prints to stdout, it reacts to
 * lines on stdin, and it can spawn a child of its own so that "kill" can be proven to take the
 * whole tree rather than just the process we started.
 *
 * <p>Not part of the shipped jar: test sources only.
 */
public final class TestProcess {

    private TestProcess() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "sleep";
        switch (mode) {
            case "sleep" -> {
                System.out.println("READY");
                System.out.flush();
                Thread.sleep(Long.parseLong(args[1]));
            }
            case "echo" -> {
                System.out.println("READY");
                System.out.flush();
                try (BufferedReader stdin = new BufferedReader(
                        new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = stdin.readLine()) != null) {
                        if (line.equals("stop")) {
                            System.out.println("STOPPING");
                            System.out.flush();
                            return;
                        }
                        System.out.println("GOT " + line);
                        System.out.flush();
                    }
                }
            }
            case "spawn" -> {
                String java = System.getProperty("java.home") + javaBinarySuffix();
                Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                        TestProcess.class.getName(), "sleep", args[1])
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
                System.out.println("CHILD " + child.pid());
                System.out.flush();
                Thread.sleep(Long.parseLong(args[1]));
            }
            case "spawn-inherit" -> {
                // A grandchild that inherits this process's standard output and outlives it. That is what a
                // wrapper script, a launcher that execs the real server, or a mod that spawns something does - 
                // and it keeps the output pipe open after the process we started is already gone.
                String java = System.getProperty("java.home") + javaBinarySuffix();
                Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                        TestProcess.class.getName(), "sleep", args[1])
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                        .start();
                System.out.println("CHILD " + child.pid());
                System.out.flush();
            }
            case "slow-stop" -> {
                // A server whose save takes work: it answers "stop" by saving for a while, and only then dies.
                System.out.println("READY");
                System.out.flush();
                java.nio.file.Path dir = java.nio.file.Path.of("").toAbsolutePath();
                try (BufferedReader stdin = new BufferedReader(
                        new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = stdin.readLine()) != null) {
                        if (line.equals("stop")) {
                            long begin = System.currentTimeMillis();
                            System.out.println("SAVING");
                            System.out.flush();
                            Thread.sleep(Long.parseLong(args[1]));
                            java.nio.file.Files.writeString(dir.resolve("stop.times"),
                                    begin + " " + System.currentTimeMillis());
                            System.out.println("STOPPING");
                            System.out.flush();
                            return;
                        }
                        System.out.println("GOT " + line);
                        System.out.flush();
                    }
                }
            }
            case "fail" -> {
                System.out.println("READY");
                System.out.flush();
                System.exit(Integer.parseInt(args[1]));
            }
            case "flood" -> {
                System.out.println("READY");
                System.out.flush();
                for (int i = 0; i < Integer.parseInt(args[1]); i++) {
                    System.out.println("flood-" + i);
                }
                System.out.flush();
                Thread.sleep(5_000);
            }
            default -> throw new IllegalArgumentException("unknown mode: " + mode);
        }
    }

    static String javaBinarySuffix() {
        return System.getProperty("os.name", "").toLowerCase().contains("win") ? "\\bin\\java.exe" : "/bin/java";
    }
}