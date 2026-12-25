package com.cielcompanion.service;

import com.google.gson.JsonObject;

import java.time.Instant;

/** Side-effect-free receipt classification for the existing initiative ledger. */
public final class InitiativeCadenceRegistryRegression {
    public static void main(String[] args) {
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("device_id", "device-test");
        var records = new com.google.gson.JsonArray();
        JsonObject due = new JsonObject();
        due.addProperty("key", "fixed-line-cache-maintenance:2026-12-25");
        due.addProperty("owner_device", "device-test");
        due.addProperty("status", "pending");
        due.addProperty("next_attempt_at", 100L);
        records.add(due);
        snapshot.add("records", records);
        JsonObject report = InitiativeCadenceRegistry.report(snapshot, "Asia/Tokyo", Instant.ofEpochMilli(200L));
        check("device-test".equals(report.get("owner_device").getAsString()), "owner");
        check("Asia/Tokyo".equals(report.get("timezone").getAsString()), "timezone");
        var rows = report.getAsJsonArray("assignments");
        check(rows.size() == 4, "four definitions");
        check(rows.get(0).getAsJsonObject().get("existing_registered").getAsBoolean(), "daily cache is existing");
        check("due".equals(rows.get(0).getAsJsonObject().get("due_status").getAsString()), "explicit due");
        check(!rows.get(1).getAsJsonObject().get("enabled").getAsBoolean(), "proposals disabled");
        JsonObject legacy = new JsonObject(); legacy.addProperty("device_id", "device-test");
        var unknown = new com.google.gson.JsonArray();
        JsonObject old = new JsonObject(); old.addProperty("key", "fixed-line-cache-maintenance:old");
        old.addProperty("owner_device", "device-test"); old.addProperty("status", "legacy"); unknown.add(old); legacy.add("records", unknown);
        check("unknown".equals(InitiativeCadenceRegistry.report(legacy, "not-a-zone", Instant.ofEpochMilli(200L))
                .getAsJsonArray("assignments").get(0).getAsJsonObject().get("due_status").getAsString()), "legacy unknown");
        System.out.println("PASS: disabled cadence report, owner/timezone binding, existing daily registration, explicit due, and legacy unknown.");
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
