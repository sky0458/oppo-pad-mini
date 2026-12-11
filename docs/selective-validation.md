# Selective Validation (CI group)

Stable control branch: `ci/selective-validation`. Workflow: `.github/workflows/selective-validation.yml`. Update only `.github/selective-validation.json` on this branch to launch a new run; never create a new workflow/branch for each retry. Use full 40-character tested source SHA, explicit task list and a unique request_id. Example:
```json
{"source_sha":"3cc1b9701d7f8e34402d0d79ec84a8f13bd421e6","tasks":["arm64-core","arm64-packets"],"request_id":"arm64-recheck-001"}
```
For plan-only verification set tasks=[] and plan_only=true. No implicit all/default task. Jobs are independent, fail-fast false, with per-task artifact identity and run-attempt suffix. GitHub's Re-run failed jobs retries only failures at the same SHA; when code changes, submit a new request with the new immutable SHA and affected task IDs. Do not rerun passed tasks just to make a new green run. Concurrent requests do not cancel each other. Test source is checked out with full history; source SHA and frozen baseline are checked before relevant tests. Control SHA is distinct from source SHA. No secrets, no fixed-certificate signing, no releases, no branch promotion, no changes to full Android CI or its thresholds. Debug APK is debug-signed, not the fixed-certificate installable package. Final official CI/signing remains on its authorized branch.

| Task ID | Scope |
|---|---|
| benchmark-harness | Existing benchmark/checkpoint Python unit tests |
| rust-tests | Release/debug Rust and version correctness |
| host-jni | Production Socket/JNI correctness |
| native-release | Unchanged 105 historical comparisons and paired thresholds |
| arm64-idct | ARM64 IDCT differential |
| arm64-core | ARM64 MVS core differential |
| arm64-packets | ARM64 MVS packet differential |
| arm64-tests | ARM64 release library tests |
| native-jni-performance | JNI/Zlib/MVS/reader benchmarks |
| presentation-smoke | Existing presentation smoke |
| loopback-0190 / 0192 / 0193 / 0194 | Respective existing historical loopback gate |
| android-quality | Android qualityGate and two debug variants |
| debug-apk | Debug APK with source identity and ABI/alignment verification |

The workflow also defines workflow_dispatch, but GitHub only exposes manual dispatch for a workflow present on the default branch; request-file push is the supported route without modifying main. Existing historical runs remain in Actions; no new runs should be launched from obsolete per-incident workflows. Existing active runs are not canceled. A successful selective run is not full CI approval. No signing secrets may be added to this arbitrary-source workflow.
