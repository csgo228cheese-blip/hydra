package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.core.Instance;
import net.hydra.core.InstanceStore;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Network screen: the ports a server may use, who may change them, and where a new one comes from.
 *
 * <p>The interface calls {@code /network/allocations} for this and reads Pterodactyl's own shapes, so what is
 * asserted here is those shapes plus the two things this core decides for itself: an allocation's id is its port,
 * and a new allocation can only come from a port the container actually owns ({@code ownedPorts}) - a port the
 * host does not map is a port nobody can reach.
 */
class NetworkAllocationsTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root, List<Integer> ownedPorts) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        }, ownedPorts);
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        });
    }

    private Instance stored(String id) {
        return panel.core().instances().stream().filter(one -> one.id().equals(id)).findFirst().orElseThrow();
    }

    private JsonArray allocations(String id) throws Exception {
        return panel.json(panel.get("/api/client/servers/" + id + "/network/allocations")).getAsJsonArray("data");
    }

    private static JsonObject attributesOf(JsonArray data, int index) {
        return data.get(index).getAsJsonObject().getAsJsonObject("attributes");
    }

    private HttpResponse<String> create(String id) throws Exception {
        return panel.post("/api/client/servers/" + id + "/network/allocations", "{}");
    }

    @Test
    void thePortThatFacesTheWorldIsTheFirstAllocation(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570, 25571));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int primary = stored("redstone").port();

        JsonArray listed = allocations("redstone");
        assertEquals(1, listed.size(), listed.toString());
        JsonObject only = attributesOf(listed, 0);
        assertEquals(primary, only.get("id").getAsInt(), "an allocation is named by its port");
        assertEquals(primary, only.get("port").getAsInt());
        assertEquals("", only.get("notes").getAsString());
        assertTrue(only.get("is_default").getAsBoolean());
        assertEquals("127.0.0.1", only.get("ip").getAsString(), "the address a player types");

        // The dashboard reads the same list out of the server it loads, and the limit it prints is what the
        // container has left to hand out.
        JsonObject detail = panel.json(panel.get("/api/client/servers/redstone")).getAsJsonObject("attributes");
        JsonArray fromDetail = detail.getAsJsonObject("relationships").getAsJsonObject("allocations")
                .getAsJsonArray("data");
        assertEquals(1, fromDetail.size(), fromDetail.toString());
        assertEquals(3, detail.getAsJsonObject("feature_limits").get("allocations").getAsInt(),
                "the port it has, plus the two the container owns");
    }

    @Test
    void aNewAllocationComesFromAPortTheContainerOwns(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570, 25571));
        panel.createServer("redstone");
        panel.loginAsOwner();

        HttpResponse<String> created = create("redstone");
        assertEquals(200, created.statusCode(), created.body());
        JsonObject item = panel.json(created).getAsJsonObject("attributes");
        assertEquals(25570, item.get("id").getAsInt(), "the first port the operator declared");
        assertEquals(25570, item.get("port").getAsInt());
        assertFalse(item.get("is_default").getAsBoolean());
        assertEquals(List.of(25570), stored("redstone").allocations().stream()
                .map(Instance.Allocation::port).toList());

        assertEquals(2, allocations("redstone").size());
        assertEquals(25570, attributesOf(allocations("redstone"), 1).get("port").getAsInt());

        assertEquals(25571, panel.json(create("redstone")).getAsJsonObject("attributes").get("port").getAsInt(),
                "the next port, not the same one again");

        HttpResponse<String> exhausted = create("redstone");
        assertEquals(400, exhausted.statusCode(), exhausted.body());
        assertTrue(errorDetail(exhausted).contains("already assigned to a server"), errorDetail(exhausted));
    }

    @Test
    void aNoteBelongsToThePortItIsWrittenOn(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int primary = stored("redstone").port();
        assertEquals(200, create("redstone").statusCode());

        HttpResponse<String> noted = panel.post("/api/client/servers/redstone/network/allocations/25570",
                "{\"notes\":\"Geyser, UDP 19132\"}");
        assertEquals(200, noted.statusCode(), noted.body());
        assertEquals("Geyser, UDP 19132",
                panel.json(noted).getAsJsonObject("attributes").get("notes").getAsString());

        HttpResponse<String> primaryNote = panel.post("/api/client/servers/redstone/network/allocations/" + primary,
                "{\"notes\":\"the game port\"}");
        assertEquals(200, primaryNote.statusCode(), primaryNote.body());

        JsonArray listed = allocations("redstone");
        assertEquals("the game port", attributesOf(listed, 0).get("notes").getAsString());
        assertEquals("Geyser, UDP 19132", attributesOf(listed, 1).get("notes").getAsString());

        HttpResponse<String> cleared = panel.post("/api/client/servers/redstone/network/allocations/25570",
                "{\"notes\":null}");
        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals("", panel.json(cleared).getAsJsonObject("attributes").get("notes").getAsString());

        HttpResponse<String> tooLong = panel.post("/api/client/servers/redstone/network/allocations/25570",
                "{\"notes\":\"" + "x".repeat(256) + "\"}");
        assertEquals(422, tooLong.statusCode(), tooLong.body());
    }

    @Test
    void anotherOfTheServersPortsCanBecomeThePrimaryOne(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int oldPrimary = stored("redstone").port();
        create("redstone");
        panel.post("/api/client/servers/redstone/network/allocations/" + oldPrimary, "{\"notes\":\"old\"}");

        HttpResponse<String> promoted = panel.post(
                "/api/client/servers/redstone/network/allocations/25570/primary", "{}");
        assertEquals(200, promoted.statusCode(), promoted.body());
        JsonObject item = panel.json(promoted).getAsJsonObject("attributes");
        assertEquals(25570, item.get("port").getAsInt());
        assertTrue(item.get("is_default").getAsBoolean());

        assertEquals(25570, stored("redstone").port(), "the server now faces the world on the new port");
        String properties = Files.readString(panel.core().instanceDirectory("redstone").resolve("server.properties"));
        assertTrue(properties.contains("server-port=25570"), properties);
        assertTrue(properties.contains("query.port=25570"), properties);

        JsonArray listed = allocations("redstone");
        assertEquals(2, listed.size(), listed.toString());
        assertEquals(25570, attributesOf(listed, 0).get("port").getAsInt());
        assertEquals(oldPrimary, attributesOf(listed, 1).get("port").getAsInt(),
                "the old primary is still the server's, it just no longer faces the world");
        assertEquals("old", attributesOf(listed, 1).get("notes").getAsString(), "and it keeps its note");
    }

    @Test
    void thePrimaryPortCannotBeReleasedButAnExtraOneCan(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int primary = stored("redstone").port();
        create("redstone");

        HttpResponse<String> refused = panel.delete(
                "/api/client/servers/redstone/network/allocations/" + primary);
        assertEquals(400, refused.statusCode(), refused.body());
        assertTrue(errorDetail(refused).contains("primary allocation"), errorDetail(refused));

        HttpResponse<String> released = panel.delete("/api/client/servers/redstone/network/allocations/25570");
        assertEquals(204, released.statusCode(), released.body());
        assertEquals(1, allocations("redstone").size());
        assertTrue(stored("redstone").allocations().isEmpty());

        // And the port is back in the container's pool, which is where a later allocation takes it from.
        assertEquals(25570, panel.json(create("redstone")).getAsJsonObject("attributes").get("port").getAsInt());
    }

    @Test
    void aPortOfAnotherServerIsNotFoundRatherThanForbidden(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570, 25571));
        panel.createServer("redstone");
        panel.createServer("other");
        panel.loginAsOwner();
        int otherPrimary = stored("other").port();
        assertNotEquals(stored("redstone").port(), otherPrimary, "the two servers must not share a port");

        assertEquals(404, panel.delete(
                "/api/client/servers/redstone/network/allocations/" + otherPrimary).statusCode());
        assertEquals(404, panel.post(
                "/api/client/servers/redstone/network/allocations/" + otherPrimary + "/primary", "{}").statusCode());
        assertEquals(404, panel.delete("/api/client/servers/redstone/network/allocations/not-a-port").statusCode());
        assertEquals(404, panel.delete("/api/client/servers/redstone/network/allocations/65000").statusCode());
        assertEquals(404, panel.delete("/api/client/servers/nosuchserver/network/allocations/25570").statusCode());
    }

    @Test
    void aContainerThatOwnsNoSparePortsSaysSoInsteadOfOfferingNothing(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("redstone");
        panel.loginAsOwner();

        JsonObject detail = panel.json(panel.get("/api/client/servers/redstone")).getAsJsonObject("attributes");
        assertEquals(1, detail.getAsJsonObject("feature_limits").get("allocations").getAsInt(),
                "one allocation: the port it already has");

        HttpResponse<String> refused = create("redstone");
        assertEquals(400, refused.statusCode(), refused.body());
        assertTrue(errorDetail(refused).contains("ownedPorts"), "the operator is told what to declare: "
                + errorDetail(refused));
    }

    @Test
    void whoMayManagePorts(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        UserStore.User bob = panel.users().create("bob", "", "another long password", UserStore.Role.USER);
        UserStore.User carol = panel.users().create("carol", "", "yet another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "redstone", Set.of(Permission.POWER));
        panel.grants().grant(carol.id(), "redstone", Set.of(Permission.ALLOCATIONS));

        panel.loginAsOwner();
        JsonObject catalogue = panel.json(panel.get("/api/client/permissions"))
                .getAsJsonObject("attributes").getAsJsonObject("permissions").getAsJsonObject("allocation");
        assertTrue(catalogue.getAsJsonObject("keys").keySet().containsAll(
                Set.of("read", "create", "update", "delete")), catalogue.toString());

        panel.logout();
        panel.login("bob", "another long password");
        assertEquals(403, panel.get("/api/client/servers/redstone/network/allocations").statusCode());
        assertEquals(403, create("redstone").statusCode());

        panel.logout();
        panel.login("carol", "yet another long password");
        assertEquals(200, panel.get("/api/client/servers/redstone/network/allocations").statusCode());
        assertEquals(200, create("redstone").statusCode());
    }

    @Test
    void allocationsSurviveARestart(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        panel.loginAsOwner();
        create("redstone");
        panel.post("/api/client/servers/redstone/network/allocations/25570", "{\"notes\":\"voice\"}");
        panel.post("/api/client/servers/redstone/network/allocations/" + stored("redstone").port(),
                "{\"notes\":\"game\"}");

        Instance reloaded = new InstanceStore(root.resolve("runtime/state.json")).get("redstone").orElseThrow();
        assertEquals("game", reloaded.portNotes(), "the note on the primary port is written down");
        assertEquals(1, reloaded.allocations().size(), reloaded.allocations().toString());
        assertEquals(25570, reloaded.allocations().get(0).port());
        assertEquals("voice", reloaded.allocations().get(0).notes());
    }

    @Test
    void aPrimaryPortCanBeMovedAndTheFilesFollow(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int oldPort = stored("redstone").port();

        HttpResponse<String> moved = panel.put("/api/client/servers/redstone/network/allocations/" + oldPort,
                "{\"port\":25570}");
        assertEquals(200, moved.statusCode(), moved.body());
        JsonObject item = panel.json(moved).getAsJsonObject("attributes");
        assertEquals(25570, item.get("id").getAsInt(), "an allocation is still named by its port");
        assertEquals(25570, item.get("port").getAsInt());
        assertTrue(item.get("is_default").getAsBoolean());

        assertEquals(25570, stored("redstone").port(), "the server now faces the world on the new port");
        String properties = Files.readString(panel.core().instanceDirectory("redstone").resolve("server.properties"));
        assertTrue(properties.contains("server-port=25570"), properties);
        assertTrue(properties.contains("query.port=25570"), properties);

        JsonArray listed = allocations("redstone");
        assertEquals(1, listed.size(), listed.toString());
        assertEquals(25570, attributesOf(listed, 0).get("port").getAsInt());
    }

    @Test
    void anExtraPortCanBeMovedKeepingItsNote(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570, 25571));
        panel.createServer("redstone");
        panel.loginAsOwner();
        int primary = stored("redstone").port();
        create("redstone");
        panel.post("/api/client/servers/redstone/network/allocations/25570", "{\"notes\":\"voice\"}");

        HttpResponse<String> moved = panel.put("/api/client/servers/redstone/network/allocations/25570",
                "{\"port\":25571}");
        assertEquals(200, moved.statusCode(), moved.body());
        JsonObject item = panel.json(moved).getAsJsonObject("attributes");
        assertEquals(25571, item.get("port").getAsInt());
        assertEquals("voice", item.get("notes").getAsString());
        assertFalse(item.get("is_default").getAsBoolean());
        assertEquals(primary, stored("redstone").port(), "the primary port is untouched");
        assertEquals(1, stored("redstone").allocations().size());
        assertEquals(25571, stored("redstone").allocations().get(0).port());
        assertEquals("voice", stored("redstone").allocations().get(0).notes());

        // The old number is free again and the next allocation takes it.
        assertEquals(25570, panel.json(create("redstone")).getAsJsonObject("attributes").get("port").getAsInt());
    }

    @Test
    void aPortMoveToATakenOrOwnPortIsRefused(@TempDir Path root) throws Exception {
        panel = start(root, List.of(25570, 25571));
        panel.createServer("redstone");
        panel.createServer("other");
        panel.loginAsOwner();
        int redstone = stored("redstone").port();
        int other = stored("other").port();
        create("redstone");

        HttpResponse<String> taken = panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                "{\"port\":" + other + "}");
        assertEquals(409, taken.statusCode(), taken.body());
        assertTrue(errorDetail(taken).contains("other"), errorDetail(taken));

        HttpResponse<String> own = panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                "{\"port\":25570}");
        assertEquals(422, own.statusCode(), own.body());
        assertTrue(errorDetail(own).contains("already belongs to this server"), errorDetail(own));

        assertEquals(422, panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                "{\"port\":70000}").statusCode());
        assertEquals(422, panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                "{\"port\":\"abc\"}").statusCode());
        for (String invalid : List.of("25571.5", "4294992867", "null", "[]")) {
            assertEquals(422, panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                    "{\"port\":" + invalid + "}").statusCode());
        }
        HttpResponse<String> panelPort = panel.put("/api/client/servers/redstone/network/allocations/" + redstone,
                "{\"port\":8080}");
        assertEquals(422, panelPort.statusCode(), panelPort.body());
        assertTrue(errorDetail(panelPort).contains("panel itself listens"), errorDetail(panelPort));
        assertEquals(404, panel.put("/api/client/servers/redstone/network/allocations/65000",
                "{\"port\":30000}").statusCode());
        assertEquals(redstone, stored("redstone").port(), "nothing moved");
        assertEquals(25570, stored("redstone").allocations().get(0).port(), "nor did the extra port");
    }

    private String errorDetail(HttpResponse<String> response) {
        return panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail").getAsString();
    }
}