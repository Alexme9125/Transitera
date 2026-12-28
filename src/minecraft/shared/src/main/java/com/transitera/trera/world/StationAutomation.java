package com.transitera.trera.world;

import com.transitera.trera.api.catalog.VehicleSpec;
import com.machinera.mhera.power.FeItems;
import com.machinera.mhera.world.MachineAutomation;
import com.transitera.trera.core.BlockPos3i;
import com.transitera.trera.core.DispatchClock;
import com.transitera.trera.core.DispatchRules;
import com.transitera.trera.core.DispatchRules.Mode;
import com.transitera.trera.core.DroneStationLayout;
import com.transitera.trera.core.LogisticsConstants;
import com.transitera.trera.core.StationType;
import com.transitera.trera.core.TransitPhase;
import com.transitera.trera.core.TransitRecord;
import com.transitera.trera.core.VirtualTransitEngine;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/** Shared server scheduler. Planning is read-only until the normal launch path accepts the trip. */
public final class StationAutomation {
    public interface Station extends Container {
        StationType stationType();
        StationAutomation automation();
        void setTargetPos(BlockPos target);
        void setAutoReturn(boolean value);
        BlockPos getBlockPos();
        boolean isAutoReturn();
        BlockPos getTargetPos();
        String getTargetDimension();
        String getStatusKey();
        void setStatusKey(String key);
        long getStoredFe();
        List<ItemStack> collectGoods(ServerLevel level, int slots);
        List<ItemStack> deliverGoods(ServerLevel level, List<ItemStack> cargo);
        boolean matchesCargo(ItemStack a, ItemStack b);

        default int bankSize() {
            return stationType() == StationType.ENERGY_STATION
                    ? DroneStationLayout.ENERGY.zoneSize : LogisticsConstants.STATION_OUTBOUND_SLOTS;
        }
    }

    /** The landing world's manifest is authoritative, including while travelling across dimensions. */
    public interface Manifests {
        VirtualTransitEngine flights();
        List<ItemStack> freight(UUID id);
        void freight(UUID id, List<ItemStack> items);
    }

    private record Cut(int slot, int amount) {}

    /** Batches and replenishment have an exact manifest. Open loads use the existing upgrade-aware loader. */
    public final class Plan {
        private final List<Cut> cuts;
        private final boolean open;
        private final Set<String> satisfied;

        private Plan(List<Cut> cuts, boolean open, Set<String> satisfied) {
            this.cuts = List.copyOf(cuts);
            this.open = open;
            this.satisfied = satisfied;
        }

        public boolean open() { return open; }

        public List<ItemStack> take(Station station, ServerLevel level, int capacity) {
            if (open) return station.collectGoods(level, capacity);
            // Commit the high-water mark only after the flight was actually accepted.
            filling.removeAll(satisfied);
            List<ItemStack> cargo = new ArrayList<>();
            for (Cut cut : cuts) {
                if (cargo.size() >= capacity) break;
                ItemStack stack = station.removeItem(cut.slot(), cut.amount());
                if (!stack.isEmpty()) cargo.add(stack);
            }
            return cargo;
        }
    }

    private static final int MAX_STOCK_TYPES = LogisticsConstants.BOAT_CARGO_SLOTS + LogisticsConstants.STATION_OUTBOUND_SLOTS;
    private final Station station;
    private final boolean energy;
    private DispatchRules rules;
    private DispatchClock clock = new DispatchClock();
    private final Set<String> filling = new LinkedHashSet<>();
    private int progress;
    private int seconds = -1;
    private long nextCheck;

    public StationAutomation(Station station) {
        this.station = station;
        energy = station instanceof EnergyStationPort;
        rules = DispatchRules.defaults(energy);
    }

    public DispatchRules rules() { return rules; }
    public int progress() { return progress; }
    public int seconds() { return seconds; }
    public boolean redstone() { return rules.mode() == Mode.REDSTONE; }
    public boolean scheduled() { return rules.mode().scheduled(); }
    public String timers() { return clock.save(); }

