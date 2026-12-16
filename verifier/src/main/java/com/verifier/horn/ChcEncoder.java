package com.verifier.horn;

import com.verifier.harness.Harness;
import com.verifier.soot.SootUpAnalyzer;
import com.verifier.typestate.TypestateSpec;
import sootup.core.jimple.basic.Immediate;
import sootup.core.jimple.basic.Local;
import sootup.core.jimple.basic.Value;
import sootup.core.jimple.common.constant.IntConstant;
import sootup.core.jimple.common.constant.NullConstant;
import sootup.core.jimple.common.expr.*;
import sootup.core.jimple.common.ref.JInstanceFieldRef;
import sootup.core.jimple.common.ref.JStaticFieldRef;
import sootup.core.jimple.common.stmt.*;
import sootup.core.jimple.javabytecode.stmt.JEnterMonitorStmt;
import sootup.core.jimple.javabytecode.stmt.JExitMonitorStmt;
import sootup.core.model.SootMethod;
import sootup.core.signatures.FieldSignature;
import sootup.core.signatures.MethodSignature;

import java.util.*;

/**
 * Translates SootUp Jimple CFGs (with bounded inter-procedural inlining,
 * {@code synchronized} monitor tracking, shared field reads/writes, and
 * optional {@link TypestateSpec} contracts) into Constrained Horn Clauses.
 */
public final class ChcEncoder {

    public enum CheckMode {
        ALL,
        PROTOCOL,
        DATARACE
    }

    public record Condition(
            int id,
            String kind,
            String description,
            String rulePremise
    ) {}

    public record EncodedProgram(
            String smt2Script,
            String baseSmt2Script,
            List<Condition> conditions,
            int totalConditionsDiscovered,
            List<String> invParamNames,
            List<ThreadInfo> threads,
            TypestateSpec.Globals globals
    ) {
        public String smt2ForQuery(String queryRel) {
            return baseSmt2Script + "\n(query " + queryRel + " :print-certificate true)\n";
        }
    }

    public record ThreadInfo(
            int index,
            String name,
            String className,
            int pcParamIndex,
            int donePc,
            Map<Integer, String> pcDescriptions
    ) {}

    private final SootUpAnalyzer analyzer;
    private final TypestateSpec spec;

    public ChcEncoder(SootUpAnalyzer analyzer, TypestateSpec spec) {
        this.analyzer = analyzer;
        this.spec = spec;
    }

    public EncodedProgram encode(Harness harness) {
        return encode(harness, CheckMode.ALL, 0);
    }

    public EncodedProgram encode(Harness harness, CheckMode checkMode) {
        return encode(harness, checkMode, 0);
    }

    public EncodedProgram encode(Harness harness, CheckMode checkMode, int maxConditions) {
        return encode(harness, checkMode, maxConditions, false);
    }

    public EncodedProgram encode(Harness harness, CheckMode checkMode, int maxConditions, boolean spuriousWakeups) {
        // 1. Build inlined CFGs for each thread and discover shared fields, locks, and contracts
        List<ThreadCfg> threadCfgs = new ArrayList<>();
        Set<String> discoveredGlobals = new LinkedHashSet<>();
        Set<String> waitLockKeys = new LinkedHashSet<>();
        boolean usesTypestateContracts = false;

        for (int i = 0; i < harness.threads().size(); i++) {
            Harness.ThreadSpec ts = harness.threads().get(i);
            ThreadCfg tc = extractThreadCfg(i, ts, discoveredGlobals, waitLockKeys);
            if (tc.usesContracts) {
                usesTypestateContracts = true;
            }
            threadCfgs.add(tc);
        }

        for (String wk : waitLockKeys) {
            discoveredGlobals.add(lockVar(wk));
            discoveredGlobals.add(lockDepthVar(wk));
            for (int i = 0; i < threadCfgs.size(); i++) {
                discoveredGlobals.add(waitVar(wk, i));
                discoveredGlobals.add(waitDepthVar(wk, i));
            }
        }

        boolean includeDemoGlobals = usesTypestateContracts && !spec.hasCustomSpec();
        TypestateSpec.Globals globals = new TypestateSpec.Globals(
                includeDemoGlobals ? harness.planVersions() : List.of());

        // 2. Build ordered Inv(...) parameter list
        List<String> invParams = new ArrayList<>();
        if (includeDemoGlobals) {
            invParams.addAll(globals.allVars());
        }
        if (spec.hasCustomSpec()) {
            for (var cg : spec.customGlobals()) {
                invParams.add(cg.name());
            }
        }
        invParams.addAll(discoveredGlobals);

        for (ThreadCfg tc : threadCfgs) {
            buildAndContractTransitions(tc, globals, threadCfgs.size(), spuriousWakeups);
        }

        List<ThreadInfo> threadInfos = new ArrayList<>();
        for (ThreadCfg tc : threadCfgs) {
            int pcIdx = invParams.size();
            invParams.add(tc.pcVar());
            invParams.addAll(tc.stateVars());
            threadInfos.add(new ThreadInfo(
                    tc.index, tc.spec.name(), tc.spec.className(),
                    pcIdx, tc.donePc, tc.pcDescriptions));
        }

        // 3. Emit SMT-LIB2 Horn script
        StringBuilder smt = new StringBuilder();
        smt.append("; Auto-generated by ChcEncoder from SootUp Jimple CFGs\n");
        smt.append("(set-logic HORN)\n\n");

        smt.append("(declare-rel Inv (");
        for (int i = 0; i < invParams.size(); i++) {
            if (i > 0) smt.append(' ');
            smt.append("Int");
        }
        smt.append("))\n");
        smt.append("(declare-rel Bad ())\n\n");

        for (String p : invParams) {
            smt.append("(declare-var ").append(p).append(" Int)\n");
        }
        smt.append("\n");

        emitInitRule(smt, harness, globals, includeDemoGlobals, discoveredGlobals, threadCfgs, invParams);

        for (ThreadCfg tc : threadCfgs) {
            emitThreadTransitions(smt, tc, invParams);
        }

        // Collect all Bad conditions (protocol, throw, custom spec, deadlock, datarace)
        List<Condition> allConditions = new ArrayList<>();
        String invAll = invCall(invParams, Map.of());
        boolean checkProtocol = (checkMode == CheckMode.ALL || checkMode == CheckMode.PROTOCOL);
        boolean checkDataRace = (checkMode == CheckMode.ALL || checkMode == CheckMode.DATARACE);

        if (checkProtocol) {
            for (ThreadCfg tc : threadCfgs) {
                for (BadCheck b : tc.badChecks) {
                    StringBuilder prem = new StringBuilder("(and ").append(invAll)
                            .append(" (= ").append(tc.pcVar()).append(' ').append(b.pc()).append(')');
                    if (!"true".equals(b.guard())) {
                        prem.append(' ').append(b.guard());
                    }
                    prem.append(')');
                    allConditions.add(new Condition(
                            allConditions.size(), b.kind(),
                            tc.spec.name() + ": " + b.description(), prem.toString()));
                }
            }
            if (includeDemoGlobals) {
                allConditions.add(new Condition(
                        allConditions.size(), "PROTOCOL",
                        "DnsRecordStore reached EMPTY_OR_INVALID",
                        "(and " + invAll + " (= " + TypestateSpec.Globals.HEALTH + " "
                                + TypestateSpec.RecordTypestate.EMPTY_OR_INVALID.code + "))"));
                allConditions.add(new Condition(
                        allConditions.size(), "PROTOCOL",
                        "DnsRecordStore version regressed",
                        "(and " + invAll + " (= " + TypestateSpec.Globals.REGRESSED + " 1))"));
            }
            if (spec.hasCustomSpec()) {
                for (String badExpr : spec.customBadRules()) {
                    allConditions.add(new Condition(
                            allConditions.size(), "PROTOCOL",
                            "Custom spec violation: " + badExpr,
                            "(and " + invAll + " " + badExpr + ")"));
                }
            }
        }

        // Deadlock checks (nested lock cycle + waiter-list / missed-signal deadlocks)
        collectDeadlockConditions(allConditions, threadCfgs, invAll);
        collectWaitDeadlockConditions(allConditions, threadCfgs, invAll);

        if (checkDataRace) {
            collectDataRaceConditions(allConditions, threadCfgs, invAll);
        }

        int totalDiscovered = allConditions.size();
        List<Condition> activeConditions = (maxConditions > 0 && allConditions.size() > maxConditions)
                ? new ArrayList<>(allConditions.subList(0, maxConditions))
                : allConditions;

        for (Condition c : activeConditions) {
            smt.append("(declare-rel Bad_").append(c.id()).append(" ())\n");
        }
        smt.append('\n');

        for (Condition c : activeConditions) {
            smt.append("; [").append(c.kind()).append("] ").append(c.description()).append('\n');
            smt.append("(rule (=> ").append(c.rulePremise()).append(" Bad_").append(c.id()).append("))\n");
            smt.append("(rule (=> ").append(c.rulePremise()).append(" Bad))\n");
        }
        smt.append('\n');

        String baseSmt = smt.toString();
        String fullSmt = baseSmt + "(query Bad :print-certificate true)\n";
        return new EncodedProgram(fullSmt, baseSmt, activeConditions, totalDiscovered, invParams, threadInfos, globals);
    }

