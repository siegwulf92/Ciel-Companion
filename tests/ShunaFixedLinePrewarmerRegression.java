package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Provider-free lifecycle regression for multi-entry Shuna prewarming. */
public final class ShunaFixedLinePrewarmerRegression {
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
        Path root = Files.createTempDirectory("ciel-shuna-prewarm-").toAbsolutePath();
        System.setProperty("ciel.root", root.toString());
        System.setProperty("ciel.fixedLineCache.voiceId", "shuna-qwen-phonokana");
        System.setProperty("ciel.fixedLineCache.modelSha256", "a".repeat(64));
        System.setProperty("ciel.fixedLineCache.referenceSha256", "b".repeat(64));
        Path store = root.resolve(".local/shuna-fixed-lines");
        System.setProperty("ciel.fixedLineCacheStore", store.toString());
        System.clearProperty("ciel.fixedLineCacheManifest");
        LineManager.load();
        List<DialogueLine> lines = List.of(
                LineManager.getBootGreetingLines().get(0),
                LineManager.getLoginGreetingLines().get(0));
        AtomicInteger calls = new AtomicInteger();
        ShunaFixedLinePrewarmer.Generator generator = text -> { calls.incrementAndGet(); return silentWav(); };

        var deferred = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> false);
        if (!"deferred".equals(deferred.state()) || calls.get() != 0) throw new AssertionError("battery/active defer failed");
        var first = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        var second = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        var noop = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        if (!"generated".equals(first.state()) || !"generated".equals(second.state())
                || !"noop".equals(noop.state()) || calls.get() != 2) {
            throw new AssertionError("one generation per missing entry failed: " + first + " / " + second + " / " + noop);
        }

        // A fresh invocation reads the durable multi-entry index; it must not regenerate.
        var reopened = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        if (!"noop".equals(reopened.state()) || calls.get() != 2) throw new AssertionError("restart/no-op failed");

        // Legacy single-entry manifests must survive the first multi-entry rewrite.
        var modern = com.google.gson.JsonParser.parseString(Files.readString(store.resolve("current.json")))
                .getAsJsonObject();
        var legacy = modern.getAsJsonArray("entries").get(0).getAsJsonObject().deepCopy();
        legacy.addProperty("line_id", "boot_greeting.0");
        legacy.remove("cache_version");
        Files.writeString(store.resolve("current.json"), legacy.toString());
        var upgraded = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        if (!"noop".equals(upgraded.state()) || calls.get() != 2) throw new AssertionError("legacy upgrade failed");
        var upgradedDocument = com.google.gson.JsonParser.parseString(Files.readString(store.resolve("current.json")))
                .getAsJsonObject();
        if (!upgradedDocument.has("entries") || upgradedDocument.getAsJsonArray("entries").size() != 2) {
            throw new AssertionError("legacy entry was not retained during upgrade size="
                    + upgradedDocument.getAsJsonArray("entries").size());
        }
        boolean migratedKey = false;
        for (var item : upgradedDocument.getAsJsonArray("entries")) {
            if (item.getAsJsonObject().get("line_id").getAsString().contains(".speechtext3.")) {
                migratedKey = true;
                break;
            }
        }
        if (!migratedKey) throw new AssertionError("raw cache key not migrated entries=" + upgradedDocument.getAsJsonArray("entries"));
        var preparedBoot = ShunaFixedLinePrewarmer.prepareForCacheForTests(lines.get(0));
        var preparedLogin = ShunaFixedLinePrewarmer.prepareForCacheForTests(lines.get(1));
        String fallbackPhonokana = SpeechService.prepareQwenLocalTextForTests(
                "Welcome back, Master.", "warm_login_fallback", "ja-JP");
        String astronomyPhonokana = SpeechService.prepareQwenLocalTextForTests(
                "The moon is visible tonight.", "dynamic.astronomy", "ja-JP");
        if (!SpeechService.isSafePreparedPhonokana(fallbackPhonokana)
                || !SpeechService.isSafePreparedPhonokana(astronomyPhonokana)
                || fallbackPhonokana.matches(".*[a-zA-Z].*")
                || astronomyPhonokana.matches(".*[a-zA-Z].*")) {
            throw new AssertionError("local Shuna phonokana boundary failed fallback="
                    + fallbackPhonokana + " astronomy=" + astronomyPhonokana);
        }
        var bootPath = FixedLineSpeechCache.resolveVerifiedWavForTests(preparedBoot.text(), preparedBoot.key(), "ja-JP");
        var loginPath = FixedLineSpeechCache.resolveVerifiedWavForTests(preparedLogin.text(), preparedLogin.key(), "ja-JP");
        var wrongPath = FixedLineSpeechCache.resolveVerifiedWavForTests(preparedBoot.text(), "wrong-key", "ja-JP");
        if (bootPath == null || loginPath == null || wrongPath != null) {
            throw new AssertionError("production fixed-line selector failed after reopen boot=" + bootPath
                    + " login=" + loginPath + " wrong=" + wrongPath + " keys=" + preparedBoot.key() + "/" + preparedLogin.key());
        }

        // A Breeze/Azure identity must never be accepted as a Shuna cache hit.
        upgradedDocument.getAsJsonArray("entries").get(0).getAsJsonObject().addProperty("provider", "azure");
        Files.writeString(store.resolve("current.json"), upgradedDocument.toString());
        var identityRepair = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        if (!"failed".equals(identityRepair.state()) || calls.get() != 2) {
            throw new AssertionError("mixed-provider identity was not rejected atomically: " + identityRepair + " calls=" + calls.get());
        }
        upgradedDocument.getAsJsonArray("entries").get(0).getAsJsonObject().addProperty("provider", "qwen-local");
        Files.writeString(store.resolve("current.json"), upgradedDocument.toString());

        // Corruption invalidates the matching entry and causes exactly one bounded repair.
        var current = com.google.gson.JsonParser.parseString(Files.readString(store.resolve("current.json"))).getAsJsonObject();
        String wav = current.getAsJsonArray("entries").get(0).getAsJsonObject().get("wav").getAsString();
        Files.write(root.resolve(wav), new byte[]{1, 2, 3});
        var repaired = ShunaFixedLinePrewarmer.runOnceForTests(store, lines, generator, () -> true);
        if (!"generated".equals(repaired.state()) || calls.get() != 3) throw new AssertionError("corrupt repair failed: " + repaired + " calls=" + calls.get());

        // A same-version directory can be corrupt even when its index entry
        // still looks valid.  The writer must quarantine that exact directory
        // and atomically promote fresh bytes instead of silently retaining it.
        Path sameVersionStore = root.resolve(".local/shuna-fixed-lines-same-version");
        AtomicInteger sameVersionCalls = new AtomicInteger();
        var sameVersionGenerator = (ShunaFixedLinePrewarmer.Generator) text -> {
            sameVersionCalls.incrementAndGet();
            return silentWav();
        };
        var sameFirst = ShunaFixedLinePrewarmer.runOnceForTests(sameVersionStore,
                List.of(lines.get(0)), sameVersionGenerator, () -> true);
        if (!"generated".equals(sameFirst.state())) throw new AssertionError("same-version setup failed");
        var sameDocument = com.google.gson.JsonParser.parseString(
                Files.readString(sameVersionStore.resolve("current.json"))).getAsJsonObject();
        String sameVersion = sameDocument.getAsJsonArray("entries").get(0).getAsJsonObject()
                .get("cache_version").getAsString();
        Files.write(sameVersionStore.resolve("versions").resolve(sameVersion).resolve("audio.wav"),
                new byte[]{1, 2, 3});
        var sameRepair = ShunaFixedLinePrewarmer.runOnceForTests(sameVersionStore,
                List.of(lines.get(0)), sameVersionGenerator, () -> true);
        if (!"generated".equals(sameRepair.state()) || sameVersionCalls.get() != 2) {
            throw new AssertionError("same-version corrupt directory was not repaired");
        }
        try (var children = Files.list(sameVersionStore.resolve("versions"))) {
            if (children.noneMatch(path -> path.getFileName().toString().startsWith(".corrupt-"))) {
                throw new AssertionError("corrupt version was not retained for audit");
            }
        }
        // Oversized and malformed version members are rejected before any
        // unbounded read or manifest trust decision.
        Path activeVersion = sameVersionStore.resolve("versions").resolve(sameVersion);
        Files.write(activeVersion.resolve("audio.wav"), new byte[16 * 1024 * 1024 + 1]);
        Files.writeString(activeVersion.resolve("manifest.json"), "{");
        var boundedRepair = ShunaFixedLinePrewarmer.runOnceForTests(sameVersionStore,
                List.of(lines.get(0)), sameVersionGenerator, () -> true);
        if (!"generated".equals(boundedRepair.state()) || sameVersionCalls.get() != 3) {
            throw new AssertionError("oversized or malformed version was not repaired safely");
        }
        if (ShunaFixedLinePrewarmer.backoffSeconds(1) != 30L
                || ShunaFixedLinePrewarmer.backoffSeconds(4) != 240L
                || ShunaFixedLinePrewarmer.backoffSeconds(99) != 600L) {
            throw new AssertionError("failure backoff bounds failed");
        }
        Path batchStore = root.resolve(".local/shuna-fixed-lines-batch");
        List<DialogueLine> batchLines = List.of(
                new DialogueLine("batch-a", "バッチ エー。"),
                new DialogueLine("batch-b", "バッチ ビー。"),
                new DialogueLine("batch-c", "バッチ シー。"));
        var capped = ShunaFixedLinePrewarmer.runBatchForMaintenance(batchStore, batchLines, generator, () -> true, 2);
        if (capped.generated() != 2 || capped.initiallyMissing() != 3 || capped.remainingMissing() != 1) {
            throw new AssertionError("daily cap did not leave durable pending work: " + capped);
        }
        var resumed = ShunaFixedLinePrewarmer.runBatchForMaintenance(batchStore, batchLines, generator, () -> true, 2);
        if (resumed.generated() != 1 || resumed.remainingMissing() != 0) throw new AssertionError("pending batch did not resume");
        System.out.println("ShunaFixedLinePrewarmerRegression: PASS");
    }
}
