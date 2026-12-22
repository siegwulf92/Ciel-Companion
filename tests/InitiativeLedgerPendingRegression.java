package com.cielcompanion.service;

import java.util.UUID;

/** Synthetic durable-ledger transition test; uses only this isolated worktree. */
public final class InitiativeLedgerPendingRegression {
    public static void main(String[] args) {
        String key = "shuna-maintenance-regression-" + UUID.randomUUID();
        InitiativeLedgerService.initialize();
        String id = InitiativeLedgerService.claim(key, "tts-cache", "synthetic");
        require(id != null, "initial claim failed");
        InitiativeLedgerService.pending(id, "generated=2; pending=3", System.currentTimeMillis() + 86_400_000L);
        require(InitiativeLedgerService.claim(key, "tts-cache", "duplicate") == null, "future pending was duplicated");
        require(InitiativeLedgerService.nextAttemptAt(key) > System.currentTimeMillis(), "future retry time was not durable");
        require("pending".equals(InitiativeLedgerService.statusForKey(key)), "pending status was not durable");
        InitiativeLedgerService.pending(id, "generated=2; pending=3", 0L);
        String resumed = InitiativeLedgerService.claim(key, "tts-cache", "resume");
        require(id.equals(resumed), "pending work did not resume under the same receipt");
        InitiativeLedgerService.complete(id, "generated=3; pending=0");
        require(InitiativeLedgerService.claim(key, "tts-cache", "after-complete") == null, "completed work was reclaimed");
        require(InitiativeLedgerService.nextAttemptAt(key) == 0L, "completed work retained a retry time");
        require("completed".equals(InitiativeLedgerService.statusForKey(key)), "completed status was not durable");
        System.out.println("InitiativeLedgerPendingRegression: PASS");
    }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