    // ---------------------------------------------------------------------
    // CFG extraction & shared-state discovery
    // ---------------------------------------------------------------------

    private static final class ThreadCfg {
        final int index;
        final Harness.ThreadSpec spec;
        final InlinedCfg inlined;
        final List<String> trackedLocals = new ArrayList<>();
        final List<String> trackedFields = new ArrayList<>();
        final Map<Integer, Integer> cutpointPc = new LinkedHashMap<>(); // node.id -> pc
        final Map<Integer, String> pcDescriptions = new LinkedHashMap<>();
        final List<Integer> cutpointNodes = new ArrayList<>();
        final List<Transition> transitions = new ArrayList<>();
        final List<BadCheck> badChecks = new ArrayList<>();
        final Map<Integer, Set<String>> pcReads = new LinkedHashMap<>();
        final Map<Integer, Set<String>> pcWrites = new LinkedHashMap<>();
        final Map<Integer, String> pcMonitorWait = new LinkedHashMap<>();
        final Map<Integer, String> pcWaitSetWait = new LinkedHashMap<>();
        final Map<String, String> lockOrigins = new LinkedHashMap<>();
        boolean usesContracts = false;
        int donePc;

        ThreadCfg(int index, Harness.ThreadSpec spec, InlinedCfg inlined) {
            this.index = index;
            this.spec = spec;
            this.inlined = inlined;
            this.trackedLocals.addAll(inlined.trackedLocals);
        }

        String prefix() { return "t" + index + "_"; }
        String pcVar() { return prefix() + "pc"; }
        String localVar(String name) { return prefix() + sanitize(name); }
        String fieldVar(String name) { return prefix() + "f_" + sanitize(name); }

        List<String> stateVars() {
            List<String> vars = new ArrayList<>();
            for (String f : trackedFields) vars.add(fieldVar(f));
            for (String l : trackedLocals) vars.add(localVar(l));
            return vars;
        }
    }

    private ThreadCfg extractThreadCfg(
            int threadIdx,
            Harness.ThreadSpec ts,
            Set<String> discoveredGlobals,
            Set<String> waitLockKeys
    ) {
        var optClass = analyzer.loadClass(ts.className());
        if (optClass.isEmpty()) {
            throw new IllegalArgumentException("Class not found: " + ts.className());
        }
        SootMethod runMethod = optClass.get().getMethods().stream()
                .filter(m -> m.getName().equals("run") && m.hasBody())
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No concrete run() in " + ts.className()));

        InlinedCfg inlined = InlinedCfg.build(runMethod, analyzer, spec);
        ThreadCfg tc = new ThreadCfg(threadIdx, ts, inlined);
        tc.trackedFields.addAll(ts.intFields().keySet());
        resolveLockOrigins(tc);

        // BFS over inlined nodes from entryId
        List<Integer> reachableIds = new ArrayList<>();
        Set<Integer> visited = new LinkedHashSet<>();
        Deque<Integer> q = new ArrayDeque<>();
        q.add(inlined.entryId);
        visited.add(inlined.entryId);
        while (!q.isEmpty()) {
            int id = q.poll();
            reachableIds.add(id);
            for (int succ : inlined.nodes.get(id).succs) {
                if (visited.add(succ)) q.add(succ);
            }
        }

        // Discover shared fields, locks, and cutpoints
        for (int id : reachableIds) {
            InlinedCfg.Node n = inlined.nodes.get(id);
            if (n.kind == InlinedCfg.Kind.MONITOR_ENTER || n.kind == InlinedCfg.Kind.MONITOR_EXIT) {
                String lKey = monitorKeyForNode(n, tc);
                discoveredGlobals.add(lockVar(lKey));
                discoveredGlobals.add(lockDepthVar(lKey));
            } else if (n.kind == InlinedCfg.Kind.WAIT_ENTER || n.kind == InlinedCfg.Kind.WAIT_RESUME
                    || n.kind == InlinedCfg.Kind.NOTIFY || n.kind == InlinedCfg.Kind.NOTIFY_ALL) {
                waitLockKeys.add(monitorKeyForNode(n, tc));
            } else if (n.kind == InlinedCfg.Kind.STMT) {
                if (isSharedContractCall(n.stmt)) {
                    tc.usesContracts = true;
                }
                if (n.stmt instanceof JEnterMonitorStmt || n.stmt instanceof JExitMonitorStmt) {
                    String lKey = monitorKeyForNode(n, tc);
                    discoveredGlobals.add(lockVar(lKey));
                    discoveredGlobals.add(lockDepthVar(lKey));
                }
                String sharedField = sharedFieldVar(n, tc);
                if (sharedField != null) {
                    discoveredGlobals.add(sharedField);
                }
            }

            boolean isCutpoint = (id == inlined.entryId)
                    || isYieldNode(n, tc);
            if (isCutpoint) {
                int pc = tc.cutpointNodes.size();
                tc.cutpointPc.put(id, pc);
                tc.cutpointNodes.add(id);
                tc.pcDescriptions.put(pc, summarizeNode(n));
                recordFieldAccess(n, tc, pc);
                recordMonitorWait(n, tc, pc);
                if (n.kind == InlinedCfg.Kind.WAIT_RESUME) {
                    tc.pcWaitSetWait.put(pc, monitorKeyForNode(n, tc));
                }
            }
        }
        tc.donePc = tc.cutpointNodes.size();
        tc.pcDescriptions.put(tc.donePc, "DONE (returned)");
        return tc;
    }

