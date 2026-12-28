package com.transitera.trera.qa;

import com.machinera.mhera.access.MachineAccess.Channel;
import com.machinera.mhera.access.MachineAccess.Mode;
import com.machinera.mhera.access.MachineAccess;
import com.machinera.mhera.content.PowerGrid;
import com.machinera.mhera.power.EuItems;
import com.machinera.mhera.power.FeItems;
import com.transitera.trera.TreraRegistries;
import com.transitera.trera.blockentity.CargoStationBlockEntity;
import com.transitera.trera.blockentity.EnergyStationBlockEntity;
import com.transitera.trera.core.DispatchFailure;
import com.transitera.trera.core.StationType;
import com.transitera.trera.menu.CargoStationMenu;
import com.transitera.trera.world.LogisticsLevelManager;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.common.util.FakePlayer;

/** Exercises the native menu, network, redstone and real drone flights on the dedicated server. */
final class EnergyStationChecks {
    private static final BlockPos ORIGIN = new BlockPos(70, 64, 4);
    private static final BlockPos TARGET = new BlockPos(78, 64, 4);
    private static final BlockPos PERSIST = new BlockPos(14, 64, -42);

    static EnergyStationBlockEntity place(ServerLevel level, BlockPos pos) {
        level.setBlockAndUpdate(pos, TreraRegistries.ENERGY_STATION_BLOCK.get().defaultBlockState());
        return (EnergyStationBlockEntity) level.getBlockEntity(pos);
    }

    private static ItemStack battery(long charge) {
        ItemStack stack = new ItemStack(QaChecks.item("mhera:re_battery"));
        EuItems.restoreEnergy(stack, charge);
        return stack;
    }

    private static final BlockPos SUPPLIER = new BlockPos(2, 64, 6);
    private static final BlockPos RECEIVER = SUPPLIER.east(2);

    static void wire(ServerLevel level, FakePlayer player) {
        var supply = place(level, SUPPLIER);
        var receiver = place(level, RECEIVER);
        MachineAccess.set(supply, Channel.ENERGY, 2, Mode.OUTPUT.ordinal());
        MachineAccess.set(receiver, Channel.ENERGY, 3, Mode.INPUT.ordinal());
        supply.setItem(supply.layout().upgrades, ioUpgrades(4));
        receiver.setItem(receiver.layout().upgrades, ioUpgrades(4));
        supply.setItem(59, highRateBattery(160_000_000));
        receiver.setItem(29, highRateBattery(0));
        QaChecks.survivalPlace(level, player, "mhera:uhv_cable", SUPPLIER.east());
    }

    static long cableCharge(ServerLevel level) {
        return FeItems.stored(((EnergyStationBlockEntity) level.getBlockEntity(RECEIVER)).getItem(29));
    }

    static void verifyCable(ServerLevel level, QaChecks checks, long previousCharge) {
        var supply = (EnergyStationBlockEntity) level.getBlockEntity(SUPPLIER);
        var receiver = (EnergyStationBlockEntity) level.getBlockEntity(RECEIVER);
        long charged = FeItems.stored(receiver.getItem(29));
        long total = charged + receiver.getStoredFe() + supply.getStoredFe() + FeItems.stored(supply.getItem(59));
        long rate = charged - previousCharge;
        checks.check("energy.cable_flow", rate == PowerGrid.cableRating("uhv_cable") && total == 160_000_000,
                "rate=" + rate + ", charged=" + charged + ", total=" + total);
    }

    private static ItemStack highRateBattery(long charge) {
        String id = QaChecks.hasItem("mhera:ternary_lithium_battery")
                ? "mhera:ternary_lithium_battery" : "mhera:charging_lapotron_crystal";
        ItemStack stack = new ItemStack(QaChecks.item(id));
        EuItems.restoreEnergy(stack, charge);
        return stack;
    }

