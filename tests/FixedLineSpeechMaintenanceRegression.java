package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.service.ShunaFixedLinePrewarmer.MaintenanceBatchResult;
import java.nio.file.Files;
import java.nio.file.Path;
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
        require("pending".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(2, 5, 3, "pending"))), "partial batch became terminal");
        require("completed".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(2, 2, 0, "noop"))), "complete batch not terminal");
        require("failed".equals(FixedLineSpeechMaintenance.ledgerState(new MaintenanceBatchResult(0, 0, 0, "invalid-limit"))), "invalid batch became terminal");
        System.out.println("FixedLineSpeechMaintenanceRegression: PASS");
    }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
