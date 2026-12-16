package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The command line is where the operator's numbers become the child JVM's reality: memory,
 * CPU count and jar. A bug here is a server that dies with an out-of-memory error or, worse,
 * one that quietly ignores its limits and starves every other instance.
 */
class MinecraftCommandTest {

    private static final Path JAVA = Path.of("my-java");

    @Test
    void aServerGetsItsLimitsPinnedOnTheCommandLine() {
        assertEquals(List.of(
                        "my-java",
                        "-Xms128M",
                        "-Xmx1024M",
                        "-XX:ActiveProcessorCount=1",
                        "-XX:+UseG1GC",
                        "-XX:MaxMetaspaceSize=256M",
                        "-XX:MaxDirectMemorySize=1024M",
                        "-Dterminal.jline=false",
                        "-Dterminal.ansi=true",
                        "-jar",
                        "server.jar",
                        "nogui"),
                MinecraftCommand.build(JAVA, Instance.server("survival", 25566)));
    }

    @Test
    void operatorJvmArgsComeBeforeTheJarAndAppArgsAfterIt() {
        Instance instance = new Instance("s", "s", "paper.jar", "21", 2048, 2, 25566,
                "-XX:+AlwaysPreTouch -Dfile.encoding=UTF-8", "--forceUpgrade", Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertTrue(cmd.indexOf("-XX:+AlwaysPreTouch") < cmd.indexOf("-jar"));
        assertTrue(cmd.indexOf("-Dfile.encoding=UTF-8") < cmd.indexOf("-jar"));
        assertTrue(cmd.indexOf("--forceUpgrade") > cmd.indexOf("paper.jar"));
        assertTrue(cmd.contains("-Xmx2048M"));
        assertTrue(cmd.contains("-XX:ActiveProcessorCount=2"));
    }

    @Test
    void aForgeStyleServerIsLaunchedWithItsGeneratedArgumentsFile() {
        Instance forge = Instance.server("modded", 25566)
                .withSoftware("forge", "47.4.0")
                .withLaunch(LaunchMode.ARGS_FILE,
                        "libraries/net/minecraftforge/forge/1.20.1-47.4.0/unix_args.txt");

        List<String> cmd = MinecraftCommand.build(JAVA, forge);

        assertTrue(cmd.contains("@libraries/net/minecraftforge/forge/1.20.1-47.4.0/unix_args.txt"),
                "an arguments file is passed with an @, not as a jar: " + cmd);
        assertFalse(cmd.contains("-jar"), "there is no main-class jar to launch: " + cmd);
        assertFalse(cmd.contains("nogui"), "the generated file decides its own arguments: " + cmd);
        assertTrue(cmd.contains("-Xmx1024M"), "and the limits are still ours: " + cmd);
    }

    @Test
    void anArgumentsFileLaunchWithNoFileIsRefusedInsteadOfStartingNothing() {
        Instance broken = Instance.server("modded", 25566).withLaunch(LaunchMode.ARGS_FILE, "");

        assertThrows(IllegalArgumentException.class, () -> MinecraftCommand.build(JAVA, broken));
    }

    @Test
    void theProxyIsNotGivenTheNoguiArgument() {
        List<String> cmd = MinecraftCommand.build(JAVA, Instance.proxy("proxy", 25565));
        assertEquals(List.of(
                        "my-java",
                        "-Xms128M",
                        "-Xmx512M",
                        "-XX:ActiveProcessorCount=1",
                        "-XX:+UseG1GC",
                        "-XX:MaxMetaspaceSize=256M",
                        "-XX:MaxDirectMemorySize=1024M",
                        "-Dterminal.jline=false",
                        "-Dterminal.ansi=true",
                        "-jar",
                        "velocity.jar"),
                cmd);
    }

    @Test
    void anExplicitGarbageCollectorChoiceByTheOperatorIsNotOverridden() {
        Instance instance = new Instance("s", "s", "paper.jar", "21", 1024, 1, 25566,
                "-XX:+UseZGC", "", Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertTrue(cmd.contains("-XX:+UseZGC"));
        assertFalse(cmd.contains("-XX:+UseG1GC"));
    }

    @Test
    void anOperatorSuppliedMetaspaceSizeIsNotDuplicated() {
        Instance instance = new Instance("s", "s", "paper.jar", "21", 1024, 1, 25566,
                "-XX:MaxMetaspaceSize=256M", "", Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertEquals(1, cmd.stream().filter(a -> a.startsWith("-XX:MaxMetaspaceSize")).count());
        assertTrue(cmd.contains("-XX:MaxMetaspaceSize=256M"));
    }

    @Test
    void quotedArgumentsStayOneArgument() {
        Instance instance = new Instance("s", "s", "paper.jar", "21", 1024, 1, 25566,
                "-Dname=\"two words\"", "\"a b\"", Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertTrue(cmd.contains("-Dname=two words"));
        assertTrue(cmd.contains("a b"));
    }

    @Test
    void anUnbalancedQuoteIsRefusedInsteadOfSilentlyManglingTheCommand() {
        Instance instance = new Instance("s", "s", "paper.jar", "21", 1024, 1, 25566,
                "-Dname=\"unclosed", "", Instance.Role.SERVER, Instance.Bind.LOOPBACK, false);

        assertThrows(IllegalArgumentException.class, () -> MinecraftCommand.build(JAVA, instance));
    }

    @Test
    void blankArgumentStringsContributeNothing() {
        List<String> cmd = MinecraftCommand.build(JAVA, Instance.server("survival", 25566));
        assertFalse(cmd.contains(""));
    }

    @Test
    void noguiIsNotAskedForTwice() {
        Instance instance = Instance.server("survival", 25566).withAppArgs("nogui");

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertEquals(1, cmd.stream().filter(argument -> argument.equalsIgnoreCase("nogui")).count(),
                "the previous core recorded appArgs=nogui, and the line an operator reads must not repeat it: "
                        + cmd);
        assertTrue(cmd.get(cmd.size() - 1).equalsIgnoreCase("nogui"), cmd.toString());
    }

    @Test
    void theHeapCeilingAndProcessorCountAreOnTheLine() {
        Instance instance = Instance.server("survival", 25566).withMemoryMb(6144).withCpus(3);

        List<String> cmd = MinecraftCommand.build(JAVA, instance);

        assertTrue(cmd.contains("-Xmx6144M"), cmd.toString());
        assertTrue(cmd.contains("-Xms128M"), cmd.toString());
        assertTrue(cmd.contains("-XX:ActiveProcessorCount=3"), cmd.toString());
        assertTrue(cmd.contains("-Dterminal.ansi=true"), "so the console is coloured, not plain: " + cmd);
    }

    @Test
    void metaspaceGrowsWithTheHeapSoALargeModpackDoesNotRunOutOfIt(@TempDir Path dir) {
        // A flat half a gigabyte is right for a vanilla server and far too small for four hundred mods, which
        // die with OutOfMemoryError: Metaspace in the middle of loading.
        assertEquals(256, MinecraftCommand.sideMemoryMb(1024, 256));
        assertEquals(512, MinecraftCommand.sideMemoryMb(4096, 256));
        assertEquals(1024, MinecraftCommand.sideMemoryMb(8192, 256));
        assertEquals(1024, MinecraftCommand.sideMemoryMb(16384, 256));

        Instance small = Instance.server("survival", 25566).withMemoryMb(1024);
        Instance large = Instance.server("packed", 25567).withMemoryMb(8192);

        assertTrue(MinecraftCommand.build(JAVA, small).contains("-XX:MaxMetaspaceSize=256M"));
        assertTrue(MinecraftCommand.build(JAVA, large).contains("-XX:MaxMetaspaceSize=1024M"));
    }

    @Test
    void aPackShipsItsJvmArgumentsAndTheyAreReadButNotItsHeap(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("user_jvm_args.txt"), """
                # A pack's own tuning, the way NeoForge packs ship it
                -XX:+UseZGC
                -Xmx10G
                -XX:MaxMetaspaceSize=2G
                """);
        Instance instance = Instance.server("packed", 25566).withMemoryMb(4096);

        List<String> cmd = MinecraftCommand.build(JAVA, instance, dir);

        assertTrue(cmd.contains("-XX:+UseZGC"), "the pack's own GC choice is honoured: " + cmd);
        assertTrue(cmd.contains("-XX:MaxMetaspaceSize=2G"), cmd.toString());
        assertEquals(1, cmd.stream().filter(a -> a.startsWith("-XX:MaxMetaspaceSize")).count(),
                "and it is not also given ours: " + cmd);
        assertTrue(cmd.contains("-Xmx4096M"), cmd.toString());
        assertFalse(cmd.stream().anyMatch(a -> a.equals("-Xmx10G")),
                "the heap is the panel's memory setting, not the pack's: " + cmd);
        assertFalse(cmd.stream().anyMatch(a -> a.startsWith("#")), cmd.toString());
    }
}
