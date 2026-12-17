#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
hp=app/src/appleHpLab/java/io/github/externalvnc/hpbridge
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 17 -d "$out" \
    "$hp/OfflineSurfaceProbe.java" "$hp/OfflineCallbackLedger.java" "$hp/OfflineListenerAudit.java" \
    scripts/validation/OfflineListenerAuditTest.java \
    scripts/validation/OfflineSurfaceProbeTest.java scripts/validation/OfflineCallbackLedgerTest.java \
    scripts/validation/OfflineTwoStageProofModel.java scripts/validation/OfflineTwoStageProofModelTest.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$out" io.github.externalvnc.hpbridge.OfflineSurfaceProbeTest
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$out" io.github.externalvnc.hpbridge.OfflineCallbackLedgerTest
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$out" io.github.externalvnc.hpbridge.OfflineTwoStageProofModelTest
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$out" io.github.externalvnc.hpbridge.OfflineListenerAuditTest
