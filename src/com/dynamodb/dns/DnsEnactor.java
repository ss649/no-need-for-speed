package com.dynamodb.dns;

import java.util.concurrent.CountDownLatch;

/**
 * Models a concurrent DynamoDB DNS Enactor worker.
 * Each Enactor fetches a plan, performs a freshness check against DnsRecordStore,
 * applies the plan, and triggers cleanup of older plans.
 */
public class DnsEnactor implements Runnable {

    private final String name;
    private final PlanStore planStore;
    private final DnsRecordStore dnsRecordStore;
    private final int targetVersion;
    private final CountDownLatch stalledAfterCheckLatch;
    private final CountDownLatch resumeApplyLatch;

    /**
     * Creates an Enactor without artificial delay hooks (normal execution).
     */
    public DnsEnactor(String name, PlanStore planStore, DnsRecordStore dnsRecordStore, int targetVersion) {
        this(name, planStore, dnsRecordStore, targetVersion, null, null);
    }

    /**
     * Creates an Enactor with optional coordination latches to deterministically
     * reproduce a delay between the freshness check (TOC) and apply (TOU).
     */
    public DnsEnactor(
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

        // Time-of-Check (TOC): compare plan version against current DNS record version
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

        // Optional delay window between freshness check and DNS apply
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
                    "RESUMED after delay! Proceeding to apply v" + plan.getVersion() + " without re-checking freshness");
        }

        // Time-of-Use (TOU): apply the plan without atomic version verification
        ControlPlaneLogger.log(name, "Applying plan v" + plan.getVersion() + " to DnsRecordStore");
        dnsRecordStore.applyRecord(plan);

        // Post-apply cleanup of older plans
        ControlPlaneLogger.log(name, "Running cleanup for plans older than v" + plan.getVersion());
        int cleaned = planStore.cleanupOlderThan(plan.getVersion());
        ControlPlaneLogger.log(name, "Cleanup finished (cleaned " + cleaned + " older plan(s))");
    }
}
