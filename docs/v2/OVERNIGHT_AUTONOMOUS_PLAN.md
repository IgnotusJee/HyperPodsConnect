# Overnight Autonomous Engineering Plan (Post-Phase 3 Backlog)

> **Baseline Commit**: `c6b0443` on branch `refactor/v2-audit-and-governance`
> **Execution Mode**: Fully unattended, offline-verifiable (NO physical Android device / NO ADB), 3 sequential waves × 3 strictly file-disjoint isolated Git worktrees.
> **Governance**: Strictly follows [AGENTS.md](../../AGENTS.md) — Occam's Razor, True Multi-Brand Abstraction, Evidence Before Claims, No Self-Approval, and 2-round rework ceiling.

---

## 1. Execution Architecture & Token Discipline

- **Top-Level Orchestrator (Gemini Neon)**: Ultra-thin routing, wave integration (cherry-pick/merge), quota-gate enforcement, and final report. Minimize Gemini turns by launching all 3 worktrees of a wave in parallel, batching reviews in parallel, and only waking on completions or scheduled quota checks.
- **Parallel GPT Workers (`isolation: "worktree"`)**: Each wave spawns 3 GPT workers (`gpt-6.2-sol` / `gpt-6.3-astra`) with **strictly disjoint file ownership** so merges are conflict-free.
- **Independent Review Gate (No Self-Approval)**:
  - `gpt-6.2-sol` implementations → independently reviewed by `gpt-6.3-astra` (`high`).
  - `gpt-6.3-astra` implementations (`W1-A`, `W2-C`) → independently reviewed by **Gemini Neon** (or another non-author reviewer per `AGENTS.md`).
  - Rework ceiling: at most 2 Sol rework rounds per blocker before reassigning to Astra.

### Hard Stop Conditions (Highest Priority)

1. **GPT Quota Reset (100% Remaining, ~06:00 local time)**:
   - Monitor Codex `rate_limits` periodically (via `codex app-server` `account/rateLimits/read` or latest `~/.codex/sessions/**/*.jsonl` `payload.rate_limits`).
   - If quota resets (`primary.used_percent <= 1.0` after previously observing `used_percent >= 10.0`, OR `primary.used_percent` drops sharply by `>= 20%`, OR `primary.resets_at` advances to a newer epoch):
     - **IMMEDIATELY cancel all running GPT delegates (`task_cancel`)**, stop starting new tasks, do NOT burn the fresh cycle's quota, leave the repo clean (commit/push any already-passed wave work), and report status to the user.
2. **GPT Quota Exhausted**:
   - If `primary.used_percent >= 100.0`, `rate_limit_reached_type != null`, or GPT delegation fails with quota/rate-limit error:
     - **STOP immediately** (no silent substitution or downgrade per `AGENTS.md`), leave repo clean, push passed commits, and report progress.
3. **All 9 Tasks Completed**:
   - Once Wave 1 + Wave 2 + Wave 3 pass independent review and the final integrated offline gate passes, **STOP** — do NOT manufacture speculative backlog just to burn quota.

---

## 2. Wave Plan & Disjoint File Ownership

### Wave 1 — Correctness, Privacy & Network Failure Handling

