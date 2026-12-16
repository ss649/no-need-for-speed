package com.verifier.horn;

import com.verifier.soot.SootUpAnalyzer;
import com.verifier.typestate.TypestateSpec;
import sootup.core.graph.StmtGraph;
import sootup.core.jimple.basic.Immediate;
import sootup.core.jimple.basic.Local;
import sootup.core.jimple.common.expr.AbstractInstanceInvokeExpr;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.stmt.*;
import sootup.core.model.Body;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;

import java.util.*;

/**
 * Flattens a {@link SootMethod} (typically {@code run()}) and bounded-depth
 * calls to user-defined helper methods into a single intra-procedural CFG,
 * inserting explicit monitor enter/exit nodes for {@code synchronized} methods.
 */
public final class InlinedCfg {

    public enum Kind {
        STMT,
        MONITOR_ENTER,
        MONITOR_EXIT,
        WAIT_ENTER,
        WAIT_RESUME,
        NOTIFY,
        NOTIFY_ALL,
        BIND_PARAM,
        ASSIGN_RETURN
    }

    public static final class Node {
        public final int id;
        public final Kind kind;
        public final String scope;
        public final Stmt stmt;
        public final String monitorClass;
        public final String targetVar;     // for BIND_PARAM / ASSIGN_RETURN
        public final Immediate sourceImm;  // for BIND_PARAM / ASSIGN_RETURN
        public final String sourceScope;   // scope of sourceImm
        public final List<Integer> succs = new ArrayList<>();

        public Node(int id, Kind kind, String scope, Stmt stmt, String monitorClass,
                    String targetVar, Immediate sourceImm, String sourceScope) {
            this.id = id;
            this.kind = kind;
            this.scope = scope;
            this.stmt = stmt;
            this.monitorClass = monitorClass;
            this.targetVar = targetVar;
            this.sourceImm = sourceImm;
            this.sourceScope = sourceScope;
        }
    }

    public final List<Node> nodes = new ArrayList<>();
    public final Set<String> trackedLocals = new LinkedHashSet<>();
    public int entryId = 0;

    private static final int MAX_INLINE_DEPTH = 3;

    private InlinedCfg() {}

    public static InlinedCfg build(
            SootMethod rootMethod,
            SootUpAnalyzer analyzer,
            TypestateSpec spec
    ) {
        InlinedCfg cfg = new InlinedCfg();
        int[] callCounter = {0};
        List<Integer> exits = new ArrayList<>();
        cfg.entryId = cfg.inlineMethod(
                rootMethod, "", null, List.of(), null, "", 0,
                callCounter, analyzer, spec, exits);
        return cfg;
    }

