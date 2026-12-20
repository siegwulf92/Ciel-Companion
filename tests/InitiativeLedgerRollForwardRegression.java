package com.cielcompanion.service;

import java.time.LocalDate;
import com.google.gson.JsonObject;

/** Run as two JVMs against the same -Dciel.root: seed, then resume. */
public final class InitiativeLedgerRollForwardRegression {
    private static final String PREFIX = "shuna-roll-forward-regression";
    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("seed or resume");
        InitiativeLedgerService.initialize();
        if ("seed".equals(args[0])) {
            String key = PREFIX + ":" + LocalDate.now();
            String id = InitiativeLedgerService.claim(key, "tts-cache", "seed");
            require(id != null, "seed claim failed");
            InitiativeLedgerService.pending(id, "generated=2; pending=3", System.currentTimeMillis() + 86_400_000L);
            System.out.println("seed=" + id);
        } else if ("resume".equals(args[0])) {
            String key = PREFIX + ":" + LocalDate.now().plusDays(1);
            String id = InitiativeLedgerService.rollForwardPending(PREFIX, key);
            require(id != null, "pending receipt did not roll forward");
            require(InitiativeLedgerService.claim(key, "tts-cache", "duplicate") == null,
                    "rolled receipt was duplicated");
            InitiativeLedgerService.complete(id, "generated=5; pending=0");
            require(InitiativeLedgerService.claim(key, "tts-cache", "after-complete") == null,
                    "completed rolled receipt was reclaimed");
            String stalePrefix = PREFIX + "-stale";
            String staleOld = stalePrefix + ":" + LocalDate.now();
            String staleNew = stalePrefix + ":" + LocalDate.now().plusDays(1);
            String staleId = InitiativeLedgerService.claim(staleOld, "tts-cache", "stale");
            require(staleId != null, "stale seed claim failed");
            InitiativeLedgerService.pending(staleId, "pending", 0L);
            String currentId = InitiativeLedgerService.claim(staleNew, "tts-cache", "current");
            require(currentId != null, "current claim failed");
            InitiativeLedgerService.complete(currentId, "complete");
            require(InitiativeLedgerService.rollForwardPending(stalePrefix, staleNew) == null,
                    "stale row unexpectedly replaced completed current row");
            boolean superseded = false;
            for (var row : InitiativeLedgerService.snapshot().getAsJsonArray("records")) {
                JsonObject object = row.getAsJsonObject();
                if (staleId.equals(object.get("id").getAsString())) {
                    superseded = "superseded".equals(object.get("status").getAsString())
                            && currentId.equals(object.get("superseded_by").getAsString());
                }
            }
            require(superseded, "stale pending row was not superseded");
            System.out.println("InitiativeLedgerRollForwardRegression: PASS");
        } else throw new IllegalArgumentException("seed or resume");
    }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
