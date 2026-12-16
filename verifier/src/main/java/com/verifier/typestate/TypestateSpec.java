package com.verifier.typestate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Typestate specification for the DynamoDB DNS model.
 *
 * Two parts:
 *  1. Typestate automata (abstract states) for DnsPlan and the live DNS record.
 *  2. API contracts: for each shared-state method, its precondition on argument
 *     typestates (the "protocol") and its effect on the abstract state.
 *
 * Client code (the Enactor threads) is NOT described here: its control flow is
 * extracted automatically from Jimple by ChcEncoder. The contracts only describe
 * what each store method does, the way a typestate API protocol would.
 */
public final class TypestateSpec {

    public static final String PLAN_CLASS = "com.dynamodb.dns.DnsPlan";
    public static final String RECORD_STORE_CLASS = "com.dynamodb.dns.DnsRecordStore";
    public static final String PLAN_STORE_CLASS = "com.dynamodb.dns.PlanStore";

    /** Mirrors com.dynamodb.dns.DnsPlan.PlanState. CLEANED_UP is terminal. */
    public enum PlanTypestate {
        CREATED(0), ACTIVE(1), SUPERSEDED(2), CLEANED_UP(3);
        public final int code;
        PlanTypestate(int code) { this.code = code; }
        public static String nameOf(long code) {
            for (PlanTypestate s : values()) if (s.code == code) return s.name();
            return "?" + code;
        }
    }

    /** Mirrors com.dynamodb.dns.DnsRecordStore.RecordHealth. EMPTY_OR_INVALID is the error state. */
    public enum RecordTypestate {
        UNINITIALIZED(0), VALID(1), EMPTY_OR_INVALID(2);
        public final int code;
        RecordTypestate(int code) { this.code = code; }
        public static String nameOf(long code) {
            for (RecordTypestate s : values()) if (s.code == code) return s.name();
            return "?" + code;
        }
    }

    // ---------------------------------------------------------------------
    // Symbolic shared state
    // ---------------------------------------------------------------------

    /** Names of the shared (global) state variables in the Horn encoding. */
    public static final class Globals {
        public static final String ACTIVE_VER = "g_activeVer";
        public static final String HEALTH = "g_health";
        /** Ghost flag: set when the live DNS version ever moves backwards. */
        public static final String REGRESSED = "g_regressed";

        private final List<Integer> planVersions;

        public Globals(List<Integer> planVersions) {
            this.planVersions = List.copyOf(planVersions);
        }

        public List<Integer> planVersions() { return planVersions; }

        public String planStateVar(int version) { return "g_plan" + version + "_state"; }

        /** SMT term for "typestate of the plan whose version is {@code ref}". */
        public String planStateOf(String ref) {
            String expr = "(- 1)";
            for (int i = planVersions.size() - 1; i >= 0; i--) {
                int v = planVersions.get(i);
                expr = "(ite (= " + ref + " " + v + ") " + planStateVar(v) + " " + expr + ")";
            }
            return expr;
        }

        /** SMT term: 1 if {@code ref} names an existing plan version. */
        public String planExists(String ref) {
            StringBuilder sb = new StringBuilder("(or");
            for (int v : planVersions) sb.append(" (= ").append(ref).append(" ").append(v).append(")");
            return sb.append(")").toString();
        }

        public List<String> allVars() {
            List<String> vars = new ArrayList<>();
            vars.add(ACTIVE_VER);
            vars.add(HEALTH);
            vars.add(REGRESSED);
            for (int v : planVersions) vars.add(planStateVar(v));
            return vars;
        }
    }

    // ---------------------------------------------------------------------
    // API contracts
    // ---------------------------------------------------------------------

    /**
     * Abstract effect of one call.
     *
     * @param updates       simultaneous updates to global vars (terms over the pre-state)
     * @param result        term for the return value, or null if unconstrained
     * @param precondition  typestate precondition that must hold at the call, or null
     * @param preconditionDescription human-readable protocol rule
     * @param writesSharedState true if the call mutates shared state (atomicity matters)
     */
    public record Effect(Map<String, String> updates, String result,
                         String precondition, String preconditionDescription,
                         boolean writesSharedState) {}

    @FunctionalInterface
    public interface Contract {
        Effect encode(Globals g, String receiver, List<String> args);
    }

    private final Map<String, Contract> contracts = new LinkedHashMap<>();
    private final Set<String> extraTrackedTypes = new LinkedHashSet<>();
    private final List<SpecLoader.CustomGlobal> customGlobals = new ArrayList<>();
    private final List<String> customBadRules = new ArrayList<>();
    private final boolean hasCustomSpec;

    public TypestateSpec() {
        this(null);
    }

