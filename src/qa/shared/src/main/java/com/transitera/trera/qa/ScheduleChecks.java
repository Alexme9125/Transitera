package com.transitera.trera.qa;

import com.transitera.trera.core.BlockPos3i;
import com.transitera.trera.core.DispatchRules.ReturnLoad;
import com.transitera.trera.core.TransitRecord;
import com.transitera.trera.core.Vec3d;
import com.transitera.trera.core.VehicleKind;
import com.transitera.trera.world.ReturnFreight;
import com.transitera.trera.world.StationAutomation.Manifests;
import com.transitera.trera.world.StationAutomation.Station;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Five routes crossing a real server restart. The last two deadlines fall after the save. */
final class ScheduleChecks {
    private static final String[] MODES = {"ANY", "COUNT", "FULL", "QUIET", "FULL"};
    private static final Item[] GOODS = {Items.COAL, Items.GOLD_INGOT, Items.STONE, Items.FLINT, Items.SAND};
    private static final int[] EXPECTED = {7, 8, 12, 7, 7};

    private static BlockPos at(BlockPos reference, int index) {
        return new BlockPos((reference.getX() & ~15) + (index < 0 ? 6 : 1 + 3 * index), reference.getY(),
                (reference.getZ() & ~15) + (index < 0 ? 9 : 12));
    }

    static boolean isTestRoute(BlockPos reference, BlockPos origin) {
        for (int i = 0; i < MODES.length; i++) {
            if (at(reference, i).equals(origin)) return true;
        }
        return origin.equals(at(reference, 0).north(7));
    }

    static void prepare(ServerLevel level, BlockPos reference, Function<BlockPos, Station> place,
                        ItemStack chip, ItemStack drone) {
        // Twelve small stacks cross the low mark. Only the saved refill state can trigger
        // the second drone after the interval, when the first delivery is already in flight.
        BlockPos start = at(reference, 0).north(7);
        Station supplier = place.apply(start);
        Station customer = place.apply(start.east(3));
        customer.setItem(27, new ItemStack(Items.IRON_INGOT, 4));
        FeFixture.set((BlockEntity) supplier, 12800);
        supplier.setTargetPos(customer.getBlockPos());
        supplier.setAutoReturn(false);
        supplier.setItem(54, chip.copy());
        supplier.setItem(55, drone.copy());
        supplier.setItem(56, drone.copy());
        for (int i = 0; i < 12; i++) supplier.setItem(i, new ItemStack(Items.IRON_INGOT));
        supplier.setItem(12, new ItemStack(Items.IRON_INGOT, 40));
        supplier.automation().configure("1,RESTOCK,8,2,0,2,10,32,NONE");

        BlockPos destination = at(reference, -1);
        place.apply(destination);
        for (int i = 0; i < MODES.length; i++) {
            Station sender = place.apply(at(reference, i));
            FeFixture.set((BlockEntity) sender, 6400);
            sender.setTargetPos(destination);
            sender.setAutoReturn(false);
            sender.setItem(54, chip.copy());
            sender.setItem(55, drone.copy());
            if (i == 2) {
                for (int slot = 0; slot < 12; slot++) sender.setItem(slot, new ItemStack(GOODS[i]));
            } else {
                sender.setItem(0, new ItemStack(GOODS[i], i == 1 ? 13 : 7));
            }
            String timeout = i == 4 ? "2" : "0";
            if (!sender.automation().configure("1," + MODES[i] + ",8,2," + timeout + ",1,16,32,NONE")) {
                throw new AssertionError("Invalid fixture for " + MODES[i]);
            }
        }
    }

    /** An exchange can fill the return hold before any newly delivered cell discharges. */
    static UUID verifyExchange(ServerLevel level, Station station, Manifests data,
                               ItemStack charged, ItemStack spent) {
        BlockPos from = station.getTargetPos(), to = station.getBlockPos();
        var flight = new TransitRecord(UUID.randomUUID(), VehicleKind.STANDARD_DRONE,
                new BlockPos3i(from.getX(), from.getY(), from.getZ()),
                new BlockPos3i(to.getX(), to.getY(), to.getZ()), 0, 0, true, false,
                List.of(new Vec3d(to.getX(), to.getY(), to.getZ())), 1, false, 0, 0);
        flight.setPickup(ReturnLoad.WAIT_EMPTY);
        int slots = flight.vehicleKind().cargoSlots();
        for (int i = 0; i < station.bankSize(); i++) {
            station.setItem(station.bankSize() + i, (i < slots ? spent : charged).copy());
        }
        if (!ReturnFreight.exchange(level, flight, data, Collections.nCopies(slots, charged))
                || data.freight(flight.id()).size() != slots
                || !ReturnFreight.ready(level, flight, data, 3200)) {
            throw new AssertionError("Full return hold blocked after exchanging spent cells");
        }
        data.freight(flight.id(), Collections.nCopies(slots - 1, spent));
        if (ReturnFreight.ready(level, flight, data, 3200)) {
            throw new AssertionError("Partial return hold left before discharge");
        }
        station.setItem(station.bankSize(), spent.copy());
        if (!ReturnFreight.ready(level, flight, data, 3200)) {
            throw new AssertionError("Spent cells in the hold and bank must count together");
        }
        return flight.id();
    }

    static boolean verify(ServerLevel level, BlockPos reference) {
        BlockPos start = at(reference, 0).north(7);
        Station supplier = (Station) level.getBlockEntity(start);
        Station customer = (Station) level.getBlockEntity(start.east(3));
        if (customer.getItem(27).getCount() != 32 || supplier.getItem(12).getCount() != 24
                || supplier.getStoredFe() != 6400 || !supplier.automation().pendingStock().isEmpty()) {
            throw new AssertionError("Split restock left " + supplier.getItem(12) + " and delivered "
                    + customer.getItem(27) + " with " + supplier.getStoredFe() + " FE remaining");
        }
        Station destination = (Station) level.getBlockEntity(at(reference, -1));
        for (int i = 0; i < MODES.length; i++) {
            Station sender = (Station) level.getBlockEntity(at(reference, i));
            int received = 0;
            for (int slot = 27; slot < 54; slot++) {
                ItemStack s = destination.getItem(slot);
                if (s.is(GOODS[i])) received += s.getCount();
            }
            if (received != EXPECTED[i] || sender.getStoredFe() != 3200
                    || sender.getItem(0).getCount() != (i == 1 ? 5 : 0)) {
                throw new AssertionError("Schedule " + i + " " + MODES[i] + " received=" + received
                        + " FE=" + sender.getStoredFe() + " status=" + sender.getStatusKey());
            }
        }
        return true;
    }
}
