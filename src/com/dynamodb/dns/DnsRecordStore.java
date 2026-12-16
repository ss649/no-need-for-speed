package com.dynamodb.dns;

import java.util.ArrayList;
import java.util.List;

/**
 * Simulated Route 53 DNS record store for a regional DynamoDB endpoint.
 * Intentionally models non-atomic check-then-act vulnerability when Enactors
 * perform freshness checks separately from applying records.
 */
public class DnsRecordStore {

    public enum RecordHealth {
        UNINITIALIZED,
        VALID,
        EMPTY_OR_INVALID
    }

    /**
     * Immutable point-in-time view of the live DNS record.
     */
    public static class Snapshot {
        private final String domainName;
        private final int activeVersion;
        private final List<String> endpoints;
        private final RecordHealth health;

        public Snapshot(String domainName, int activeVersion, List<String> endpoints, RecordHealth health) {
            this.domainName = domainName;
            this.activeVersion = activeVersion;
            this.endpoints = new ArrayList<>(endpoints);
            this.health = health;
        }

        public String getDomainName() {
            return domainName;
        }

        public int getActiveVersion() {
            return activeVersion;
        }

        public List<String> getEndpoints() {
            return new ArrayList<>(endpoints);
        }

        public RecordHealth getHealth() {
            return health;
        }

        @Override
        public String toString() {
            return domainName + " [version=v" + activeVersion + ", health=" + health
                    + ", endpoints=" + endpoints + "]";
        }
    }

    private final String domainName;
    private int activeVersion = 0;
    private final List<String> activeEndpoints = new ArrayList<>();
    private RecordHealth health = RecordHealth.UNINITIALIZED;

    public DnsRecordStore(String domainName) {
        this.domainName = domainName;
    }

    public synchronized int getActiveVersion() {
        return activeVersion;
    }

    /**
     * Applies the given plan to the live DNS record without re-checking freshness.
     * If the plan has already been cleaned up (empty endpoints), the DNS record
     * becomes EMPTY_OR_INVALID, modeling the outage state.
     */
    public synchronized void applyRecord(DnsPlan plan) {
        List<String> newEndpoints = plan.getEndpoints();
        DnsPlan.PlanState planState = plan.getState();

        this.activeVersion = plan.getVersion();
        this.activeEndpoints.clear();
        this.activeEndpoints.addAll(newEndpoints);

        if (planState == DnsPlan.PlanState.CLEANED_UP || this.activeEndpoints.isEmpty()) {
            this.health = RecordHealth.EMPTY_OR_INVALID;
        } else {
            this.health = RecordHealth.VALID;
            plan.markActive();
        }

        ControlPlaneLogger.log("DnsRecordStore",
                "Applied v" + activeVersion + " (planState=" + planState + ") -> " + getSnapshot());
    }

    /**
     * FIXED variant: atomically re-checks freshness and plan validity inside the
     * same critical section as the write (compare-and-set on the version).
     * Rejects plans that are no longer newer than the live record, or that have
     * already been cleaned up / have no endpoints.
     *
     * @return true if the plan was applied, false if it was rejected
     */
    public synchronized boolean applyRecordIfNewer(DnsPlan plan) {
        DnsPlan.PlanState planState = plan.getState();
        List<String> newEndpoints = plan.getEndpoints();

        if (plan.getVersion() <= this.activeVersion) {
            ControlPlaneLogger.log("DnsRecordStore",
                    "REJECTED v" + plan.getVersion() + ": not newer than active v" + activeVersion
                            + " (atomic version check)");
            return false;
        }
        if (planState == DnsPlan.PlanState.CLEANED_UP || newEndpoints.isEmpty()) {
            ControlPlaneLogger.log("DnsRecordStore",
                    "REJECTED v" + plan.getVersion() + ": plan is " + planState + " / has no endpoints");
            return false;
        }

        this.activeVersion = plan.getVersion();
        this.activeEndpoints.clear();
        this.activeEndpoints.addAll(newEndpoints);
        this.health = RecordHealth.VALID;
        plan.markActive();

        ControlPlaneLogger.log("DnsRecordStore",
                "Atomically applied v" + activeVersion + " -> " + getSnapshot());
        return true;
    }

    public synchronized Snapshot getSnapshot() {
        return new Snapshot(domainName, activeVersion, activeEndpoints, health);
    }
}
