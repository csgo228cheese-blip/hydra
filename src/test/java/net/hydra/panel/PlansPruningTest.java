package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The modpack plans that were previewed and never installed.
 *
 * <p>A plan is what a preview leaves behind so the install one click later is the same pack. A preview that is
 * abandoned must not stay in memory for the life of the process: the map would grow with every preview anybody
 * ever did, which is a leak nobody would ever notice until it was tens of thousands of entries.
 */
class PlansPruningTest {

    @Test
    void aPlanNobodyInstalledForHalfAnHourIsForgotten() {
        long now = 1_000_000_000_000L;
        Map<String, Long> plans = new HashMap<>();
        plans.put("abandoned", now - Duration.ofMinutes(31).toMillis());
        plans.put("about-to-be-installed", now - Duration.ofMinutes(1).toMillis());

        PanelServlet.prunePlans(plans, (Long at) -> at, now);

        assertEquals(Set.of("about-to-be-installed"), plans.keySet());
    }

    @Test
    void andNoMoreThanSixtyFourAreKeptEvenWhenTheyAreAllRecent() {
        long now = 1_000_000_000_000L;
        Map<String, Long> plans = new HashMap<>();
        for (int i = 0; i < 100; i++) {
            // plan-0 is the newest, plan-99 the oldest, all within the hour.
            plans.put("plan-" + i, now - i * 1_000L);
        }

        PanelServlet.prunePlans(plans, (Long at) -> at, now);

        assertEquals(64, plans.size());
        assertTrue(plans.containsKey("plan-0"), "the plan just previewed has to survive");
        assertFalse(plans.containsKey("plan-99"), "the ones read longest ago go first");
    }

    @Test
    void aMapThatIsAlreadySmallIsLeftAlone() {
        long now = 1_000_000_000_000L;
        Map<String, Long> plans = new HashMap<>();
        plans.put("only-one", now);

        PanelServlet.prunePlans(plans, (Long at) -> at, now);

        assertEquals(Set.of("only-one"), plans.keySet());
    }
}