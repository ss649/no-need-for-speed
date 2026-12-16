package com.dynamodb.dns;

import java.util.HashMap;
import java.util.Map;

/**
 * Shared repository storing DNS plans produced by the Planner.
 * Supports saving new plans, fetching plans by version, and cleaning up old plans.
 */
public class PlanStore {

    private final Map<Integer, DnsPlan> plans = new HashMap<>();
    private int latestVersion = 0;

    /**
     * Persists a newly generated DNS plan and updates the latest version pointer.
     */
    public synchronized void savePlan(DnsPlan plan) {
        plans.put(plan.getVersion(), plan);
        if (plan.getVersion() > latestVersion) {
            latestVersion = plan.getVersion();
        }
        ControlPlaneLogger.log("PlanStore",
                "Saved " + plan + " (latestVersion=v" + latestVersion + ")");
    }

    public synchronized DnsPlan getPlan(int version) {
        return plans.get(version);
    }

    public synchronized DnsPlan getLatestPlan() {
        if (latestVersion == 0) {
            return null;
        }
        return plans.get(latestVersion);
    }

    /**
     * Marks all plans strictly older than {@code activeVersion} as CLEANED_UP
     * and clears their endpoint lists.
     *
     * @return the number of plans cleaned up in this pass
     */
    public synchronized int cleanupOlderThan(int activeVersion) {
        int cleanedCount = 0;
        for (DnsPlan plan : plans.values()) {
            if (plan.getVersion() < activeVersion && plan.getState() != DnsPlan.PlanState.CLEANED_UP) {
                plan.markCleanedUp();
                cleanedCount++;
                ControlPlaneLogger.log("PlanStore",
                        "Cleanup marked v" + plan.getVersion() + " as CLEANED_UP (endpoints cleared)");
            }
        }
        return cleanedCount;
    }
}