    private boolean isYieldNode(InlinedCfg.Node n, ThreadCfg tc) {
        if (n.kind == InlinedCfg.Kind.MONITOR_ENTER || n.kind == InlinedCfg.Kind.MONITOR_EXIT
                || n.kind == InlinedCfg.Kind.WAIT_ENTER || n.kind == InlinedCfg.Kind.WAIT_RESUME
                || n.kind == InlinedCfg.Kind.NOTIFY || n.kind == InlinedCfg.Kind.NOTIFY_ALL) {
            return true;
        }
        if (n.kind != InlinedCfg.Kind.STMT) {
            return false;
        }
        Stmt s = n.stmt;
        if ((s instanceof JReturnVoidStmt || s instanceof JReturnStmt) && n.succs.isEmpty()) {
            return true;
        }
        if (s instanceof JThrowStmt) {
            return true;
        }
        if (s instanceof JEnterMonitorStmt || s instanceof JExitMonitorStmt) {
            return true;
        }
        if (s instanceof JIfStmt ifStmt && isTrackedCondition(ifStmt, n.scope, tc)) {
            return true;
        }
        if (isSharedContractCall(s)) {
            return true;
        }
        return sharedFieldVar(n, tc) != null;
    }

    private void recordFieldAccess(InlinedCfg.Node n, ThreadCfg tc, int pc) {
        if (n.kind != InlinedCfg.Kind.STMT || !(n.stmt instanceof JAssignStmt ja)) {
            return;
        }
        if (ja.getLeftOp() instanceof JInstanceFieldRef ifr) {
            String f = sharedInstanceFieldVar(ifr, n.scope, tc);
            if (f != null) tc.pcWrites.computeIfAbsent(pc, k -> new LinkedHashSet<>()).add(f);
        } else if (ja.getLeftOp() instanceof JStaticFieldRef sfr && spec.isTrackedType(sfr.getType().toString())) {
            tc.pcWrites.computeIfAbsent(pc, k -> new LinkedHashSet<>()).add(staticFieldVar(sfr.getFieldSignature()));
        }
        if (ja.getRightOp() instanceof JInstanceFieldRef ifr) {
            String f = sharedInstanceFieldVar(ifr, n.scope, tc);
            if (f != null) tc.pcReads.computeIfAbsent(pc, k -> new LinkedHashSet<>()).add(f);
        } else if (ja.getRightOp() instanceof JStaticFieldRef sfr && spec.isTrackedType(sfr.getType().toString())) {
            tc.pcReads.computeIfAbsent(pc, k -> new LinkedHashSet<>()).add(staticFieldVar(sfr.getFieldSignature()));
        }
    }

    private void recordMonitorWait(InlinedCfg.Node n, ThreadCfg tc, int pc) {
        if (n.kind == InlinedCfg.Kind.MONITOR_ENTER
                || (n.kind == InlinedCfg.Kind.STMT && n.stmt instanceof JEnterMonitorStmt)) {
            tc.pcMonitorWait.put(pc, lockVar(monitorKeyForNode(n, tc)));
        }
    }

    private void collectWaitDeadlockConditions(
            List<Condition> out,
            List<ThreadCfg> threadCfgs,
            String invAll
    ) {
        for (int i = 0; i < threadCfgs.size(); i++) {
            ThreadCfg ti = threadCfgs.get(i);
            int tidI = i + 1;
            for (var wI : ti.pcWaitSetWait.entrySet()) {
                int pcI = wI.getKey();
                String lKeyI = wI.getValue();
                for (int j = 0; j < threadCfgs.size(); j++) {
                    if (i == j) continue;
                    ThreadCfg tj = threadCfgs.get(j);
                    // Case A1: Ti is waiting on lKeyI and Tj has already finished (missed signal)
                    String premDone = "(and " + invAll
                            + " (= " + ti.pcVar() + " " + pcI + ")"
                            + " (= " + waitVar(lKeyI, i) + " 1)"
                            + " (= " + tj.pcVar() + " " + tj.donePc + "))";
                    out.add(new Condition(
                            out.size(), "WAIT_DEADLOCK",
                            "Missed signal / permanent wait: " + ti.spec.name() + "@pc=" + pcI
                                    + " waiting on " + lKeyI + " after " + tj.spec.name() + " finished",
                            premDone));

                    // Case A2: Both Ti and Tj are waiting in wait-sets (mutual wait deadlock)
                    if (i < j) {
                        for (var wJ : tj.pcWaitSetWait.entrySet()) {
                            String premBoth = "(and " + invAll
                                    + " (= " + ti.pcVar() + " " + pcI + ")"
                                    + " (= " + waitVar(lKeyI, i) + " 1)"
                                    + " (= " + tj.pcVar() + " " + wJ.getKey() + ")"
                                    + " (= " + waitVar(wJ.getValue(), j) + " 1))";
                            out.add(new Condition(
                                    out.size(), "WAIT_DEADLOCK",
                                    "Mutual wait deadlock: " + ti.spec.name() + "@pc=" + pcI
                                            + " (waiting on " + lKeyI + ") and "
                                            + tj.spec.name() + "@pc=" + wJ.getKey()
                                            + " (waiting on " + wJ.getValue() + ")",
                                    premBoth));
                        }
                    }

                    // Case B: Ti is waiting in wait-set while holding an outer lock needed by Tj
                    for (var mJ : tj.pcMonitorWait.entrySet()) {
                        String lockWantJ = mJ.getValue();
                        String premHybrid = "(and " + invAll
                                + " (= " + ti.pcVar() + " " + pcI + ")"
                                + " (= " + waitVar(lKeyI, i) + " 1)"
                                + " (= " + tj.pcVar() + " " + mJ.getKey() + ")"
                                + " (= " + lockWantJ + " " + tidI + "))";
                        out.add(new Condition(
                                out.size(), "WAIT_DEADLOCK",
                                "Nested lock + wait deadlock: " + ti.spec.name() + "@pc=" + pcI
                                        + " waiting on " + lKeyI + " while holding " + lockWantJ
                                        + " needed by " + tj.spec.name() + "@pc=" + mJ.getKey(),
                                premHybrid));
                    }
                }
            }
        }
    }

    private void collectDeadlockConditions(
            List<Condition> out,
            List<ThreadCfg> threadCfgs,
            String invAll
    ) {
        for (int i = 0; i < threadCfgs.size(); i++) {
            ThreadCfg ti = threadCfgs.get(i);
            int tidI = i + 1;
            for (int j = i + 1; j < threadCfgs.size(); j++) {
                ThreadCfg tj = threadCfgs.get(j);
                int tidJ = j + 1;
                for (var eI : ti.pcMonitorWait.entrySet()) {
                    String lockWantI = eI.getValue();
                    for (var eJ : tj.pcMonitorWait.entrySet()) {
                        String lockWantJ = eJ.getValue();
                        if (lockWantI.equals(lockWantJ)) continue;
                        // Circular wait: Ti wants lockWantI (held by Tj) while Tj wants lockWantJ (held by Ti)
                        String prem = "(and " + invAll
                                + " (= " + ti.pcVar() + " " + eI.getKey() + ")"
                                + " (= " + tj.pcVar() + " " + eJ.getKey() + ")"
                                + " (= " + lockWantI + " " + tidJ + ")"
                                + " (= " + lockWantJ + " " + tidI + "))";
                        out.add(new Condition(
                                out.size(), "DEADLOCK",
                                "Nested lock deadlock between " + ti.spec.name() + "@pc=" + eI.getKey()
                                        + " (waiting for " + lockWantI + ") and "
                                        + tj.spec.name() + "@pc=" + eJ.getKey()
                                        + " (waiting for " + lockWantJ + ")",
                                prem));
                    }
                }
            }
        }
    }

