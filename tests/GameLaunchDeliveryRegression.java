package com.cielcompanion.service;

import com.google.gson.JsonObject;

public final class GameLaunchDeliveryRegression {
    public static void main(String[] args) {
        long before = 1_000_000L;
        JsonObject claim = new JsonObject();
        claim.addProperty("pid", 42);
        claim.addProperty("claimed_at", before);
        if (GameProgress.hasRecentLaunchDelivery(claim, 42, before + 1000)) {
            throw new AssertionError("A legacy queued-only claim suppressed a real launch.");
        }
        claim.addProperty("delivered_at", before);
        if (!GameProgress.hasRecentLaunchDelivery(claim, 42, before + 1000)
                || !GameProgress.hasRecentLaunchDelivery(claim, 43, before + 1000)
                || GameProgress.hasRecentLaunchDelivery(claim, 43, before + 13 * 3_600_000L)) {
            throw new AssertionError("Confirmed speech must suppress duplicate launches for the intended window.");
        }
        if (GameProgress.hasRecentLaunchDelivery(null, 42, before)) {
            throw new AssertionError("An empty record suppressed launch commentary.");
        }
        System.out.println("Game launch delivery and duplicate suppression regressions passed.");
    }
}