    private static ItemStack ioUpgrades(int count) {
        return count == 0 ? ItemStack.EMPTY : new ItemStack(QaChecks.item("mhera:transformer_upgrade"), count);
    }

    private static void verifyIo(ServerLevel level, EnergyStationBlockEntity station, QaChecks checks) {
        long limit = PowerGrid.cableRating("uhv_cable");
        int slot = station.layout().upgrades;
        for (int count = 0; count <= 5; count++) {
            station.setItem(slot, ioUpgrades(Math.min(3, count)));
            station.setItem(slot + 1, ioUpgrades(Math.max(0, count - 3)));
            int tier = Math.min(4, count);
            long rate = 512L << (2 * tier);
            boolean portOk = station.maxReceive() == rate && station.maxExtract() == rate;
            var sync = station.buildSyncPayload(level);
            checks.check("energy.io.tier." + count, portOk && station.feCapacity() == limit
                    && sync.ioUpgrades() == tier && sync.inputFePerTick() == rate,
                    "cap=" + station.feCapacity() + ", rate=" + station.maxReceive() + ", sync=" + sync.inputFePerTick());
        }
        station.setItem(30, highRateBattery(limit * 2));
        station.setItem(0, highRateBattery(0));
        station.serverTick(level);
        long charged = FeItems.stored(station.getItem(0));
        long remaining = FeItems.stored(station.getItem(30));
        checks.check("energy.io.banks", charged == limit && remaining == limit && station.getStoredFe() == 0
                && QaPlatform.blockFeReceive(level, TARGET, Direction.UP, 1, true) == 0, "charged=" + charged + ", remaining=" + remaining);
        station.clearContent();
        checks.check("energy.io.removed", station.maxReceive() == 512 && station.maxExtract() == 512,
                "rate=" + station.maxReceive());
    }

