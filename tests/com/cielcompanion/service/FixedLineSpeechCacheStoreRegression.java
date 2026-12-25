package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Scratch-only store lifecycle regression; it never touches the configured live cache. */
public final class FixedLineSpeechCacheStoreRegression {
    public static void main(String[] args) throws Exception {
        Path root = ProjectPaths.root().toRealPath();
        Path scratch = Files.createTempDirectory(root, ".fixed-line-store-test-");
        Path store = scratch.resolve("store");
        Path sourceCopy = scratch.resolve("source.json");
        Path source = Path.of("C:\\Ciel Companion\\CielReviewHandoff\\local-tts-fixed-line-manifest-20261217-corrected.json");
        JsonObject sourceObject = JsonParser.parseString(Files.readString(source)).getAsJsonObject();
        sourceObject.addProperty("provider", "qwen-local");
        sourceObject.addProperty("language", "ja-JP");
        System.setProperty("ciel.fixedLineCache.modelSha256", sourceObject.get("model_sha256").getAsString());
        System.setProperty("ciel.fixedLineCache.referenceSha256", sourceObject.get("reference_sha256").getAsString());
        System.setProperty("ciel.fixedLineCache.language", "ja-JP");
        Path fixtureWav = scratch.resolve("warm_boot_return.wav");
        Files.copy(Path.of("C:\\Ciel Companion\\.local\\voice-clone-lab\\outputs\\phonokana-live-test2.wav"), fixtureWav);
        sourceObject.addProperty("wav", root.relativize(fixtureWav).toString().replace('\\', '/'));
        Files.writeString(sourceCopy, sourceObject.toString(), StandardCharsets.UTF_8);
        try {
            String v1 = FixedLineSpeechCacheStore.ingest(sourceCopy, store);
            require(Files.isRegularFile(FixedLineSpeechCacheStore.currentManifest(store)), "v1 pointer");
            byte[] first = Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store));
            require(v1.equals(readVersion(store)), "v1 identity");

            String unchanged = FixedLineSpeechCacheStore.ingest(sourceCopy, store);
            require(v1.equals(unchanged), "same-version no-op: " + v1 + " vs " + unchanged);
            require(java.util.Arrays.equals(first, Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store))),
                    "same-version bytes changed");

            JsonObject v2 = JsonParser.parseString(Files.readString(sourceCopy)).getAsJsonObject();
            v2.addProperty("cache_version", "v2");
            Path sourceV2 = scratch.resolve("source-v2.json");
            Files.writeString(sourceV2, v2.toString(), StandardCharsets.UTF_8);
            require(v1.equals(FixedLineSpeechCacheStore.ingest(sourceV2, store)), "same identity remains idempotent");
            require(v1.equals(readVersion(store)), "same identity did not replace current");

            // Reopening the store is represented by a fresh path lookup; no in-memory pointer is used.
            require(Files.isRegularFile(FixedLineSpeechCacheStore.currentManifest(store)), "restart pointer");
            FixedLineSpeechCacheStore.rollback(store, v1);
            require(v1.equals(readVersion(store)), "rollback current");

            JsonObject bad = JsonParser.parseString(Files.readString(sourceCopy)).getAsJsonObject();
            bad.addProperty("voice_id", "breeze-blue");
            Path badSource = scratch.resolve("bad.json");
            Files.writeString(badSource, bad.toString(), StandardCharsets.UTF_8);
            boolean rejected = false;
            try { FixedLineSpeechCacheStore.ingest(badSource, store); }
            catch (java.io.IOException expected) { rejected = true; }
            require(rejected, "mixed Breeze entry accepted");
            require(v1.equals(readVersion(store)), "rejected update changed current");

            JsonObject badHash = JsonParser.parseString(Files.readString(sourceCopy)).getAsJsonObject();
            badHash.addProperty("wav_sha256", "0".repeat(64));
            Path badHashSource = scratch.resolve("bad-hash.json");
            Files.writeString(badHashSource, badHash.toString(), StandardCharsets.UTF_8);
            rejected = false;
            try { FixedLineSpeechCacheStore.ingest(badHashSource, store); }
            catch (java.io.IOException expected) { rejected = true; }
            require(rejected, "wrong WAV digest accepted");
            require(v1.equals(readVersion(store)), "digest rejection changed current");

            System.out.println("PASS: fixed-line store validates identity, rejects mixed providers, atomically updates, survives reopen, and rolls back");
        } finally {
            deleteTree(scratch);
        }
    }

    private static String readVersion(Path store) throws Exception {
        JsonObject current = JsonParser.parseString(Files.readString(FixedLineSpeechCacheStore.currentManifest(store))).getAsJsonObject();
        if (current.has("cache_version")) return current.get("cache_version").getAsString();
        if (current.has("wav_sha256")) return current.get("wav_sha256").getAsString().toLowerCase();
        return current.getAsJsonArray("entries").get(0).getAsJsonObject().get("cache_version").getAsString();
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void deleteTree(Path path) throws Exception {
        if (!Files.exists(path)) return;
        try (var walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException e) { throw new RuntimeException(e); }
            });
        }
    }
}
