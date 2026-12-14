package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Set;
import net.hydra.core.CoreConfig;
import net.hydra.core.Permission;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The schedules screen: the interface's own shapes, wired to the scheduler.
 *
 * <p>What matters here is that a schedule written through the screen comes back the way the screen expects
 * it - five separate cron fields, tasks with a sequence, and both timestamps - because a shape the interface
 * cannot read is a schedule nobody can edit.
 */
class SchedulesPanelTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        }, new SoftwareCatalog(url -> {
            throw new IOException("the tests have no network");
        }));
    }

    private static String createBody(String name, String cron) {
        String[] fields = cron.split("\\s+");
        return "{\"name\":\"" + name + "\",\"is_active\":true,\"only_when_online\":false,"
                + "\"minute\":\"" + fields[0] + "\",\"hour\":\"" + fields[1] + "\","
                + "\"day_of_month\":\"" + fields[2] + "\",\"month\":\"" + fields[3] + "\","
                + "\"day_of_week\":\"" + fields[4] + "\"}";
    }

    @Test
    void aScheduleIsCreatedAndComesBackInTheShapeTheScreenReads(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();
        String path = "/api/client/servers/" + instance.id() + "/schedules";

        HttpResponse<String> created = panel.post(path, createBody("nightly restart", "0 4 * * *"));

        assertEquals(200, created.statusCode(), created.body());
        JsonObject object = panel.json(created);
        assertEquals("server_schedule", object.get("object").getAsString());
        JsonObject attributes = object.getAsJsonObject("attributes");
        assertEquals("nightly restart", attributes.get("name").getAsString());
        assertTrue(attributes.get("is_active").getAsBoolean());
        assertEquals("0", attributes.getAsJsonObject("cron").get("minute").getAsString());
        assertEquals("4", attributes.getAsJsonObject("cron").get("hour").getAsString());
        assertTrue(attributes.get("next_run_at").getAsString().contains("T"),
                "the screen shows when it runs next: " + attributes.get("next_run_at"));
        assertTrue(!attributes.has("last_run_at") || attributes.get("last_run_at").isJsonNull(),
                "it has not run yet");

        JsonArray listed = panel.json(panel.get(path)).getAsJsonArray("data");
        assertEquals(1, listed.size());
        assertEquals(attributes.get("id").getAsString(),
                listed.get(0).getAsJsonObject().getAsJsonObject("attributes").get("id").getAsString());
    }

    @Test
    void aCronExpressionTheScreenGetsWrongIsRefusedWithAReadableReason(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();

        HttpResponse<String> response = panel.post("/api/client/servers/" + instance.id() + "/schedules",
                createBody("broken", "0 99 * * *"));

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("hour"), response.body());
        assertTrue(panel.schedules().forServer(instance.id()).isEmpty(), "and nothing was stored");
    }

    @Test
    void stepsAreAddedUpdatedAndRemovedInOrder(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();
        String path = "/api/client/servers/" + instance.id() + "/schedules";
        String id = panel.json(panel.post(path, createBody("nightly", "0 4 * * *")))
                .getAsJsonObject("attributes").get("id").getAsString();

        assertEquals(200, panel.post(path + "/" + id + "/tasks",
                "{\"action\":\"backup\",\"payload\":\"nightly\"}").statusCode());
        assertEquals(200, panel.post(path + "/" + id + "/tasks",
                "{\"action\":\"power\",\"payload\":\"restart\"}").statusCode());

        JsonArray tasks = panel.json(panel.get(path + "/" + id)).getAsJsonObject("relationships")
                .getAsJsonObject("tasks").getAsJsonArray("data");
        assertEquals(2, tasks.size());
        JsonObject first = tasks.get(0).getAsJsonObject().getAsJsonObject("attributes");
        assertEquals("backup", first.get("action").getAsString());
        assertEquals(1, first.get("sequence_id").getAsInt(), "the order is what the screen shows");
        assertEquals("nightly", first.get("payload").getAsString());

        String taskId = first.get("id").getAsString();
        assertEquals(204, panel.send("DELETE", path + "/" + id + "/tasks/" + taskId, "", "application/json")
                .statusCode());

        JsonArray remaining = panel.json(panel.get(path + "/" + id)).getAsJsonObject("relationships")
                .getAsJsonObject("tasks").getAsJsonArray("data");
        assertEquals(1, remaining.size());
        assertEquals(1, remaining.get(0).getAsJsonObject().getAsJsonObject("attributes")
                .get("sequence_id").getAsInt(), "and the numbering closes the gap");
    }

    @Test
    void executingAScheduleNowRunsItsStepsThroughTheCore(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();
        String path = "/api/client/servers/" + instance.id() + "/schedules";
        String id = panel.json(panel.post(path, createBody("nightly", "0 4 * * *")))
                .getAsJsonObject("attributes").get("id").getAsString();
        // A power step on a server with no jar: the core refuses, and the schedule reports why.
        panel.post(path + "/" + id + "/tasks", "{\"action\":\"power\",\"payload\":\"start\"}");

        HttpResponse<String> response = panel.post(path + "/" + id + "/execute", "{}");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("jar"), response.body());
    }

    @Test
    void aScheduleCanBeTurnedOffWithoutDeletingItAndThenRemoved(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();
        String path = "/api/client/servers/" + instance.id() + "/schedules";
        String id = panel.json(panel.post(path, createBody("nightly", "0 4 * * *")))
                .getAsJsonObject("attributes").get("id").getAsString();

        HttpResponse<String> off = panel.post(path + "/" + id,
                "{\"name\":\"nightly\",\"is_active\":false,\"minute\":\"0\",\"hour\":\"4\","
                        + "\"day_of_month\":\"*\",\"month\":\"*\",\"day_of_week\":\"*\"}");

        assertEquals(200, off.statusCode(), off.body());
        assertFalse(panel.json(off).getAsJsonObject("attributes").get("is_active").getAsBoolean());
        assertFalse(panel.schedules().due(System.currentTimeMillis()).stream()
                .anyMatch(schedule -> schedule.id().equals(id)), "a disabled schedule is never due");

        assertEquals(204, panel.send("DELETE", path + "/" + id, "", "application/json").statusCode());
        assertEquals(0, panel.json(panel.get(path)).getAsJsonArray("data").size());
    }

    @Test
    void schedulesOfOneServerAreNotVisibleFromAnother(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance first = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        net.hydra.core.Instance second = panel.core().create(net.hydra.core.Instance.server("lobby", 25567));
        panel.loginAsOwner();
        String id = panel.json(panel.post("/api/client/servers/" + first.id() + "/schedules",
                createBody("nightly", "0 4 * * *"))).getAsJsonObject("attributes").get("id").getAsString();

        HttpResponse<String> foreign = panel.get("/api/client/servers/" + second.id() + "/schedules/" + id);

        assertEquals(404, foreign.statusCode(), "a schedule belongs to the server it was made for");
    }

    @Test
    void aScheduleNeedsThePermissionForIt(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), instance.id(), Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/" + instance.id() + "/schedules").statusCode());
        assertEquals(403, panel.post("/api/client/servers/" + instance.id() + "/schedules",
                createBody("mine", "0 4 * * *")).statusCode());
    }

    @Test
    void deletingAServerTakesItsSchedulesWithIt(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566));
        panel.loginAsOwner();
        panel.post("/api/client/servers/" + instance.id() + "/schedules", createBody("nightly", "0 4 * * *"));
        assertEquals(1, panel.schedules().all().size());

        assertEquals(204, panel.send("DELETE", "/api/client/servers/" + instance.id(), "",
                "application/json").statusCode());

        assertEquals(0, panel.schedules().all().size(), "a schedule for a server that is gone cannot run");
    }

    @Test
    void theSchedulerRunsAScheduleThatComesRoundAndTheScreenSeesTheResult(@TempDir Path root) throws Exception {
        panel = start(root);
        net.hydra.core.Instance instance = panel.core().create(net.hydra.core.Instance.server("survival", 25566)
                .withSoftware("paper", "1.21.4"));
        panel.loginAsOwner();
        String path = "/api/client/servers/" + instance.id() + "/schedules";
        String id = panel.json(panel.post(path, createBody("backup nightly", "* * * * *")))
                .getAsJsonObject("attributes").get("id").getAsString();
        panel.post(path + "/" + id + "/tasks", "{\"action\":\"backup\",\"payload\":\"nightly\"}");

        // Make it due now, the way a core that was down at the scheduled time would find it.
        net.hydra.core.Schedules.Schedule schedule = panel.schedules().byId(id).orElseThrow();
        panel.schedules().put(schedule.withTiming(0L, System.currentTimeMillis() - 1));
        new net.hydra.core.Scheduler(panel.schedules(), new net.hydra.core.Scheduler.Actions() {
            @Override
            public void command(String serverId, String command) {
                throw new AssertionError("this schedule only backs up");
            }

            @Override
            public void power(String serverId, String action) {
                throw new AssertionError("this schedule only backs up");
            }

            @Override
            public void backup(String serverId, String name) {
                panel.activity().record("server:schedule.backup", "Backed up " + name, null, serverId,
                        java.util.Map.of());
            }
        }, (serverId, message) -> { }).tick();

        JsonObject attributes = panel.json(panel.get(path + "/" + id)).getAsJsonObject("attributes");
        assertTrue(attributes.get("last_run_at").getAsString().contains("T"),
                "the screen shows that it ran: " + attributes.get("last_run_at"));
        assertTrue(panel.activity().recent("server:schedule.backup", 5).stream()
                .anyMatch(entry -> entry.serverId().equals(instance.id())), "and what it did");
    }
}