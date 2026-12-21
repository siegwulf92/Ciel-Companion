package com.cielcompanion.service;

/** Deterministic pronunciation-input regression for warm-return durations. */
public final class WarmReturnDurationRegression {
    private static void expect(String actual, String expected) {
        if (!expected.equals(actual)) {
            throw new AssertionError("expected='" + expected + "' actual='" + actual + "'");
        }
        if (actual.matches(".*[0-9].*")) {
            throw new AssertionError("duration still contains digits: " + actual);
        }
    }

    public static void main(String[] args) {
        expect(WarmReturnDuration.formatEnglishDuration(60), "sixty seconds");
        expect(WarmReturnDuration.formatEnglishDuration(61), "sixty-one seconds");
        expect(WarmReturnDuration.formatEnglishDuration(120), "one hundred twenty seconds");
        expect(WarmReturnDuration.formatEnglishDuration(3_661),
                "three thousand six hundred sixty-one seconds");
        expect(WarmReturnDuration.formatEnglishDuration(1), "one second");
        String maximum = WarmReturnDuration.formatEnglishDuration(Long.MAX_VALUE);
        if (!maximum.startsWith("nine quintillion") || maximum.matches(".*[0-9].*")) {
            throw new AssertionError("maximum long must remain digit-free English: " + maximum);
        }
        boolean rejected = false;
        try {
            WarmReturnDuration.formatEnglishDuration(-1);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        if (!rejected) throw new AssertionError("negative durations must be rejected");
        System.out.println("WarmReturnDurationRegression: PASS");
    }
}
