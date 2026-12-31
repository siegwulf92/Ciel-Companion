package com.cielcompanion.service;

/** Small state holder for result-bearing automatic astronomy line delivery. */
public final class AutomaticAstronomyDeliveryState {
    private final int lineCount;
    private int nextIndex;

    public AutomaticAstronomyDeliveryState(int lineCount) {
        if (lineCount < 0) throw new IllegalArgumentException("lineCount must not be negative");
        this.lineCount = lineCount;
    }

    public synchronized int nextIndex() {
        return nextIndex;
    }

    /** Advances only after one line reports an actual successful delivery. */
    public synchronized boolean recordDelivered() {
        if (nextIndex < lineCount) nextIndex++;
        return nextIndex >= lineCount;
    }

    /** Returns completion only for a true speech result; false leaves progress unchanged. */
    public synchronized boolean recordResult(boolean delivered) {
        return delivered && recordDelivered();
    }

    public synchronized boolean complete() {
        return nextIndex >= lineCount;
    }

    public static boolean safeToContinue(boolean currentReport,
                                         boolean sessionLocked,
                                         boolean gaming,
                                         boolean media,
                                         boolean streaming,
                                         boolean hardMuted,
                                         boolean speechPending) {
        return currentReport && !sessionLocked && !gaming && !media
                && !streaming && !hardMuted && !speechPending;
    }
}
