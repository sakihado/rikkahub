# C01 Main-Session Context Baseline — synthetic workloads, not real sessions

Recorded on pre-C01 main (`e225a746`) before changing measurement or context algorithms.
All workloads live in `ContextBaselineWorkloads.kt` and are replayed by `ContextBaselineTest.kt`
using deterministic IDs, timestamps, and offline wire capture (zero live API calls, zero paid OCR).

- `longLoopBacklog` (C06/C08/C10): starts ~268K with 22 old trimmable tool batches already outside
  `keepRecentAgentSteps = 8`, 24 consecutive steps of ~4K each, preference 272K. Replays
  `unmanaged_400k`, `unmanaged_300k_hard_cap` (aborts on hard cap, never counts skipped steps as
  savings), `current_auto`, and test-only `simple_fixed_watermark`.
- `longLoopSliding` (C06/C08/C10): starts ~268K with 0 initially trimmable batches; each of the 24
  steps slides one ~4K batch out of recent protection while adding ~4K.
- `compositeSession` (C03.1/C10): combines early server-search + local mixed turns, 40 mid-session
  already-referenced (`foldCall = false`) calls still carrying ~50.6K chars of inline script args,
  and late concentrated reads. Keeps idle history preview (`55,679`) separate from full compiled
  API input (`55,891`).
- `c031MixedServerAndThought` (C03.1): 10 old local steps under pure local (`10`), server search
  after step 4 (`3`), server search at start (`0`), and server search after step 4 + non-replayed
  plain thought (byte-identical pre-trim wire digest `249495b4842acf20`, drops from `3` to `0`).
- `c031StagedParallelTrim` (C03.1): parallel pair of large-script calls — direct max trim (`302`
  tokens) vs single-item `TRIM` then max trim (stuck at `4,409` tokens).
- `c031AppendRestoresFolded` (C03.1): 2 folded batches followed by small local append (`2,358`
  tokens) vs small local + server search (markers stay in `state.trimmed`, old payloads re-enter at
  `10,524` tokens).
- `perItemReferenceScaling` (C03.1/C10): design discussion (no summary, fixed prose + write +
  failed shell + `ask_user` decision) with 10 / 50 / 200 routine reads comparing full replay,
  output-only trim, and per-item fold (`330` -> `1,650` -> `6,600` reference tokens).
- `investigationHandoff` (C04/C10): read-only investigation with mid-task constraint, `session_state`
  hypothesis disproved in the same step, interrupted before next inference, and resumed on a foreign
  model (Claude) that cannot replay Model A's Responses encrypted reasoning (`with_working_notes` vs
  `without_working_notes`).
- `endToEndParity` (C01/C03): real `TurnEngine` + `ConversationSession` + `SessionContext` +
  rejection retry + idle `manualPlan` + `ContextCommands.TRIM` + toolless `dispatchCompression`.

Re-run via `./tools/fast-check.sh app --tests '*ContextBaselineTest'`.
Synthetic token estimates and local timings are comparative offline baselines, not live bills.

## Independent pre-C01 replay

Replayed both fixture files against the unchanged production tree at `e225a746` (before C01,
without the new meter arguments). The same `baseline.json` matched byte for byte. Do not update
that file to make a later strategy pass. Record its trajectory against these fixed workloads instead.

One ARM64 PRoot / Java 21 unit-test run on the phone. Each cell is **full prompt compilations /
elapsed ms / observed heap delta KiB**. Elapsed time covers the loop, not Gradle. Heap delta is
`max(0, usedAfter - usedBefore)`; GC can mask allocations. A zero is not zero allocation or a
peak-memory measurement. Timings and memory are diagnostic samples, not regression thresholds.

| Original comparison | Backlog | Sliding |
| --- | ---: | ---: |
| Unmanaged, 400K | 24 / 1307 / 27555 | 24 / 242 / 36516 |
| Unmanaged, 300K hard cap | 8 / 79 / 11553 | 9 / 49 / 11279 |
| Pre-C01 automatic | 25 / 2426 / 0 | 43 / 557 / 0 |
| Simple fixed watermark | 25 / 250 / 0 | 43 / 450 / 0 |

The 300K runs stop **before dispatch** on steps 8 and 9, respectively. Their failed final
compilations count; unfinished work is not savings. All other runs complete 24 steps without
a summary. JVM warm-up and run order differ; do not infer a speedup from a single replay.

## H03 originals replay

`ContextBaselineTest` runs both snapshots. `baseline.json` remains the original comparison.
`OriginalWorkloads.kt` rebuilds the same synthetic inputs as v2 declarations, responses and
receipts using the fixture's explicit step numbers, not an importer for real conversations.
`originals.json` records that second run. The investigation and rejection cases enter the
originals path in `TurnEngine` and `SessionContext`, not just a final prompt conversion.

