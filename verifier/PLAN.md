# Typestate + Horn Solver (SootUp + Z3/Spacer) Implementation Plan

## Goal
Automatically detect the TOCTOU + stale-cleanup race condition in the Java DynamoDB DNS model (`src/com/dynamodb/dns/`) by:
1. Lifting compiled Java bytecode into Jimple IR via **SootUp** (`1.3.0`).
2. Tracking **typestate** lifecycles (`DnsPlan.PlanState`, `DnsRecordStore.RecordHealth`) across concurrent workers.
3. Encoding the concurrent control-flow + typestate transitions as **Constrained Horn Clauses (CHCs)**.
4. Solving the CHCs with **Z3/Spacer** (`z3-turnkey` / `z3` CLI) to prove safety (`unsat`) or exhibit a reachable race (`sat`).

---

## Architecture & Pipeline

### Phase 1: Bytecode Ingestion & CFG Extraction (`SootUpAnalyzer`)
- Load `../out` (compiled `.class` files of `com.dynamodb.dns.*`) via `JavaClassPathAnalysisInputLocation` and `JavaView`.
- Locate concurrent entry points (`Runnable.run()` implementations such as `DnsEnactor.run()`) and shared-state methods (`DnsRecordStore.getActiveVersion()`, `DnsRecordStore.applyRecord(DnsPlan)`, `PlanStore.cleanupOlderThan(int)`).
- Extract intra-procedural `StmtGraph<?>` (Jimple CFGs) and inline/summarize calls to tracked shared-state methods.

### Phase 2: Typestate Abstraction (`TypestateSpec`)
- Define tracked typestate automata:
  - `DnsPlan`: `CREATED (0) -> ACTIVE (1) -> SUPERSEDED (2) -> CLEANED_UP (3)`
  - `DnsRecordStore`: `UNINITIALIZED (0) -> VALID (1) -> EMPTY_OR_INVALID (2)`
- Map Jimple method calls and field writes to typestate transitions and guards:
  - `DnsRecordStore.getActiveVersion()` reads `activeVer`.
  - `DnsPlan.markCleanedUp()` / `PlanStore.cleanupOlderThan(v)` transitions plans with `version < v` to `CLEANED_UP (3)`.
  - `DnsRecordStore.applyRecord(plan)` writes `activeVer = plan.version` and transitions `health` to `EMPTY_OR_INVALID (2)` if `plan.state == CLEANED_UP`.

### Phase 3: Concurrent CHC Encoding (`ChcEncoder` — next to build)
- Represent global system state as a single inductive predicate `Inv(activeVer, health, planStates..., pc_1, ..., pc_k)` where `pc_i` is the Jimple basic-block / statement index of thread `i` (e.g., `Enactor-A` and `Enactor-B`).
- For each Jimple step `(pc -> pc')` of thread `i`:
  - Emit a Horn rule `(rule (=> (and (Inv ... pc_i ...) <branch/guard>) (Inv ... pc_i' ... <updated state>)))`.
  - Non-synchronized steps interleave freely; `synchronized` methods (`getActiveVersion`, `applyRecord`, `cleanupOlderThan`) are encoded as atomic transitions, while the gap between `getActiveVersion` (TOC) and `applyRecord` (TOU) naturally allows interleaving by other threads.
- Emit the safety query:
  - `Bad` is reachable if `health == EMPTY_OR_INVALID (2)` (or if a `CLEANED_UP` plan is passed to `applyRecord`).

### Phase 4: Z3/Spacer Solving & Counterexample Reporting (`SpacerSolver`)
- Run Spacer on the generated `(set-logic HORN)` script (via `z3-turnkey` `Fixedpoint` API or `z3` CLI).
- Interpret result:
  - `SAT` -> Race condition detected (`Bad` reachable). Print the Spacer trace/certificate showing the exact interleaving (`Enactor-A` TOC -> `Enactor-B` apply + cleanup -> `Enactor-A` TOU).
  - `UNSAT` -> Safe (no race condition under the modeled abstraction, e.g., after fixing `applyRecord` with an atomic CAS/version check).

---

## Verification Milestones
1. **PoC Horn Query (`verifier/examples/dynamodb_race_poc.smt2`)**: Hand-written CHC encoding of the `DnsEnactor` race verified directly with `z3`.
2. **SootUp CFG Dump (`VerifierMain`)**: Load `out/` classes and dump `DnsEnactor.run()` Jimple IR.
3. **Automated `ChcEncoder`**: Generate the `.smt2` Horn clauses directly from SootUp Jimple CFGs instead of hand-writing them.
4. **Fix Validation**: Add an atomic version check in `DnsRecordStore.applyRecord` (or a fixed variant) and verify Spacer flips from `SAT` (race found) to `UNSAT` (safe).
