package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Immutable identity and bounded lifetime for one automatic astronomy report. */
public final class AutomaticAstronomyDeliveryBatch {
    private final long generation;
    private final LocalDate localDate;
    private final long expiresAtEpochMillis;
    private final List<DialogueLine> lines;
    private final Map<Integer, HolidayService.HolidayGreeting> holidayClaims;
    private final AutomaticAstronomyDeliveryState delivery;
    private int speechInFlightIndex = -1;

    public AutomaticAstronomyDeliveryBatch(long generation, LocalDate localDate,
                                           long expiresAtEpochMillis, List<DialogueLine> lines) {
        this(generation, localDate, expiresAtEpochMillis, lines, Map.of());
    }

    public AutomaticAstronomyDeliveryBatch(long generation, LocalDate localDate,
                                           long expiresAtEpochMillis, List<DialogueLine> lines,
                                           Map<Integer, HolidayService.HolidayGreeting> holidayClaims) {
        if (localDate == null || lines == null) throw new IllegalArgumentException("batch identity is required");
        if (holidayClaims == null || holidayClaims.keySet().stream()
                .anyMatch(index -> index < 0 || index >= lines.size())) {
            throw new IllegalArgumentException("holiday claim index is outside the report");
        }
        this.generation = generation;
        this.localDate = localDate;
        this.expiresAtEpochMillis = expiresAtEpochMillis;
        this.lines = List.copyOf(lines);
        this.holidayClaims = Map.copyOf(holidayClaims);
        this.delivery = new AutomaticAstronomyDeliveryState(lines.size());
    }

    public long generation() { return generation; }
    public LocalDate localDate() { return localDate; }
    public List<DialogueLine> lines() { return lines; }
    public synchronized int deliveredCount() { return delivery.nextIndex(); }
    public synchronized int nextIndex() { return delivery.nextIndex(); }
    public synchronized boolean complete() { return delivery.complete(); }
    public synchronized boolean recordResult(boolean delivered) { return delivery.recordResult(delivered); }
    public synchronized boolean beginSpeech(int lineIndex) {
        if (speechInFlightIndex >= 0 || lineIndex != delivery.nextIndex() || delivery.complete()) return false;
        speechInFlightIndex = lineIndex;
        return true;
    }
    public synchronized void completeSpeech(int lineIndex) {
        if (speechInFlightIndex == lineIndex) speechInFlightIndex = -1;
    }
    public Optional<HolidayService.HolidayGreeting> holidayClaimAt(int lineIndex) {
        return Optional.ofNullable(holidayClaims.get(lineIndex));
    }
    public synchronized Map<Integer, HolidayService.HolidayGreeting> releasableHolidayClaims() {
        return holidayClaims.entrySet().stream()
                .filter(entry -> entry.getKey() >= delivery.nextIndex()
                        && entry.getKey() != speechInFlightIndex)
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public boolean isCurrent(long expectedGeneration, LocalDate expectedDate, long nowEpochMillis) {
        return generation == expectedGeneration && localDate.equals(expectedDate)
                && nowEpochMillis <= expiresAtEpochMillis;
    }
}
