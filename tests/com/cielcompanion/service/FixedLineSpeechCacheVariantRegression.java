package com.cielcompanion.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.cielcompanion.util.ProjectPaths;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Production-path cache selection using the two real desktop-generated Shuna clips. */
public final class FixedLineSpeechCacheVariantRegression {
    private static final String REQUESTED_KEY = "boot_greeting.11.speechtext3.94d049f78e3131c3";
    private static final String[] PROPERTIES = {
            "ciel.root", "ciel.fixedLineCacheManifest", "ciel.fixedLineCacheStore",
            "ciel.fixedLineCache.voiceId", "ciel.fixedLineCache.modelSha256",
            "ciel.fixedLineCache.referenceSha256", "ciel.fixedLineCache.language"
    };

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("installed Ciel root required");
        Path installedRoot = Path.of(args[0]).toRealPath();
        JsonObject installed = JsonParser.parseString(Files.readString(
                installedRoot.resolve("voice_cache/Shuna/current.json"))).getAsJsonObject();
        JsonArray installedEntries = installed.getAsJsonArray("entries");
        if (installedEntries.size() != 2) throw new AssertionError("expected exactly two real Shuna entries");

        String[] prior = new String[PROPERTIES.length];
        Path root = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "ciel-fixed-cache-root-");
        try {
            for (int i = 0; i < PROPERTIES.length; i++) prior[i] = System.getProperty(PROPERTIES[i]);
            System.setProperty("ciel.root", root.toString());
            Path store = root.resolve("voice_cache/Shuna");
            Files.createDirectories(store);
            List<JsonObject> entries = new ArrayList<>();
            Set<String> validDigests = new HashSet<>();
            Set<String> validTexts = new HashSet<>();
            for (var item : installedEntries) {
                JsonObject entry = item.getAsJsonObject().deepCopy();
                Path sourceWav = installedRoot.resolve(entry.get("wav").getAsString()).normalize().toRealPath();
                Path targetWav = root.resolve(entry.get("wav").getAsString()).normalize();
                Files.createDirectories(targetWav.getParent());
                Files.copy(sourceWav, targetWav);
                entries.add(entry);
                validDigests.add(entry.get("wav_sha256").getAsString().toLowerCase());
                validTexts.add(entry.get("text").getAsString());
            }
            JsonObject invalid = entries.get(0).deepCopy();
            invalid.addProperty("line_id", "boot_greeting.2.speechtext3.1111111111111111");
            invalid.addProperty("text", "INVALID CACHE VARIANT");
            invalid.addProperty("wav_sha256", "0".repeat(64));
            entries.add(invalid);
            JsonObject wrongText = entries.get(1).deepCopy();
            wrongText.addProperty("line_id", "boot_greeting.3.speechtext3.2222222222222222");
            wrongText.addProperty("text", "WRONG STATIC CATALOG TEXT");
            entries.add(wrongText);
            JsonObject dynamic = entries.get(0).deepCopy();
            dynamic.addProperty("line_id", "warm_boot_return.0.speechtext3.3333333333333333");
            entries.add(dynamic);
            JsonObject index = new JsonObject();
            index.addProperty("schema", 2);
            JsonArray array = new JsonArray();
            entries.forEach(array::add);
            index.add("entries", array);
            Files.writeString(store.resolve("current.json"), index.toString(), StandardCharsets.UTF_8);

            JsonObject identity = entries.get(0);
            System.setProperty("ciel.fixedLineCacheStore", store.toString());
            System.setProperty("ciel.fixedLineCache.voiceId", identity.get("voice_id").getAsString());
            System.setProperty("ciel.fixedLineCache.modelSha256", identity.get("model_sha256").getAsString());
            System.setProperty("ciel.fixedLineCache.referenceSha256", identity.get("reference_sha256").getAsString());
            System.setProperty("ciel.fixedLineCache.language", identity.get("language").getAsString());
            LineManager.load();
            String requestedText = LineManager.getBootGreetingLines().stream()
                    .filter(line -> line.key().equals("boot_greeting.11"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("boot_greeting.11 missing from production catalog"))
                    .text();

            Set<String> selectedDigests = new HashSet<>();
            for (int i = 0; i < 128; i++) {
                Path selected = FixedLineSpeechCache.resolveVerifiedWavForTests(requestedText, REQUESTED_KEY, "ja-JP");
                if (selected == null) throw new AssertionError("variant cache miss before provider fallback");
                selectedDigests.add(sha256(selected));
                if (!validDigests.contains(sha256(selected))) throw new AssertionError("invalid variant selected");
            }
            if (!selectedDigests.equals(validDigests)) {
                throw new AssertionError("randomized selector did not expose both valid variants: " + selectedDigests);
            }
            if (FixedLineSpeechCache.resolveVerifiedWavForTests("WRONG STATIC CATALOG TEXT",
                    "boot_greeting.3.speechtext3.2222222222222222", "ja-JP") != null) {
                throw new AssertionError("wrong catalog text was accepted as a static variant");
            }
            if (FixedLineSpeechCache.resolveVerifiedWavForTests("Welcome back, Master. I was offline for 90 seconds.",
                    "warm_boot_return.0.speechtext3.3333333333333333", "ja-JP") != null) {
                throw new AssertionError("dynamic warm-return duration was accepted as a static variant");
            }

            FixedLineSpeechCache.resetForTests();
            List<String> sinkTexts = new ArrayList<>();
            int[] sinkCalls = {0};
            AzureSpeechService.setProviderOutputSinkForTests((file, key, speechText) -> {
                sinkCalls[0]++;
                sinkTexts.add(speechText);
                String digest;
                try {
                    digest = sha256(file.toPath());
                } catch (Exception failure) {
                    throw new AssertionError("unable to hash sink WAV", failure);
                }
                if (!validDigests.contains(digest)) throw new AssertionError("production sink received invalid WAV");
                return true;
            });
            Method execute = SpeechService.class.getDeclaredMethod("executeSpeechBlocking", String.class, String.class,
                    int.class, String.class, String.class, String.class, long.class, boolean.class);
            execute.setAccessible(true);
            boolean delivered = (Boolean) execute.invoke(null, requestedText, REQUESTED_KEY, 0,
                    "default", "+0%", "ja-JP", 0L, false);
            if (!delivered || sinkCalls[0] != 1 || !validTexts.contains(sinkTexts.get(0))) {
                throw new AssertionError("production variant did not deliver exactly one valid cached clip");
            }

            Files.writeString(store.resolve("current.json"), "{\"schema\":2,\"entries\":[]}", StandardCharsets.UTF_8);
            FixedLineSpeechCache.resetForTests();
            if (FixedLineSpeechCache.resolveVerifiedWavForTests(requestedText, REQUESTED_KEY, "ja-JP") != null
                    || FixedLineSpeechCache.tryPlay(requestedText, REQUESTED_KEY, "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("empty cache did not fail closed");
            }
            System.out.println("PASS: real two-variant boot cache selected only verified Shuna clips, production sink delivered one, invalid and empty cache rejected");
        } finally {
            AzureSpeechService.clearProviderOutputSinkForTests();
            for (int i = 0; i < PROPERTIES.length; i++) {
                if (prior[i] == null) System.clearProperty(PROPERTIES[i]); else System.setProperty(PROPERTIES[i], prior[i]);
            }
            deleteTree(root);
        }
    }

    private static String sha256(Path path) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        }
    }
}
