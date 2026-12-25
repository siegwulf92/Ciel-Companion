package com.cielcompanion.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Read-only definitions and receipt classification for owner-reviewed cadence.
 * This class never registers, claims, dispatches, or completes work.
 */
public final class InitiativeCadenceRegistry {
    private record Definition(String id, String keyPrefix, String cadence, String mode,
                              boolean existingRegistered, boolean enabled) { }

    private InitiativeCadenceRegistry() { }

    /** The daily cache owner is already registered; the other definitions are proposals only. */
    private static List<Definition> definitions() {
        return List.of(
                new Definition("daily.static_cache_maintenance", "fixed-line-cache-maintenance", "daily",
                        "guarded-local", true, false),
                new Definition("daily.receipt_reconciliation_health", "receipt-reconciliation-health", "daily",
                        "read-only", false, false),
                new Definition("weekly.storage_audit_dry_run", "storage-audit-dry-run", "weekly",
                        "dry-run", false, false),
                new Definition("monthly.goal_evidence_review", "goal-evidence-review", "monthly",
                        "read-only", false, false));
    }

    /** Builds a redacted report from an existing ledger snapshot; it has no side effects. */
    public static JsonObject report(JsonObject ledgerSnapshot, String timezoneName, Instant now) {
        ZoneId zone = validZone(timezoneName);
        String owner = text(ledgerSnapshot, "device_id", "unknown");
        JsonObject result = new JsonObject();
        result.addProperty("schema_version", 1);
        result.addProperty("enabled", false);
        result.addProperty("owner_device", owner);
        result.addProperty("timezone", zone.getId());
        result.addProperty("observed_at", now.toString());
        JsonArray assignments = new JsonArray();
        for (Definition definition : definitions()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", definition.id());
            row.addProperty("key_prefix", definition.keyPrefix());
            row.addProperty("cadence", definition.cadence());
            row.addProperty("mode", definition.mode());
            row.addProperty("existing_registered", definition.existingRegistered());
            row.addProperty("enabled", definition.enabled());
            row.addProperty("due_status", classify(ledgerSnapshot, definition.keyPrefix(), owner, now));
            assignments.add(row);
        }
        result.add("assignments", assignments);
        return result;
    }

    private static String classify(JsonObject snapshot, String prefix, String owner, Instant now) {
        if (!snapshot.has("records") || !snapshot.get("records").isJsonArray()) return "unknown";
        for (var element : snapshot.getAsJsonArray("records")) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            String key = text(row, "key", "");
            if (!key.equals(prefix) && !key.startsWith(prefix + ":")) continue;
            if (!owner.equals(text(row, "owner_device", owner))) return "unknown";
            String status = text(row, "status", "").toLowerCase(java.util.Locale.ROOT);
            if (List.of("completed", "succeeded", "cancelled", "superseded").contains(status)) return "terminal";
            if (!List.of("pending", "running", "queued", "failed", "deferred", "blocked").contains(status)) return "unknown";
            long due = number(row, "next_attempt_at", -1L);
            if (due < 0) return "unknown";
            return due <= now.toEpochMilli() ? "due" : "not_due";
        }
        return "unknown";
    }

    private static ZoneId validZone(String value) {
        try { return ZoneId.of(value == null || value.isBlank() ? ZoneId.systemDefault().getId() : value.trim()); }
        catch (RuntimeException ignored) { return ZoneId.systemDefault(); }
    }

    private static String text(JsonObject value, String key, String fallback) {
        try { return value != null && value.has(key) ? value.get(key).getAsString() : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }

    private static long number(JsonObject value, String key, long fallback) {
        try { return value.has(key) ? value.get(key).getAsLong() : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }
}