    private int inlineMethod(
            SootMethod method,
            String scope,
            String callerScope,
            List<Immediate> callerArgs,
            Local returnTarget,
            String returnScope,
            int depth,
            int[] callCounter,
            SootUpAnalyzer analyzer,
            TypestateSpec spec,
            List<Integer> outExits
    ) {
        Body body = method.getBody();
        StmtGraph<?> graph = body.getStmtGraph();

        for (Local l : body.getLocals()) {
            if (spec.isTrackedType(l.getType().toString())) {
                trackedLocals.add(scope + l.getName());
            }
        }

        // Collect reachable statements (normal edges)
        List<Stmt> reachable = new ArrayList<>();
        Set<Stmt> visited = new LinkedHashSet<>();
        Deque<Stmt> q = new ArrayDeque<>();
        Stmt start = graph.getStartingStmt();
        q.add(start);
        visited.add(start);
        while (!q.isEmpty()) {
            Stmt s = q.poll();
            reachable.add(s);
            for (Stmt succ : graph.successors(s)) {
                if (visited.add(succ)) q.add(succ);
            }
        }

        // Optional entry wrapper: monitor enter for synchronized methods, plus parameter bindings
        int preEntry = -1;
        int prev = -1;

        if (method.isSynchronized()) {
            String lockCls = method.getDeclaringClassType().getFullyQualifiedName();
            int monId = addNode(Kind.MONITOR_ENTER, scope, start, lockCls, null, null, scope);
            preEntry = monId;
            prev = monId;
        }

        if (!callerArgs.isEmpty()) {
            // Bind @parameterN identity statements
            for (Stmt s : reachable) {
                if (s instanceof JIdentityStmt idStmt) {
                    String rhsStr = idStmt.getRightOp().toString();
                    if (rhsStr.startsWith("@parameter")) {
                        Local lhs = idStmt.getLeftOp();
                        int idx = Integer.parseInt(rhsStr.substring("@parameter".length(), rhsStr.indexOf(':')));
                        if (idx < callerArgs.size()) {
                            int bId = addNode(Kind.BIND_PARAM, scope, s, null,
                                    scope + lhs.getName(), callerArgs.get(idx), callerScope);
                            if (preEntry == -1) preEntry = bId;
                            if (prev != -1) nodes.get(prev).succs.add(bId);
                            prev = bId;
                        }
                    }
                }
            }
        }

        // Create entry/exit node indices for each reachable statement
        Map<Stmt, Integer> stmtEntry = new LinkedHashMap<>();
        Map<Stmt, List<Integer>> stmtExits = new LinkedHashMap<>();

        for (Stmt s : reachable) {
            AbstractInvokeExpr inlineInvoke = findInlineableInvoke(s, depth, analyzer, spec);
            if (inlineInvoke != null) {
                SootMethod callee = resolveConcreteCallee(inlineInvoke, analyzer).orElseThrow();
                String childScope = "c" + (++callCounter[0]) + "_";
                Local lhs = null;
                if (s instanceof JAssignStmt ja && ja.getLeftOp() instanceof Local) {
                    lhs = (Local) ja.getLeftOp();
                }
                List<Integer> childExits = new ArrayList<>();
                int childEntry = inlineMethod(
                        callee, childScope, scope, inlineInvoke.getArgs(),
                        lhs, scope, depth + 1, callCounter, analyzer, spec, childExits);
                stmtEntry.put(s, childEntry);
                stmtExits.put(s, childExits);
            } else if (s instanceof JReturnStmt ret) {
                int curExit = -1;
                int first = -1;
                if (returnTarget != null && trackedLocals.contains(returnScope + returnTarget.getName())) {
                    int assignId = addNode(Kind.ASSIGN_RETURN, scope, s, null,
                            returnScope + returnTarget.getName(), ret.getOp(), scope);
                    first = assignId;
                    curExit = assignId;
                }
                if (method.isSynchronized()) {
                    String lockCls = method.getDeclaringClassType().getFullyQualifiedName();
                    int monExit = addNode(Kind.MONITOR_EXIT, scope, s, lockCls, null, null, scope);
                    if (first == -1) first = monExit;
                    if (curExit != -1) nodes.get(curExit).succs.add(monExit);
                    curExit = monExit;
                }
                if (first == -1) {
                    first = addNode(Kind.STMT, scope, s, null, null, null, scope);
                    curExit = first;
                }
                stmtEntry.put(s, first);
                if (depth == 0) {
                    // Root method return ends the thread
                    stmtExits.put(s, List.of());
                } else {
                    outExits.add(curExit);
                    stmtExits.put(s, List.of());
                }
            } else if (s instanceof JReturnVoidStmt) {
                int id;
                if (method.isSynchronized()) {
                    String lockCls = method.getDeclaringClassType().getFullyQualifiedName();
                    id = addNode(Kind.MONITOR_EXIT, scope, s, lockCls, null, null, scope);
                } else {
                    id = addNode(Kind.STMT, scope, s, null, null, null, scope);
                }
                stmtEntry.put(s, id);
                if (depth > 0) {
                    outExits.add(id);
                }
                stmtExits.put(s, List.of());
            } else if (isWaitInvoke(s)) {
                int enterId = addNode(Kind.WAIT_ENTER, scope, s, null, null, null, scope);
                int resumeId = addNode(Kind.WAIT_RESUME, scope, s, null, null, null, scope);
                nodes.get(enterId).succs.add(resumeId);
                stmtEntry.put(s, enterId);
                stmtExits.put(s, List.of(resumeId));
            } else if (isNotifyInvoke(s)) {
                int id = addNode(Kind.NOTIFY, scope, s, null, null, null, scope);
                stmtEntry.put(s, id);
                stmtExits.put(s, List.of(id));
            } else if (isNotifyAllInvoke(s)) {
                int id = addNode(Kind.NOTIFY_ALL, scope, s, null, null, null, scope);
                stmtEntry.put(s, id);
                stmtExits.put(s, List.of(id));
            } else {
                int id = addNode(Kind.STMT, scope, s, null, null, null, scope);
                stmtEntry.put(s, id);
                stmtExits.put(s, List.of(id));
            }
        }

        // Wire intra-method edges
        for (Stmt s : reachable) {
            if (s instanceof JReturnStmt || s instanceof JReturnVoidStmt) {
                continue;
            }
            List<Integer> exits = stmtExits.get(s);
            List<Stmt> succs = graph.successors(s);
            if (succs.isEmpty() && depth > 0) {
                outExits.addAll(exits);
            }
            for (Stmt succ : succs) {
                Integer targetId = stmtEntry.get(succ);
                if (targetId != null) {
                    for (int ex : exits) {
                        nodes.get(ex).succs.add(targetId);
                    }
                }
            }
        }

        int bodyEntry = stmtEntry.get(start);
        if (prev != -1) {
            nodes.get(prev).succs.add(bodyEntry);
            return preEntry;
        }
        return bodyEntry;
    }

