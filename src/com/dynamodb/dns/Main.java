package com.dynamodb.dns;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point demonstrating both a normal DynamoDB DNS control-plane update
 * and the TOCTOU + cleanup race condition inspired by the October 2025 AWS us-east-1 outage.
 */
public class Main {

    private static final String DOMAIN = "dynamodb.us-east-1.amazonaws.com";

    public static void main(String[] args) throws InterruptedException {
        String mode = args.length > 0 ? args[0].toLowerCase() : "both";

        if ("normal".equals(mode) || "both".equals(mode) || "all".equals(mode)) {
            runNormalScenario();
        }
        if ("race".equals(mode) || "both".equals(mode) || "all".equals(mode)) {
            runRaceConditionScenario();
        }
        if ("fixed".equals(mode) || "all".equals(mode)) {
            runFixedScenario();
        }
    }

    /**
     * Normal execution: Planner publishes v1 and v2 sequentially, and Enactors
     * apply them without overlapping check-and-apply stalls.
     */
    private static void runNormalScenario() throws InterruptedException {
        ControlPlaneLogger.reset();
        ControlPlaneLogger.banner("SCENARIO 1: NORMAL DNS CONTROL PLANE EXECUTION");

        PlanStore planStore = new PlanStore();
        DnsRecordStore dnsRecordStore = new DnsRecordStore(DOMAIN);
        DnsPlanner planner = new DnsPlanner(planStore);

        // Publish and apply v1
        planner.publishPlan(1, Arrays.asList("10.0.1.10", "10.0.1.11"));
        Thread enactorA = new Thread(new DnsEnactor("Enactor-A", planStore, dnsRecordStore, 1), "Enactor-A");
        enactorA.start();
        enactorA.join();

        // Publish and apply v2
        planner.publishPlan(2, Arrays.asList("10.0.2.10", "10.0.2.11"));
        Thread enactorB = new Thread(new DnsEnactor("Enactor-B", planStore, dnsRecordStore, 2), "Enactor-B");
        enactorB.start();
        enactorB.join();

        DnsRecordStore.Snapshot finalSnapshot = dnsRecordStore.getSnapshot();
        ControlPlaneLogger.log("Main", "FINAL DNS STATE: " + finalSnapshot);
    }

    /**
     * Race-condition execution:
     * 1. Baseline v1 is active in DnsRecordStore.
     * 2. Planner publishes v2; Enactor-A passes freshness check (v2 > v1) and stalls.
     * 3. Planner publishes v3; Enactor-B applies v3 and cleans up v2 (clearing its endpoints).
     * 4. Enactor-A wakes up and applies the cleaned-up v2 plan, clobbering DnsRecordStore
     *    with an empty endpoint list (EMPTY_OR_INVALID).
     */
    private static void runRaceConditionScenario() throws InterruptedException {
        ControlPlaneLogger.reset();
        ControlPlaneLogger.banner("SCENARIO 2: RACE CONDITION (STALE ENACTOR + CLEANUP CLOBBER)");

        PlanStore planStore = new PlanStore();
        DnsRecordStore dnsRecordStore = new DnsRecordStore(DOMAIN);
        DnsPlanner planner = new DnsPlanner(planStore);

        // Baseline v1
        planner.publishPlan(1, Arrays.asList("10.0.1.10", "10.0.1.11"));
        Thread initEnactor = new Thread(new DnsEnactor("Enactor-Init", planStore, dnsRecordStore, 1), "Enactor-Init");
        initEnactor.start();
        initEnactor.join();

        // Planner publishes v2
        planner.publishPlan(2, Arrays.asList("10.0.2.10", "10.0.2.11"));

        // Enactor-A starts for v2 and stalls right after passing freshness check
        CountDownLatch enactorAStalled = new CountDownLatch(1);
        CountDownLatch resumeEnactorA = new CountDownLatch(1);
        Thread enactorA = new Thread(
                new DnsEnactor("Enactor-A", planStore, dnsRecordStore, 2, enactorAStalled, resumeEnactorA),
                "Enactor-A");
        enactorA.start();
        enactorAStalled.await();

        // While Enactor-A is stalled, Planner publishes v3 and Enactor-B applies v3 + runs cleanup
        planner.publishPlan(3, Arrays.asList("10.0.3.10", "10.0.3.11"));
        Thread enactorB = new Thread(new DnsEnactor("Enactor-B", planStore, dnsRecordStore, 3), "Enactor-B");
        enactorB.start();
        enactorB.join();

        // Wake delayed Enactor-A: it applies stale/cleaned-up v2 without re-checking freshness
        resumeEnactorA.countDown();
        enactorA.join();

        DnsRecordStore.Snapshot finalSnapshot = dnsRecordStore.getSnapshot();
        ControlPlaneLogger.log("Main", "FINAL DNS STATE: " + finalSnapshot);
        if (finalSnapshot.getHealth() == DnsRecordStore.RecordHealth.EMPTY_OR_INVALID) {
            ControlPlaneLogger.log("Main",
                    "ALERT: RACE CONDITION TRIGGERED - DynamoDB DNS record is EMPTY/INVALID!");
        }
    }

    /**
     * Fixed execution: the exact same interleaving as the race scenario, but using
     * SafeDnsEnactor, whose apply step atomically re-checks freshness. The delayed
     * Enactor-A's stale v2 is rejected and the DNS record stays VALID at v3.
     */
    private static void runFixedScenario() throws InterruptedException {
        ControlPlaneLogger.reset();
        ControlPlaneLogger.banner("SCENARIO 3: FIXED (ATOMIC CHECK-AND-APPLY, SAME INTERLEAVING)");

        PlanStore planStore = new PlanStore();
        DnsRecordStore dnsRecordStore = new DnsRecordStore(DOMAIN);
        DnsPlanner planner = new DnsPlanner(planStore);

        planner.publishPlan(1, Arrays.asList("10.0.1.10", "10.0.1.11"));
        Thread initEnactor = new Thread(
                new SafeDnsEnactor("Enactor-Init", planStore, dnsRecordStore, 1), "Enactor-Init");
        initEnactor.start();
        initEnactor.join();

        planner.publishPlan(2, Arrays.asList("10.0.2.10", "10.0.2.11"));

        CountDownLatch enactorAStalled = new CountDownLatch(1);
        CountDownLatch resumeEnactorA = new CountDownLatch(1);
        Thread enactorA = new Thread(
                new SafeDnsEnactor("Enactor-A", planStore, dnsRecordStore, 2, enactorAStalled, resumeEnactorA),
                "Enactor-A");
        enactorA.start();
        enactorAStalled.await();

        planner.publishPlan(3, Arrays.asList("10.0.3.10", "10.0.3.11"));
        Thread enactorB = new Thread(
                new SafeDnsEnactor("Enactor-B", planStore, dnsRecordStore, 3), "Enactor-B");
        enactorB.start();
        enactorB.join();

        resumeEnactorA.countDown();
        enactorA.join();

        DnsRecordStore.Snapshot finalSnapshot = dnsRecordStore.getSnapshot();
        ControlPlaneLogger.log("Main", "FINAL DNS STATE: " + finalSnapshot);
        if (finalSnapshot.getHealth() == DnsRecordStore.RecordHealth.VALID) {
            ControlPlaneLogger.log("Main", "OK: Fix held - stale plan rejected, DNS record remains VALID.");
        } else {
            ControlPlaneLogger.log("Main", "ALERT: Fix FAILED - DNS record is " + finalSnapshot.getHealth());
        }
    }
}
