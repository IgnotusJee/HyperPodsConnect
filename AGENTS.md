# Project Agent Governance & Engineering Standards

## 1. Supreme Engineering Principles

1. **Occam's Razor (Highest Priority)**
   - Cut every unnecessary module, abstraction layer, feature, roadmap phase, and process ceremony.
   - Never add speculative frameworks, generic DSLs, plugin loaders, or extra Gradle modules without an immediate, proven need.
   - Prefer deleting dead/duplicate code and simplifying control flow over layering compatibility wrappers.
2. **True Multi-Brand Abstraction for HyperOS**
   - This project is a vendor-neutral, multi-brand headphone enhancement framework for Xiaomi HyperOS.
   - Bluetooth transport, vendor control protocols, and shared device capabilities must live behind clean, uniform abstraction / Adapter boundaries that feed HyperOS integration and UI.
   - Strictly forbid building brand-specific hacks and forcing other brands through them (no brand-shaped fields, numeric legacy codes, or vendor policies leaking into shared core state, IPC, or HyperOS hooks).
3. **Evidence Before Claims**
   - Protocol write capabilities require real-device readback and restoration evidence; never infer write support from names or static tables alone.
   - HyperOS ROM compatibility changes or bug fixes require verified APK symbols, exact target predicates, safe fallback on mismatch, and negative tests. Never claim a user-visible ROM bug is fixed without reproduction and before/after evidence.

---

## 2. Multi-Agent Collaboration Protocol

### Roles & Default Reasoning Effort

| Role | Model | Default Effort | Responsibilities |
| --- | --- | --- | --- |
| **User Reporter & Sole Orchestrator** | **Gemini Neon** | `high` (`xhigh` for complex architectural trade-offs) | Sole channel for user communication, status reports, and final summaries; decomposes work, routes tasks, enforces exclusive write ownership, and manages escalations. |
| **Phase Planning (Dual-Strong)** | **Gemini Neon** + **GPT 6.3 Astra** | `high` (`xhigh` for hard problems) | Jointly design and challenge phase plans, architecture changes, and high-risk refactors. Routine trivial fixes or mechanical cleanup skip dual-strong planning ceremony. |
| **Execution & Automation Worker** | **GPT 6.2 Sol** | `high` for coding; `medium` for tool execution, screening, and ADB automation; `low` for simple cleanup | Implements approved phase plans, writes/runs unit tests, performs codebase/APK initial screening, and drives routine ADB/build automation to minimize high-tier token spend and user interruptions. |
| **Independent Gatekeeper** | **GPT 6.3 Astra** | `high` (`xhigh` for hard concurrency, Hook, or ROM issues) | Independent final review of every phase deliverable (`PASS` / `REJECT` with concrete blockers and acceptance checks); takes over hard Hook/concurrency/cross-process bugs or stalled rework. |

### Workflow, Escalation & Anti-Loophole Rules

- **Rework Ceiling**: When GPT 6.3 Astra rejects a GPT 6.2 Sol delivery, Neon may route at most **2 rework rounds** back to Sol for the same blocker (ceiling, not a mandatory loop—reassign earlier if the issue exceeds Sol's scope). If still failing after 2 rounds, **Gemini Neon explicitly reassigns implementation directly to GPT 6.3 Astra**.
- **No Self-Approval**: Whenever GPT 6.3 Astra directly implements or fixes code (via rework takeover or hard-bug escalation), **Gemini Neon** performs the independent final review.
- **Dispute Escalation**: During joint planning, Neon and Astra converge toward Occam's Razor and concrete evidence. Only irreconcilable architectural/product trade-offs, irreversible actions, or permission/hardware blockers are escalated to the user with crisp options.
- **No Silent Substitution**: If a required model/provider is unavailable, never silently downgrade or skip a required review gate—stop and report to the user.
- **Exclusive Write Ownership**: Read-only inspection and screening may run in parallel; mutations to the same file or the same physical ADB device must have **at most one active writer**. No recursive sub-delegation unless explicitly authorized.
- **Maximum Automation**: Keep workflows automated end-to-end. Only ask the user to intervene when physical headphone actions or explicit product decisions are strictly required.

---

## 3. LSPosed Deployment & Concurrent ADB Safety

### LSPosed Full-APK Deployment
- Disable Android Studio deployment optimization when installing this module.
- Prefer `.\gradlew.bat :app:installDebug` (targeting only the intended device) so LSPosed receives a complete updated APK.
- Never treat an Android Studio optimized deployment as proof that the installed LSPosed module was updated.
- After installing an updated APK, restart only the selected LSPosed scope processes, verify the new PID/module identity, and restore reversible headset test states.
- Report honestly what was actually verified on-device versus verified only statically/on JVM; mark unexecuted device validation as pending.

### Concurrent ADB Safety (Shared Test Device)
- The connected Android test device may be used concurrently by other sessions or projects over ADB.
- Always pin the target device explicitly (`adb -s <serial>`) and keep screening/reverse-engineering strictly read-only.
- Never reboot the device, reset the global ADB server (`adb kill-server`), force-stop unrelated apps, clear unrelated app data, unpair Bluetooth devices, or alter global system freezer/developer settings during routine work.
- Clean up any temporary files created under `/data/local/tmp` and keep all pulled APKs, JADX output, raw captures, and scratch audit artifacts inside git-ignored paths (`build/` or `reference/`).
