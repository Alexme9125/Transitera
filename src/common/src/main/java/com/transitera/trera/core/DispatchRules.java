package com.transitera.trera.core;

import java.util.Locale;
import java.util.Optional;

/** Bounded, versioned station settings. Absent pre-scheduling data keeps the original trigger. */
public record DispatchRules(Mode mode, int batch, int quietSeconds, int maxWaitSeconds,
                            int intervalSeconds, int low, int high, ReturnLoad pickup) {
    public enum Mode {
        REDSTONE, MANUAL, ANY, COUNT, STACKS, FULL, QUIET, RESTOCK;

        public boolean scheduled() {
            return this != REDSTONE && this != MANUAL;
        }

        public boolean canTimeout() {
            return this == COUNT || this == STACKS || this == FULL || this == QUIET;
        }

        public String key(boolean energy) {
            return "gui.trera.schedule." + (energy && this == RESTOCK ? "power" : name().toLowerCase(Locale.ROOT));
        }
    }

    public enum ReturnLoad {
        NONE, CARGO, EMPTY, WAIT_EMPTY;

        /** Never reinterpret an unknown return policy as permission to take local inventory. */
        public static ReturnLoad read(String value) {
            for (ReturnLoad option : values()) if (option.name().equals(value)) return option;
            return NONE;
        }
    }

    public static DispatchRules defaults(boolean energy) {
        return new DispatchRules(Mode.REDSTONE, energy ? 12 : 64, 5, 60, 1,
                energy ? 25 : 64, energy ? 80 : 256, ReturnLoad.NONE);
    }

    public boolean valid(boolean energy) {
        int maxBatch = energy ? 30 : (mode == Mode.STACKS ? 27 : 1728);
        boolean compatible = energy ? pickup != ReturnLoad.CARGO && mode != Mode.STACKS
                : pickup == ReturnLoad.NONE || pickup == ReturnLoad.CARGO;
        return compatible && batch >= 1 && batch <= maxBatch
                && quietSeconds >= 1 && quietSeconds <= 3600
                && maxWaitSeconds >= 0 && maxWaitSeconds <= 86400
                && intervalSeconds >= 1 && intervalSeconds <= 3600
                && low >= 1 && high >= low && high <= (energy ? 100 : 1728);
    }

    /** Fits the existing bounded 64-character station action argument. */
    public String encode() {
        return "1," + mode + "," + batch + "," + quietSeconds + "," + maxWaitSeconds
                + "," + intervalSeconds + "," + low + "," + high + "," + pickup;
    }

    public static Optional<DispatchRules> decode(String text, boolean energy) {
        if (text == null || text.length() > 64) return Optional.empty();
        String[] p = text.split(",", -1);
        if (p.length != 9 || !p[0].equals("1")) return Optional.empty();
        try {
            DispatchRules rules = new DispatchRules(Mode.valueOf(p[1]), Integer.parseInt(p[2]),
                    Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5]),
                    Integer.parseInt(p[6]), Integer.parseInt(p[7]), ReturnLoad.valueOf(p[8]));
            return rules.valid(energy) ? Optional.of(rules) : Optional.empty();
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** A loaded buffer smaller than a cargo hold must still be able to trigger a full trip. */
    public boolean ready(int items, int stacks, int capacity, boolean sourceFull) {
        if (items <= 0 || capacity <= 0) return false;
        return switch (mode) {
            case ANY -> true;
            case COUNT -> items >= batch;
            case STACKS -> stacks >= batch;
            case FULL -> stacks >= capacity || sourceFull;
            default -> false;
        };
    }
}