    static void setup(ServerLevel level, FakePlayer player, QaChecks checks) {
        var station = place(level, ORIGIN);
        verifyIo(level, place(level, TARGET), checks);
        var menu = new CargoStationMenu(71, player.getInventory(), station);
        var remote = new CargoStationMenu(72, player.getInventory(), station, ORIGIN.north(), "test");
        checks.check("energy.menu", menu.slots.size() == 108 && station.getContainerSize() == 72
                && menu.showsAccessPanel() && !remote.showsAccessPanel()
                && !remote.getSlot(59).mayPlace(battery(1)) && !remote.getSlot(59).mayPickup(player));
        var wrench = new ItemStack(QaChecks.item("mhera:electric_wrench"));
        for (int slot = 0; slot < 60; slot++) {
            checks.check("energy.socket." + slot, menu.getSlot(slot).mayPlace(battery(0))
                    && menu.getSlot(slot).getMaxStackSize() == 1 && !menu.getSlot(slot).mayPlace(wrench)
                    && !station.canPlaceItem(slot, new ItemStack(Items.DIRT)));
        }
        for (String id : List.of("re_battery", "advanced_re_battery", "energy_crystal", "lapotron_crystal",
                "lead_acid_battery", "lithium_iron_phosphate_battery", "ternary_lithium_battery")) {
            if (!QaChecks.hasItem("mhera:" + id)) continue;
            ItemStack cell = new ItemStack(QaChecks.item("mhera:" + id));
            checks.check("energy.battery." + id, station.canPlaceItem(29, cell) && station.canPlaceItem(59, cell)
                    && FeItems.charge(cell, 100) == 100 && FeItems.discharge(cell, 100) == 100);
        }
        player.getInventory().setItem(9, new ItemStack(QaChecks.item("mhera:re_battery"), 32));
        menu.quickMoveStack(player, 72);
        checks.check("energy.shift_split", station.getItem(29).getCount() == 1 && station.getItem(30).isEmpty()
                && player.getInventory().getItem(9).getCount() == 2);
        player.getInventory().clearContent();
        station.clearContent();
        var stack = new ItemStack(QaChecks.item("mhera:re_battery"), 5);
        checks.check("energy.sided_stack", QaPlatform.insertBatteries(level, ORIGIN, 0, stack, true) == 1
                && station.getItem(0).isEmpty()
                && QaPlatform.insertBatteries(level, ORIGIN, 0, stack, false) == 1
                && QaPlatform.insertBatteries(level, ORIGIN, 0, stack, false) == 0
                && QaPlatform.insertBatteries(level, ORIGIN, 30, stack, false) == 0
                && QaPlatform.insertBatteries(level, ORIGIN, 1, wrench, false) == 0
                && station.getItem(0).getCount() == 1 && station.getItem(30).isEmpty());
        station.clearContent();
        var invalid = new ItemStack(Items.STONE);
        var overflow = station.receiveIncomingCargo(level, List.of(invalid,
                new ItemStack(QaChecks.item("mhera:re_battery"), 32)));
        checks.check("energy.unload_overflow", overflow.size() == 2 && overflow.get(0).is(Items.STONE)
                && overflow.get(1).getCount() == 2 && station.getItem(59).getCount() == 1);
        station.swapCargoZones();
        checks.check("energy.swap", station.getItem(29).getCount() == 1 && station.getItem(59).isEmpty());
        station.clearContent();
        checks.check("energy.side_masks", MachineAccess.set(station, Channel.ENERGY, 0, Mode.INPUT.ordinal())
                && MachineAccess.set(station, Channel.ENERGY, 1, Mode.OUTPUT.ordinal())
                && MachineAccess.set(station, Channel.ENERGY, 4, Mode.BLOCKED.ordinal())
                && MachineAccess.set(station, Channel.ITEM, 0, Mode.BLOCKED.ordinal())
                && !station.canPlaceItemThroughFace(0, battery(0), Direction.UP)
                && station.canPlaceItemThroughFace(0, battery(0), Direction.EAST)
                && !station.canPlaceItemThroughFace(0, wrench, Direction.EAST)
                && !station.canPlaceItemThroughFace(30, battery(0), Direction.EAST));
        checks.check("energy.fe", !QaPlatform.hasBlockFeCapability(level, ORIGIN, Direction.NORTH)
                && QaPlatform.blockFeReceive(level, ORIGIN, Direction.DOWN, 1000, false) == 0
                && QaPlatform.blockFeReceive(level, ORIGIN, Direction.UP, 1000, true) == 512
                && station.getStoredFe() == 0
                && QaPlatform.blockFeReceive(level, ORIGIN, Direction.UP, 1000, false) == 512
                && QaPlatform.blockFeReceive(level, ORIGIN, Direction.WEST, 1, false) == 0
                && QaPlatform.blockFeExtract(level, ORIGIN, Direction.UP, 1000, false) == 0
                && QaPlatform.blockFeExtract(level, ORIGIN, Direction.DOWN, 412, true) == 412
                && station.getStoredFe() == 512
                && QaPlatform.blockFeExtract(level, ORIGIN, Direction.DOWN, 412, false) == 412);
        station.setItem(29, battery(0));
        station.setItem(59, battery(500));
    }