    private static boolean isWaitInvoke(Stmt s) {
        if (!(s instanceof JInvokeStmt ji)) return false;
        MethodSignature sig = ji.getInvokeExpr().getMethodSignature();
        String cls = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        return (cls.equals("java.lang.Object") && name.equals("wait"))
                || (cls.equals("java.util.concurrent.locks.Condition") && name.equals("await"));
    }

    private static boolean isNotifyInvoke(Stmt s) {
        if (!(s instanceof JInvokeStmt ji)) return false;
        MethodSignature sig = ji.getInvokeExpr().getMethodSignature();
        String cls = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        return (cls.equals("java.lang.Object") && name.equals("notify"))
                || (cls.equals("java.util.concurrent.locks.Condition") && name.equals("signal"));
    }

    private static boolean isNotifyAllInvoke(Stmt s) {
        if (!(s instanceof JInvokeStmt ji)) return false;
        MethodSignature sig = ji.getInvokeExpr().getMethodSignature();
        String cls = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        return (cls.equals("java.lang.Object") && name.equals("notifyAll"))
                || (cls.equals("java.util.concurrent.locks.Condition") && name.equals("signalAll"));
    }

    private AbstractInvokeExpr findInlineableInvoke(
            Stmt s,
            int depth,
            SootUpAnalyzer analyzer,
            TypestateSpec spec
    ) {
        if (depth >= MAX_INLINE_DEPTH) {
            return null;
        }
        AbstractInvokeExpr inv = null;
        if (s instanceof JInvokeStmt ji) inv = ji.getInvokeExpr();
        else if (s instanceof JAssignStmt ja && ja.containsInvokeExpr()) inv = ja.getInvokeExpr();
        if (inv == null || inv instanceof JDynamicInvokeExpr) return null;

        MethodSignature sig = inv.getMethodSignature();
        String cls = sig.getDeclClassType().getFullyQualifiedName();
        if (spec.contractFor(cls, sig.getName()).isPresent()) {
            return null; // Handled by TypestateSpec contract
        }
        if (cls.startsWith("java.") || cls.startsWith("javax.") || cls.startsWith("sun.")
                || cls.startsWith("jdk.") || cls.equals("com.dynamodb.dns.ControlPlaneLogger")
                || sig.getName().equals("<init>")) {
            return null;
        }
        return resolveConcreteCallee(inv, analyzer).isPresent() ? inv : null;
    }

    private Optional<SootMethod> resolveConcreteCallee(AbstractInvokeExpr inv, SootUpAnalyzer analyzer) {
        MethodSignature sig = inv.getMethodSignature();
        String cls = sig.getDeclClassType().getFullyQualifiedName();
        return analyzer.loadClass(cls).flatMap(sc ->
                sc.getMethods().stream()
                        .filter(m -> m.getSignature().equals(sig) && m.hasBody())
                        .findFirst());
    }

    private int addNode(Kind kind, String scope, Stmt stmt, String monitorClass,
                        String targetVar, Immediate sourceImm, String sourceScope) {
        int id = nodes.size();
        nodes.add(new Node(id, kind, scope, stmt, monitorClass, targetVar, sourceImm, sourceScope));
        return id;
    }

    public int inDegree(int nodeId) {
        int deg = 0;
        for (Node n : nodes) {
            for (int succ : n.succs) {
                if (succ == nodeId) deg++;
            }
        }
        return deg;
    }
}