    /** Continue a multi-vehicle refill above its low threshold after reloading a station. */
    public String pendingStock() {
        return String.join(",", filling);
    }

    public void restore(String settings, String timers, String pendingStock) {
        reset();
        rules = DispatchRules.decode(settings, energy).orElseGet(() -> DispatchRules.defaults(energy));
        clock = DispatchClock.load(timers);
        if (rules.mode() == Mode.RESTOCK && !pendingStock.isEmpty() && pendingStock.length() <= MAX_STOCK_TYPES * 257) {
            for (String id : pendingStock.split(",", MAX_STOCK_TYPES + 1)) {
                if (filling.size() == MAX_STOCK_TYPES) break;
                if (id.length() <= 256 && !id.isEmpty()) filling.add(id);
            }
        }
    }

    public void reset() {
        nextCheck = 0;
        progress = 0;
        seconds = -1;
        clock = new DispatchClock();
        filling.clear();
        if (station instanceof EnergyStationPort port) port.batteries().waitForDeparture(false);
    }

    /** Invalid client input cannot replace a working configuration. */
    public boolean configure(String text) {
        DispatchRules parsed = DispatchRules.decode(text, energy).orElse(null);
        if (parsed == null) return false;
        if (!parsed.equals(rules)) {
            reset();
            rules = parsed;
            station.setStatusKey("status.trera.schedule.saved");
            station.setChanged();
        }
        return true;
    }

    public void departed(ServerLevel level, TransitRecord record) {
        record.setPickup(rules.pickup());
        clock.launched(level.getGameTime());
        seconds = -1;
        progress = 0;
        station.setChanged();
    }

    private void status(String key) {
        String full = "status.trera.schedule." + key;
        if (!station.getStatusKey().equals(full)) station.setStatusKey(full);
    }

    /** Prefer the smallest available drone that fits the batch, or the largest for a split shipment. */
    public VehicleSpec choose(List<VehicleSpec> drones) {
        int slots = 0;
        int remaining = rules.mode() == Mode.COUNT ? rules.batch() : Integer.MAX_VALUE;
        for (int i = 0; i < station.bankSize() && remaining > 0; i++) {
            ItemStack s = station.getItem(i);
            if (s.isEmpty() || (energy && !FeItems.full(s))) continue;
            slots++;
            remaining -= s.getCount();
        }
        if (rules.mode() == Mode.STACKS) slots = Math.min(slots, rules.batch());
        VehicleSpec best = null;
        for (VehicleSpec candidate : drones) {
            if (best == null || (best.cargoSlots() < slots && candidate.cargoSlots() > best.cargoSlots())
                    || (candidate.cargoSlots() >= slots && candidate.cargoSlots() < best.cargoSlots())) {
                best = candidate;
            }
        }
        return best;
    }

    /** Poll at most four times per second. Do not query another world while collecting a local batch. */
    public boolean due(long now) {
        if (!scheduled() || now < nextCheck) return false;
        nextCheck = now + 5;
        return true;
    }

    public Plan plan(ServerLevel level, int capacity, Container hold,
                     Function<ServerLevel, Manifests> worlds) {
        Plan result = evaluate(level, capacity, hold, worlds);
        if (result == null && station instanceof EnergyStationPort port) {
            // A removed drone or a destination that went offline must not starve the local grid.
            port.batteries().waitForDeparture(false);
        }
        return result;
    }

