package com.cielcompanion.service;

/**
 * Formats the warm-return elapsed duration as English words.
 *
 * The Japanese voice consumes English source for its phonetic path. Keeping
 * digits here makes some providers read the number with Japanese digit names,
 * so this deliberately emits only ASCII English words while preserving the
 * exact number of seconds.
 */
final class WarmReturnDuration {
    private static final String[] ONES = {
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
            "seventeen", "eighteen", "nineteen"
    };
    private static final String[] TENS = {
            "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
    };
    private static final String[] SCALES = {
            "", "thousand", "million", "billion", "trillion", "quadrillion", "quintillion"
    };

    private WarmReturnDuration() { }

    static String formatEnglishDuration(long seconds) {
        if (seconds < 0) throw new IllegalArgumentException("seconds must be non-negative");
        return numberToWords(seconds) + (seconds == 1 ? " second" : " seconds");
    }

    static String numberToWords(long value) {
        if (value < 0) throw new IllegalArgumentException("value must be non-negative");
        if (value < 20) return ONES[(int) value];
        if (value < 100) {
            return TENS[(int) (value / 10)] + (value % 10 == 0 ? "" : "-" + ONES[(int) (value % 10)]);
        }
        if (value < 1_000) {
            return ONES[(int) (value / 100)] + " hundred"
                    + (value % 100 == 0 ? "" : " " + numberToWords(value % 100));
        }
        long scale = 1_000;
        int scaleIndex = 1;
        while (value / scale >= 1_000 && scaleIndex < SCALES.length - 1) {
            scale *= 1_000;
            scaleIndex++;
        }
        long high = value / scale;
        long remainder = value % scale;
        return numberToWords(high) + " " + SCALES[scaleIndex]
                + (remainder == 0 ? "" : " " + numberToWords(remainder));
    }
}
