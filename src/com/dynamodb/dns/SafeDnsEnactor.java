package com.dynamodb.dns;

import java.util.concurrent.CountDownLatch;

/**
 * FIXED DNS Enactor. Same steps and the same optional stall window as
 * {@link DnsEnactor}, but the apply step uses
 * {@link DnsRecordStore#applyRecordIfNewer(DnsPlan)}, which re-checks freshness
 * and plan validity atomically with the write. Cleanup only runs if the apply
 * actually succeeded.
 *
 * The verifier should report this class as SAFE and {@link DnsEnactor} as RACY.
 */
public class SafeDnsEnactor implements Runnable {

    private final String name;
    private final PlanStore planStore;
    private final DnsRecordStore dnsRecordStore;
    private final int targetVersion;
    private final CountDownLatch stalledAfterCheckLatch;
    private final CountDownLatch resumeApplyLatch;

    public SafeDnsEnactor(String name, PlanStore planStore, DnsRecordStore dnsRecordStore, int targetVersion) {
        this(name, planStore, dnsRecordStore, targetVersion, null, null);
    }

    public SafeDnsEnactor(
            String name,
            PlanStore planStore,
            DnsRecordStore dnsRecordStore,
            int targetVersion,
            CountDownLatch stalledAfterCheckLatch,
            CountDownLatch resumeApplyLatch) {
        this.name = name;
        this.planStore = planStore;
        this.dnsRecordStore = dnsRecordStore;
        this.targetVersion = targetVersion;
        this.stalledAfterCheckLatch = stalledAfterCheckLatch;
        this.resumeApplyLatch = resumeApplyLatch;
    }

    @Override
    public void run() {
        ControlPlaneLogger.log(name, "Fetching plan v" + targetVersion + " from PlanStore");
        DnsPlan plan = planStore.getPlan(targetVersion);
        if (plan == null) {
            ControlPlaneLogger.log(name, "Plan v" + targetVersion + " not found; aborting");
            return;
        }

        // Early (advisory) freshness check - kept to mirror DnsEnactor; NOT relied on for safety.
        int currentActiveVersion = dnsRecordStore.getActiveVersion();
        boolean isFresh = plan.getVersion() > currentActiveVersion;
        ControlPlaneLogger.log(name,
                "Freshness check: plan=v" + plan.getVersion()
                        + " > active=v" + currentActiveVersion + " -> "
                        + (isFresh ? "PASSED" : "FAILED (stale)"));
        if (!isFresh) {
            ControlPlaneLogger.log(name, "Skipping stale plan v" + plan.getVersion());
            return;
        }

        // Same delay window as the buggy Enactor
        if (stalledAfterCheckLatch != null && resumeApplyLatch != null) {
            ControlPlaneLogger.log(name,
                    "STALLED after freshness check (simulating GC pause / network delay)...");
            stalledAfterCheckLatch.countDown();
            try {
                resumeApplyLatch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ControlPlaneLogger.log(name, "Interrupted while stalled; aborting");
                return;
            }
            ControlPlaneLogger.log(name,
                    "RESUMED after delay! Attempting ATOMIC apply of v" + plan.getVersion());
        }

        // FIX: check-and-apply happen inside one critical section
        ControlPlaneLogger.log(name, "Atomically applying plan v" + plan.getVersion() + " to DnsRecordStore");
        boolean applied = dnsRecordStore.applyRecordIfNewer(plan);
        if (!applied) {
            ControlPlaneLogger.log(name, "Apply of v" + plan.getVersion() + " rejected; skipping cleanup");
            return;
        }

        ControlPlaneLogger.log(name, "Running cleanup for plans older than v" + plan.getVersion());
        int cleaned = planStore.cleanupOlderThan(plan.getVersion());
        ControlPlaneLogger.log(name, "Cleanup finished (cleaned " + cleaned + " older plan(s))");
    }
}
