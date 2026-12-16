# Use the project-local JDK in .tools/ if present, otherwise fall back to PATH.
JDK_HOME ?= $(firstword $(wildcard .tools/jdk-*))
ifneq ($(JDK_HOME),)
JAVAC = $(JDK_HOME)/bin/javac
JAVA = $(JDK_HOME)/bin/java
else
JAVAC = javac
JAVA = java
endif
SRC_DIR = src
OUT_DIR = out
MAIN_CLASS = com.dynamodb.dns.Main

.PHONY: all build run run-all run-normal run-race run-fixed verify verify-compile test-specs clean

all: build

build:
	mkdir -p $(OUT_DIR)
	$(JAVAC) -g -d $(OUT_DIR) $(shell find $(SRC_DIR) -name "*.java")

run: build
	$(JAVA) -cp $(OUT_DIR) $(MAIN_CLASS) both

run-normal: build
	$(JAVA) -cp $(OUT_DIR) $(MAIN_CLASS) normal

run-race: build
	$(JAVA) -cp $(OUT_DIR) $(MAIN_CLASS) race

run-fixed: build
	$(JAVA) -cp $(OUT_DIR) $(MAIN_CLASS) fixed

run-all: build
	$(JAVA) -cp $(OUT_DIR) $(MAIN_CLASS) all

clean:
	rm -rf $(OUT_DIR) verifier/target

# ---------------------------------------------------------------------------
# Verifier (SootUp + Z3/Spacer). Uses the project-local Maven + offline repo in
# .tools/m2 (populated once with network access via `dependency:go-offline`).
# ---------------------------------------------------------------------------
MVN = $(CURDIR)/.tools/apache-maven-3.9.9/bin/mvn
M2_REPO = $(CURDIR)/.tools/m2
MVN_RUN = cd verifier && JAVA_HOME=$(CURDIR)/$(JDK_HOME) $(MVN) -B -q -o -Dmaven.repo.local=$(M2_REPO)

verify-compile:
	$(MVN_RUN) compile

# Runs the automated SootUp + Typestate + Z3/Spacer verifier on DnsEnactor and SafeDnsEnactor.
verify: build verify-compile
	$(MVN_RUN) exec:java -Dexec.args="$(CURDIR)/$(OUT_DIR)"

test-specs:
	bash verifier/scripts/test_specs.sh
