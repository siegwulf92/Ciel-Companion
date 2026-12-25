package com.cielcompanion.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Real two-line schema-2 import and store-fence regression; writes only a fresh temp root. */
public final class FixedLineSpeechCacheMultiEntryRegression {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("archive path required");
        Path root = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "ciel-multientry-root-");
        System.setProperty("ciel.root", root.toString());
        Path unpack = root.resolve("incoming");
        Path store = root.resolve("voice_cache/Shuna");
        try {
            unpack(args[0], unpack);
            Path archiveIndex = unpack.resolve("voice_cache/Shuna/current.json");
            JsonObject document = JsonParser.parseString(Files.readString(archiveIndex)).getAsJsonObject();
            JsonArray entries = document.getAsJsonArray("entries");
            require(entries.size() == 2, "expected two real archive entries");
            for (var item : entries) {
                JsonObject entry = item.getAsJsonObject();
                entry.addProperty("wav", root.relativize(unpack.resolve(entry.get("wav").getAsString())).toString().replace('\\', '/'));
            }
            Path source = root.resolve("import.json");
            Files.writeString(source, document.toString(), StandardCharsets.UTF_8);
            configure(entries.get(0).getAsJsonObject());
            require(FixedLineSpeechCache.importOwnerApprovedManifest(source), "owner import seam rejected staged manifest");
            require(countEntries(root.resolve("voice_cache/Shuna")) == 2, "owner import did not create canonical index");
            FixedLineSpeechCacheStore.ingest(source, store);
            System.setProperty("ciel.fixedLineCacheStore", store.toString());
            require(FixedLineSpeechCacheStore.currentManifest(store).toFile().isFile(), "index created");
            for (int i = 0; i < entries.size(); i++) {
                JsonObject line = entries.get(i).getAsJsonObject();
                require(FixedLineSpeechCache.resolveVerifiedWavForTests(line.get("text").getAsString(),
                        line.get("line_id").getAsString(), line.get("language").getAsString()) != null,
                        "real entry selectable " + i);
            }
            byte[] before = Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store));

            JsonObject third = entries.get(0).getAsJsonObject().deepCopy();
            third.addProperty("line_id", "boot_greeting.synthetic-preserved");
            third.addProperty("text", third.get("text").getAsString() + " 追加。");
            third.addProperty("cache_version", "synthetic-preserved-" + third.get("wav_sha256").getAsString().substring(0, 12));
            Path thirdManifest = root.resolve("third.json");
            Files.writeString(thirdManifest, third.toString(), StandardCharsets.UTF_8);
            FixedLineSpeechCacheStore.ingest(thirdManifest, store);
            require(countEntries(store) == 3, "third entry merged without losing real entries");

            for (String kind : List.of("identity", "hash", "path", "format", "language")) {
                byte[] stable = Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store));
                JsonObject bad = third.deepCopy();
                switch (kind) {
                    case "identity" -> bad.addProperty("provider", "azure");
                    case "hash" -> bad.addProperty("wav_sha256", "0".repeat(64));
                    case "path" -> bad.addProperty("wav", "../outside.wav");
                    case "format" -> bad.addProperty("format", "PCM16 mono 22050 Hz");
                    case "language" -> bad.addProperty("language", "en-US");
                }
                Path badPath = root.resolve("bad-" + kind + ".json");
                Files.writeString(badPath, bad.toString(), StandardCharsets.UTF_8);
                boolean rejected = false;
                try { FixedLineSpeechCacheStore.ingest(badPath, store); }
                catch (IOException expected) { rejected = true; }
                require(rejected, kind + " input accepted");
                require(java.util.Arrays.equals(stable, Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store))),
                        kind + " rejection changed index");
                Path fresh = root.resolve("fresh-" + kind).resolve("voice_cache/Shuna");
                rejected = false;
                try { FixedLineSpeechCacheStore.ingest(badPath, fresh); }
                catch (IOException expected) { rejected = true; }
                require(rejected && !Files.exists(fresh.resolve("current.json")), kind + " accepted into empty store");
            }
            require(!java.util.Arrays.equals(before, Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store))),
                    "third entry was not committed");

            byte[] realAudio = Files.readAllBytes(root.resolve(entries.get(0).getAsJsonObject().get("wav").getAsString()));
            JsonObject generated = entries.get(0).getAsJsonObject().deepCopy();
            generated.addProperty("line_id", "prewarm.concurrent");
            generated.addProperty("text", "コンカレント。");
            generated.addProperty("cache_version", "prewarm-concurrent-" + generated.get("wav_sha256").getAsString().substring(0, 12));
            var pool = Executors.newFixedThreadPool(2);
            Future<?> a = pool.submit(() -> FixedLineSpeechCacheStore.ingest(source, store));
            Future<?> b = pool.submit(() -> {
                try { FixedLineSpeechCacheStore.commitGeneratedEntry(store, generated, realAudio); }
                catch (IOException failure) { throw new RuntimeException(failure); }
            });
            a.get(); Object prewarmResult = b.get(); pool.shutdown(); pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            require(countEntries(store) == 4, "concurrent import preserved all entries: " + countEntries(store) + " result=" + prewarmResult);
            JsonObject migrationIndex = JsonParser.parseString(Files.readString(FixedLineSpeechCacheStore.currentManifest(store))).getAsJsonObject();
            List<JsonObject> migrationEntries = new java.util.ArrayList<>();
            for (var item : migrationIndex.getAsJsonArray("entries")) migrationEntries.add(item.getAsJsonObject().deepCopy());
            migrationEntries.get(0).addProperty("line_id", "boot_greeting.migrated");
            JsonObject concurrent = migrationEntries.get(0).deepCopy();
            concurrent.addProperty("line_id", "migration.concurrent");
            concurrent.addProperty("cache_version", "migration-concurrent-" + concurrent.get("wav_sha256").getAsString().substring(0, 12));
            var race = Executors.newFixedThreadPool(2);
            Future<?> migration = race.submit(() -> { try { FixedLineSpeechCacheStore.replaceEntries(store, migrationEntries); } catch (IOException e) { throw new RuntimeException(e); } });
            Future<?> unrelated = race.submit(() -> { try { FixedLineSpeechCacheStore.commitGeneratedEntry(store, concurrent, realAudio); } catch (IOException e) { throw new RuntimeException(e); } });
            migration.get(); unrelated.get(); race.shutdown(); race.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            require(countEntries(store) == 5, "migration race lost unrelated entry");
            boolean rollbackRejected = false;
            try { FixedLineSpeechCacheStore.rollback(store, "."); } catch (IOException expected) { rollbackRejected = true; }
            require(rollbackRejected, "dot rollback version accepted");
            JsonObject collision = migrationEntries.get(0).deepCopy();
            collision.addProperty("text", collision.get("text").getAsString() + " changed");
            byte[] collisionIndex = Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store));
            boolean collisionRejected = false;
            try { FixedLineSpeechCacheStore.replaceEntries(store, List.of(collision)); }
            catch (IOException expected) { collisionRejected = true; }
            require(collisionRejected && java.util.Arrays.equals(collisionIndex,
                    Files.readAllBytes(FixedLineSpeechCacheStore.currentManifest(store))), "stale migration collision accepted");
            Path outside = Files.createTempDirectory(root.getParent(), "ciel-outside-store-");
            try {
                Files.writeString(outside.resolve("sentinel.txt"), "sentinel", StandardCharsets.UTF_8);
                boolean outsideRejected = false;
                try { FixedLineSpeechCacheStore.ingest(source, outside.resolve("voice_cache/Shuna")); }
                catch (IOException expected) { outsideRejected = true; }
                require(outsideRejected && "sentinel".equals(Files.readString(outside.resolve("sentinel.txt"))),
                        "outside store was touched");
            } finally { deleteTree(outside); }
            require(FixedLineSpeechCacheStore.currentManifest(store).toFile().isFile(), "reopen index");
            System.out.println("PASS: real schema2 two-entry import, third-entry preservation, rejection atomicity, selector reuse, and concurrent prewarm fence");
        } finally {
            deleteTree(root);
        }
    }

    private static void configure(JsonObject entry) {
        System.setProperty("ciel.fixedLineCacheStore", "");
        System.setProperty("ciel.fixedLineCache.voiceId", entry.get("voice_id").getAsString());
        System.setProperty("ciel.fixedLineCache.modelSha256", entry.get("model_sha256").getAsString());
        System.setProperty("ciel.fixedLineCache.referenceSha256", entry.get("reference_sha256").getAsString());
        System.setProperty("ciel.localTts.languageCode", entry.get("language").getAsString());
        System.setProperty("ciel.localTts.koboldModelSha256", entry.get("model_sha256").getAsString());
        System.setProperty("ciel.localTts.referenceSha256", entry.get("reference_sha256").getAsString());
    }

    private static int countEntries(Path store) throws Exception {
        JsonObject index = JsonParser.parseString(Files.readString(FixedLineSpeechCacheStore.currentManifest(store))).getAsJsonObject();
        return index.getAsJsonArray("entries").size();
    }

    private static void unpack(String zip, Path target) throws IOException {
        Files.createDirectories(target);
        Path base = target.toAbsolutePath().normalize();
        try (InputStream input = Files.newInputStream(Path.of(zip)); ZipInputStream zis = new ZipInputStream(input)) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = zis.getNextEntry()) != null) {
                Path output = base.resolve(entry.getName()).normalize();
                if (!output.startsWith(base) || entry.isDirectory()) continue;
                Files.createDirectories(output.getParent());
                try (var out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW)) {
                    int n; long total = 0;
                    while ((n = zis.read(buffer)) != -1) { total += n; if (total > 16 * 1024 * 1024) throw new IOException("archive member too large"); out.write(buffer, 0, n); }
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        for (int attempt = 0; attempt < 3 && Files.exists(root); attempt++) {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } });
            }
            if (Files.exists(root)) try { Thread.sleep(50L); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
        }
    }

    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