The converter accepts a complete recorded segment or uses a non-routable `unknown-c01`
source. It never uses the destination to infer history. It checks the ordered parts and
local batches after projection. Zero `followingPartCount` places a conclusion after the
results: the separate response slot represents that existing prose, not another dispatch.
`ask_user` answers have a decision and no executor dispatch. A returned shell receipt is
not a thrown tool error: its `success=false`, exit code and output must survive verbatim.

Alongside both whole 402-field snapshots the test checks the ordered digest of all 190
mock HTTP bodies per variant, including successful long-loop steps (not blocked steps).
The comparison fixes otherwise random session IDs, retaining the UUID width. The pairwise
audit found 76 byte-identical bodies, 103 differing only by versioned aliases, seven with
server evidence addresses and four with adjacent marker splitting and aliases. Aliases
mapped one-to-one; no fields are stripped from the regression digests.

- Both complete 24-step trajectories, hard stops (8/9), compilation and commit counts,
  composite costs, staged parallel trim and foreign-model handover match. Adjacent responses
  in one answer do not each incur the history framing allowance. A supplement is a real input.
- Downgraded server evidence points to `history://message/<response>/part/<block>` instead
  of an answer and provider call ID. The `srv-mix` reference is six bytes shorter (two
  estimated tokens). The mixed-transcript trim counts remain 10/3/0/0.
- In `c031AppendRestoresFolded`, substituting a default Responses source incorrectly sent
  `web_search_call` and `late query` (42,828 bytes). With unknown provenance both versions
  send just evidence for `srv-late`: 10,524 tokens / 42,870 bytes versus 10,522 / 42,863.
  Replacing only the seven-byte-longer `/tool/srv-late` address with the response-local
  `/part/0` address makes the bodies identical. The foreign-source control also downgrades;
  the explicitly compatible control sends the same native query byte for byte.
- The Responses adapter serializes adjacent folded markers from separate responses as
  separate assistant items instead of multiple blocks of one item. For 10/50/200 reads,
  marker costs remain 330/1650/6600; folded wire bytes change by −23/+17/+167. Appending a
  server search still restores both folded batches. These are not C03.1 improvements.
- In the end-to-end case the first two request digests match. Versioned tool aliases change
  the reduced retry and the tool-free compression legend. The retry otherwise has identical
  JSON, with three main dispatches, one rejection, one local result, two adopted responses,
  one committed trim and no automatic summary. Idle preview remains 2282 / 1506 net.

## C03.1 local representations

`ContextBaselineTest` starts with the frozen `baseline.json` and `originals.json`, not a
fresh snapshot. It applies only the reviewed deltas and still compares every metric and
the ordered digest of 190 mock HTTP bodies per variant. The unchanged legacy aggregates
cannot establish independent responses in a mixed transcript. They do support upgrading
a complete parallel batch; the composite preview can also release its 40 large arguments.

| Same v2 task | Before (`c919c215`) | C03.1 |
| --- | --- | --- |
| Eligible local steps: plain / after 4 / search first / after 4 with omitted thought | 10 / 3 / 0 / 0 | 10 / 10 / 10 / 10; mixed inputs 7,508 → 1,578 tokens, 31,675 → 7,566 wire bytes |
| Direct / staged parallel trim | 302 / 4,409 tokens | 302 / 302 tokens; 1,207 bytes either way, no second saving |
| Append a local call without / with a server item | 2,358 / 10,522 tokens | 2,358 / 2,392 tokens; 9,654 / 9,825 bytes |
| Composite idle preview, same 55,679-token history | 4 targets, 7,264 net | 50 targets, 35,858 net; no summary |

`CompactReadsTest` additionally uses the same no-handoff design discussion and frozen
fixture tool definitions. With 10 / 50 / 200 reads, one group entry and ordinary trimming
of eligible non-read operations give **524 / 524 / 524** estimated tokens and
**2,407 / 2,407 / 2,408** wire bytes. The separate per-item record comparator above
preserves the non-read operations in full; not all the absolute difference is index cost.
For the group alone, the locator and count grow by one digit. The test uses only a locator
found in the outgoing request to search and read specific versions. `OriginalContextTest`
checks supplement boundaries, archived output, fork, reopened lookup copies and revocation.

## C06 automatic selection vs fixed watermark

On the same 24 business steps as C01, the planner sees a `MainInputWindow` only through the last
completed step. The fixture reports the previous estimate as actual and 85% cached on extension,
without claiming a real tariff. Total input is also the equivalent cost **only under a flat rate
of one, no cache discount**. These two tasks need no extra lookups, summary or control-only
steps. The 300K controls remain interrupted, not savings. Both frozen JSON files stay unchanged.