    private Plan evaluate(ServerLevel level, int capacity, Container hold,
                          Function<ServerLevel, Manifests> worlds) {
        long now = level.getGameTime();
        Mode mode = rules.mode();
        List<Cut> cuts = new ArrayList<>();
        int stacks = 0, items = 0, signature = 1;
        int aboard = 0;
        if (hold != null) {
            for (int i = 0; i < hold.getContainerSize(); i++) {
                ItemStack s = hold.getItem(i);
                if (s.isEmpty()) continue;
                aboard++;
                items += s.getCount();
                signature = signature * 31 + MachineAutomation.id(s).hashCode() + 31 * s.getCount();
            }
        }
        int aboardItems = items;
        int bank = station.bankSize();
        for (int i = 0; i < bank; i++) {
            ItemStack s = station.getItem(i);
            if (s.isEmpty() || (energy && (!BatteryBays.accepts(s) || !FeItems.full(s)))) continue;
            items += s.getCount();
            stacks++;
            signature = signature * 31 + MachineAutomation.id(s).hashCode() + 31 * s.getCount();
        }
        clock.observe(now, items, signature);
        progress = mode == Mode.COUNT ? items : stacks + aboard;
        seconds = clock.deadline(now, rules);
        if (items == 0) {
            status(energy ? "charging" : "empty");
            return null;
        }
        if (station.getTargetPos() == null) {
            station.setStatusKey("status.trera.failure.no_target");
            return null;
        }
        if (capacity <= 0) {
            station.setStatusKey("status.trera.failure.no_vehicle");
            return null;
        }
        int interval = clock.intervalLeft(now, rules);
        if (interval > 0) {
            seconds = interval;
            status("interval");
            return null;
        }
        if (mode != Mode.RESTOCK && seconds != 0
                && !rules.ready(items, stacks + aboard, capacity, stacks == bank)) {
            status(mode == Mode.QUIET ? "quiet" : "batch");
            return null;
        }
        if (mode == Mode.RESTOCK) {
            ServerLevel landing = DroneLinks.resolve(level, station.getTargetDimension(),
                    world -> worlds.apply(world).flights().stationRegistry());
            BlockPos pos = station.getTargetPos();
            if (landing == null || !landing.hasChunkAt(pos)) {
                status("offline");
                return null;
            }
            if (!(landing.getBlockEntity(pos) instanceof Station target) || target == station
                    || target.stationType() != station.stationType()) {
                station.setStatusKey("status.trera.failure.target_not_found");
                return null;
            }
            boolean exchange = energy && station.isAutoReturn() && rules.pickup() != DispatchRules.ReturnLoad.NONE
                    && station.getBlockPos().equals(target.getTargetPos())
                    && target.getTargetDimension().equals(landing == level ? "" : worlds.apply(level).flights().stationRegistry().dimensionId());
            Demand demand = new Demand(target, worlds.apply(landing), pos, exchange);
            // A manually loaded boat must never silently carry unrelated goods on a supply trip.
            if (hold != null) {
                for (int i = 0; i < hold.getContainerSize(); i++) {
                    ItemStack s = hold.getItem(i);
                    if (!s.isEmpty() && demand.claim(s) != s.getCount()) {
                        status("hold");
                        return null;
                    }
                }
            }
            for (int i = 0; i < bank && cuts.size() + aboard < capacity; i++) {
                ItemStack s = station.getItem(i);
                if (s.isEmpty() || (energy && (!BatteryBays.accepts(s) || !FeItems.full(s)))) continue;
                int count = demand.claim(s);
                if (count > 0) cuts.add(new Cut(i, count));
            }
            if (cuts.isEmpty() && aboard == 0) {
                status(demand.full ? "full_target" : "enough");
                return null;
            }
            return new Plan(cuts, false, demand.satisfied);
        }
        if (!energy && mode != Mode.COUNT && mode != Mode.STACKS) return new Plan(List.of(), true, Set.of());
        int count = mode == Mode.COUNT ? rules.batch() - aboardItems : Integer.MAX_VALUE;
        int limit = mode == Mode.STACKS ? Math.min(capacity, rules.batch()) : capacity;
        for (int i = 0; i < bank && cuts.size() + aboard < limit && count > 0; i++) {
            ItemStack s = station.getItem(i);
            if (s.isEmpty() || (energy && (!BatteryBays.accepts(s) || !FeItems.full(s)))) continue;
            int take = Math.min(count, s.getCount());
            cuts.add(new Cut(i, take));
            count -= take;
        }
        return new Plan(cuts, false, Set.of());
    }