| Task | Model | Exclusive File Ownership | Core Objective & Offline Gate |
| --- | --- | --- | --- |
| **W1-A**: SPP connection teardown generation safety | `gpt-6.3-astra` (`high`) | `transport/android/src/main/kotlin/.../SppTransport.kt`<br>`transport/android/src/test/kotlin/.../{SppTransportTest,FakeSppSocket}.kt` | Fix concurrent `close()` vs blocked `connectJob.await()` race & shared termination flag across reopen. Reopen **same** `SppTransport` instance repeatedly with fresh sockets; zero surviving connect/reader/writer jobs; late connect success/failure cannot resurrect closed transport or overwrite replacement. Run `:transport:android:testDebugUnitTest`. |
| **W1-B**: Fixture privacy & capture sanitizer gaps | `gpt-6.2-sol` (`high`) | `tools/verify_fixture_privacy.py`<br>`tools/bluetooth-capture/analysis/sanitize.py`<br>`tools/tests/test_fixture_privacy.py` (new)<br>`tools/tests/test_capture_sanitize.py` (new) | Detect quoted JSON sensitive fields (`"token"`, `"adbSerial"`, `"IRK"`, etc.) & common MAC delimiters while preserving legitimate placeholders. Fix `sanitize.py` failing to catch UTF-8 names embedded between invalid binary bytes; conservatively exclude name-bearing device-list responses; rejected raw frames must never leak to sanitized outputs. Existing fixtures unchanged & pass. Run `python -B -m unittest discover -s tools/tests` & `python -B tools/verify_fixture_privacy.py`. |
| **W1-C**: Official artwork network failure testability | `gpt-6.2-sol` (`high`) | `app/src/main/java/org/hyperpods/connect/utils/RootManager.kt`<br>Optional `OfficialArtworkDownloader.kt`<br>`app/src/test/java/org/hyperpods/connect/utils/RootManagerArtworkTest.kt` | Add clean injectable connection seam (zero live network, no TLS bypass, no alternate CDN, no retries/new deps). Exercise TLS handshake failure, DNS failure, timeout, HTTP redirects/errors, invalid MIME, empty body, oversized declared/chunked responses, and valid multi-resource success. Fail fast on first resource error, avoid logging full raw URLs, disconnect/close streams on all paths, reuse `DeviceArtworkValidator.MAX_BYTE_COUNT`. Run `:app:testDebugUnitTest :app:testReleaseUnitTest`. |

### Wave 2 — Protocol Integrity & Archive Persistence

*(Start Wave 2 from the integrated Wave 1 commit.)*

| Task | Model | Exclusive File Ownership | Core Objective & Offline Gate |
| --- | --- | --- | --- |
| **W2-A**: Sony `TandemStreamDecoder` interrupted-escape recovery | `gpt-6.2-sol` (`high`) | `protocol/sony/src/main/kotlin/.../frame/TandemStreamDecoder.kt`<br>`protocol/sony/src/test/kotlin/.../TandemCodecTest.kt` | Fix `escaped` branch consuming a following `SOF` as an invalid escape and discarding the next valid frame. Reproduce `SOF + ESCAPE + valid encoded frame` across every chunk boundary; recover valid frame once; test malformed escapes, oversized bodies, reset, embedded escaped markers, and concatenation. Existing captures unchanged. Run `:protocol:sony:test`. |
| **W2-B**: OPPO `OppoMessageCodec` frame-length consistency | `gpt-6.2-sol` (`high`) | `protocol/oppo/src/main/kotlin/.../message/{OppoMessageCodec,OppoMessage}.kt`<br>`protocol/oppo/src/test/kotlin/.../{OppoStreamDecodingTest,OppoParsersTest,OppoSessionTest}.kt` | Validate `encodedLength` consistency and reject/mark surplus inner payload bytes so trailing bytes cannot appear as a complete message; preserve truncated-packet diagnostic contract; malformed frames must never satisfy waiters or update state; test multibyte lengths, malformed varints, fragmentation, adjacent valid frames. Existing golden/capture fixtures unchanged. Run `:protocol:oppo:test`. |
| **W2-C**: `DeviceProfileArchive` & `DeviceProfileRepository` hardening | `gpt-6.3-astra` (`high`) | `core/src/main/kotlin/.../profile/DeviceProfileArchive.kt`<br>`core/src/test/kotlin/.../profile/DeviceProfileArchiveTest.kt`<br>`app/src/main/java/.../profile/DeviceProfileRepository.kt`<br>`app/src/main/java/.../ui/pages/SettingsPage.kt`<br>`app/src/test/java/.../profile/DeviceProfileRepositoryTest.kt` (new) | Reject malformed/negative/future schema versions, conflicting duplicate IDs, invalid enums, and mismatched fingerprints before persistence; preserve unversioned & legacy `CLEAR_BASS` migration + round-trips. Bound external import size, move document I/O off UI thread, serialize repository RMW across instances. Robolectric tests prove failed imports leave prefs intact and concurrent writes preserve both devices. Run `:core:test :app:testDebugUnitTest :app:testReleaseUnitTest`. |

