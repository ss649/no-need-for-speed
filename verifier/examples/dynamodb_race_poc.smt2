; Proof-of-concept CHC encoding for Z3/Spacer modeling the DynamoDB DNS race condition.
; Models two concurrent DnsEnactor threads (A and B) interacting with:
;   - activeVer  : DnsRecordStore.activeVersion
;   - health     : DnsRecordStore.health (0=UNINIT, 1=VALID, 2=EMPTY_OR_INVALID)
;   - p2State    : DnsPlan(v2).state (0=CREATED, 1=ACTIVE, 2=SUPERSEDED, 3=CLEANED_UP)
;   - p3State    : DnsPlan(v3).state (0=CREATED, 1=ACTIVE, 2=SUPERSEDED, 3=CLEANED_UP)
;   - pcA        : Enactor-A PC (0=INIT, 1=CHECKED_FRESH_V2, 2=APPLIED_V2, 3=DONE)
;   - pcB        : Enactor-B PC (0=INIT, 1=CHECKED_FRESH_V3, 2=APPLIED_V3, 3=DONE)

(set-logic HORN)
(set-option :fp.engine spacer)

(declare-rel Inv (Int Int Int Int Int Int))
(declare-rel Bad ())

(declare-var activeVer Int)
(declare-var health Int)
(declare-var p2State Int)
(declare-var p3State Int)
(declare-var pcA Int)
(declare-var pcB Int)
(declare-var nextHealth Int)

; Initial state: v1 is active & VALID; v2 and v3 plans are CREATED; both Enactors at PC=0
(rule (Inv 1 1 0 0 0 0))

; --- Enactor A (targetVersion = 2) ---
; Step A0 -> A1: Freshness check (2 > activeVer)
(rule (=> (and (Inv activeVer health p2State p3State 0 pcB)
               (> 2 activeVer))
          (Inv activeVer health p2State p3State 1 pcB)))

; Step A1 -> A2: Non-atomic applyRecord(v2)
; If p2State == CLEANED_UP (3), DnsRecordStore transitions to EMPTY_OR_INVALID (2), else VALID (1)
(rule (=> (and (Inv activeVer health p2State p3State 1 pcB)
               (= nextHealth (ite (= p2State 3) 2 1)))
          (Inv 2 nextHealth (ite (= p2State 3) 3 1) p3State 2 pcB)))

; Step A2 -> A3: cleanupOlderThan(2) (no-op on v2/v3)
(rule (=> (Inv activeVer health p2State p3State 2 pcB)
          (Inv activeVer health p2State p3State 3 pcB)))

; --- Enactor B (targetVersion = 3) ---
; Step B0 -> B1: Freshness check (3 > activeVer)
(rule (=> (and (Inv activeVer health p2State p3State pcA 0)
               (> 3 activeVer))
          (Inv activeVer health p2State p3State pcA 1)))

; Step B1 -> B2: Non-atomic applyRecord(v3)
(rule (=> (and (Inv activeVer health p2State p3State pcA 1)
               (= nextHealth (ite (= p3State 3) 2 1)))
          (Inv 3 nextHealth p2State (ite (= p3State 3) 3 1) pcA 2)))

; Step B2 -> B3: cleanupOlderThan(3) marks v2 as CLEANED_UP (3)
(rule (=> (Inv activeVer health p2State p3State pcA 2)
          (Inv activeVer health 3 p3State pcA 3)))

; --- Error / Typestate Violation ---
; Bad state: DnsRecordStore reaches EMPTY_OR_INVALID (health == 2)
(rule (=> (and (Inv activeVer health p2State p3State pcA pcB)
               (= health 2))
          Bad))

(query Bad :print-certificate true)