    static void launch(ServerLevel level, QaChecks checks) {
        var station = (EnergyStationBlockEntity) level.getBlockEntity(ORIGIN);
        long charged = FeItems.stored(station.getItem(29));
        long left = FeItems.stored(station.getItem(59));
        checks.check("energy.both_banks", charged > 0 && left < 500
                && charged + left + station.getStoredFe() == 600, charged + "/" + left + "/" + station.getStoredFe());
        station.clearContent();
        FeFixture.set(station, 20000);
        station.setTargetPos(TARGET);
        station.setItem(60, new ItemStack(TreraRegistries.RF_CHIP_1_ITEM.get()));
        station.setItem(61, new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        station.setItem(0, battery(250));
        level.setBlockAndUpdate(ORIGIN.north(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        checks.check("energy.no_full_no_fare", station.getStoredFe() == 20000 && station.countReadyDrones() == 1
                && station.getStatusKey().equals(DispatchFailure.NO_BATTERY_CARGO.translationKey()), station.getStatusKey());
        level.setBlockAndUpdate(ORIGIN.north(), Blocks.AIR.defaultBlockState());
        station.setItem(29, battery(40000));
        station.setItem(66, new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        level.setBlockAndUpdate(ORIGIN.north(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        checks.check("energy.redstone_only_full", station.getItem(29).isEmpty() && FeItems.stored(station.getItem(0)) == 250
                && station.countReadyDrones() == 1 && station.getStoredFe() == 16800, station.getStatusKey());
        level.setBlockAndUpdate(ORIGIN.north(), Blocks.AIR.defaultBlockState());
        station.setItem(1, battery(0));
        checks.check("energy.manual_partial_and_empty", station.handleManualDispatchWithResult(level)
                && station.getItem(0).isEmpty() && station.getItem(1).isEmpty()
                && station.getStoredFe() == 13600, station.getStatusKey());
    }

    static void verifyDelivery(ServerLevel level, QaChecks checks) {
        var station = (EnergyStationBlockEntity) level.getBlockEntity(TARGET);
        long total = station.getStoredFe();
        int cells = 0;
        for (int i = 30; i < 60; i++) {
            if (!station.getItem(i).isEmpty()) cells++;
            total += FeItems.stored(station.getItem(i));
        }
        checks.check("energy.drone_delivery", cells == 3 && total == 40250 && station.getStoredFe() > 0
                && station.countReadyDrones() == 2, "cells=" + cells + ", FE=" + total + ", docked=" + station.countReadyDrones());
    }

    private static final BlockPos SUPPLY_TEST = PERSIST.south(2);
    private static final BlockPos DEMAND_TEST = PERSIST.south(5);
    private static final String RULE = "1,RESTOCK,12,5,60,1,10,25,EMPTY";

    private static final BlockPos GOODS_A = PERSIST.west(4);
    private static final BlockPos GOODS_B = PERSIST.west(8);

    static boolean scheduledInFlight(ServerLevel level) {
        var flights = LogisticsLevelManager.getData(level).engine();
        return flights.activeTransits().stream().anyMatch(t -> {
            var pos = t.originPos();
            var origin = new BlockPos(pos.x(), pos.y(), pos.z());
            return origin.equals(SUPPLY_TEST) || origin.equals(GOODS_A)
                    || ScheduleChecks.isTestRoute(PERSIST, origin);
        });
    }

    private static CargoStationBlockEntity goods(ServerLevel level, BlockPos pos) {
        level.setBlockAndUpdate(pos, QaChecks.block("trera:cargo_station").defaultBlockState());
        return (CargoStationBlockEntity) level.getBlockEntity(pos);
    }

    static void write(ServerLevel level) {
        ScheduleChecks.prepare(level, PERSIST, pos -> goods(level, pos),
                new ItemStack(TreraRegistries.RF_CHIP_1_ITEM.get()),
                new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        var goods = goods(level, GOODS_A);
        var receiver = goods(level, GOODS_B);
        FeFixture.set(goods, 12800);
        goods.setTargetPos(GOODS_B);
        goods.setAutoReturn(false);
        receiver.setItem(27, new ItemStack(Items.IRON_INGOT, 4));
        receiver.setItem(28, new ItemStack(Items.GOLD_INGOT, 15));
        goods.setItem(0, new ItemStack(Items.GOLD_INGOT, 19));
        goods.setItem(1, new ItemStack(Items.IRON_INGOT, 60));
        goods.setItem(54, new ItemStack(TreraRegistries.RF_CHIP_1_ITEM.get()));
        goods.setItem(55, new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        goods.setItem(56, goods.getItem(55).copy());
        goods.automation().configure("1,RESTOCK,16,3,20,1,10,32,NONE");
        var supply = place(level, SUPPLY_TEST);
        var demand = place(level, DEMAND_TEST);
        FeFixture.set(supply, 3200);
        supply.setTargetPos(DEMAND_TEST);
        demand.setTargetPos(SUPPLY_TEST);
        var landing = LogisticsLevelManager.getData(level);
        landing.removeCargo(ScheduleChecks.verifyExchange(level, demand, landing, battery(40000), battery(0)));
        supply.setAutoReturn(true);
        supply.setItem(0, battery(40000));
        supply.setItem(1, battery(40000));
        // The first inbound cell must exchange with a spent cell, even with no empty socket.
        for (int i = 30; i < 60; i++) demand.setItem(i, battery(0));
        supply.setItem(60, new ItemStack(TreraRegistries.RF_CHIP_1_ITEM.get()));
        supply.setItem(61, new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        supply.automation().configure(RULE);
        var station = place(level, PERSIST);
        FeFixture.set(station, 1234);
        station.setItem(29, battery(40000));
        station.setItem(59, battery(0));
        station.setItem(66, new ItemStack(TreraRegistries.TRANSPORT_DRONE_ITEM.get()));
        MachineAccess.set(station, Channel.ENERGY, 2, Mode.OUTPUT.ordinal());
    }

    static void read(ServerLevel level, QaChecks checks) {
        checks.check("schedule.cold_batches", ScheduleChecks.verify(level, PERSIST),
                "item counts, full load, idle, timeout and immediate departure");
        var goods = (CargoStationBlockEntity) level.getBlockEntity(GOODS_A);
        var receiver = (CargoStationBlockEntity) level.getBlockEntity(GOODS_B);
        checks.check("schedule.per_item_stock_and_inbound",
                goods.getStoredFe() == 9600 && goods.getItem(0).getCount() == 19
                        && goods.getItem(1).getCount() == 32 && !goods.getItem(56).isEmpty()
                        && receiver.getItem(27).getCount() == 32 && receiver.getItem(28).getCount() == 15,
                "FE=" + goods.getStoredFe() + ", cargo=" + receiver.getItem(27) + ", " + goods.getStatusKey());
        var supply = (EnergyStationBlockEntity) level.getBlockEntity(SUPPLY_TEST);
        var demand = (EnergyStationBlockEntity) level.getBlockEntity(DEMAND_TEST);
        int recovered = 0;
        for (int i = 0; i < 30; i++) {
            if (!supply.getItem(i).isEmpty() && FeItems.stored(supply.getItem(i)) == 0) recovered++;
        }
        long delivered = demand.getStoredFe();
        for (int slot = 30; slot < 60; slot++) delivered += FeItems.stored(demand.getItem(slot));
        checks.check("schedule.power_and_empty_return",
                supply.automation().rules().encode().equals(RULE) && supply.getStoredFe() == 0
                        && !supply.getItem(0).isEmpty() && FeItems.stored(supply.getItem(0)) == 0
                        && FeItems.stored(supply.getItem(1)) == 40000 && delivered == 36800
                        && recovered == 12 && !supply.getItem(61).isEmpty(),
                "supplied=" + delivered + ", recovered=" + recovered + ", charge=" + supply.getItem(0) + ", bay=" + supply.getItem(61) + ", status=" + supply.getStatusKey() + "/" + demand.getStatusKey());
        var station = (EnergyStationBlockEntity) level.getBlockEntity(PERSIST);
        checks.check("energy.cold_restart", station != null && station.getStoredFe() == 1234
                && FeItems.stored(station.getItem(29)) == 40000 && !station.getItem(59).isEmpty()
                && station.countReadyDrones() == 1 && MachineAccess.packed(station, Channel.ENERGY) == 32
                && LogisticsLevelManager.getData(level).stationRegistry().get(
                        com.transitera.trera.world.LogisticsSavedData.toPos3i(PERSIST)).orElseThrow().type()
                        == StationType.ENERGY_STATION);
    }
}
