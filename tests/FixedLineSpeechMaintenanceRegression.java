package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.service.ShunaFixedLinePrewarmer.MaintenanceBatchResult;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public final class FixedLineSpeechMaintenanceRegression {
    private static void putInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff); out.write((value >>> 8) & 0xff);
        out.write((value >>> 16) & 0xff); out.write((value >>> 24) & 0xff);
    }

    private static byte[] silentWav() {
        int samples = 120;
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + samples * 2);
        out.writeBytes(new byte[]{'R','I','F','F'}); putInt(out, 36 + samples * 2);
        out.writeBytes(new byte[]{'W','A','V','E','f','m','t',' '}); putInt(out, 16);
        out.write(1); out.write(0); out.write(1); out.write(0); putInt(out, 24000); putInt(out, 48000);
        out.write(2); out.write(0); out.write(16); out.write(0);
        out.writeBytes(new byte[]{'d','a','t','a'}); putInt(out, samples * 2);
        out.writeBytes(new byte[samples * 2]);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        FixedLineSpeechMaintenance.Readiness ready = new FixedLineSpeechMaintenance.Readiness(true, true, false, false, false, false, true);
        require(FixedLineSpeechMaintenance.blockedReason(ready, false, false) == null, "ready state blocked");
        require(FixedLineSpeechMaintenance.blockedReason(
                new FixedLineSpeechMaintenance.Readiness(true, false, false, false, false, false, true), false, false) == null,
                "unknown UPS telemetry incorrectly blocked silent prewarm");
        require(FixedLineSpeechMaintenance.blockedReason(
                new FixedLineSpeechMaintenance.Readiness(true, true, false, true, false, false, true), false, false) == null,
                "active media incorrectly blocked silent prewarm");
        require(FixedLineSpeechMaintenance.blockedReason(
                new FixedLineSpeechMaintenance.Readiness(true, true, false, false, true, true, true), false, false) .equals("speech-active"),
                "active speech did not defer maintenance");
        require("resource-pressure".equals(FixedLineSpeechMaintenance.blockedReason(ready, true, false)),
                "sustained resource pressure did not defer maintenance");
        require("inference-active".equals(FixedLineSpeechMaintenance.blockedReason(ready, false, true)),
                "active inference did not defer maintenance");
        require("ups-quiesced".equals(FixedLineSpeechMaintenance.blockedReason(ready, false, false, true)),
                "confirmed UPS quiesce did not defer maintenance");
        var lines = List.of(new DialogueLine("line-a", "テスト エー。"), new DialogueLine("line-b", "テスト ビー。"), new DialogueLine("line-c", "テスト シー。"));
        Path root = Files.createTempDirectory("ciel-maintenance-policy-").toAbsolutePath();
        System.setProperty("ciel.root", root.toString());
        System.setProperty("ciel.fixedLineCache.voiceId", "shuna-qwen-phonokana");
        System.setProperty("ciel.fixedLineCache.modelSha256", "a".repeat(64));
        System.setProperty("ciel.fixedLineCache.referenceSha256", "b".repeat(64));
        Path store = root.resolve(".local/shuna-fixed-lines");
        System.setProperty("ciel.fixedLineCacheStore", store.toString());
        AtomicInteger productionCalls = new AtomicInteger();
        var production = ShunaFixedLinePrewarmer.runOnceForTests(store, List.of(lines.get(0)), text -> {
            productionCalls.incrementAndGet(); return silentWav();
        }, () -> FixedLineSpeechMaintenance.blockedReason(
                new FixedLineSpeechMaintenance.Readiness(true, false, false, true, true, false, true), false, false) == null);
        require("generated".equals(production.state()) && productionCalls.get() == 1,
                "production prewarm entry did not proceed during media/unknown UPS");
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
        require(FixedLineSpeechMaintenance.blockedRetryDelay("resource-pressure") >= 15 * 60 * 1000L,
                "resource pressure retry was shortened");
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
