package com.transitera.trera;

import com.transitera.trera.core.*;
import com.transitera.trera.core.DispatchRules.Mode;
import com.transitera.trera.core.DispatchRules.ReturnLoad;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DispatchRulesTest {
    private static DispatchRules rule(Mode mode) {
        return new DispatchRules(mode, 8, 3, 10, 2, 16, 32, ReturnLoad.NONE);
    }

    @Test
    void oldSavesStayOnRedstoneAndMalformedRequestsAreRejected() {
        for (boolean energy : new boolean[]{true, false}) {
            var legacy = DispatchRules.decode("", energy).orElseGet(() -> DispatchRules.defaults(energy));
            assertEquals(Mode.REDSTONE, legacy.mode());
            assertEquals(ReturnLoad.NONE, legacy.pickup());
            assertFalse(legacy.mode().scheduled());
            assertFalse(rule(Mode.MANUAL).mode().scheduled());
            for (Mode mode : Mode.values()) {
                if (energy && mode == Mode.STACKS) continue;
                assertEquals(rule(mode), DispatchRules.decode(rule(mode).encode(), energy).orElseThrow());
            }
            for (String invalid : new String[]{"", "1,MANUAL", "1,ANY,1,1,1,0,2,4,NONE",
                    "1,ANY,1,1,1,5,4,2,NONE", "1,ANY,1,1,-1,5,2,4,NONE",
                    "1,ANY,1,1,1,5,2,4,OTHER", "2,ANY,1,1,0,5,2,4,NONE", "x".repeat(65)}) {
                assertTrue(DispatchRules.decode(invalid, energy).isEmpty());
            }
        }
        assertTrue(DispatchRules.decode("1,RESTOCK,12,3,5,1,20,101,EMPTY", true).isEmpty());
        assertTrue(DispatchRules.decode("1,RESTOCK,12,3,5,1,20,100,CARGO", true).isEmpty());
        assertTrue(DispatchRules.decode("1,RESTOCK,12,3,5,1,20,100,EMPTY", false).isEmpty());
        assertTrue(DispatchRules.decode("1,STACKS,28,3,5,1,20,100,NONE", false).isEmpty());
    }

    @Test
    void triggersSeparateItemsSlotsAndEffectiveFullCapacity() {
        for (Mode mode : Mode.values()) {
            assertFalse(rule(mode).ready(0, 0, 12, false));
            assertFalse(rule(mode).ready(100, 27, 0, true));
        }
        assertTrue(rule(Mode.ANY).ready(1, 1, 12, false));
        assertFalse(rule(Mode.COUNT).ready(7, 1, 12, false));
        assertTrue(rule(Mode.COUNT).ready(8, 1, 12, false));
        assertFalse(rule(Mode.STACKS).ready(64, 1, 12, false));
        assertTrue(rule(Mode.STACKS).ready(64, 8, 12, false));
        assertTrue(rule(Mode.FULL).ready(12, 12, 12, false));
        assertFalse(rule(Mode.FULL).ready(26, 26, 36, false));
        assertTrue(rule(Mode.FULL).ready(27, 27, 36, true));
        assertTrue(rule(Mode.FULL).ready(27, 27, 54, true));
        assertTrue(rule(Mode.FULL).ready(30, 30, 36, true));
    }

    @Test
    void idleTimeoutAndCooldownSurviveRestartsWithoutResettingTheFirstDeadline() {
        var clock = new DispatchClock();
        var quiet = rule(Mode.QUIET);
        clock.observe(20, 0, 0);
        assertEquals(-1, clock.deadline(20, quiet));
        clock.observe(100, 1, 5);
        clock.observe(140, 2, 5);
        assertEquals(1, clock.deadline(199, quiet));
        assertEquals(0, clock.deadline(200, quiet));
        clock.observe(259, 3, 5);
        clock = DispatchClock.load(clock.save());
        clock.observe(280, 4, 5);
        assertEquals(1, clock.deadline(280, quiet));
        assertEquals(0, clock.deadline(300, quiet));
        assertEquals(0, clock.deadline(300, rule(Mode.FULL)));
        assertEquals(-1, clock.deadline(300, rule(Mode.RESTOCK)));
        clock.launched(301);
        clock = DispatchClock.load(clock.save());
        assertEquals(1, clock.intervalLeft(340, quiet));
        assertEquals(0, clock.intervalLeft(341, quiet));
        clock.observe(342, 1, 5);
        assertEquals(10, clock.deadline(342, rule(Mode.COUNT)));
        clock.observe(355, 0, 1);
        assertEquals(-1, clock.deadline(900, quiet));
    }

    @Test
    void unpaidReturnNeverTakesGoodsAndHomeRetriesUntilFreightFits() {
        var registry = new StationRegistry("minecraft:overworld");
        var origin = new BlockPos3i(0, 64, 0);
        var target = new BlockPos3i(16, 64, 0);
        registry.register(origin, StationType.CARGO_STATION, "A", null);
        registry.register(target, StationType.CARGO_STATION, "B", null);
        registry.setDockedDrones(origin, 1);
        var engine = new VirtualTransitEngine(registry);
        var launch = engine.dispatchDrone(new VirtualTransitEngine.DroneDispatchRequest(
                UUID.randomUUID(), VehicleKind.STANDARD_DRONE, origin, 0, target, true, true,
                RfChipTier.TIER_1, UpgradeSummary.EMPTY, 3200, 0, EnergyPriority.FE_FIRST, null));
        assertTrue(launch.isSuccess());
        registry.setDockedDrones(origin, 0);
        launch.transit().setPickup(ReturnLoad.CARGO);
        engine.loadSnapshots(engine.captureSnapshots());
        var bridge = new VirtualTransitEngine.TransitWorldBridge() {
            int loads;
            int payments;
            int deliveries;
            boolean canPay;
            boolean canUnload;
            public boolean isChunkLoaded(int x, int z) { return true; }
            public boolean tryUnloadAtTarget(TransitRecord t) { return true; }
            public boolean tryPayReturnAtTarget(TransitRecord t, EnergyCost cost) {
                if (canPay) payments++;
                return canPay;
            }
            public void collectReturn(TransitRecord t) {
                assertEquals(ReturnLoad.CARGO, t.pickup());
                loads++;
            }
            public boolean unloadReturn(TransitRecord t) {
                deliveries++;
                return canUnload;
            }
        };
        for (int i = 0; i < 250; i++) engine.tick(bridge);
        assertEquals(0, bridge.loads);
        assertEquals(0, bridge.deliveries);
        assertEquals(6, registry.freeBays(origin));
        bridge.canPay = true;
        for (int i = 0; i < 250; i++) engine.tick(bridge);
        assertEquals(1, bridge.loads);
        assertEquals(1, bridge.payments);
        assertTrue(bridge.deliveries > 1);
        assertEquals(5, registry.freeBays(origin));
        assertEquals(1, engine.pendingArrivalsAt(origin).size());
        engine.loadSnapshots(engine.captureSnapshots());
        bridge.canUnload = true;
        assertEquals(1, engine.tick(bridge).completed().size());
        assertEquals(1, bridge.loads);
        assertEquals(1, bridge.payments);
        assertEquals(6, registry.freeBays(origin));
        assertTrue(engine.activeTransits().isEmpty());
    }
}
