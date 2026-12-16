#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
JDK_DIR="$(ls -d "${ROOT_DIR}/.tools"/jdk-* 2>/dev/null | head -1 || true)"
MVN_BIN="${ROOT_DIR}/.tools/apache-maven-3.9.9/bin/mvn"
M2_REPO="${ROOT_DIR}/.tools/m2"

if [[ -n "${JDK_DIR}" ]]; then
    export JAVA_HOME="${JDK_DIR}"
    JAVA_BIN="${JDK_DIR}/bin/java"
else
    JAVA_BIN="java"
fi

cd "${ROOT_DIR}/verifier"
if [[ ! -s target/cp.txt ]]; then
    "${MVN_BIN}" -B -q -o -Dmaven.repo.local="${M2_REPO}" compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
else
    "${MVN_BIN}" -B -q -o -Dmaven.repo.local="${M2_REPO}" compile
fi
CP="target/classes:$(cat target/cp.txt)"

TARGET_JAVA="${ROOT_DIR}/verifier/examples/FileProtocolRace.java"
SPEC_DIR="${ROOT_DIR}/verifier/examples/specs"

PASS=0
FAIL=0

run_case() {
    local name="$1"
    local spec="$2"
    local target="$3"
    local expect_exit="$4"
    local expect_grep="$5"

    set +e
    out="$("${JAVA_BIN}" -cp "${CP}" com.verifier.VerifierMain "${TARGET_JAVA}" --spec "${SPEC_DIR}/${spec}" --target "${target}" 2>&1)"
    rc=$?
    set -e

    if [[ "${rc}" -eq "${expect_exit}" ]] && grep -qE "${expect_grep}" <<< "${out}"; then
        printf "  [PASS] %-24s (exit=%d, matched '%s')\n" "${name}" "${rc}" "${expect_grep}"
        PASS=$((PASS + 1))
    else
        printf "  [FAIL] %-24s (exit=%d expected=%d, expected grep '%s')\n" "${name}" "${rc}" "${expect_exit}" "${expect_grep}"
        echo "${out}" | sed 's/^/         /'
        FAIL=$((FAIL + 1))
    fi
}

echo "Running spec-validation & wrong-annotation rejection suite..."
run_case "typo_class"          "typo_class.spec"          'FileProtocolRace$SafeWorker'  3 "INVALID SPEC.*class not found"
run_case "typo_method"         "typo_method.spec"         'FileProtocolRace$SafeWorker'  3 "INVALID SPEC.*method 'flsuh' not found"
run_case "undeclared_global"   "undeclared_global.spec"   'FileProtocolRace$SafeWorker'  3 "INVALID SPEC.*undeclared global 'g_missing'"
run_case "bad_syntax"          "bad_syntax.spec"          'FileProtocolRace$SafeWorker'  3 "INVALID SPEC.*unclosed '\\('"
run_case "bad_arg_index"       "bad_arg_index.spec"       'FileProtocolRace$SafeWorker'  3 "INVALID SPEC.*\\\$arg0 out of bounds"
run_case "wrong_initial_state" "wrong_initial_state.spec" 'FileProtocolRace$SafeWorker'  0 "WARNING \(spec\).*already violated in the initial state"
run_case "too_strict"          "too_strict.spec"          'FileProtocolRace$SafeWorker'  0 "result: RACE_FOUND"
run_case "correct_safe"        "correct.spec"             'FileProtocolRace$SafeWorker'  0 "result: SAFE"
run_case "correct_buggy"       "correct.spec"             'FileProtocolRace$BuggyWorker' 0 "result: RACE_FOUND"

echo "Summary: ${PASS} passed, ${FAIL} failed."
[[ "${FAIL}" -eq 0 ]]
