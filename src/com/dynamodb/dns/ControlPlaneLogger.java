package com.dynamodb.dns;

/**
 * Thread-safe console logger that prints step-by-step control plane events
 * with monotonic sequence numbers and elapsed timestamps.
 */
public final class ControlPlaneLogger {

    private static long startTimeNanos = System.nanoTime();
    private static int stepCounter = 0;

    private ControlPlaneLogger() {
    }

    /**
     * Resets the sequence counter and elapsed timer for a new scenario run.
     */
    public static synchronized void reset() {
        startTimeNanos = System.nanoTime();
        stepCounter = 0;
    }

    /**
     * Logs a single control-plane event from a named component.
     */
    public static synchronized void log(String component, String message) {
        stepCounter++;
        long elapsedMs = (System.nanoTime() - startTimeNanos) / 1_000_000L;
        System.out.printf("[step=%02d | +%04dms | %-14s] %s%n",
                stepCounter, elapsedMs, component, message);
    }

    /**
     * Prints a section banner to separate scenarios clearly in terminal output.
     */
    public static synchronized void banner(String title) {
        System.out.println();
        System.out.println("========================================================================");
        System.out.println(" " + title);
        System.out.println("========================================================================");
    }
}
