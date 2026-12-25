package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;
import java.util.List;

/** Local-only delivery for personal occasions; it never routes private text to hosted TTS. */
final class PersonalCalendarLocalSpeech {
    private PersonalCalendarLocalSpeech() { }

    /**
     * Personal command responses may contain owner-supplied labels and dates.
     * Keep that path local-only: unlike ordinary dialogue it must never fall
     * through to Breeze, Azure, or another hosted provider when Qwen is absent.
     */
    static boolean deliverCommand(String text, String key) {
        if (text == null || text.isBlank() || !KoboldLocalTtsService.isConfigured()) return false;
        String localText = SpeechService.prepareQwenLocalText(text, key, "ja-JP");
        return !localText.isBlank() && KoboldLocalTtsService.speak(localText);
    }

    static boolean deliver(PersonalCalendarService.Due due) {
        String text = dynamicText(due);
        if (KoboldLocalTtsService.isConfigured()) {
            String localText = SpeechService.prepareQwenLocalText(text, "personal_calendar.dynamic", "ja-JP");
            if (!localText.isBlank() && KoboldLocalTtsService.speak(localText)) {
                System.out.println("[Personal Calendar] local dynamic delivery completed");
                return true;
            }
        }
        // Generic approved Shuna fallback contains no personal label/date. It is
        // selected only from an already validated local fixed-line cache.
        DialogueLine line = ShunaFixedLineCatalog.personalLine(due.entry().kind(), due.stage());
        if (line != null) {
            String key = com.cielcompanion.util.SpeechText.cacheKey(line.key(), line.text(), "ja-JP");
            if (FixedLineSpeechCache.tryPlay(line.text(), key, "ja-JP") == FixedLineSpeechCache.Result.HIT) {
                System.out.println("[Personal Calendar] generic local cache fallback completed");
                return true;
            }
        }
        System.out.println("[Personal Calendar] deferred reason=local-renderer-and-generic-cache-unavailable");
        return false;
    }

    static String dynamicText(PersonalCalendarService.Due due) {
        String relation = switch (due.stage()) {
            case CURRENT -> "today";
            case FOLLOW_UP -> "yesterday";
            case ADVANCE -> due.daysUntil() == 1 ? "tomorrow" : "in " + numberWord(due.daysUntil()) + " days";
        };
        int variant = Math.floorMod(due.entry().identity().hashCode() + due.year(), 3);
        return switch (variant) {
            case 0 -> "A small personal note: " + due.entry().label() + "'s " + due.entry().kind() + " is " + relation + ". I hope the day feels warm and kind.";
            case 1 -> "Just a gentle reminder: " + due.entry().label() + "'s " + due.entry().kind() + " is " + relation + ". Make room for a little kindness.";
            default -> "I noticed a personal occasion for " + due.entry().label() + " " + relation + ". A thoughtful moment may be lovely.";
        };
    }

    private static String numberWord(int number) {
        return switch (number) {
            case 2 -> "two"; case 3 -> "three"; case 4 -> "four"; case 5 -> "five";
            case 6 -> "six"; case 7 -> "seven"; case 8 -> "eight"; case 9 -> "nine";
            case 10 -> "ten"; case 11 -> "eleven"; case 12 -> "twelve"; case 13 -> "thirteen";
            case 14 -> "fourteen"; case 15 -> "fifteen"; case 16 -> "sixteen"; case 17 -> "seventeen";
            case 18 -> "eighteen"; case 19 -> "nineteen"; case 20 -> "twenty"; case 21 -> "twenty-one";
            case 22 -> "twenty-two"; case 23 -> "twenty-three"; case 24 -> "twenty-four"; case 25 -> "twenty-five";
            case 26 -> "twenty-six"; case 27 -> "twenty-seven"; case 28 -> "twenty-eight"; case 29 -> "twenty-nine";
            case 30 -> "thirty"; default -> Integer.toString(number);
        };
    }

}
