package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The migration the operator actually performs: point the old folder of servers at this core and
 * start it.
 *
 * <p>The tests that matter most here are the ones that prove nothing is touched - the same files,
 * the same bytes, the same timestamps - because the promise is that the old jar can be put back and
 * find everything exactly as it was.
 */
class AdoptionTest {

    private static CoreConfig config() {
        return new CoreConfig("0.0.0.0", 8080, 25565, 8192, List.of(), "", "");
    }

    /** A folder that looks like a server the previous core ran. */
    private static Path server(Path root, String name, String... properties) throws IOException {
        Path directory = root.resolve("instances").resolve(name);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("server.jar"), "not a real jar", StandardCharsets.UTF_8);
        if (properties.length > 0) {
            Files.writeString(directory.resolve("server.properties"),
                    String.join(System.lineSeparator(), properties) + System.lineSeparator(), StandardCharsets.UTF_8);
        }
        return directory;
    }

    private static Adoption.Report scan(Path root, Instance... known) throws IOException {
        return Adoption.scan(root.resolve("instances"), root.resolve("servers"),
                root.resolve("data").resolve("servers.json"), List.of(known), config());
    }

    @Test
    void adoptionRespectsExtraPortsOnExistingServers(@TempDir Path root) throws IOException {
        server(root, "other", "server-port=25566");
        Instance known = Instance.server("original", 25565).withAllocation(25566, "voice");
        assertEquals(25567, scan(root, known).adopted().get(0).port());
    }

    /** The state of a folder, so a test can prove a migration changed nothing inside it. */
    private static List<String> fingerprint(Path directory) throws IOException {
        List<String> entries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.comparing(Path::toString)).toList()) {
                entries.add(directory.relativize(path) + " " + (Files.isDirectory(path) ? "dir"
                        : Files.size(path) + " " + Files.getLastModifiedTime(path).toMillis()));
            }
        }
        return entries;
    }

    @Test
    void aFolderNoInstanceClaimsBecomesAServer(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570", "server-ip=0.0.0.0", "motd=my world");

        Adoption.Report report = scan(root);

        assertEquals(1, report.adopted().size());
        Instance adopted = report.adopted().get(0);
        assertEquals("survival", adopted.id());
        assertEquals("survival", adopted.directory());
        assertEquals(25570, adopted.port(), "the port the server was actually on, not a default");
        assertEquals(Instance.Bind.ALL, adopted.bind(), "it was reachable before; it stays reachable");
        assertEquals("server.jar", adopted.jar());
        assertFalse(adopted.autostart(), "taking over is not the same as starting everything at once");
        assertTrue(report.notes().get(0).contains("adopted"), report.notes().toString());
    }

    @Test
    void nothingInsideTheFolderIsWritten(@TempDir Path root) throws IOException {
        Path directory = server(root, "survival", "server-port=25570", "motd=leave me alone");
        Files.writeString(directory.resolve("ops.json"), "[{\"name\":\"operator\"}]", StandardCharsets.UTF_8);
        Files.createDirectories(directory.resolve("world"));
        Files.writeString(directory.resolve("world").resolve("level.dat"), "the world", StandardCharsets.UTF_8);
        List<String> before = fingerprint(directory);

        scan(root);

        assertEquals(before, fingerprint(directory),
                "adoption must read the folder and write nothing: the old core has to keep working on it");
    }

    @Test
    void thePreviousCoresDefinitionsAreUsedWhenTheyAreThere(@TempDir Path root) throws IOException {
        Path directory = server(root, "survival", "server-port=25570");
        Files.writeString(directory.resolve("paper.jar"), "a stand-in for the real paper jar",
                StandardCharsets.UTF_8);
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, """
                [
                  {"id":"survival","name":"Survival","description":"the main one","port":25580,"memoryMb":6144,
                   "cpus":3,"javaVersion":"17","jarName":"paper.jar","autostart":true,
                   "jvmArgs":"-XX:+UseG1GC","appArgs":"--nogui","diskGb":20}
                ]
                """, StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        Instance adopted = report.adopted().get(0);
        assertEquals("Survival", adopted.name());
        assertEquals("the main one", adopted.description());
        assertEquals(25580, adopted.port());
        assertEquals(6144, adopted.memoryMb(), "the real memory limit is the one thing a guess cannot replace");
        assertEquals(3, adopted.cpus());
        assertEquals("17", adopted.javaVersion());
        assertEquals("paper.jar", adopted.jar(), "and it is the jar the server was started from");
        assertEquals("-XX:+UseG1GC", adopted.jvmArgs());
        assertEquals("--nogui", adopted.appArgs());
        assertTrue(adopted.autostart());
    }

    @Test
    void aFolderNameThatIsNotAnIdBecomesAnIdWithoutRenamingAnything(@TempDir Path root) throws IOException {
        server(root, "My Server", "server-port=25571");

        Adoption.Report report = scan(root);

        Instance adopted = report.adopted().get(0);
        assertEquals("my-server", adopted.id());
        assertEquals("My Server", adopted.directory(), "the folder keeps its name: it is somebody's world");
        assertTrue(Files.isDirectory(root.resolve("instances").resolve("My Server")));
    }

    @Test
    void foldersThatAreAlreadyClaimedAreLeftAlone(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570");
        server(root, "creative", "server-port=25572");
        Instance known = new Instance("survival", "Survival", "paper.jar", "21", 2048, 2, 25570, "", "",
                Instance.Role.SERVER, Instance.Bind.LOOPBACK, false, "", "", "", LaunchMode.JAR, "", "survival");

        Adoption.Report report = scan(root, known);

        assertEquals(1, report.adopted().size());
        assertEquals("creative", report.adopted().get(0).id());
    }

    @Test
    void aFolderWithNothingToStartIsReportedAndSkipped(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve("instances").resolve("empty"));
        Files.writeString(root.resolve("instances").resolve("empty").resolve("eula.txt"), "eula=true");
        Files.writeString(root.resolve("instances").resolve("empty").resolve("note.txt"), "no jar here");

        Adoption.Report report = scan(root);

        assertTrue(report.adopted().isEmpty());
        assertEquals(1, report.notes().size());
        assertTrue(report.notes().get(0).contains("no jar"), report.notes().get(0));
    }

    @Test
    void aForgeOrNeoForgeFolderIsAdoptedAsAnArgumentsFileServer(@TempDir Path root) throws IOException {
        Path directory = root.resolve("instances").resolve("modded");
        Files.createDirectories(directory.resolve("libraries/net/minecraftforge/forge/1.20.1-47.2.0"));
        Files.writeString(directory.resolve("libraries/net/minecraftforge/forge/1.20.1-47.2.0/unix_args.txt"),
                "-p libraries/...", StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        Instance adopted = report.adopted().get(0);
        assertEquals(LaunchMode.ARGS_FILE, adopted.launchMode());
        assertEquals("libraries/net/minecraftforge/forge/1.20.1-47.2.0/unix_args.txt", adopted.argsFile());
    }

    @Test
    void twoServersCannotEndUpOnTheSamePort(@TempDir Path root) throws IOException {
        server(root, "one", "server-port=25565");
        server(root, "two", "server-port=25565");

        Adoption.Report report = scan(root);

        List<Integer> ports = report.adopted().stream().map(Instance::port).toList();
        assertEquals(2, ports.size());
        assertFalse(ports.get(0).equals(ports.get(1)), "two servers on one port is one server");
        assertTrue(ports.get(0) == 25565 || ports.get(1) == 25565, "the first keeps the number it had");
    }

    @Test
    void thePanelPortIsNeverHandedToAServer(@TempDir Path root) throws IOException {
        server(root, "panel", "server-port=8080");

        Adoption.Report report = scan(root);

        assertFalse(report.adopted().get(0).port() == 8080,
                "a server on the panel's port would take the panel down with it");
    }

    @Test
    void theJavaVersionComesFromWhatTheJarSays(@TempDir Path root) throws IOException {
        assertEquals("25", Adoption.javaForMinecraft("26.1.2"));
        assertEquals("21", Adoption.javaForMinecraft("1.21.4"));
        assertEquals("21", Adoption.javaForMinecraft("1.20.5"));
        assertEquals("17", Adoption.javaForMinecraft("1.20.4"));
        assertEquals("17", Adoption.javaForMinecraft("1.18.2"));
        assertEquals("17", Adoption.javaForMinecraft("1.17.1"));
        assertEquals("8", Adoption.javaForMinecraft("1.16.5"));
        assertEquals("8", Adoption.javaForMinecraft("1.12.2"));
        assertEquals("", Adoption.javaForMinecraft("23w31a"));
        assertEquals("", Adoption.javaForMinecraft(""));
        assertEquals("8", Adoption.javaForClassMajor(52));
        assertEquals("11", Adoption.javaForClassMajor(55));
        assertEquals("17", Adoption.javaForClassMajor(61));
        assertEquals("21", Adoption.javaForClassMajor(65));
        assertEquals("25", Adoption.javaForClassMajor(69));
    }

    @Test
    void aRecordedJavaVersionWinsOverAGuess(@TempDir Path root) throws IOException {
        server(root, "old", "server-port=25573");
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "[{\"id\":\"old\",\"jarName\":\"server.jar\",\"javaVersion\":\"8\"}]",
                StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        assertEquals("8", report.adopted().get(0).javaVersion(),
                "a 1.12 server on Java 21 does not start, and the old core knew which one it was");
    }

    @Test
    void aServerThatListenedOnlyOnLoopbackKeepsDoingThat(@TempDir Path root) throws IOException {
        server(root, "backend", "server-port=25574", "server-ip=127.0.0.1");

        Adoption.Report report = scan(root);

        assertEquals(Instance.Bind.LOOPBACK, report.adopted().get(0).bind());
    }

    @Test
    void theCoreRecordsWhatItAdopted(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570");
        Core core = new Core(root, config(), (instance, directory) -> null);

        List<String> notes = core.adoptExisting();

        assertEquals(1, core.instances().size());
        assertEquals("survival", core.instances().get(0).id());
        assertEquals(25570, core.instances().get(0).port());
        assertEquals("instances/survival", root.relativize(core.instanceDirectory("survival")).toString()
                .replace('\\', '/'));
        assertTrue(notes.get(0).contains("adopted"));
        assertTrue(Files.isRegularFile(root.resolve("runtime").resolve("state.json")),
                "the takeover has to survive a restart, or it happens again on every boot");

        Core reopened = new Core(root, config(), (instance, directory) -> null);
        assertEquals(1, reopened.instances().size(), "and the second boot must not adopt it twice");
        assertTrue(reopened.adoptExisting().isEmpty());
        assertEquals(1, reopened.instances().size());
    }

    @Test
    void adoptingTwiceIsNotAdoptingTwice(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570");
        Core core = new Core(root, config(), (instance, directory) -> null);

        core.adoptExisting();
        core.adoptExisting();

        assertEquals(1, core.instances().size());
    }

    @Test
    void anUnreadableLegacyFileIsIgnoredRatherThanFatal(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570");
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "{ not json at all", StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        assertEquals(1, report.adopted().size());
        assertEquals(25570, report.adopted().get(0).port(), "the folder still knows its own port");
    }

    @Test
    void aFolderThePreviousCoreLeftInServersIsAdoptedToo(@TempDir Path root) throws IOException {
        Path directory = root.resolve("servers").resolve("survival");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("server.jar"), "the old server", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("server.properties"), "server-port=25590" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "[{\"id\":\"survival\",\"name\":\"Survival\",\"memoryMb\":3072,"
                + "\"javaVersion\":\"21\",\"jarName\":\"server.jar\",\"port\":25590}]", StandardCharsets.UTF_8);
        Core core = new Core(root, config(), (instance, directory2) -> null);

        List<String> notes = core.adoptExisting();

        assertEquals(1, core.instances().size(), "the previous core's folder name does not have to be renamed");
        assertTrue(notes.get(0).contains("servers/survival"), notes.get(0));
        assertEquals(3072, core.instances().get(0).memoryMb());
        assertEquals(root.resolve("servers").resolve("survival").normalize(),
                core.instanceDirectory("survival"), "and the files stay where they are");
        assertFalse(Files.exists(root.resolve("instances").resolve("survival")),
                "nothing is copied or moved to make the record tidier");
    }

    @Test
    void aFolderNameUsedInBothRootsIsClaimedOnce(@TempDir Path root) throws IOException {
        server(root, "survival", "server-port=25570");
        Path legacyFolder = root.resolve("servers").resolve("survival");
        Files.createDirectories(legacyFolder);
        Files.writeString(legacyFolder.resolve("server.jar"), "the older copy", StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        assertEquals(1, report.adopted().size(), "two folders, one name: the first that exists wins");
        assertTrue(report.notes().stream().anyMatch(note -> note.contains("already claimed")),
                report.notes().toString());
    }

    @Test
    void aStaleJavaVersionInTheOldFileIsRaisedToWhatTheJarNeeds(@TempDir Path root) throws IOException {
        assertEquals("21", Adoption.higherJava("17", "21"));
        assertEquals("25", Adoption.higherJava("25", "21"));
        assertEquals("17", Adoption.higherJava("17", ""));
        assertEquals("8", Adoption.higherJava("", "8"));
        assertEquals("17", Adoption.higherJava("17", null));

        server(root, "survival", "server-port=25570");
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "[{\"id\":\"survival\",\"jarName\":\"server.jar\",\"javaVersion\":\"8\"}]",
                StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        assertEquals("8", report.adopted().get(0).javaVersion(),
                "a jar with no version metadata keeps the version that was recorded");
    }

    @Test
    void aJavaVersionThisCoreCannotRunIsReplacedOnceAndSaidOutLoud(@TempDir Path root) throws IOException {
        assertEquals("25", Adoption.provisionableJava("24"));
        assertEquals("17", Adoption.provisionableJava("16"));
        assertEquals("8", Adoption.provisionableJava("7"));
        assertEquals("21", Adoption.provisionableJava("not-a-number"),
                "a value nobody can read falls back to the default, and the report shows it");
        assertEquals("26", Adoption.provisionableJava("26"),
                "a version above everything this core provides is kept, so the start refuses it by name");

        server(root, "survival", "server-port=25570");
        Path legacy = root.resolve("data").resolve("servers.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "[{\"id\":\"survival\",\"jarName\":\"server.jar\",\"javaVersion\":\"24\"}]",
                StandardCharsets.UTF_8);

        Adoption.Report report = scan(root);

        assertEquals("25", report.adopted().get(0).javaVersion(),
                "the migration is the one place where a substitution is a decision, not a surprise at start");
        assertTrue(report.notes().get(0).contains("the record said Java 24"),
                "and it has to be visible: " + report.notes().get(0));
    }

    @Test
    void aFolderThatIsOnlyPartOfAServerIsNotAdoptedAsOne(@TempDir Path root) throws IOException {
        // Paper keeps its own downloaded jars in a cache folder, which is a folder with a jar in it.
        Path cache = root.resolve("instances").resolve("cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("mojang_1.21.4.jar"), "a cached vanilla jar");

        Adoption.Report report = scan(root);

        assertTrue(report.adopted().isEmpty(), "a jar in a folder is not by itself a server");
        assertTrue(report.notes().stream().anyMatch(note -> note.contains("hold no server")),
                report.notes().toString());
    }

    @Test
    void aFolderWithAJarAndAWorldIsAServerWhateverTheJarIsCalled(@TempDir Path root) throws IOException {
        Path folder = root.resolve("instances").resolve("mystery");
        Files.createDirectories(folder.resolve("world"));
        Files.writeString(folder.resolve("custom-name.jar"), "the server");

        Adoption.Report report = scan(root);

        assertEquals(1, report.adopted().size());
        assertEquals("custom-name.jar", report.adopted().get(0).jar());
    }

    @Test
    void slugNeverProducesSomethingUnusableAsAnId() {
        assertEquals("survival", Adoption.slug("survival"));
        assertEquals("my-server", Adoption.slug("My Server"));
        assertEquals("2024-world", Adoption.slug("2024 world"));
        assertEquals("server", Adoption.slug("..."));
        assertEquals("server", Adoption.slug("!@#$"));
        assertEquals("server", Adoption.slug("мир"));
        assertTrue(Adoption.slug("a".repeat(80)).length() <= 32);
        for (String folder : new String[]{"My Server", "мир", "..", ".hidden", "UPPER", "a b c"}) {
            assertTrue(InstanceStore.isValidId(Adoption.slug(folder)),
                    "a slug must be a usable id: <" + folder + "> -> <" + Adoption.slug(folder) + ">");
        }
    }
}