    /** Simulate storage, accounting for every other delivery to this address before claiming capacity. */
    private final class Demand {
        private final List<ItemStack> storage = new ArrayList<>();
        private final Set<String> satisfied = new HashSet<>();
        private final Map<String, Long> quantities = new HashMap<>();
        private final long capacity;
        private boolean full;

        Demand(Station target, Manifests data, BlockPos targetPos, boolean exchange) {
            int size = target.bankSize();
            for (int i = size; i < size * 2; i++) {
                ItemStack s = target.getItem(i);
                storage.add(exchange && BatteryBays.accepts(s) && FeItems.stored(s) == 0
                        ? ItemStack.EMPTY : s.copy());
                if (!s.isEmpty()) add(s, s.getCount());
            }
            BlockPos3i address = new BlockPos3i(targetPos.getX(), targetPos.getY(), targetPos.getZ());
            for (TransitRecord t : data.flights().activeTransits()) {
                boolean returning = t.phase() == TransitPhase.EN_ROUTE_RETURN;
                if (!(returning ? t.originPos() : t.targetPos()).equals(address)
                        || (returning && energy) || t.phase() == TransitPhase.WAITING_RETURN_ENERGY) continue;
                for (ItemStack s : data.freight(t.id())) {
                    if (s.isEmpty()) continue;
                    add(s, s.getCount());
                    reserve(s, s.getCount());
                }
            }
            if (target instanceof EnergyStationPort port) {
                quantities.merge("fe", target.getStoredFe(), Long::sum);
                capacity = port.feCapacity();
            } else {
                capacity = 0;
            }
        }

        private void add(ItemStack s, int count) {
            if (energy) quantities.merge("fe", (long) FeItems.stored(s), Long::sum);
            else quantities.merge(MachineAutomation.id(s), (long) count, Long::sum);
        }

        private int reserve(ItemStack s, int count) {
            int left = count;
            if (!energy) {
                for (ItemStack slot : storage) {
                    if (slot.isEmpty() || !station.matchesCargo(slot, s)) continue;
                    int moved = Math.min(left, Math.max(0, slot.getMaxStackSize() - slot.getCount()));
                    slot.grow(moved);
                    left -= moved;
                    if (left == 0) return count;
                }
            }
            for (int i = 0; i < storage.size() && left > 0; i++) {
                if (!storage.get(i).isEmpty()) continue;
                ItemStack copy = s.copy();
                copy.setCount(Math.min(left, energy ? 1 : s.getMaxStackSize()));
                storage.set(i, copy);
                left -= copy.getCount();
            }
            return count - left;
        }

        int claim(ItemStack stack) {
            String id = energy ? "fe" : MachineAutomation.id(stack);
            long available = quantities.getOrDefault(id, 0L);
            long low = energy ? (capacity * rules.low() + 99) / 100 : rules.low();
            long high = energy ? (capacity * rules.high() + 99) / 100 : rules.high();
            if (available >= high) {
                if (!satisfied.contains(id) && filling.remove(id)) station.setChanged();
                return 0;
            }
            if (available < low && filling.add(id)) {
                // Bound old, no-longer-supplied item types to one boat and one outbound bank.
                if (filling.size() > MAX_STOCK_TYPES) {
                    filling.remove(filling.iterator().next());
                }
                station.setChanged();
            }
            if (!filling.contains(id)) return 0;
            int count = reserve(stack, energy ? 1 : (int) Math.min(stack.getCount(), high - available));
            if (count > 0) {
                add(stack, count);
                if (quantities.get(id) >= high) satisfied.add(id);
            } else {
                full = true;
            }
            return count;
        }
    }
}
