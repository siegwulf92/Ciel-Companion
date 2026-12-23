package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.service.ShunaFixedLinePrewarmer.MaintenanceBatchResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class FixedLineSpeechMaintenanceRegression {
    public static void main(String[] args) throws Exception {
        FixedLineSpeechMaintenance.Readiness ready = new FixedLineSpeechMaintenance.Readiness(true, true, false, false, false, false, true);
        require(FixedLineSpeechMaintenance.blockedReason(ready) == null, "ready state blocked");
        require("power-unknown".equals(FixedLineSpeechMaintenance.blockedReason(new FixedLineSpeechMaintenance.Readiness(true, false, false, false, false, false, true))), "unknown power accepted");
        require("media-active".equals(FixedLineSpeechMaintenance.blockedReason(new FixedLineSpeechMaintenance.Readiness(true, true, false, true, false, false, true))), "media not deferred");
        require("gaming-active".equals(FixedLineSpeechMaintenance.blockedReason(new FixedLineSpeechMaintenance.Readiness(true, true, false, false, true, false, true))), "gaming not deferred");
        var lines = List.of(new DialogueLine("line-a", "テスト エー。"), new DialogueLine("line-b", "テスト ビー。"), new DialogueLine("line-c", "テスト シー。"));
        var noOp = FixedLineSpeechMaintenance.planForTests(lines, Set.of("line-a", "line-b", "line-c"), 2, (line, path) -> { throw new AssertionError("cache miss generated"); });
        require(noOp.generated() == 0 && noOp.missing() == 0, "valid cache was not a no-op");
        var bounded = FixedLineSpeechMaintenance.planForTests(lines, Set.of("line-a"), 2, (line, path) -> {
            try { Files.writeString(path, "synthetic"); return true; }
            catch (Exception failure) { return false; }
        });
        require(bounded.generated() == 2 && bounded.missing() == 2 && bounded.deferred() == 0, "bounded batch failed");
        var remaining = new HashSet<String>();
        var first = FixedLineSpeechMaintenance.planForTests(lines, Set.of(), 2, (line, path) -> {
            remaining.add(line.key());
            return true;
        });
        require(first.generated() == 2 && first.deferred() == 1, "first same-day batch did not remain bounded");
        var second = FixedLineSpeechMaintenance.planForTests(lines, remaining, 2, (line, path) -> {
            remaining.add(line.key());
            return true;
        });
        require(second.generated() == 1 && second.missing() == 1 && second.deferred() == 0,
                "second same-day batch did not resume only remaining work");
        require(remaining.size() == 3, "same-day batches duplicated or lost a line");
        require("pending".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(2, 5, 3, "pending"))), "partial batch became terminal");
        require("completed".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(2, 2, 0, "noop"))), "complete batch not terminal");
        require("failed".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(0, 0, 0, "invalid-limit"))), "invalid batch became terminal");
        long now = System.currentTimeMillis();
        long retry = FixedLineSpeechMaintenance.nextCheckAfter(java.time.LocalDate.now(), now,
                "pending", 3);
        require(retry >= now + 15 * 60 * 1000L, "partial batch did not receive bounded retry delay");
        long tomorrow = FixedLineSpeechMaintenance.nextCheckAfter(java.time.LocalDate.now(), now,
                "completed", 0);
        require(tomorrow > now && tomorrow <= now + 25 * 60 * 60 * 1000L,
                "completed batch did not roll to next local day");
        long failedRetry = FixedLineSpeechMaintenance.nextCheckAfter(java.time.LocalDate.now(), now,
                "failed", 0);
        require(failedRetry >= now + 15 * 60 * 1000L, "failed batch retried too quickly");
        require(FixedLineSpeechMaintenance.blockedRetryDelay("power-unknown") <= 60 * 1000L,
                "unknown power retry exceeded one minute");
        require(FixedLineSpeechMaintenance.blockedRetryDelay("media-active") >= 15 * 60 * 1000L,
                "media guard retry was shortened");
        String maintenanceSource = Files.readString(Path.of(
                "src/main/java/com/cielcompanion/service/FixedLineSpeechMaintenance.java"));
        require(maintenanceSource.contains("KoboldLocalTtsService.generateWavForPrewarm(text)"),
                "enabled maintenance owner still uses the interactive renderer deadline");
        require(!maintenanceSource.contains("KoboldLocalTtsService.generateWav(text)"),
                "enabled maintenance owner retained a short renderer path");
        System.out.println("FixedLineSpeechMaintenanceRegression: PASS");
    }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
