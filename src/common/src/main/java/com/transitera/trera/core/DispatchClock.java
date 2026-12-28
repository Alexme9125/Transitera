package com.transitera.trera.core;

/** Game-time deadlines. Failed dispatches never restart a batch or its maximum wait. */
public final class DispatchClock {
    private long first = -1;
    private long lastInput = -1;
    private long lastLaunch = -1;
    private int previous;
    private int fingerprint;

    public void observe(long now, int items, int signature) {
        if (items <= 0 || now < first) {
            first = lastInput = -1;
        } else if (first < 0) {
            first = lastInput = now;
        } else if (items > previous || (items == previous && signature != fingerprint)) {
            lastInput = now;
        }
        previous = items;
        fingerprint = signature;
    }

    public void launched(long now) {
        first = lastInput = -1;
        lastLaunch = now;
        previous = fingerprint = 0;
    }

    public int intervalLeft(long now, DispatchRules rules) {
        return left(now, lastLaunch, rules.intervalSeconds());
    }

    /** Seconds remaining, or -1 when no deadline is active. */
    public int deadline(long now, DispatchRules rules) {
        if (first < 0 || !rules.mode().canTimeout()) return -1;
        int limit = rules.maxWaitSeconds() == 0 ? -1 : left(now, first, rules.maxWaitSeconds());
        if (rules.mode() != DispatchRules.Mode.QUIET) return limit;
        int quiet = left(now, lastInput, rules.quietSeconds());
        return limit < 0 ? quiet : Math.min(quiet, limit);
    }

    private static int left(long now, long since, int seconds) {
        if (since < 0 || since > now) return 0;
        return (int) Math.max(0, seconds - (now - since) / 20);
    }

    public String save() {
        return first + "," + lastInput + "," + lastLaunch + "," + previous + "," + fingerprint;
    }

    public static DispatchClock load(String saved) {
        DispatchClock clock = new DispatchClock();
        if (saved == null || saved.length() > 100) return clock;
        String[] values = saved.split(",", -1);
        if (values.length != 5) return clock;
        try {
            clock.first = Long.parseLong(values[0]);
            clock.lastInput = Long.parseLong(values[1]);
            clock.lastLaunch = Long.parseLong(values[2]);
            clock.previous = Integer.parseInt(values[3]);
            clock.fingerprint = Integer.parseInt(values[4]);
            return clock;
        } catch (NumberFormatException invalid) {
            return new DispatchClock();
        }
    }
}