    private void collectDataRaceConditions(
            List<Condition> out,
            List<ThreadCfg> threadCfgs,
            String invAll
    ) {
        for (int i = 0; i < threadCfgs.size(); i++) {
            ThreadCfg ti = threadCfgs.get(i);
            for (int j = i + 1; j < threadCfgs.size(); j++) {
                ThreadCfg tj = threadCfgs.get(j);
                for (int pcI = 0; pcI < ti.donePc; pcI++) {
                    Set<String> wI = ti.pcWrites.getOrDefault(pcI, Set.of());
                    Set<String> rI = ti.pcReads.getOrDefault(pcI, Set.of());
                    if (wI.isEmpty() && rI.isEmpty()) continue;

                    for (int pcJ = 0; pcJ < tj.donePc; pcJ++) {
                        Set<String> wJ = tj.pcWrites.getOrDefault(pcJ, Set.of());
                        Set<String> rJ = tj.pcReads.getOrDefault(pcJ, Set.of());
                        if (wJ.isEmpty() && rJ.isEmpty()) continue;

                        Set<String> conflicting = new LinkedHashSet<>();
                        for (String f : wI) {
                            if (wJ.contains(f) || rJ.contains(f)) conflicting.add(f);
                        }
                        for (String f : wJ) {
                            if (rI.contains(f)) conflicting.add(f);
                        }
                        if (!conflicting.isEmpty()) {
                            String prem = "(and " + invAll
                                    + " (= " + ti.pcVar() + " " + pcI + ")"
                                    + " (= " + tj.pcVar() + " " + pcJ + "))";
                            out.add(new Condition(
                                    out.size(), "DATARACE",
                                    "Data race on " + conflicting + " ("
                                            + ti.spec.name() + "@pc=" + pcI + " vs "
                                            + tj.spec.name() + "@pc=" + pcJ + ")",
                                    prem));
                        }
                    }
                }
            }
        }
    }

    private String sharedFieldVar(InlinedCfg.Node n, ThreadCfg tc) {
        if (n.kind != InlinedCfg.Kind.STMT || !(n.stmt instanceof JAssignStmt ja)) {
            return null;
        }
        if (ja.getLeftOp() instanceof JInstanceFieldRef ifr) {
            return sharedInstanceFieldVar(ifr, n.scope, tc);
        }
        if (ja.getRightOp() instanceof JInstanceFieldRef ifr) {
            return sharedInstanceFieldVar(ifr, n.scope, tc);
        }
        if (ja.getLeftOp() instanceof JStaticFieldRef sfr && spec.isTrackedType(sfr.getType().toString())) {
            return staticFieldVar(sfr.getFieldSignature());
        }
        if (ja.getRightOp() instanceof JStaticFieldRef sfr && spec.isTrackedType(sfr.getType().toString())) {
            return staticFieldVar(sfr.getFieldSignature());
        }
        return null;
    }

    private String sharedInstanceFieldVar(JInstanceFieldRef ifr, String scope, ThreadCfg tc) {
        if (!spec.isTrackedType(ifr.getType().toString())) {
            return null;
        }
        // Fields on root Runnable's `this` that are listed in ThreadSpec.intFields are thread-local
        if (scope.isEmpty() && ifr.getBase().getName().equals("this")
                && tc.trackedFields.contains(ifr.getFieldSignature().getName())) {
            return null;
        }
        FieldSignature sig = ifr.getFieldSignature();
        return "g_" + sanitize(sig.getDeclClassType().getClassName()) + "_" + sanitize(sig.getName());
    }

    private static String staticFieldVar(FieldSignature sig) {
        return "g_" + sanitize(sig.getDeclClassType().getClassName()) + "_" + sanitize(sig.getName());
    }

