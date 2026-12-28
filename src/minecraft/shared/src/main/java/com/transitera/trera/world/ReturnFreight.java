package com.transitera.trera.world;

import com.machinera.mhera.power.FeItems;
import com.transitera.trera.api.TransiteraApi;
import com.transitera.trera.core.BlockPos3i;
import com.transitera.trera.core.DispatchRules.ReturnLoad;
import com.transitera.trera.core.StationType;
import com.transitera.trera.core.TransitRecord;
import com.transitera.trera.world.StationAutomation.Manifests;
import com.transitera.trera.world.StationAutomation.Station;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

/** Return loads belong to the same transit, including the reserved bay and the original fare. */
public final class ReturnFreight {
    private ReturnFreight() {}

    private static Station at(ServerLevel world, BlockPos3i pos, TransitRecord flight) {
        BlockPos block = new BlockPos(pos.x(), pos.y(), pos.z());
        if (!world.hasChunkAt(block) || !(world.getBlockEntity(block) instanceof Station station)) return null;
        StationType expected = flight.vehicleKind().isBoat() ? StationType.SMART_PORT
                : flight.pickup() == ReturnLoad.CARGO ? StationType.CARGO_STATION : StationType.ENERGY_STATION;
        return station.stationType() == expected ? station : null;
    }

    /** Only a station explicitly addressing this origin may supply a return load. */
    private static Station partner(ServerLevel level, TransitRecord flight) {
        Station station = at(level, flight.targetPos(), flight);
        BlockPos3i home = flight.originPos();
        if (station == null || !new BlockPos(home.x(), home.y(), home.z()).equals(station.getTargetPos())
                || !flight.riftDeparture().equals(station.getTargetDimension())) return null;
        return station;
    }

    /** Exchange spent cells only if the entire remaining delivery can be accepted in this tick.
     * A full discharge bank would otherwise prevent both unloading and the return pickup. */
    public static boolean exchange(ServerLevel level, TransitRecord flight, Manifests data, List<ItemStack> cargo) {
        if (cargo.isEmpty() || (flight.pickup() != ReturnLoad.EMPTY && flight.pickup() != ReturnLoad.WAIT_EMPTY)) {
            return false;
        }
        Station station = partner(level, flight);
        if (station == null || cargo.size() > capacity(flight)) return false;
        for (ItemStack s : cargo) {
            if (!BatteryBays.accepts(s) || s.getCount() != 1 || FeItems.stored(s) == 0) return false;
        }
        List<Integer> available = new ArrayList<>();
        List<Integer> spent = new ArrayList<>();
        for (int i = station.bankSize(); i < station.bankSize() * 2; i++) {
            ItemStack s = station.getItem(i);
            if (s.isEmpty()) available.add(i);
            else if (BatteryBays.accepts(s) && FeItems.stored(s) == 0) spent.add(i);
        }
        if (available.size() >= cargo.size() || available.size() + spent.size() < cargo.size()) return false;
        available.addAll(spent);
        List<ItemStack> displaced = new ArrayList<>();
        for (int i = 0; i < cargo.size(); i++) {
            int slot = available.get(i);
            if (!station.getItem(slot).isEmpty()) displaced.add(station.removeItem(slot, 1));
            station.setItem(slot, cargo.get(i).copy());
        }
        data.freight(flight.id(), displaced);
        return true;
    }

    public static boolean ready(ServerLevel level, TransitRecord flight, Manifests landing, long fare) {
        Station station = partner(level, flight);
        if (station == null) return true;
        // exchange() has already moved spent cells out of the bank, one per cargo slot.
        int empty = landing.freight(flight.id()).size();
        boolean charging = false;
        for (int i = station.bankSize(); i < 2 * station.bankSize(); i++) {
            ItemStack stack = station.getItem(i);
            if (!BatteryBays.accepts(stack)) continue;
            if (FeItems.stored(stack) > 0) charging = true;
            else empty++;
        }
        if (!charging || empty >= capacity(flight)) return true;
        if (station instanceof EnergyStationPort port && fare < port.feCapacity()) {
            port.batteries().reserveFare(level.getGameTime(), fare);
        }
        if (!station.getStatusKey().equals("status.trera.schedule.discharge")) {
            station.setStatusKey("status.trera.schedule.discharge");
        }
        return false;
    }

    private static int capacity(TransitRecord flight) {
        return TransiteraApi.vehicles().get(flight.vehicleId()).map(spec -> spec.cargoSlots())
                .orElse(flight.vehicleKind().cargoSlots());
    }

    /** Called once after a successful return booking. Store directly in the home world for rifts. */
    public static void collect(ServerLevel level, TransitRecord flight, Manifests landing, Manifests home) {
        Station station = partner(level, flight);
        int limit = capacity(flight);
        // Any cells exchanged at touchdown are already on board, even after a save or route change.
        List<ItemStack> cargo = new ArrayList<>(landing.freight(flight.id()));
        if (station != null) {
            if (flight.pickup() == ReturnLoad.CARGO && cargo.isEmpty()) {
                cargo = station.collectGoods(level, limit);
            } else if (station instanceof EnergyStationPort) {
                for (int i = station.bankSize(); i < 2 * station.bankSize() && cargo.size() < limit; i++) {
                    ItemStack s = station.getItem(i);
                    if (BatteryBays.accepts(s) && FeItems.stored(s) == 0) cargo.add(station.removeItem(i, 1));
                }
            }
        }
        if (!cargo.isEmpty()) home.freight(flight.id(), cargo);
    }

    /** Never send returned cells through the discharge bank. Retry only the undelivered suffix. */
    public static boolean unload(ServerLevel level, TransitRecord flight, Manifests home) {
        List<ItemStack> cargo = home.freight(flight.id());
        if (cargo.isEmpty()) return true;
        Station station = at(level, flight.originPos(), flight);
        if (station == null) return true; // Existing completion logic recovers the vehicle and cargo.
        List<ItemStack> left;
        if (flight.pickup() == ReturnLoad.CARGO) {
            left = station.deliverGoods(level, cargo);
        } else {
            left = new ArrayList<>();
            int slot = 0;
            for (ItemStack stack : cargo) {
                while (slot < station.bankSize() && !station.getItem(slot).isEmpty()) slot++;
                if (slot < station.bankSize() && stack.getCount() == 1 && BatteryBays.accepts(stack)) {
                    station.setItem(slot++, stack.copy());
                } else {
                    left.add(stack);
                }
            }
        }
        home.freight(flight.id(), left);
        if (!left.isEmpty() && !station.getStatusKey().equals("status.trera.unloading")) {
            station.setStatusKey("status.trera.unloading");
        }
        return left.isEmpty();
    }
}