### Wave 3 — Release Integrity & Targeted Cleanup

*(Start Wave 3 from the integrated Wave 2 commit.)*

| Task | Model | Exclusive File Ownership | Core Objective & Offline Gate |
| --- | --- | --- | --- |
| **W3-A**: CI signing isolation & Python regressions | `gpt-6.2-sol` (`high`) | `.github/workflows/build.yml` | Split read-only validation from signing/publishing permissions (`contents: write` & signing secrets restricted strictly to publishing path). Add temporary keystore cleanup traps, password env refs, deterministic APK selection, `apksigner verify`, explicit Java 22 toolchain matching Gradle modules, and W1-B Python unittest step. Preserve unsigned artifact fallback and all existing checks. Validate locally via YAML/syntax checks, `bash -n`, and synthetic disposable keystore test in `build/`. |
| **W3-B**: Complete LSPosed APK metadata verification | `gpt-6.2-sol` (`high`) | `app/build.gradle.kts` | Extend existing packaging verification task (no new module/plugin) to verify exact `java_init.list` entry, `minApiVersion=101`, `targetApiVersion=101`, `staticScope=true`, and existing 4-package scope. Test missing/duplicate/wrong metadata on disposable APK copies under `build/`. Run `:app:assembleDebug :app:assembleRelease :app:verifyDebugPackaging :app:verifyReleasePackaging`. |
| **W3-C**: Remove verified dead resources & modernize debug clipboard | `gpt-6.2-sol` (`medium`) | `app/src/main/res/values/{strings,colors,dimens}.xml`<br>`app/src/main/res/values-zh-rCN/strings.xml`<br>`app/src/main/res/drawable/{ic_nav_info,ic_nav_settings}.xml`<br>`app/src/main/java/.../ui/pages/RfcommDebugPage.kt` | Verify static & dynamic references before removing unused resources while keeping zh-CN/default translation parity. Replace deprecated `LocalClipboardManager` in `RfcommDebugPage.kt` preserving copied log content & feedback. Reduce verified `UnusedResources` warnings with zero new lint errors/suppressions. Run `:app:lintDebug :app:test :app:assembleDebug :app:assembleRelease`. |

---

## 3. Explicitly Excluded (Do Not Cross These Boundaries)

- No blanket further decomposition of `SonySession`, `OppoSession`, or HyperOS hooks based solely on line count.
- No speculative dependency upgrades, global lint suppressions, indiscriminate KTX rewrites, or removal of required synchronous preference commits.
- No new unverified protocol writes, capability whitelists, ROM predicates, TLS certificate bypasses, or speculative vendor abstractions.
- No ADB commands, device deployment, live CDN downloads, GitHub release publishing, or claims of physical-device verification.

---

## 4. Final Integrated Offline Gate

Run after Wave 3 integration (substitute `.\gradlew.bat` on Windows; use `bash gradlew` on Linux):

```bash
python -B -m unittest discover -s tools/tests
python -B tools/verify_fixture_privacy.py

bash gradlew \
  :core:test \
  :protocol:oppo:test \
  :protocol:sony:test \
  :transport:android:testDebugUnitTest \
  :app:test \
  :app:lintDebug \
  :transport:android:compileDebugAndroidTestKotlin \
  :app:compileDebugAndroidTestKotlin \
  :app:assembleDebug \
  :app:assembleRelease \
  :app:verifyDebugPackaging \
  :app:verifyReleasePackaging

git diff --check c6b0443..HEAD
```