    /**
     * Traces monitor locals back through local copies and field reads so distinct
     * lock instances of the same type (e.g., {@code Object lock1}, {@code Object lock2})
     * get distinct lock keys instead of colliding on {@code java.lang.Object}.
     */
    private static void resolveLockOrigins(ThreadCfg tc) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (InlinedCfg.Node n : tc.inlined.nodes) {
                if (n.kind == InlinedCfg.Kind.BIND_PARAM && n.sourceImm instanceof Local src) {
                    String orig = tc.lockOrigins.get(n.sourceScope + src.getName());
                    if (orig != null && !orig.equals(tc.lockOrigins.get(n.targetVar))) {
                        tc.lockOrigins.put(n.targetVar, orig);
                        changed = true;
                    }
                } else if (n.kind == InlinedCfg.Kind.STMT && n.stmt instanceof JAssignStmt ja
                        && ja.getLeftOp() instanceof Local lhs) {
                    String lhsKey = n.scope + lhs.getName();
                    Value rhs = ja.getRightOp();
                    String orig = null;
                    if (rhs instanceof Local src) {
                        orig = tc.lockOrigins.get(n.scope + src.getName());
                    } else if (rhs instanceof JInstanceFieldRef ifr) {
                        FieldSignature fs = ifr.getFieldSignature();
                        orig = fs.getDeclClassType().getClassName() + "_" + fs.getName();
                    } else if (rhs instanceof JStaticFieldRef sfr) {
                        FieldSignature fs = sfr.getFieldSignature();
                        orig = fs.getDeclClassType().getClassName() + "_" + fs.getName();
                    }
                    if (orig != null && !orig.equals(tc.lockOrigins.get(lhsKey))) {
                        tc.lockOrigins.put(lhsKey, orig);
                        changed = true;
                    }
                }
            }
        }
    }

    private static String monitorKeyForNode(InlinedCfg.Node n, ThreadCfg tc) {
        if (n.kind == InlinedCfg.Kind.MONITOR_ENTER || n.kind == InlinedCfg.Kind.MONITOR_EXIT) {
            return simpleClassName(n.monitorClass);
        }
        Local l = null;
        if (n.stmt instanceof JEnterMonitorStmt em && em.getOp() instanceof Local loc) {
            l = loc;
        } else if (n.stmt instanceof JExitMonitorStmt ex && ex.getOp() instanceof Local loc) {
            l = loc;
        } else if (n.stmt instanceof JInvokeStmt ji
                && ji.getInvokeExpr() instanceof AbstractInstanceInvokeExpr inst) {
            l = inst.getBase();
        }
        if (l != null) {
            String orig = tc.lockOrigins.get(n.scope + l.getName());
            if (orig != null) {
                return tc.spec.lockFieldOverrides().getOrDefault(orig, orig);
            }
            return simpleClassName(l.getType().toString());
        }
        return "unknown";
    }

    private static String simpleClassName(String fqn) {
        int lastDot = fqn.lastIndexOf('.');
        return lastDot >= 0 ? fqn.substring(lastDot + 1) : fqn;
    }

    private static String lockVar(String lockKey) {
        return "g_lock_" + sanitize(lockKey);
    }

    private static String lockDepthVar(String lockKey) {
        return "g_lock_depth_" + sanitize(lockKey);
    }

    private static String waitVar(String lockKey, int threadIdx) {
        return "g_wait_" + sanitize(lockKey) + "_t" + threadIdx;
    }

    private static String waitDepthVar(String lockKey, int threadIdx) {
        return "g_wait_depth_" + sanitize(lockKey) + "_t" + threadIdx;
    }

    private boolean isSharedContractCall(Stmt s) {
        AbstractInvokeExpr inv = null;
        if (s instanceof JInvokeStmt ji) inv = ji.getInvokeExpr();
        else if (s instanceof JAssignStmt ja && ja.containsInvokeExpr()) inv = ja.getInvokeExpr();
        if (inv == null) return false;
        String cls = inv.getMethodSignature().getDeclClassType().getFullyQualifiedName();
        return !cls.equals(TypestateSpec.PLAN_CLASS) && contractFor(inv).isPresent();
    }

    private boolean isContractCall(Stmt s) {
        if (s instanceof JInvokeStmt inv) return contractFor(inv.getInvokeExpr()).isPresent();
        if (s instanceof JAssignStmt assign && assign.containsInvokeExpr()) {
            return contractFor(assign.getInvokeExpr()).isPresent();
        }
        return false;
    }

    private Optional<TypestateSpec.Contract> contractFor(AbstractInvokeExpr expr) {
        MethodSignature sig = expr.getMethodSignature();
        return spec.contractFor(sig.getDeclClassType().getFullyQualifiedName(), sig.getName());
    }

    // ---------------------------------------------------------------------
    // Transition collection & Lipton contraction
    // ---------------------------------------------------------------------

    private record Transition(
            int fromPc,
            int toPc,
            List<String> guards,
            Map<String, String> globalUpdates,
            Map<String, String> localUpdates
    ) {}

    private record BadCheck(int pc, String kind, String guard, String description) {}

    private void buildAndContractTransitions(
            ThreadCfg tc,
            TypestateSpec.Globals globals,
            int totalThreads,
            boolean spuriousWakeups
    ) {
        int tid = tc.index + 1;
        for (int pc = 0; pc < tc.cutpointNodes.size(); pc++) {
            int nodeId = tc.cutpointNodes.get(pc);
            InlinedCfg.Node n = tc.inlined.nodes.get(nodeId);
            Map<String, String> env = identityEnv(tc);

            if (n.kind == InlinedCfg.Kind.WAIT_ENTER) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                String wv = waitVar(lKey, tc.index);
                String wdv = waitDepthVar(lKey, tc.index);
                tc.badChecks.add(new BadCheck(pc, "PROTOCOL", "(not (= " + lv + " " + tid + "))",
                        "IllegalMonitorStateException: wait() on " + lKey + " without holding its monitor"));
                List<String> guards = List.of("(= " + lv + " " + tid + ")");
                Map<String, String> gUpd = Map.of(
                        wdv, dv,
                        lv, "0",
                        dv, "0",
                        wv, "1");
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (n.kind == InlinedCfg.Kind.WAIT_RESUME) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                String wv = waitVar(lKey, tc.index);
                String wdv = waitDepthVar(lKey, tc.index);
                List<String> guards = spuriousWakeups
                        ? List.of("(= " + lv + " 0)")
                        : List.of("(= " + wv + " 0)", "(= " + lv + " 0)");
                Map<String, String> gUpd = Map.of(
                        lv, String.valueOf(tid),
                        dv, wdv,
                        wdv, "0",
                        wv, "0");
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (n.kind == InlinedCfg.Kind.NOTIFY) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                tc.badChecks.add(new BadCheck(pc, "PROTOCOL", "(not (= " + lv + " " + tid + "))",
                        "IllegalMonitorStateException: notify() on " + lKey + " without holding its monitor"));
                // Non-deterministically wake one waiting thread j != tc.index
                List<String> noneWaiting = new ArrayList<>();
                noneWaiting.add("(= " + lv + " " + tid + ")");
                for (int j = 0; j < totalThreads; j++) {
                    if (j == tc.index) continue;
                    String wj = waitVar(lKey, j);
                    noneWaiting.add("(= " + wj + " 0)");
                    List<String> wakeGuards = List.of("(= " + lv + " " + tid + ")", "(= " + wj + " 1)");
                    Map<String, String> wakeUpd = Map.of(wj, "0");
                    for (int succ : n.succs) {
                        collectChain(tc, globals, pc, succ, wakeGuards, new LinkedHashMap<>(wakeUpd), new LinkedHashMap<>(env));
                    }
                }
                // Or no-op if no thread is waiting
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, noneWaiting, new LinkedHashMap<>(), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (n.kind == InlinedCfg.Kind.NOTIFY_ALL) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                tc.badChecks.add(new BadCheck(pc, "PROTOCOL", "(not (= " + lv + " " + tid + "))",
                        "IllegalMonitorStateException: notifyAll() on " + lKey + " without holding its monitor"));
                List<String> guards = List.of("(= " + lv + " " + tid + ")");
                Map<String, String> gUpd = new LinkedHashMap<>();
                for (int j = 0; j < totalThreads; j++) {
                    if (j != tc.index) {
                        gUpd.put(waitVar(lKey, j), "0");
                    }
                }
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (n.kind == InlinedCfg.Kind.MONITOR_ENTER) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                List<String> guards = List.of("(or (= " + lv + " 0) (= " + lv + " " + tid + "))");
                Map<String, String> gUpd = Map.of(
                        lv, String.valueOf(tid),
                        dv, "(ite (= " + lv + " 0) 1 (+ " + dv + " 1))");
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (n.kind == InlinedCfg.Kind.MONITOR_EXIT) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                List<String> guards = List.of("(= " + lv + " " + tid + ")");
                Map<String, String> gUpd = Map.of(
                        dv, "(ite (> " + dv + " 1) (- " + dv + " 1) 0)",
                        lv, "(ite (<= " + dv + " 1) 0 " + lv + ")");
                if (n.succs.isEmpty()) {
                    addUniqueTransition(tc, new Transition(pc, tc.donePc, guards, gUpd, env));
                } else {
                    for (int succ : n.succs) {
                        collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                    }
                }
                continue;
            }

            Stmt start = n.stmt;
            if ((start instanceof JReturnVoidStmt || start instanceof JReturnStmt) && n.succs.isEmpty()) {
                addUniqueTransition(tc, new Transition(pc, tc.donePc, List.of(), Map.of(), env));
                continue;
            }
            if (start instanceof JThrowStmt) {
                tc.badChecks.add(new BadCheck(pc, "THROW", "true", "Reachable throw: " + summarizeNode(n)));
                continue;
            }
            if (start instanceof JEnterMonitorStmt) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                List<String> guards = List.of("(or (= " + lv + " 0) (= " + lv + " " + tid + "))");
                Map<String, String> gUpd = Map.of(
                        lv, String.valueOf(tid),
                        dv, "(ite (= " + lv + " 0) 1 (+ " + dv + " 1))");
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }
            if (start instanceof JExitMonitorStmt) {
                String lKey = monitorKeyForNode(n, tc);
                String lv = lockVar(lKey);
                String dv = lockDepthVar(lKey);
                List<String> guards = List.of("(= " + lv + " " + tid + ")");
                Map<String, String> gUpd = Map.of(
                        dv, "(ite (> " + dv + " 1) (- " + dv + " 1) 0)",
                        lv, "(ite (<= " + dv + " 1) 0 " + lv + ")");
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ, guards, new LinkedHashMap<>(gUpd), new LinkedHashMap<>(env));
                }
                continue;
            }

            if (start instanceof JIfStmt ifStmt) {
                // In InlinedCfg, ifStmt has [fallthrough (false), branchTarget (true)] or [single]
                List<Integer> succs = n.succs;
                Optional<String> cond = translateCondition(ifStmt.getCondition(), n.scope, env);
                if (succs.size() == 2 && cond.isPresent()) {
                    // Identify true target by matching StmtPosition / Stmt equality
                    int falseSucc = succs.get(0);
                    int trueSucc = succs.get(1);
                    // SootUp's JIfStmt puts fallthrough first in successors(); double-check via getTargetStmts if needed
                    collectChain(tc, globals, pc, falseSucc,
                            List.of("(not " + cond.get() + ")"), new LinkedHashMap<>(), new LinkedHashMap<>(env));
                    collectChain(tc, globals, pc, trueSucc,
                            List.of(cond.get()), new LinkedHashMap<>(), new LinkedHashMap<>(env));
                } else {
                    for (int succ : succs) {
                        collectChain(tc, globals, pc, succ,
                                List.of(), new LinkedHashMap<>(), new LinkedHashMap<>(env));
                    }
                }
                continue;
            }

            Map<String, String> globalUpdates = new LinkedHashMap<>();
            if (isContractCall(start)) {
                collectContractStmt(tc, globals, pc, n, env, globalUpdates);
            } else {
                applyNodeEffect(globals, tc, n, env, globalUpdates);
            }

            if (n.succs.isEmpty()) {
                addUniqueTransition(tc, new Transition(pc, tc.donePc, List.of(), globalUpdates, env));
            } else {
                for (int succ : n.succs) {
                    collectChain(tc, globals, pc, succ,
                            List.of(), new LinkedHashMap<>(globalUpdates), new LinkedHashMap<>(env));
                }
            }
        }

        // Contract purely local intermediate PCs (Lipton reduction)
        for (int p = 1; p < tc.donePc; p++) {
            int nodeId = tc.cutpointNodes.get(p);
            InlinedCfg.Node n = tc.inlined.nodes.get(nodeId);
            if (n.kind == InlinedCfg.Kind.MONITOR_ENTER || n.kind == InlinedCfg.Kind.MONITOR_EXIT
                    || n.kind == InlinedCfg.Kind.WAIT_ENTER || n.kind == InlinedCfg.Kind.WAIT_RESUME
                    || n.kind == InlinedCfg.Kind.NOTIFY || n.kind == InlinedCfg.Kind.NOTIFY_ALL) continue;
            if (n.stmt instanceof JEnterMonitorStmt || n.stmt instanceof JExitMonitorStmt) continue;
            if (isSharedContractCall(n.stmt) || sharedFieldVar(n, tc) != null) continue;
            final int targetPc = p;
            if (tc.badChecks.stream().anyMatch(b -> b.pc() == targetPc)) continue;

            List<Transition> incoming = new ArrayList<>();
            List<Transition> outgoing = new ArrayList<>();
            List<Transition> others = new ArrayList<>();
            for (Transition t : tc.transitions) {
                if (t.fromPc() == p && t.toPc() == p) {
                    incoming.clear();
                    break;
                } else if (t.toPc() == p) {
                    incoming.add(t);
                } else if (t.fromPc() == p) {
                    outgoing.add(t);
                } else {
                    others.add(t);
                }
            }
            if (incoming.isEmpty() || outgoing.isEmpty()) continue;

            tc.transitions.clear();
            tc.transitions.addAll(others);
            for (Transition in : incoming) {
                for (Transition out : outgoing) {
                    Map<String, String> sub = new LinkedHashMap<>();
                    for (String l : tc.trackedLocals) {
                        sub.put(tc.localVar(l), in.localUpdates().get(l));
                    }
                    List<String> mergedGuards = new ArrayList<>(in.guards());
                    for (String g : out.guards()) {
                        mergedGuards.add(substituteExpr(g, sub));
                    }
                    Map<String, String> mergedGlobals = new LinkedHashMap<>(in.globalUpdates());
                    out.globalUpdates().forEach((k, v) -> mergedGlobals.put(k, substituteExpr(v, sub)));
                    Map<String, String> mergedLocals = new LinkedHashMap<>();
                    for (String l : tc.trackedLocals) {
                        mergedLocals.put(l, substituteExpr(out.localUpdates().get(l), sub));
                    }
                    for (String f : tc.trackedFields) {
                        mergedLocals.put("field:" + f, tc.fieldVar(f));
                    }
                    addUniqueTransition(tc, new Transition(
                            in.fromPc(), out.toPc(), mergedGuards, mergedGlobals, mergedLocals));
                }
            }
        }

        // Prune dead trackedLocals
        Set<String> usedVars = new HashSet<>();
        for (Transition t : tc.transitions) {
            for (String g : t.guards()) collectReferencedVars(g, usedVars);
            for (String v : t.globalUpdates().values()) collectReferencedVars(v, usedVars);
        }
        for (BadCheck b : tc.badChecks) {
            collectReferencedVars(b.guard(), usedVars);
        }
        boolean added = true;
        while (added) {
            added = false;
            for (Transition t : tc.transitions) {
                for (String l : tc.trackedLocals) {
                    if (usedVars.contains(tc.localVar(l))) {
                        String rhs = t.localUpdates().get(l);
                        if (rhs != null) {
                            Set<String> rhsVars = new HashSet<>();
                            collectReferencedVars(rhs, rhsVars);
                            if (usedVars.addAll(rhsVars)) added = true;
                        }
                    }
                }
            }
        }
        tc.trackedLocals.removeIf(l -> !usedVars.contains(tc.localVar(l)));
    }

    private void collectChain(
            ThreadCfg tc,
            TypestateSpec.Globals globals,
            int fromPc,
            int curNodeId,
            List<String> guards,
            Map<String, String> globalUpdates,
            Map<String, String> env
    ) {
        Set<Integer> seen = new HashSet<>();
        while (!tc.cutpointPc.containsKey(curNodeId)) {
            if (!seen.add(curNodeId)) return;
            InlinedCfg.Node n = tc.inlined.nodes.get(curNodeId);
            if (n.kind == InlinedCfg.Kind.STMT && n.stmt instanceof JIfStmt) {
                for (int succ : n.succs) {
                    collectChain(tc, globals, fromPc, succ,
                            guards, new LinkedHashMap<>(globalUpdates), new LinkedHashMap<>(env));
                }
                return;
            }
            applyNodeEffect(globals, tc, n, env, globalUpdates);
            if (n.succs.isEmpty()) {
                addUniqueTransition(tc, new Transition(fromPc, tc.donePc, guards, globalUpdates, env));
                return;
            }
            curNodeId = n.succs.get(0);
        }
        int toPc = tc.cutpointPc.get(curNodeId);
        addUniqueTransition(tc, new Transition(fromPc, toPc, guards, globalUpdates, env));
    }

    private void applyNodeEffect(
            TypestateSpec.Globals globals,
            ThreadCfg tc,
            InlinedCfg.Node n,
            Map<String, String> env,
            Map<String, String> globalUpdates
    ) {
        if (n.kind == InlinedCfg.Kind.BIND_PARAM || n.kind == InlinedCfg.Kind.ASSIGN_RETURN) {
            if (tc.trackedLocals.contains(n.targetVar)) {
                String val = evalImmediate(n.sourceImm, n.sourceScope, env);
                if (val != null) env.put(n.targetVar, val);
            }
            return;
        }
        if (n.kind != InlinedCfg.Kind.STMT || !(n.stmt instanceof JAssignStmt assign)) {
            return;
        }

        // Field write: obj.field = rhs or Static.field = rhs
        if (assign.getLeftOp() instanceof JInstanceFieldRef ifr) {
            String gVar = sharedInstanceFieldVar(ifr, n.scope, tc);
            if (gVar != null && assign.getRightOp() instanceof Immediate imm) {
                String rhs = evalImmediate(imm, n.scope, env);
                if (rhs != null) globalUpdates.put(gVar, rhs);
            }
            return;
        }
        if (assign.getLeftOp() instanceof JStaticFieldRef sfr) {
            if (spec.isTrackedType(sfr.getType().toString()) && assign.getRightOp() instanceof Immediate imm) {
                String rhs = evalImmediate(imm, n.scope, env);
                if (rhs != null) globalUpdates.put(staticFieldVar(sfr.getFieldSignature()), rhs);
            }
            return;
        }

        if (!(assign.getLeftOp() instanceof Local lhs)) {
            return;
        }
        String lhsKey = n.scope + lhs.getName();
        String rhsExpr = null;
        if (assign.containsInvokeExpr()) {
            AbstractInvokeExpr invoke = assign.getInvokeExpr();
            Optional<TypestateSpec.Contract> opt = contractFor(invoke);
            if (opt.isPresent()) {
                String recvExpr = (invoke instanceof AbstractInstanceInvokeExpr inst)
                        ? evalImmediate(inst.getBase(), n.scope, env) : null;
                List<String> argExprs = new ArrayList<>();
                for (Immediate arg : invoke.getArgs()) {
                    argExprs.add(evalImmediate(arg, n.scope, env));
                }
                rhsExpr = opt.get().encode(globals, recvExpr, argExprs).result();
            }
        } else {
            Value rhs = assign.getRightOp();
            if (rhs instanceof Immediate imm) {
                rhsExpr = evalImmediate(imm, n.scope, env);
            } else if (rhs instanceof JInstanceFieldRef ifr) {
                String gVar = sharedInstanceFieldVar(ifr, n.scope, tc);
                if (gVar != null) {
                    rhsExpr = globalUpdates.getOrDefault(gVar, gVar);
                } else if (n.scope.isEmpty() && tc.trackedFields.contains(ifr.getFieldSignature().getName())) {
                    rhsExpr = env.getOrDefault("field:" + ifr.getFieldSignature().getName(), "0");
                }
            } else if (rhs instanceof JStaticFieldRef sfr) {
                String gVar = staticFieldVar(sfr.getFieldSignature());
                rhsExpr = globalUpdates.getOrDefault(gVar, gVar);
            } else if (rhs instanceof JAddExpr add) {
                rhsExpr = binop("+", add.getOp1(), add.getOp2(), n.scope, env);
            } else if (rhs instanceof JSubExpr sub) {
                rhsExpr = binop("-", sub.getOp1(), sub.getOp2(), n.scope, env);
            } else if (rhs instanceof JMulExpr mul) {
                rhsExpr = binop("*", mul.getOp1(), mul.getOp2(), n.scope, env);
            }
        }
        if (rhsExpr != null) {
            env.put(lhsKey, rhsExpr);
        }
    }

    private void collectContractStmt(
            ThreadCfg tc,
            TypestateSpec.Globals globals,
            int pc,
            InlinedCfg.Node n,
            Map<String, String> env,
            Map<String, String> globalUpdates
    ) {
        Stmt stmt = n.stmt;
        AbstractInvokeExpr invoke = (stmt instanceof JInvokeStmt ji)
                ? ji.getInvokeExpr()
                : ((JAssignStmt) stmt).getInvokeExpr();
        TypestateSpec.Contract contract = contractFor(invoke).orElseThrow();

        String recvExpr = (invoke instanceof AbstractInstanceInvokeExpr inst)
                ? evalImmediate(inst.getBase(), n.scope, env) : null;
        List<String> argExprs = new ArrayList<>();
        for (Immediate arg : invoke.getArgs()) {
            argExprs.add(evalImmediate(arg, n.scope, env));
        }

        TypestateSpec.Effect eff = contract.encode(globals, recvExpr, argExprs);
        if (eff.precondition() != null) {
            tc.badChecks.add(new BadCheck(pc, "PROTOCOL", "(not " + eff.precondition() + ")", eff.preconditionDescription()));
        }
        globalUpdates.putAll(eff.updates());
        if (stmt instanceof JAssignStmt assign && assign.getLeftOp() instanceof Local lhs) {
            String lhsKey = n.scope + lhs.getName();
            if (tc.trackedLocals.contains(lhsKey) && eff.result() != null) {
                env.put(lhsKey, eff.result());
            }
        }
    }

    // ---------------------------------------------------------------------
    // Rule emission & helpers
    // ---------------------------------------------------------------------

    private void emitInitRule(
            StringBuilder smt,
            Harness harness,
            TypestateSpec.Globals globals,
            boolean includeDemoGlobals,
            Set<String> discoveredGlobals,
            List<ThreadCfg> threadCfgs,
            List<String> invParams
    ) {
        Map<String, String> initVals = new LinkedHashMap<>();
        if (includeDemoGlobals) {
            initVals.put(TypestateSpec.Globals.ACTIVE_VER, String.valueOf(harness.initialActiveVersion()));
            initVals.put(TypestateSpec.Globals.HEALTH, String.valueOf(harness.initialHealth().code));
            initVals.put(TypestateSpec.Globals.REGRESSED, "0");
            harness.initialPlans().forEach((v, st) ->
                    initVals.put(globals.planStateVar(v), String.valueOf(st.code)));
        }
        if (spec.hasCustomSpec()) {
            for (var cg : spec.customGlobals()) {
                initVals.put(cg.name(), cg.initExpr());
            }
        }
        for (String dg : discoveredGlobals) {
            initVals.put(dg, "0");
        }

        List<String> constraints = new ArrayList<>();
        for (ThreadCfg tc : threadCfgs) {
            initVals.put(tc.pcVar(), "0");
            for (String l : tc.trackedLocals) {
                initVals.put(tc.localVar(l), "0");
            }
            for (var entry : tc.spec.intFields().entrySet()) {
                String fVar = tc.fieldVar(entry.getKey());
                if (entry.getValue() != null) {
                    initVals.put(fVar, String.valueOf(entry.getValue()));
                } else if (!harness.planVersions().isEmpty()) {
                    StringBuilder orExpr = new StringBuilder("(or");
                    for (int v : harness.planVersions()) {
                        orExpr.append(" (= ").append(fVar).append(' ').append(v).append(')');
                    }
                    orExpr.append(')');
                    constraints.add(orExpr.toString());
                }
            }
        }

        String head = invCall(invParams, initVals);
        if (constraints.isEmpty()) {
            smt.append("(rule ").append(head).append(")\n\n");
        } else {
            smt.append("(rule (=> (and ").append(String.join(" ", constraints)).append(") ")
                    .append(head).append("))\n\n");
        }
    }

    private void emitThreadTransitions(StringBuilder smt, ThreadCfg tc, List<String> invParams) {
        smt.append("; --- Thread ").append(tc.index).append(" (")
                .append(tc.spec.name()).append(" : ").append(tc.spec.className()).append(") ---\n");
        for (Transition t : tc.transitions) {
            emitStep(smt, invParams, tc, t.fromPc(), t.toPc(), t.guards(), t.globalUpdates(), t.localUpdates());
        }
        smt.append('\n');
    }

    private void emitStep(
            StringBuilder smt,
            List<String> invParams,
            ThreadCfg tc,
            int fromPc,
            int toPc,
            List<String> guards,
            Map<String, String> globalUpdates,
            Map<String, String> env
    ) {
        Map<String, String> nextVals = new LinkedHashMap<>(globalUpdates);
        nextVals.put(tc.pcVar(), String.valueOf(toPc));
        for (String l : tc.trackedLocals) {
            nextVals.put(tc.localVar(l), env.get(l));
        }

        String preInv = invCall(invParams, Map.of());
        String postInv = invCall(invParams, nextVals);
        String pcGuard = "(= " + tc.pcVar() + " " + fromPc + ")";

        smt.append("(rule (=> (and ").append(preInv).append(' ').append(pcGuard);
        for (String g : guards) smt.append(' ').append(g);
        smt.append(") ").append(postInv).append("))\n");
    }

    private static Map<String, String> identityEnv(ThreadCfg tc) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String f : tc.trackedFields) env.put("field:" + f, tc.fieldVar(f));
        for (String l : tc.trackedLocals) env.put(l, tc.localVar(l));
        return env;
    }

    private static void addUniqueTransition(ThreadCfg tc, Transition t) {
        if (!tc.transitions.contains(t)) tc.transitions.add(t);
    }

    private boolean isTrackedCondition(JIfStmt ifStmt, String scope, ThreadCfg tc) {
        AbstractConditionExpr cond = ifStmt.getCondition();
        return isTrackedImm(cond.getOp1(), scope, tc) && isTrackedImm(cond.getOp2(), scope, tc);
    }

    private boolean isTrackedImm(Immediate imm, String scope, ThreadCfg tc) {
        if (imm instanceof IntConstant || imm instanceof NullConstant) return true;
        if (imm instanceof Local l) return tc.trackedLocals.contains(scope + l.getName());
        return false;
    }

    private Optional<String> translateCondition(AbstractConditionExpr cond, String scope, Map<String, String> env) {
        String op1 = evalImmediate(cond.getOp1(), scope, env);
        String op2 = evalImmediate(cond.getOp2(), scope, env);
        if (op1 == null || op2 == null) return Optional.empty();
        String op = null;
        if (cond instanceof JEqExpr) op = "=";
        else if (cond instanceof JLtExpr) op = "<";
        else if (cond instanceof JLeExpr) op = "<=";
        else if (cond instanceof JGtExpr) op = ">";
        else if (cond instanceof JGeExpr) op = ">=";
        else if (cond instanceof JNeExpr) return Optional.of("(not (= " + op1 + " " + op2 + "))");
        if (op == null) return Optional.empty();
        return Optional.of("(" + op + " " + op1 + " " + op2 + ")");
    }

    private String binop(String op, Immediate a, Immediate b, String scope, Map<String, String> env) {
        String ea = evalImmediate(a, scope, env);
        String eb = evalImmediate(b, scope, env);
        if (ea == null || eb == null) return null;
        return "(" + op + " " + ea + " " + eb + ")";
    }

    private String evalImmediate(Immediate imm, String scope, Map<String, String> env) {
        if (imm instanceof IntConstant ic) return String.valueOf(ic.getValue());
        if (imm instanceof NullConstant) return "0";
        if (imm instanceof Local l) return env.get(scope + l.getName());
        return null;
    }

    private static String invCall(List<String> invParams, Map<String, String> overrides) {
        StringBuilder sb = new StringBuilder("(Inv");
        for (String p : invParams) sb.append(' ').append(overrides.getOrDefault(p, p));
        return sb.append(')').toString();
    }

    private static String sanitize(String s) {
        return s.replace('$', '_').replace('#', '_');
    }

    private static String substituteExpr(String expr, Map<String, String> sub) {
        if (expr == null || sub.isEmpty()) return expr;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < expr.length()) {
            char c = expr.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_') {
                int j = i + 1;
                while (j < expr.length() && (Character.isLetterOrDigit(expr.charAt(j)) || expr.charAt(j) == '_')) j++;
                String tok = expr.substring(i, j);
                out.append(sub.getOrDefault(tok, tok));
                i = j;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static void collectReferencedVars(String expr, Set<String> out) {
        int i = 0;
        while (i < expr.length()) {
            char c = expr.charAt(i);
            if (Character.isLetter(c) || c == '_') {
                int j = i + 1;
                while (j < expr.length() && (Character.isLetterOrDigit(expr.charAt(j)) || expr.charAt(j) == '_')) j++;
                out.add(expr.substring(i, j));
                i = j;
            } else {
                i++;
            }
        }
    }

    private static String summarizeNode(InlinedCfg.Node n) {
        if (n.kind == InlinedCfg.Kind.MONITOR_ENTER) return "monitorenter " + n.monitorClass;
        if (n.kind == InlinedCfg.Kind.MONITOR_EXIT) return "monitorexit " + n.monitorClass;
        Stmt s = n.stmt;
        int line = s.getPositionInfo() != null && s.getPositionInfo().getStmtPosition() != null
                ? s.getPositionInfo().getStmtPosition().getFirstLine() : -1;
        String prefix = line > 0 ? "L" + line + ": " : "";
        if (n.kind == InlinedCfg.Kind.WAIT_ENTER) return prefix + "wait() [enter]";
        if (n.kind == InlinedCfg.Kind.WAIT_RESUME) return prefix + "wait() [resume]";
        if (n.kind == InlinedCfg.Kind.NOTIFY) return prefix + "notify()";
        if (n.kind == InlinedCfg.Kind.NOTIFY_ALL) return prefix + "notifyAll()";
        if (s instanceof JReturnVoidStmt || s instanceof JReturnStmt) return prefix + "return";
        if (s instanceof JThrowStmt) return prefix + "throw " + s;
        if (s instanceof JIfStmt ifStmt) return prefix + "branch: " + ifStmt;
        if (s instanceof JInvokeStmt ji) {
            MethodSignature sig = ji.getInvokeExpr().getMethodSignature();
            return prefix + "call " + sig.getDeclClassType().getClassName() + "." + sig.getName() + "()";
        }
        if (s instanceof JAssignStmt ja && ja.containsInvokeExpr()) {
            MethodSignature sig = ja.getInvokeExpr().getMethodSignature();
            return prefix + ja.getLeftOp() + " = " + sig.getDeclClassType().getClassName() + "." + sig.getName() + "()";
        }
        return prefix + s;
    }
}
