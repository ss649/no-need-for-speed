# Mini DynamoDB DNS Control Plane Model
todo change
A minimal, zero-dependency Java model of AWS DynamoDB's DNS control plane (`DnsPlanner`, concurrent `DnsEnactor` workers, `PlanStore`, and `DnsRecordStore`) that demonstrates both normal operation and a TOCTOU + cleanup race condition inspired by the October 2025 AWS `us-east-1` outage.

## Structure

- `src/com/dynamodb/dns/DnsPlan.java` — Versioned DNS plan with explicit lifecycle states (`CREATED`, `ACTIVE`, `SUPERSEDED`, `CLEANED_UP`).
- `src/com/dynamodb/dns/PlanStore.java` — Shared plan store and `cleanupOlderThan` garbage-collection logic.
- `src/com/dynamodb/dns/DnsRecordStore.java` — Simulated Route 53 DNS record store for `dynamodb.us-east-1.amazonaws.com`.
- `src/com/dynamodb/dns/DnsPlanner.java` — Generates monotonically versioned DNS plans.
- `src/com/dynamodb/dns/DnsEnactor.java` — **BUGGY** concurrent enactor: non-atomic freshness check (TOC) → stall window → `applyRecord` (TOU) → cleanup.
- `src/com/dynamodb/dns/SafeDnsEnactor.java` — **FIXED** enactor: same flow and stall window, but applies via `DnsRecordStore.applyRecordIfNewer`, which re-checks version and plan state atomically with the write; cleanup only runs if the apply succeeded.
- `src/com/dynamodb/dns/ControlPlaneLogger.java` — Thread-safe step-by-step console logger.
- `src/com/dynamodb/dns/Main.java` — Runs the `normal`, `race`, and `fixed` scenarios.

## Scenarios

| Mode | Enactor | Expected final DNS state |
|---|---|---|
| `normal` | `DnsEnactor`, no overlap | `VALID` at v2 |
| `race` | `DnsEnactor`, A stalls after check while B applies v3 + cleans up v2 | `EMPTY_OR_INVALID`, v2, `endpoints=[]` |
| `fixed` | `SafeDnsEnactor`, identical interleaving | `VALID` at v3 (stale v2 rejected) |

## Toolchain

A project-local JDK 21 (Temurin) and Maven 3.9.9 live in `.tools/` (git-ignored). The `Makefile` uses `.tools/jdk-*` automatically if present, otherwise `javac`/`java` from `PATH`.

## Build & Run (Requires JDK 17+)

```bash
mkdir -p out
javac -d out $(find src -name "*.java")
java -cp out com.dynamodb.dns.Main both
```

Or using `make`:

```bash
make run          # normal + race
make run-all      # normal + race + fixed
make run-normal   # normal scenario only
make run-race     # race-condition scenario only
make run-fixed    # fixed scenario only
make verify       # run SootUp + Typestate + Z3/Spacer verifier on DnsEnactor & SafeDnsEnactor
```

## Verifier (`verifier/`)

The verifier automatically lifts the compiled Java bytecode in `out/` using **SootUp 1.3.0**, contracts thread-local Jimple steps via Lipton reduction, encodes concurrent interleavings and typestate contracts (`TypestateSpec`) as Constrained Horn Clauses (`ChcEncoder`), and solves them with **Z3/Spacer** (`z3-turnkey 4.14.1`):

- `com.dynamodb.dns.DnsEnactor` → **`RACE_FOUND`** (with decoded counterexample interleaving matching the 2025 DynamoDB DNS outage)
- `com.dynamodb.dns.SafeDnsEnactor` → **`SAFE`**
