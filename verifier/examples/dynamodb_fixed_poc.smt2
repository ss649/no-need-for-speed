; Proof-of-concept CHC encoding for the FIXED design (SafeDnsEnactor).
; Same state vector and interleavings as dynamodb_race_poc.smt2, but the apply step is
; DnsRecordStore.applyRecordIfNewer: version and plan-state are re-checked atomically
; with the write, and cleanup only runs if the apply succeeded.
; Expected Spacer result: unsat (Bad is unreachable) -> SAFE.
;
; State: Inv(activeVer, health, p2State, p3State, pcA, pcB)
;   health : 0=UNINIT, 1=VALID, 2=EMPTY_OR_INVALID
;   pXState: 0=CREATED, 1=ACTIVE, 2=SUPERSEDED, 3=CLEANED_UP
;   pcA/pcB: 0=INIT, 1=CHECKED, 2=APPLIED, 3=DONE

(set-logic HORN)

(declare-rel Inv (Int Int Int Int Int Int))
(declare-rel Bad ())

(declare-var activeVer Int)
(declare-var health Int)
(declare-var p2State Int)
(declare-var p3State Int)
(declare-var pcA Int)
(declare-var pcB Int)

(rule (Inv 1 1 0 0 0 0))

; --- Enactor A (v2) ---
; Advisory freshness check
(rule (=> (and (Inv activeVer health p2State p3State 0 pcB) (> 2 activeVer))
          (Inv activeVer health p2State p3State 1 pcB)))
(rule (=> (and (Inv activeVer health p2State p3State 0 pcB) (not (> 2 activeVer)))
          (Inv activeVer health p2State p3State 3 pcB)))
; Atomic applyRecordIfNewer(v2): success
(rule (=> (and (Inv activeVer health p2State p3State 1 pcB)
               (> 2 activeVer) (not (= p2State 3)))
          (Inv 2 1 1 p3State 2 pcB)))
; Atomic applyRecordIfNewer(v2): rejected -> skip cleanup
(rule (=> (and (Inv activeVer health p2State p3State 1 pcB)
               (or (not (> 2 activeVer)) (= p2State 3)))
          (Inv activeVer health p2State p3State 3 pcB)))
; cleanupOlderThan(2): nothing older than v2 is tracked
(rule (=> (Inv activeVer health p2State p3State 2 pcB)
          (Inv activeVer health p2State p3State 3 pcB)))

; --- Enactor B (v3) ---
(rule (=> (and (Inv activeVer health p2State p3State pcA 0) (> 3 activeVer))
          (Inv activeVer health p2State p3State pcA 1)))
(rule (=> (and (Inv activeVer health p2State p3State pcA 0) (not (> 3 activeVer)))
          (Inv activeVer health p2State p3State pcA 3)))
(rule (=> (and (Inv activeVer health p2State p3State pcA 1)
               (> 3 activeVer) (not (= p3State 3)))
          (Inv 3 1 p2State 1 pcA 2)))
(rule (=> (and (Inv activeVer health p2State p3State pcA 1)
               (or (not (> 3 activeVer)) (= p3State 3)))
          (Inv activeVer health p2State p3State pcA 3)))
; cleanupOlderThan(3): marks v2 CLEANED_UP
(rule (=> (Inv activeVer health p2State p3State pcA 2)
          (Inv activeVer health 3 p3State pcA 3)))

; --- Safety property ---
(rule (=> (and (Inv activeVer health p2State p3State pcA pcB) (= health 2)) Bad))

(query Bad)
