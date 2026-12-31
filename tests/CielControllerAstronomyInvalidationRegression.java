import com.cielcompanion.CielState;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.service.AutomaticAstronomyDeliveryBatch;
import com.cielcompanion.service.CielController;
import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.service.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Verifies partial astronomy invalidation restores only the current phase-1 timer. */
public final class CielControllerAstronomyInvalidationRegression {
    public static void main(String[] args) throws Exception {
        Settings.initialize();
        Method invalidate = CielController.class.getDeclaredMethod(
                "invalidateAutomaticAstronomyBatch", AutomaticAstronomyDeliveryBatch.class, long.class);
        invalidate.setAccessible(true);
        Field pendingField = CielController.class.getDeclaredField("pendingAutomaticAstronomyBatch");
        pendingField.setAccessible(true);
        Field generationField = CielController.class.getDeclaredField("idleReportGeneration");
        generationField.setAccessible(true);
        AtomicLong generation = (AtomicLong) generationField.get(null);

        try {
            ShortTermMemoryService.getMemory().setCurrentPhase(1);
            generation.set(41L);
            CielState.setNextSpeakAt(Long.MAX_VALUE);
            AutomaticAstronomyDeliveryBatch current = partialBatch(41L);
            pendingField.set(null, current);
            invalidate.invoke(null, current, 41L);
            require(CielState.getNextSpeakAt() != Long.MAX_VALUE,
                    "current partial invalidation restored ordinary phase-1 scheduling");
            require(pendingField.get(null) == null, "current invalidation cleared the pending batch");

            ShortTermMemoryService.getMemory().setCurrentPhase(1);
            generation.set(42L);
            CielState.setNextSpeakAt(Long.MAX_VALUE);
            AutomaticAstronomyDeliveryBatch stale = partialBatch(41L);
            pendingField.set(null, stale);
            invalidate.invoke(null, stale, 41L);
            require(CielState.getNextSpeakAt() == Long.MAX_VALUE,
                    "stale partial invalidation did not reschedule a newer generation");

            ShortTermMemoryService.getMemory().setCurrentPhase(0);
            generation.set(43L);
            CielState.setNextSpeakAt(Long.MAX_VALUE);
            AutomaticAstronomyDeliveryBatch returned = partialBatch(43L);
            pendingField.set(null, returned);
            invalidate.invoke(null, returned, 43L);
            require(CielState.getNextSpeakAt() == Long.MAX_VALUE,
                    "returned phase did not receive a phase-1 schedule");
        } finally {
            pendingField.set(null, null);
            ShortTermMemoryService.getMemory().setCurrentPhase(0);
            CielState.setNextSpeakAt(0);
        }
        System.out.println("CielController astronomy invalidation regression passed: current partial reports restore phase-1 scheduling; stale and returned phases remain inert.");
    }

    private static AutomaticAstronomyDeliveryBatch partialBatch(long generation) {
        AutomaticAstronomyDeliveryBatch batch = new AutomaticAstronomyDeliveryBatch(
                generation, LocalDate.now(), System.currentTimeMillis() + 60_000L,
                List.of(new DialogueLine("astronomy", "fixture"), new DialogueLine("next", "fixture")));
        require(!batch.recordResult(true), "fixture created a partial batch");
        return batch;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