| Task / strategy | Within 272K | Min–max | Total input | Trim commits / prefix changes | Full compiles |
| --- | ---: | ---: | ---: | ---: | ---: |
| Backlog unmanaged | 1 | 271651–365008 | 7639908 | 0 / 0 | 24 |
| Backlog pre-C06 | 5 | 259646–348944 | 7270436 | 1 / 1 | 25 |
| Backlog fixed | 24 | 79832–271651 | 3134714 | 1 / 1 | 25 |
| Backlog C06 | 24 | 244034–271651 | 6189030 | 4 / 11 | 36 |
| Sliding unmanaged | 1 | 271330–364779 | 7633308 | 0 / 0 | 24 |
| Sliding pre-C06 / fixed | 24 | 267407–271890 | 6455493 | 19 / 19 | 43 |
| Sliding C06 | 24 | 267407–271890 | 6455493 | 19 / 19 | 48 |

The backlog actions occur on steps 2, 8, 15 and 21. Other prefix changes include adding and
removing the optional C04 progress hint. Batching near the tail retains much more original
material than clearing everything eligible (step 2: 248480 vs 79832); the fixed control is
cheaper at the flat rate. Sliding has no extra room to batch: the output trajectory stays the
same. Neither test measures whether a model would later want the originals. Separately,
`AdaptiveContextTest` replays a 64-character excerpt through the actual reader: the initial
fixture went from 246 to 3128 tokens; now it stays at 246 with and without a trusted anchor.
`AutomaticSelectionTest` varies tier type, incremental prefix loss and waiting ceiling independently.

One before/after ARM64 PRoot run on the v2 workload, elapsed ms / observed heap delta KiB
(same GC limitations as above): pre-C06 backlog 1629 / 8694 and sliding 882 / 18579; C06
backlog 1097 / 68513 and sliding 936 / 30124. In that C06 run the fixed comparator took
496 / 0 and 912 / 0 respectively. These are diagnostic samples, not a speedup claim.
Only the final, smaller retry changes in the three-request parity case: the later of the two
equal-value logs (`old-2`) is referenced to preserve the earlier prefix. The same original is
still readable; the model, usage, execution, attempts and tool-free manual summary are unchanged.

**Sensitivity, not a bill or a quote fed to selection.** Reprice the same completed requests
using the fixture's deliberately coarse report (85% cached on an exact extension, **zero** on
*any* prefix change), read ×0.05 and remaining input written ×1.25. At flat / double whole-input
above 272K, in thousands of ordinary-input equivalents, backlog costs 2034 / 3729 unmanaged,
2214 / 3579 pre-C06, 1080 / 1080 fixed and 4592 / 4592 C06. Sliding costs 2032 / 3726 unmanaged
and 6961 / 6961 for each managed trajectory. Main output is identical and omitted. Under these
assumptions the compliance gain is **not** a cost gain. Even moving a short reminder forfeits
all cache in this simulation. Real gateways may reuse a long common prefix; compare actual reports
and where it broke, rather than pricing every rewrite as a complete miss in the online selector.

## C07 review controls

Use `d5f1c6bb` as the before revision. `ContextBaselineTest` still checks every input size
and both aggregate wire digests against the C06 expectations. Keep the synthetic reports
fixed: a hint transition counts as a miss in the coarse proxy (even when the business
prefix extends). The separate calibration counter checks continuity across that transition.

| 24-step C01 task | Within 272K | Total input | Coarse prefix changes | Lost calibration | Full prompt compilations |
| --- | ---: | ---: | ---: | ---: | ---: |
| Backlog | 24 | 6189030 | 11 | 11 → 4 | 36 → 32 |
| Sliding, explicit 8 | 24 | 6455493 | 19 | 19 → 19 | 48 → 48 |

The four hinted requests still require a second **measurement** of the compiled input,
including provider projection, payload, transport and hard limits. They do not recompile the
prompt or rerun tool prompts. No additional model step or handoff. This is not a measured
cache or price improvement. The sensitivity calculation above still applies. In one local
ARM64 PRoot v2 run before / after the fix, elapsed time for the managed 24-step runs was
980 / 925 ms (backlog) and 769 / 720 ms (sliding); heap deltas were 0 / 0 and 39298 / 0 KiB.
Heap deltas are clamped at zero across GC, not allocation counts or peak memory. These are
samples, not a benchmark claim.

Other controls (all offline):

- `OriginalTurnTest` issues eight 56,000-character business logs. Steps 2–8 also mark the
  preceding result, alternating the order of calls. All seven changes survive a reopen.
  Previously only five logs had left by the last request. Check each outgoing projection,
  receipt slots and original reads, not just the final count. `SessionWorkTest` varies three
  receipt types, parallel uncertainty, explicit holds, decision placement and revocation.
- `AutomaticSelectionTest` changes tier exposure with a 1,500-token error or 3,500-token
  growth, and compares a 13K loss against a 248K loss on the **same** baseline. It also
  separates a single cache miss after a hit from cold start and repeated misses. All quotes
  are injected fixtures; production has no trusted quote by default.
- `AdaptiveContextTest` starts below the preference with a folded dependency. Only the
  active case can use an ordinary log as exchange space. An unacceptable combined request
  must leave the starting view intact, even if the intermediate trim measured well.
