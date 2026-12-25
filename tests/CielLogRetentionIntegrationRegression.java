package com.cielcompanion.service;

public class CielLogRetentionIntegrationRegression {
    public static void main(String[] args) {
        CielLogRetention.Report report = FileLogger.retainLogs(false);
        if (report == null || report.applied()) {
            throw new AssertionError("FileLogger did not produce a dry-run retention report");
        }
        System.out.println("FileLogger retention integration passed: dry-run only, candidates="
                + report.candidates().size() + ", scannedBytes=" + report.scannedBytes());
    }
}
