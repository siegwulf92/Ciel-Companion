package com.cielcompanion.service;

import com.cielcompanion.CielCompanion;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Controlled, hardware-free checks for UPS reconciliation and recovery gates. */
public final class UpsPowerTransitionBehaviorTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var utility = new ApcUpsService.DataSignal(true, false, OptionalInt.of(100), OptionalLong.empty());
        var battery = new ApcUpsService.StatusSignal(true, true);
        var consistentBattery = new ApcUpsService.DataSignal(true, true, OptionalInt.of(95), OptionalLong.of(900));

        var contradictory = ApcUpsService.reconcileSignals(battery, utility);
        check(!contradictory.known(), "contradictory fresh sources must be unknown");
        check(!contradictory.onBattery(), "contradictory sources must not trigger battery handling");

        var confirmedBattery = ApcUpsService.reconcileSignals(battery, consistentBattery);
        check(confirmedBattery.known() && confirmedBattery.onBattery(),
                "consistent battery sources must preserve failover protection");

        var restored = ApcUpsService.reconcileSignals(
                new ApcUpsService.StatusSignal(true, false), utility);
        check(restored.known() && !restored.onBattery(), "consistent utility sources must restore utility state");

        check(ApcUpsService.isRecoveryGenerationValid(false, 7, 7),
                "matching generation should permit recovery");
        check(!ApcUpsService.isRecoveryGenerationValid(true, 7, 7),
                "a second battery transition must block pending recovery");
        check(!ApcUpsService.isRecoveryGenerationValid(false, 8, 7),
                "stale recovery generation must be rejected");

        Method recoveryGate = CielCompanion.class.getDeclaredMethod(
                "acceptPowerRestoreRecovery", boolean.class, BooleanSupplier.class, Runnable.class);
        recoveryGate.setAccessible(true);
        AtomicInteger rollbackCount = new AtomicInteger();
        check(!acceptRecovery(recoveryGate, false, rollbackCount::incrementAndGet),
                "a second battery transition after readiness must reject recovery");
        check(rollbackCount.get() == 1,
                "an invalid ready recovery must roll back the newly started router");
        check(acceptRecovery(recoveryGate, true, rollbackCount::incrementAndGet),
                "a still-valid ready recovery should be accepted");
        check(rollbackCount.get() == 1,
                "a valid recovery must not roll back the router");

        // Exercise duplicate recovery protection without starting a router.
        Field gateField = CielCompanion.class.getDeclaredField("jarvisRecoveryInFlight");
        gateField.setAccessible(true);
        AtomicBoolean gate = (AtomicBoolean) gateField.get(null);
        gate.set(true);
        CielCompanion.restartJarvisAfterPowerRestore(() -> false);
        check(gate.get(), "duplicate recovery request must not clear an active gate");
        gate.set(false);

        System.out.println("UPS power transition behavior passed: contradictory telemetry is fail-closed, " +
                "valid battery failover remains armed, stale recovery is rejected, and duplicate recovery is gated.");
    }

    private static boolean acceptRecovery(Method gate, boolean stillValid, Runnable rollback) throws Exception {
        return (Boolean) gate.invoke(null, true, (BooleanSupplier) () -> stillValid, rollback);
    }
}
