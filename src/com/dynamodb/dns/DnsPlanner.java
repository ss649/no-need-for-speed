package com.dynamodb.dns;

import java.util.List;

/**
 * Models the DynamoDB DNS Planner that generates monotonically versioned DNS plans
 * and persists them to the PlanStore.
 */
public class DnsPlanner {

    private final PlanStore planStore;

    public DnsPlanner(PlanStore planStore) {
        this.planStore = planStore;
    }

    /**
     * Creates and saves a new DNS plan with the specified version and endpoint IPs.
     */
    public DnsPlan publishPlan(int version, List<String> endpoints) {
        ControlPlaneLogger.log("Planner",
                "Generating DNS plan v" + version + " with endpoints=" + endpoints);
        DnsPlan plan = new DnsPlan(version, endpoints);
        planStore.savePlan(plan);
        return plan;
    }
}