    public TypestateSpec(SpecLoader.LoadedSpec loaded) {
        this.hasCustomSpec = (loaded != null);
        if (loaded != null) {
            extraTrackedTypes.addAll(loaded.trackedTypes());
            customGlobals.addAll(loaded.globals());
            for (SpecLoader.CustomBadRule b : loaded.badRules()) {
                customBadRules.add(b.expr());
            }
            for (SpecLoader.CustomContract cc : loaded.contracts()) {
                contracts.put(key(cc.classFqn(), cc.methodName()), (g, recv, args) -> {
                    Map<String, String> upd = new LinkedHashMap<>();
                    cc.updates().forEach((k, v) -> upd.put(k, substArgs(v, recv, args)));
                    String pre = cc.precondition() != null ? substArgs(cc.precondition(), recv, args) : null;
                    String res = cc.resultExpr() != null ? substArgs(cc.resultExpr(), recv, args) : null;
                    return new Effect(upd, res, pre, cc.preconditionDesc(), cc.writesSharedState());
                });
            }
            return;
        }
        // ---- PlanStore ----
        contracts.put(key(PLAN_STORE_CLASS, "getPlan"), (g, recv, args) ->
                new Effect(Map.of(), "(ite " + g.planExists(args.get(0)) + " " + args.get(0) + " 0)",
                        null, null, false));

        contracts.put(key(PLAN_STORE_CLASS, "cleanupOlderThan"), (g, recv, args) -> {
            Map<String, String> upd = new LinkedHashMap<>();
            for (int v : g.planVersions()) {
                upd.put(g.planStateVar(v), "(ite (< " + v + " " + args.get(0) + ") "
                        + PlanTypestate.CLEANED_UP.code + " " + g.planStateVar(v) + ")");
            }
            return new Effect(upd, null, null, null, true);
        });

        // ---- DnsRecordStore ----
        contracts.put(key(RECORD_STORE_CLASS, "getActiveVersion"), (g, recv, args) ->
                new Effect(Map.of(), Globals.ACTIVE_VER, null, null, false));

        // Non-atomic-with-respect-to-the-caller apply: writes whatever plan it is given.
        contracts.put(key(RECORD_STORE_CLASS, "applyRecord"), (g, recv, args) -> {
            String r = args.get(0);
            String st = g.planStateOf(r);
            String cleaned = "(= " + st + " " + PlanTypestate.CLEANED_UP.code + ")";
            Map<String, String> upd = new LinkedHashMap<>();
            upd.put(Globals.ACTIVE_VER, r);
            upd.put(Globals.HEALTH, "(ite " + cleaned + " " + RecordTypestate.EMPTY_OR_INVALID.code
                    + " " + RecordTypestate.VALID.code + ")");
            upd.put(Globals.REGRESSED, "(ite (< " + r + " " + Globals.ACTIVE_VER + ") 1 " + Globals.REGRESSED + ")");
            for (int v : g.planVersions()) {
                upd.put(g.planStateVar(v), "(ite (and (= " + r + " " + v + ") (not " + cleaned + ")) "
                        + PlanTypestate.ACTIVE.code + " " + g.planStateVar(v) + ")");
            }
            return new Effect(upd, null, "(not " + cleaned + ")",
                    "DnsRecordStore.applyRecord(plan) requires plan typestate != CLEANED_UP", true);
        });

        // Fixed apply: compare-and-set on version + plan validity, inside the monitor.
        contracts.put(key(RECORD_STORE_CLASS, "applyRecordIfNewer"), (g, recv, args) -> {
            String r = args.get(0);
            String st = g.planStateOf(r);
            String ok = "(and (> " + r + " " + Globals.ACTIVE_VER + ") (not (= " + st + " "
                    + PlanTypestate.CLEANED_UP.code + ")))";
            Map<String, String> upd = new LinkedHashMap<>();
            upd.put(Globals.ACTIVE_VER, "(ite " + ok + " " + r + " " + Globals.ACTIVE_VER + ")");
            upd.put(Globals.HEALTH, "(ite " + ok + " " + RecordTypestate.VALID.code + " " + Globals.HEALTH + ")");
            for (int v : g.planVersions()) {
                upd.put(g.planStateVar(v), "(ite (and " + ok + " (= " + r + " " + v + ")) "
                        + PlanTypestate.ACTIVE.code + " " + g.planStateVar(v) + ")");
            }
            return new Effect(upd, "(ite " + ok + " 1 0)", null, null, true);
        });

        // ---- DnsPlan (plan references are tracked by their version number) ----
        contracts.put(key(PLAN_CLASS, "getVersion"), (g, recv, args) ->
                new Effect(Map.of(), recv, null, null, false));
        contracts.put(key(PLAN_CLASS, "getState"), (g, recv, args) ->
                new Effect(Map.of(), recv == null ? null : g.planStateOf(recv), null, null, false));
    }

    public boolean hasCustomSpec() { return hasCustomSpec; }
    public List<SpecLoader.CustomGlobal> customGlobals() { return customGlobals; }
    public List<String> customBadRules() { return customBadRules; }

    public Optional<Contract> contractFor(String classFqn, String methodName) {
        return Optional.ofNullable(contracts.get(key(classFqn, methodName)));
    }

    /** Types whose values are tracked symbolically (ints/booleans and plan references). */
    public boolean isTrackedType(String typeName) {
        if (extraTrackedTypes.contains(typeName)) {
            return true;
        }
        return switch (typeName) {
            case "int", "boolean", "byte", "short", "char", PLAN_CLASS -> true;
            default -> false;
        };
    }

    private static String substArgs(String expr, String recv, List<String> args) {
        String out = expr;
        if (recv != null) {
            out = out.replace("$recv", recv);
        }
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i) != null) {
                out = out.replace("$arg" + i, args.get(i));
            }
        }
        return out;
    }

    private static String key(String cls, String method) {
        return cls + "#" + method;
    }
}
