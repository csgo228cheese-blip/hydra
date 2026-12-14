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
