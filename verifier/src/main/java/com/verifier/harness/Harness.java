package com.verifier.harness;

import com.verifier.typestate.TypestateSpec.PlanTypestate;
import com.verifier.typestate.TypestateSpec.RecordTypestate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Closed-world harness: which threads run concurrently and the initial shared state.
 *
 * Int fields of a thread object may be fixed (a value) or symbolic (null), in which
 * case Spacer may pick any existing plan version for them. This means the solver
 * searches over thread configurations as well as interleavings.
 */
public final class Harness {

    public record ThreadSpec(
            String name,
            String className,
            Map<String, Integer> intFields,
            Map<String, String> lockFieldOverrides) {
        public ThreadSpec(String name, String className, Map<String, Integer> intFields) {
            this(name, className, intFields, Map.of());
        }
    }

    private final List<ThreadSpec> threads;
    private final int initialActiveVersion;
    private final RecordTypestate initialHealth;
    private final LinkedHashMap<Integer, PlanTypestate> initialPlans;

    public Harness(List<ThreadSpec> threads, int initialActiveVersion, RecordTypestate initialHealth,
                   LinkedHashMap<Integer, PlanTypestate> initialPlans) {
        this.threads = List.copyOf(threads);
        this.initialActiveVersion = initialActiveVersion;
        this.initialHealth = initialHealth;
        this.initialPlans = new LinkedHashMap<>(initialPlans);
    }

    /**
     * The outage setting: v1 is live, the Planner has already produced v2 and v3, and
     * two independent Enactors (no cross-instance coordination) each pick some plan.
     */
    public static Harness dnsOutage(String enactorClass) {
        Map<String, Integer> symbolicTarget = new LinkedHashMap<>();
        symbolicTarget.put("targetVersion", null);

        LinkedHashMap<Integer, PlanTypestate> plans = new LinkedHashMap<>();
        plans.put(1, PlanTypestate.ACTIVE);
        plans.put(2, PlanTypestate.CREATED);
        plans.put(3, PlanTypestate.CREATED);

        return new Harness(
                List.of(new ThreadSpec("Enactor-A", enactorClass, symbolicTarget),
                        new ThreadSpec("Enactor-B", enactorClass, symbolicTarget)),
                1, RecordTypestate.VALID, plans);
    }

    /**
     * Generic two-thread harness for arbitrary Runnable classes (no DynamoDB fields).
     */
    public static Harness twoThreads(String className) {
        return new Harness(
                List.of(new ThreadSpec("Thread-A", className, Map.of()),
                        new ThreadSpec("Thread-B", className, Map.of())),
                0, RecordTypestate.UNINITIALIZED, new LinkedHashMap<>());
    }

    /**
     * Pairs two distinct Runnable classes running concurrently (e.g., WorkerA and WorkerB).
     */
    public static Harness pair(String classA, String classB) {
        return new Harness(
                List.of(new ThreadSpec("Thread-A", classA, Map.of()),
                        new ThreadSpec("Thread-B", classB, Map.of())),
                0, RecordTypestate.UNINITIALIZED, new LinkedHashMap<>());
    }

    public List<ThreadSpec> threads() { return threads; }
    public int initialActiveVersion() { return initialActiveVersion; }
    public RecordTypestate initialHealth() { return initialHealth; }
    public LinkedHashMap<Integer, PlanTypestate> initialPlans() { return initialPlans; }
    public List<Integer> planVersions() { return List.copyOf(initialPlans.keySet()); }
}
