# C01 Main-Session Context Baseline — synthetic workloads, not real sessions

Current automatic and manual controls: [C07.1E](#c071e-production-selection), [C08–C09](#c08-c09-targeted-rework), [C10](#c10-manual-maintenance).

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

Use `d5f1c6bb` as the before revision. At `9dba90a2`, `ContextBaselineTest` checked every input size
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

## C07.1A local strategy matrix

Production `46da8696` (only docs since `9dba90a2`). Run `./tools/fast-check.sh app --tests '*LocalStrategyMatrixTest'`.
Read `matrix`, `trajectory` (`*` = new references) and `split` in the test's XML under
`app/build/test-results/testGithubDebugUnitTest/`. The first unequal outbound body is located
by digest, not by when an internal reason code changes. `split` shows the unmodified input,
group count if inspected, decision, competing input / additional rewrite / tier (`*` selected),
then actual input and newly referenced calls. The C01 snapshots above are unchanged.

- Same C01 v2 originals, order, Responses target, tools, pins and 24 business additions.
  Separate starting policies **8** (explicit eight) and **A** (adaptive, here three batches),
  272K / 75%, 400K provider limit, local only. **F** trims all eligible positive groups once
  strictly above 272K; **C** is `WorkloadPolicy`. Neither uses manual permissions. Same
  `ContextManager.prepare`, automatic offers (checked by source and parallel group at the
  first unknown-price pressure), compiler, meter, hints and `MainInputWindow`.
- Check the adopted `ConversationContext` including records via a temporary JSON file, re-read
  it for the next step, check the actual projection against the originals and capture the
  provider body at C01's offline interceptor. A scripted response completes one sample only
  after dispatch. Not a live Agent, Room durability or a test of model comprehension.
  No marks, new notes, retries, summary, file reinvestigation or real usage reports.
- All sent requests have synthetic input equal to local measurement and 128 output. Unlike the
  frozen coarse proxy, read 85% of the available ordered common prefix (capped at input, round
  down; cold start zero), write the rest. Measure **additional** lost prefix against this step's
  unchanged projection, not the whole previous request. Never charge this loss a second time.
  No future events, cache hits or lookups are inputs to the choice.

**Unknown price, no lookups.** Rows are completed tasks, not a mix with hard stops.
Input min / lower median / max; edits = trim commits / newly referenced calls; loss = additional
prefix tokens. Full compiles / all measurements include candidate trials; only measurement
repeats for hints. Time (ms) / positive heap delta (KiB) is one ARM64 PRoot sample including
fixture I/O and wire capture, not peak allocation or a speed ranking (GC can zero the delta).

| Task | Arm | ≤272K | Min/med/max | Input | Read / miss | Edits | Loss | Compile/meas | ms/KiB |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| backlog | OFF | 1 | 271651/316300/365008 | 7639908 | 6180566/1459342 | 0/0 | 0 | 24/24 | 799/0 |
| backlog | F8 | 24 | 79832/124481/271651 | 3134886 | 2296746/838140 | 1/26 | 259883 | 25/29 | 742/18312 |
| backlog | C8 | 24 | 244034/256625/271651 | 6189030 | 4820231/1368799 | 4/23 | 253253 | 32/36 | 1316/0 |
| backlog | FA | 24 | 31832/76481/271651 | 2030886 | 1399146/631740 | 1/36 | 259883 | 25/29 | 670/83827 |
| backlog | CA | 24 | 242197/258433/271678 | 6211360 | 4931831/1279529 | 4/26 | 150599 | 32/36 | 1153/8820 |
| sliding | OFF | 1 | 271330/316023/364779 | 7633308 | 6175150/1458158 | 0/0 | 0 | 24/24 | 647/0 |
| sliding | F8 | 24 | 267407/268465/271890 | 6455493 | 4713264/1742229 | 19/24 | 637866 | 43/43 | 904/16729 |
| sliding | C8 | 18 | 267407/268891/272741 | 6479445 | 4878673/1600772 | 13/24 | 467220 | 48/48 | 952/15013 |
| sliding | FA | 24 | 247442/256915/271820 | 6208143 | 4934432/1273711 | 4/26 | 138131 | 28/32 | 569/0 |
| sliding | CA | 24 | 247866/259604/271750 | 6224115 | 4947719/1276396 | 4/25 | 134482 | 32/36 | 773/61434 |

24 requests / 3072 output each, 100% simulated coverage. Five rolling windows of 20:
all 20/20 where all steps hit; sliding C8 14–15/20 (six isolated misses, max +741);
OFF 0–1/20 (23 consecutive misses, max +93008 / +92779). At 300K OFF stops before
sending #8 / #9: **incomplete**, 7 / 8 sent, 1986796 / 2284404 input, 896 / 1024 output.

**Reprice vs rerun.** Ordinary-input equivalents including output ×1, rounded to nearest unit.
Flat charges all input ×1. Cache charges read ×0.05, write ×1.25. Whole / excess add a
×2 input tier above 270K on that same cache tariff. Excess bounds reflect unknown placement
of hits. For each tariff, left is post-hoc on UNKNOWN; right is after injecting that tariff
before selection (`=` means identical wire throughout). No real quote or bill.

| Task | Arm | Flat | Cache | Whole | Excess |
|---|---|---:|---:|---:|---:|
| backlog | F8 | 3137958 = | 1165584 = | 1505148 = | 1167648 = |
| backlog | C8 | 6192102 = | 1955082 = | 2294646 → 1914096 | 1957146 = |
| backlog | FA | 2033958 = | 862704 = | 1202268 = | 864768 = |
| backlog | CA | 6214432 = | 1849075 = | 2388662 → 1802865 | 1851316..1855579 = |
| sliding | F8 | 6458565 = | 2416521 = | 3022854 = | 2418520..2426584 = |
| sliding | C8 | 6482517 → 6462558 | 2247971 → 2417513 | 3256032 → 2523920 | 2250685..2275928 → 2418520..2426584 |
| sliding | FA | 6211215 = | 1841932 = | 2247919 = | 1843686..1845870 = |
| sliding | CA | 6227187 = | 1845953 = | 2251924 → 1832446 | 1847703..1849803 = |

**Lookups, UNKNOWN backlog.** Only after receiving #2, check one exact output marker:
`backlog-1`, `recent-24-a` (just outside eight) or `recent-29-a` (just outside three).
Same wire through #2. If absent, require the outbound ref, execute `conversation_history`
read (512 characters) on the v2 branch, require the marker on the next wire, then continue
all 22 remaining events. Each nonzero cell: **one** immediate extra request (+128 output),
net additional input / net additional cache-priced cost across the entire task. Zero means
identical wire to no lookup, not a claim about model recall.

| Arm | Early | Edge 8 | Edge A |
|---|---:|---:|---:|
| F8 | 85858/20306 | 86456/20470 | 0 |
| C8 | 0 | 264824/58300 | 0 |
| FA | 37858/9266 | 38456/9430 | 38456/9430 |
| CA | 0 | 0 | 253534/59482 |

**Where the requests diverge.** All four UNKNOWN arms send the same first request.

- Backlog #2: 275710 before maintenance. F8 / FA take all 24 / 29 groups (26 / 36 calls).
  C8 considers unchanged, 266110 and 248480, taking the last (batches 22–24);
  CA considers unchanged, 266110 and 246910, taking the last (27–29). First rewrite loss
  90080 / 43027 vs 259883 for either F. C8 acts again at 8/15/21 and CA at 9/15/23.
  The early lookup saved by C does not pay for carrying the extra originals on these tasks.
  F8 exceeds the old simple total by 172 because the shared path includes four 43-token hints.
- Sliding #2: 275393. F8 and C8 both take the two available groups to 267407. FA takes
  seven to 247442; CA compares 275393 / 271400 / 251435 and takes six, preserving the first.
  FA acts again at 9/15/21, CA at 8/14/20. Same four edits and compliance: do not credit
  the forecast with the improvement from F8 to FA. At #11 C8 alone waits at 272031 instead
  of paying 32504 prefix tokens to reach 268039. It batches at #12, not never. Repeating this
  saves six edits but costs six hits. Switch only to the old C01 reports (85% of input on
  extension without hint change, otherwise no hit, no detailed breakdown): C8 takes that cut,
  back to 19 edits and 24 hits. No other UNKNOWN managed wire changes in either loop.
- Injecting WHOLE shifts both C arms to #1 (PRICE_TIER) even below preference: backlog
  271651 → 262051, sliding 271330 → 267337. All 24 hit, no tier crossings. In C8 / CA order:

| Task, injected | First diff vs UNKNOWN | Input | Read / miss | Edits | Loss | Compile/meas |
|---|---:|---:|---:|---:|---:|---:|
| Backlog C8 whole | 1 | 6051590 | 4711220/1340370 | 5/24 | 252091 | 34/38 |
| Backlog CA whole | 1 | 6053020 | 4805402/1247618 | 5/26 | 140999 | 34/38 |
| Sliding C8 whole | 1 | 6435614 | 4603058/1832556 | 24/24 | 747556 | 48/50 |
| Sliding CA whole | 1 | 6148258 | 4879957/1268301 | 6/27 | 146327 | 36/40 |
| Sliding C8 flat or cache | 10 | 6459486 | 4716597/1742889 | 19/24 | 637937 | 48/48 |
| Sliding C8 excess | 11 | 6455493 | 4713264/1742229 | 19/24 | 637866 | 48/48 |

Flat and cache choose 271961 over 267968 at #10; excess takes the #11 cut. These C8
runs regain all six hits, but cache and excess cost more than repricing UNKNOWN. A whole-tier
quote improves C against its own unquoted path, not necessarily against F (see backlog).
The experiment isolates resource selection as a bundle, not each scoring term or the real
frequency with which evidence will be needed again.

## C07.1B offline screening

**Falsifiers before the runs** (base `fb7dbb27`, production still `9dba90a2`). Keep FA as the
strong comparator and CA as an independent control. Alter one decision at a time, including
when a simpler policy wins. No credit for violating protection, skipping work, a cheaper
single forecast, or a putative batch not actually collected on a subsequent request.

- Concentrate eligible stock vs a short tail. Keep one ordinary group at the leading or
  trailing edge only if it can prevent complete extra requests at tolerable carry. Check
  wrong-edge probes, no return, repeated lookups, processed advice and fresh activation.
- A shorter prefix alone does not justify waiting. Compare it with the remaining non-reused
  input relative to doing nothing; drop the gate if its decisions don't improve the task.
- One over-limit step vs immediate action. Reject a general wait if frequent deviations,
  early termination or lost eligibility outweigh batching. Require incremental evidence
  for predicting recoverable growth or looking past outgoing samples over a simple wait.
- Compare economic tier recognition with both ignoring price and always avoiding a whole
  crossing when feasible. Include a costly early break, natural invalidation, missing
  reports and excess-only pricing. Fewer crossings alone is not a win.
- Vary one preference at a time; separate changed eligibility from changed decisions.
  Count attempted work, actual holds, misses, rolling compliance and overhead, not knobs.

Run `./tools/fast-check.sh app --tests '*LocalStrategyScreenTest'` (`*LocalStrategyMatrixTest`
for the A controls). Same XML location and units as A. `LocalStrategyReplay` shares the v2
converter, actual `ContextManager.prepare`, compiled dispatch guard, offline Responses body
capture, JSON state round trip and `MainInputWindow`. B varies only discretionary cuts;
restoration demand, existing stages and capacity pressure go to the production chooser, not
a manual selector. No production flag, new summary, real model, new Agent loop or device DB.
`split` compares the first different wire digest, with group identity checked when both
inspect. `trial` lists remeasured sizes. `matrix` includes scans, full compilations / all
measurements, completed simulated requests (128 output each plus the extra envelope and
arguments on a mixed `session_state` call), report coverage, cumulative
input, hits and rolling min/max, peak overshoot / longest run, trim events / calls, prefix
loss and post-hoc prices in A order. Missing reports stay missing to the chooser; the offline
meter can still reprice its own simulated traffic. Timing includes checks and fixture I/O;
heap delta is not peak allocation. A visible reference or page is not proof of comprehension.

**Separate alternatives starting from F** (`ScreeningPolicy`). F is A's simple watermark, C is
unmodified `WorkloadPolicy`. Same `InformationPolicy.AGENT`, full eligible groups only.

- TAIL takes the shortest late suffix estimated to cover the gap. FIRST / EDGE leave the
  oldest / newest *ordinary*, non-redundant eligible group if the rest can meet the target;
  remeasure and fall back to all if necessary. Position is a proxy, not evidence of need.
- WAIT keeps one over-limit request before reconsidering, only below the expansion ceiling
  (automatic: twice the current observed increment, 256 minimum allowance, 10% cap). No second wait while
  over. SINGLE permits that wait for one group only. LOSS / NET instead trial the all-cut
  and wait if the structural penalty exceeds one step of carrying the saving. Neither is a
  tariff. PREDICT alone inspects the pool every step: veto WAIT if the estimated local floor
  plus business growth minus new recoverable stock would still exceed target. New stock is
  today's pre-cut amount minus yesterday's **post**-cut balance. Nothing future is spent.
- RATE vetoes WAIT below the requested measured rate. ROLL changes only that test on a full,
  completely measured window: look at the 12 staying samples instead of all 20. A separate
  follow-up, PACED, combines only SINGLE and RATE; compare it to both parents. No assumed
  future reports. Seeded 15/20 histories are synthetic priors, not extra completed work.
- AVOID also takes F's all-cut below the preference if it can avoid a known whole-input
  crossing now. ECON prices those same two alternatives once, using the pre-step reuse
  estimate (cold start zero; unavailable estimate abstains). Input only; equal outputs cancel.
  Ordinary preference cuts are unchanged. No extra tier rule for excess-only charging.

### Concentrated stock, position and evidence

UNKNOWN, adaptive, 24 business steps, 272K / 75%, no further evidence needed. All hit 24/24.
Prices below are **post-hoc** A cache equivalents (including output), not selection inputs.
`Δwork` is signed, defined below. Time / positive heap delta: one ARM64 JVM sample, ms/KiB.

| Arm | #2 sent | Total input | Cache | Edits / calls | Loss | Δwork | Compile / meas | ms/KiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| F | 31832 | 2030886 | 862704 | 1/36 | 259883 | 16177 | 25/29 | 750/18352 |
| C | 246910 | 6211360 | 1849075 | 4/26 | 150599 | 40551 | 32/36 | 1085/0 |
| TAIL | 266110 | 6497418 | 2063094 | 22/23 | 279260 | 185870 | 46/46 | 1459/22863 |
| FIRST | 39864 | 2215622 | 905137 | 1/35 | 251796 | 16122 | 25/29 | 737/30570 |
| EDGE | 41432 | 2251686 | 923280 | 1/34 | 259883 | 25777 | 25/29 | 750/0 |

For the same prepared step, let `N` be measured size, `P` possible common prefix with the
last sent projection, 0 = unchanged, 1 = selected. Distinguish `max(0,P0−P1)` (lost prefix),
`N1−P1` (structurally outside reuse, **including new content**), and `Δwork = (N1−P1)−(N0−P0)`
(net change of that floor, not an identification of individual retained tokens). `reprocess`
sums the last two for comparable pairs only, including hint changes. The *simulated* miss
is `N1−floor(.85 P1)`, charged once; neither loss nor Δwork is a second invoice.

- Backlog #2, 29 groups: F takes all, `(275710,271493) → (31832,11610)`. Loss **259883**,
  net release **243878**, remaining **20222** vs **4217**, Δwork **16005**. Simulated miss
  **21964** vs **44941** unchanged. C breaks later at 228466 but still has 18444 outside
  reuse, then carries the originals. Changing only tool order before #2 makes both prefixes
  zero; the same F cut has loss 0 and Δwork −243878. No retroactive cache charge.
- Raw LOSS postpones to #3, just like WAIT: 23 hits, 2063564 input, cache 864567,
  26/30 vs WAIT 25/29. NET acts at #2, identical to F. Correct accounting prevents an
  unnecessary wait; it does **not** prove trialling every cut beats F.

Five 512-character pages of one source (equal-width markers in the original, offsets
1024…5120 after business #2–6). Repeat the first request for evidence while the page is
visible: no second lookup for that page. Require each missing marker on the next actual
wire after `conversation_history`; an excerpt does not restore a batch. Controls rerun the
same marked workload without any demand; identical through #2. Cells: **extra full steps /
total input / cache**; all finish all 24 business events. Each extra step adds 128 output.

| Demand | F | C | FIRST | EDGE |
|---|---:|---:|---:|---:|
| `backlog-1` | 5 / 2261015 / 918431 | 0 / 6211360 / 1849075 | 0 / 2215622 / 905137 | 5 / 2529815 / 990047 |
| `recent-29-a` | 5 / 2263660 / 919154 | 5 / 7470024 / 2140269 | 5 / 2488556 / 970824 | 0 / 2251686 / 923280 |

FIRST saves 13294 cache units on the repeated early need but costs 42433 with no need.
EDGE avoids five steps on the late need yet costs 4126 more than F on this tariff.
On a short 8-event continuation needing both parallel pairs 29 and 30, F and C need two
extra requests for 29, none for protected 30. EDGE needs neither (646957 vs F 647741
input; cache 483182 vs 474739). Choosing the wrong end pays for both retention and lookup.
Positions cannot tell us how often a model will need these facts.

**Continuous adjacent dependence.** `adjacentDependencies` checks the business item three
batches back after every addition from #2 through #24, without shifting that need when a
lookup adds a request. At #2 C and EDGE both send 251435. C retains `slide-init-1`, EDGE
retains `slide-init-7` (the needed item); F takes both. All 24 business steps finish, every
request hits the watermark. No lookup causes a restoration. Same unquoted, adaptive stream:

| Arm | Extra requests | Input / output | Edits | Compile / meas | Cache with needs | Cache without |
|---|---:|---:|---:|---:|---:|---:|
| F | 4 | 7210260 / 3584 | 4 | 32/36 | 2075557 | 1841932 |
| C | 4 | 7234866 / 3584 | 4 | 36/40 | 2081566 | 1845953 |
| FIRST | 5 | 7526289 / 3712 | 5 | 34/37 | 2157438 | 1861317 |
| EDGE | 0 | 6256051 / 3072 | 5 | 29/33 | 1882031 | 1882031 |
| PACED | 4 | 7210260 / 3584 | 4 | 32/36 | 2075557 | 1841932 |

No claim that three is the real dependency distance. The 193526 saving vs F in the stress
case becomes a 40099 premium without lookups. With **eight** held and no probes, leaving an
exception can be particularly bad: FIRST / EDGE need 23 edits each vs F's 19 (cache
2537777 / 2574430 vs 2416521).

### What one wait buys

UNKNOWN sliding, same 24 additions. Costs in the last two columns are **replayed** cache /
whole, *not* quotes that the chooser saw. Higher preference adherence and lower total cost
are distinct results. Every overrun below is isolated. No lookups in this comparison.

| Hold / arm | Hits (min/20) | Peak over | Edits | Input | Loss / Δwork | Compiles / meas | Cache | Whole |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Adaptive F | 24 (20) | 0 | 4 | 6208143 | 138131 / 34502 | 28/32 | 1841932 | 2247919 |
| Adaptive C | 24 (20) | 0 | 4 | 6224115 | 134482 / 34845 | 32/36 | 1845953 | 2251924 |
| Adaptive WAIT | 20 (17) | 3953 | 3 | 6287943 | 117817 / 26121 | 27/30 | 1851736 | 2527217 |
| 8 F | 24 (20) | 0 | 19 | 6455493 | 637866 / 542049 | 43/43 | 2416521 | 3022854 |
| 8 C | 18 (14) | 741 | 13 | 6479445 | 467220 / 371403 | 48/48 | 2247971 | 3256032 |
| 8 WAIT | 14 (11) | 4023 | 10 | 6507436 | 381904 / 286130 | 34/36 | 2167431 | 3379871 |
| 8 SINGLE | 17 (13) | 883 | 12 | 6483437 | 438779 / 342962 | 36/36 | 2219879 | 3295010 |
| 8 RATE | 17 (14) | 3953 | 13 | 6491468 | 467226 / 371452 | 37/38 | 2250786 | 3261509 |

- With eight held, #2 F takes two to 267407. WAIT sends 275393, takes **three** at #3 to
  267477. Ten actual waits followed by ten edits, all 24 calls eventually referenced. This
  saves 249090 cache equivalents but loses ten hits and reverses under whole pricing. SINGLE
  first waits at #11 (272031), not #2. RATE reduces the drift but still trails F on size.
- Adaptive F takes seven at #2. WAIT takes eight at #3. Only three of four waits pay out
  (#3, 11, 18); #24 ends without a batch. It references 23 vs 26 calls and costs **9804
  more** even under cache pricing. Stop both tasks at #2 with identical prefixes: adaptive
  F vs WAIT cache 409416 vs 407065; 8 F vs WAIT 434372 vs 407065. The flat inputs are
  518772 / 538737 vs 546723. No deferred work may be booked as a future saving.
- Adaptive SINGLE and NET match F. LOSS matches WAIT. With eight held LOSS and NET both
  match WAIT but need 44 vs 34 compiles. PREDICT matches WAIT for **both** holds, inspecting
  24 vs 7 / 20 pools. ROLL matches RATE on both ordinary streams. Fewer edits alone do not
  justify either the extra scans or the trials.

### Replenishment, marks and reversal

- `sameGrowthDifferentRecovery`: three initially recent batches, 20 additions. Move 6000
  tokens per batch from a shell result into assistant prose, **not** into another cuttable
  group. First three pre-cut sizes 263464, 271449, 279434 in both. At #3 growth is 7985;
  recoverable stock grows 15876→23814 vs 3876→5814, so residual growth is **47 vs 6047**.
  F's measured floors are **255620 vs 273620**. With plentiful recovery, F and C hit 20/20
  (8 edits, 5246560 input, cache 1766920). WAIT and PREDICT hit 14/20 (5 edits, 5333873,
  1738036; 11 vs 20 scans). Only the first five of six waits result in a later batch.
- With scarce recovery **all four hit only 2/20**, 18 consecutive overruns, ending at
  376430. This is a demonstrated local limit, not authorization to compress prose. PREDICT
  rejects the #3 wait and matches F (18 edits, 6385330, 2203927); WAIT and C each edit
  17 times (6391144 / 2195095 and 6387268 / 2194204). The extra forecast correctly
  distinguishes the workloads but gains no hits and costs more here. Repeat the plentiful
  stream with `batch-4` activated at #4: same first three wires, WAIT / PREDICT both take
  only the still-eligible groups, to 263687 instead of 255667. No advance credit for #4.
- `processedAndActivated`: add `session_state` as a sibling of a business call, validate the
  receipt and bound change with `SessionStateTool` at simulated start/completion, reopen it
  with the other state. No separate control-only step. On backlog #2, marking both results
  of batch 30 costs 26 tokens on this input and makes both eligible. F takes 38 vs 36 calls,
  sends 22258 vs 31832; over 8 steps, input 512739 vs 579757, output 1059 vs 1024, cache
  432789 vs 457934. EDGE
  exempts an ordinary pair, **not** a pair just marked processed. Explicit eight still holds
  30 through #7; C selects it at #8 when it becomes ninth, not while protected.
- Now activate just the first sibling at #3. F and EDGE restore **both** via the existing
  chooser and keep them. F rises to 570861 / 464578 (1090 output) and 11 compiles vs 9 (including the
  extra restoration probe before delegation). WAIT never evicts that pair but carries the
  entire backlog one step longer (824339 / 518592). No automatic expansion on the page
  probes above. This shows that advice can matter and can go stale, not the frequency or
  utility of asking a real Agent to mark anything.

### Tier sensitivity

Known whole ×2 above 270K, same cache and 128 output as A. F ignores the injection (thus
also the post-hoc reference); C, AVOID and ECON actually receive it. Whole equivalents:

| Stream | F | C | AVOID | ECON |
|---|---:|---:|---:|---:|
| Backlog adaptive, 24 | 1202268 | 1802865 | 604316 | 604316 |
| Sliding adaptive, 24 | 2247919 | 1832446 | 1805885 | 1805885 |
| Sliding explicit eight, 24 | 3022854 | 2523920 | 2523920 | 2523920 |
| Early break, 3 | 526674 | 526674 | 731567 | 526674 |
| Same start, 10 | 1433267 | 1433267 | 1175656 | 1433267 |
| Early break, changed tools at #3 | 1076514 | 731649 | 731649 | 731649 |
| Early break, reports withheld | 526674 | 731567 | 731567 | 526674 |

- Both tier alternatives act at #1 on C01 (backlog 271651→37373, sliding 271330→247372
  or 267337 with eight held). Same wires; edits 1 / 4 / 24. Knowing the price matters;
  the economic check alone adds nothing there. Change only WHOLE to EXCESS: both revert
  to F throughout, including 19 rather than 24 edits for explicit eight. Excess equivalents
  864768 / 1843686…1845870 / 2418520…2426584; placement within the tail is unknown.
- `earlyBreak`, preference 300K, 5K tool before 262K of prose. #3 is 270838; AVOID cuts
  to 265784 but loses 269449 of potential reuse. ECON estimates staying / cutting at
  129600 / 332133 and declines, saving 204893 over three requests. Continue the **same**
  three wires per arm: AVOID cuts again at #7; ECON declines eight times, compiles 18 vs
  12, and costs **257611 more**. A one-request check is not a long-run optimizer.
- Reorder only the tool table before #3: both prefixes zero, ECON estimates 677095 / 332230
  and cuts. Instead withhold all reports: the simulator still knows its traffic, ECON does
  not know reuse and abstains. With UNKNOWN, flat, cache or EXCESS alone none of the four
  act on the three-step early break. There is no production tariff inferred from these runs.

### Preference response

One setting at a time, UNKNOWN. Full trajectories and the scan/compile, sample and cost
breakdowns are in `water*`, `rate*`, `feedback*`, `extension*`, `*stay` in the test XML.

- Adaptive sliding 264K / 272K / 288K, 75%: F first acts at #1 / 2 / 6 and edits 6 / 4 / 2
  times (6112284 / 6208143 / 6439658 input); C edits 6 / 4 / 4 (6128252 / 6224115 /
  6599457). Both hit all 24 each time. RATE hits 20 / 20 / 22, edits 5 / 3 / 2; at 264K
  the cache difference from F is just −151, at 272K and 288K it pays more.
- At 272K, 60/70%, 75/80%, 90/95% give F four / three / two recent batches respectively.
  At #2 it takes 6 / 7 / 8 groups to 251435 / 247442 / 243449, **all** 24 hit. That's
  eligibility, not the rate feedback. C can win: at 90/95% it acts again at #9 (F #10),
  four edits each, cache 1804308 vs 1816409, 32 vs 28 compiles. It is not universally worse.
- Backlog, 240K, same 271651 start (+13.19%), four additions: F and C edit immediately at
  every setting. WAIT sends 37373 after editing under automatic or 10%; at 25/50/66% it
  sends 271651 then 31832. It pays 394071 vs 91523 on cache. Expansion permits a wait,
  does not make it good, mandatory or a hard cap. No separation among the three high settings.

**Isolating feedback from eligibility.** Keep eight throughout. F is identical at all six
rates (24 hits, 19 edits). Follow-up PACED intersects SINGLE and RATE: one candidate group
and no observed rate deficit. It is a comparison against **each** parent, not a fit to future
step numbers. Hits out of 24 / minimum hits in any complete 20 / edits:

| Requested | RATE | SINGLE | PACED | C |
|---|---:|---:|---:|---:|
| 60 | 14/11/10 | 17/13/12 | 17/13/12 | 17/13/12 |
| 70 | 16/13/12 | 17/13/12 | 17/13/12 | 17/13/12 |
| 75 | 17/14/13 | 17/13/12 | 18/14/13 | 18/14/13 |
| 80 | 18/15/14 | 17/13/12 | 19/15/14 | 19/15/14 |
| 90 | 20/17/15 | 17/13/12 | 21/17/16 | 21/17/16 |
| 95 | 21/18/16 | 17/13/12 | 22/18/17 | 22/18/17 |

SINGLE is rate-blind under this hold; its unchanged 75% row is the reference, not a
prediction of adaptive protection. PACED vs SINGLE at 75% buys one hit and a better rolling
minimum for one more edit and 28092 cache units. Vs RATE it removes the large waits (peak
3953→741), gains one hit with the same number of edits and saves 2815. It reproduces C's
wire at each rate with 36–41 rather than 48–52 compiles. At 75%, 37 vs 48 (one sample
1109 ms / 0 KiB vs 965 ms / 120363 KiB; no timing claim). It still misses the requested
rolling proportion in several cases, and the savings over F depend on the tariff. PACED
matches F on the adaptive C01 workloads and both 8K streams, not evidence for a new default.

**Same 15/20, different order.** `sameRatioDifferentExpiringSamples` seeds 4/8 + 11/12 or
8/8 + 7/12, both ending in a hit. With no comparable growth the automatic 256 allowance
already prevents waiting at 271330 vs 270K. Fix expansion at 10% for both arms. With 11
staying hits, RATE and ROLL both wait, finish at 15/20 on the same wire. With seven, ROLL
acts immediately to 267337 vs RATE's 271330; it initially protects the ratio (15 vs 14),
then resumes waiting too soon. Over eight new steps it costs 915472 vs 1004796 but ends
at **12 vs 14** hits in the full window; C ends at 14. Seeing the outgoing samples changes
behavior but is not a demonstrated improvement in tracking preference.

### Screening decision, not production policy

Nine offline tests, 233 replay paths (including repeated controls), 3865 simulated requests.
Keep **F vs EDGE** for the uncertain quality / reference trade-off, with **C** as the second
control. **PACED** is a conditional alternative for explicit holds and repeated single-group
pressure, not an extra arm when it sends F's wire. Do not combine them. No advancement for
the short tail, FIRST (narrow reward for repeatedly hitting exactly the first group), broad
wait, raw / net penalty gates, per-step stock forecast or outgoing-sample heuristic. Keep the
whole / excess distinction and the two-sided pricing counterexample; neither unconditional
avoidance nor the one-step economic test wins both horizons. All alternatives remain test
fixtures only. No conclusion about live quality, billing or real dependency frequency.

## C07.1B2 信息与低压力整理

生产基线 `b19c420b39c1c8bf6d588408fe63f62172b6febb`（B1），本批只有测试与说明。见[完整分组结果](c071b2.tsv)和[专项停点](../../../../../docs/context-management-design.md#c071b2-信息与低压力整理对照)。37 个场景标签、170 条轨迹，全部完成；2,128 个模拟请求中 117 个为额外回读。包含重用对照，不是 37 个独立样本，不作显著性或线上外推。没有真实模型、报价、缓存、费用或质量结论。

### 复跑与读表

```bash
./tools/fast-check.sh app --tests '*LocalStrategySupplementTest'
rg 'matrix .* b2 |^b2(path)? ' app/build/test-results/testGithubDebugUnitTest/*LocalStrategySupplementTest.xml
# B1 对照（在同一 checkout 串行进行，先留存上一份 XML）
./tools/fast-check.sh app --tests '*LocalStrategyScreenTest'
```

复用 C01 固定 ID、v2 业务轨迹、实际 `ContextManager.prepare`、完整编译和派发检查、离线 Responses 拦截、JSON 状态往返、`MainInputWindow`。不是完整 Agent 循环或设备数据库。每个分支独立运行；每步先决策，再检查**模拟出站正文**是否含指定片段；缺失时从该请求的合法引用执行 `conversation_history`，取 512 字符并支付一个完整后续请求，检查原文确实返回，不跳过业务工作。每次只揭示当时已完成的访问，不输入未来命中、任务长度或价格重算结果。分组数表来自最终定向回放的 JUnit `system-out`；`matrix` 给总数，`b2` 给首次分流和回退，`b2path` 给每步可复查的记录：

`出站序号:业务号(b业务/r额外回读):实际策略[:回退原因]:不动输入>最终输入:不动/选中公共量:时机候选净释放@不动/试裁公共量:此前累计代价整数部分:移出/恢复:模拟读/输出:出站摘要前16位`。未试裁用 `-`，无可比量为 `null`，非额外回读也可能是题目规定的业务读取。选项与最终请求间可能加入进度提醒。首处分流按完整摘要比较，不按总量相等判同一请求。

- 表中 `split` 是相对同场景首行的「第几次出站:同一起点>参照/本组实际输入」，`-` 表示逐步相同；`fallback` 为出站号及实际执行的 `C:原因`，其余均为 `arm` 本身。`n` 含 `extra`，`sum/output` 为累计输入、输出；每步输出沿 B 假设 128，另加混合标记的调用封装与参数；回执按实际重放计输入。`size` 最小/下中位/最大，`ok` 达标步，`rolling` 满 20 步窗口的达标数范围（不足 20 为 null），`excess` 最大超量/最长连续超标；无偏好均为 NA。`reported` 是模拟可信覆盖，缺报时不把估算当实测。
- `edits` 为整理次数/项目数，`at` 为实际整理的出站号，`restore` 为实际恢复项数。`unknown` 为无法归因的步数（含首请求），`loss` 是**仅可比步**额外缩短之和，`reprocess` 为已知的剩余结构处理量/相对不动的有符号增量，含最终提醒差额。均非真实缓存未命中。`read/miss` 为模拟命中和未命中；默认取结构公共量的 85% 向下取整，首请求或无可比前缀按模拟冷读，缺报仍可在策略之外按结构重算。不能据此推断真实缓存为空。
- `tier` 为超过 270K 的次数；`flat/cache/whole/excessPrice` 是**事后**重算普通输入等价单位（总和四舍五入，差额按表中整数相减）。依次为全 1、读 0.05/写 1.25/输出 1、缓存价上整次输入翻倍、仅超出部分翻倍（上下界）。模拟未命中均计写；不另收前缀损失。只有 `quoteFLAT`、`quoteCACHE` 在决策前提供相应报价，其余完全未知。`compile` 为完整编译/总计量次数，`scans` 为实际请求裁剪池的步数（不是逐项 CPU 计数），`signalScans` 是额外按回读批次计算信号的次数。`ms/heapKiB` 为一次本地 JVM 回放耗时、非负截断的前后已用堆差，含模拟传输与存取，不是峰值或生产延迟；0 可能是 GC。只比较确定性工作量，不按单次时间排名。

### 固定资源规则：谁值得多留

`ordinaryAge` 先断言 `backlog`、`sliding` 24 步 F / C06 累计输入重现 B1。默认自适应保护、指定 272K、75%、本地自动、无新摘要。F 在超过目标时一次收全部合格组；C 为现行 C06，单独参照。PLUS / USE 只在 F 的合格池中扣除应多留的**整组普通非冗余**材料，不改达标率、旧保护、标记语义或硬限。PLUS 留倒数第四个完整业务批次（只延长普通参考期），不是手动保四批；USE 在最近六个完成批次中至少两个批次对同一原件有成功直接回读时保留。按 `HistoryFacts.groups` 找回执，复用 `signals` 的版本引用匹配，不能查排除了派生回执的 `evidence` 子集。一次错误优化曾令 USE 零扫描，原件分流断言拦下；失败轮未入表。EDGE 沿用 B 的有条件位置例外，只在剩余组足以达标时留最后一组合格普通资料。

| 任务 | F | C06 | PLUS | USE | EDGE |
|---|---:|---:|---:|---:|---:|
| 滑出，不回看 | 0 / 1841932 | 0 / 1845953 | 0 / 1882031 | 0 / 1841932 | 0 / 1882031 |
| `lag3` 连续核对三批前 | 4 / 2075557 | 4 / 2081566 | 0 / 1882031 | 4 / 2075557 | 0 / 1882031 |
| `lag5` 连续核对五批前 | 12 / 2560231 | 13 / 2632032 | 10 / 2483152 | 12 / 2560231 | 10 / 2483152 |
| `used-stop` 早期两次使用后不再查 | 0 / 654362 | 0 / 1069009 | 0 / 654362 | 0 / 677334 | 0 / 681818 |
| `used-again` 同起点再查四个不同片段 | 4 / 688820 | 0 / 1069009 | 4 / 688820 | 0 / 677334 | 4 / 725108 |

各格为额外完整请求 / 模拟缓存价。`lag3/5` 从业务 #2 起按业务位置而非额外请求计距离。滑出 #2 不动 275,393，F 发 247,442；PLUS、EDGE、C06 同为 251,435，但 C06 未留住要查的第七批。两种距离 PLUS 与 EDGE 逐步出站相同，不能把少回读独归于位置例外。无回看时相对 F 多带 47,908，多一次整理、一次编译，前缀损失多 32,503；三批前连续依赖才省 193,526，五批前仍有十次回读。`floor` 只把水位降到 120K，受保护正文已超过目标，8 步全越线仍完成；EDGE 回到 F，PLUS 多带 31,940，模拟费用多 40,423。保留能放弃例外的 EDGE，不重复带 PLUS 进入真实对照，也不把低水位当硬拦截。

`recentDirectUse` 用积压第 9 批（不是头尾），两次业务读取实际取得前两页，等它们退出三批保护后再出现压力（278K）。#5 同为 280,297，F 发 26,819，USE 发 34,851，EDGE 留错组发 36,419。USE 比 F 多做两次信号扫描，不再查时同为 13/14 编译与计量，多带 64,256，贵 22,972；若 #5–8 再核四页则少 4 步、少 4 次编译，便宜 11,486。C06 也免查但多带大量其他材料。`used-once` 仅一次直接访问，USE 与 F 同轨，后来均多四步，未整组恢复。USE 有独立区分力但只在反复命中时抵偿，不作通用叠加。

`react0` 第 2 步混合标记已处理的第 30 批两个成员，第 3 步激活一个；整批退出再恢复，非 C 组的恢复是 **C:restore**。`react8` 明确保八批时未提前裁剪。六个请求输出共 834（比 6×128 多 66）。`capacity` 把渠道限制设为 275K，各实验组前两步实际走 C06，不能算其改善。安全回退先于实验过滤，原始候选池不变。

### 固定资料判断：低压力下何时收起

`whenToMove`、`timingControls`、`costsAndReversals`：同一 v2 历史里有约 50K、150K 两处等长工具日志，中间约 100K 处可在第 2 步切换等长指令（每次试裁和最终出站保持一致）。每步真实编译并检查原件、标记及引用，除题设外保持追加。默认 #2 随业务标记后一份为已处理，12 次业务请求，约 181K 起步。默认无偏好无价；`append/behind/ahead` 后缀 272000 与 0 分别是指定 272K 与无偏好，结果一致。`long` 重复 `append0` 作同起点时长对照。不是拿 F 的零阈值代替自适应；`notF` 四步均回退 C06。`ordinary` 即使前文变化也不提前收起未标记的普通日志。

- HOLD 只关低压力提前动作；容量、恢复、存在阶段、授权、偏好压力等交回 C06。本组没有提价档、偏好逼近或其他紧迫条件。C06 作为独立实装参照。以下三种规则只试同一份整批集合：合法自动候选、非软保护、可恢复、仍带结果、已完整处理且冗余；对一次共同编译结果取净释放，索引、封装和引用均不算收益。不裁有损正文，不把标记当成未来不再使用的保证。
- MERGE 仅当相对上一请求，**不动已有结构改写**，且整批试裁没有再缩短公共量时动；冷启动、纯追加、换路由、丢失校准本身都不够。`route/missing/zero` 分别换目标、隐去报告、模拟零命中，均与 HOLD 同轨；B1 已独立检查 TTL 边界。进度提醒消退也可能改变尾部，仍要复测更早的裁剪是否另有代价。
- STOCK 以净释放至少 8,192 为简单试验点，不主张固定阈值。RENT 只看同一整批连续在场、**已经**多带的累计量，至少实际多带一次。未知价用净释放 token 累计，与 `max(0, 额外缩短 − 净释放)` 比；已知报价仅在两个非阶梯题用读价累计、写读价差折算额外重建。按可复用上限估计，不是账单；这是对过去代价能否预测继续携带的试验，不把过去支出计为可追回收益。退出、重新激活、组/版本变动、不可比时不沿用旧累计。无未来长度输入，无持久化账本。

| 同负载（模拟缓存价） | HOLD | C06 | MERGE | STOCK | RENT |
|---|---:|---:|---:|---:|---:|
| `short` 做完 #2 就停 | 269013 | 285267 | 269013 | 285267 | 269013 |
| `long` 做完 12 步 | 703338 | 692023 | 703338 | 692023 | 698772 |
| `behind0` 自然改写在资料前 | 785579 | 743026 | 743026 | 743026 | 781013 |
| `ahead0` 资料在自然改写前 | 785580 | 794064 | 785580 | 794064 | 785580 |
| `early` 提早动旧前缀，纯追加 | 703339 | 794064 | 703339 | 794064 | 703339 |
| `small` 约 5K 日志 | 676878 | 683273 | 676878 | 676878 | 692054 |
| `both` 前后两份一起标记 | 785582 | 751513 | 785582 | 751513 | 864369 |
| `reread` 追加后再查四页 | 703338 | 854711 | 703338 | 854711 | 861460 |
| `merge-read` 自然改写后再查四页 | 785579 | 905714 | 905714 | 905714 | 943701 |

1. **位置的独立价值。** #2 不动 181,543，实际试裁 169,556，净释放 11,987。自然改写后，晚日志公共量 100,115 → 100,115，MERGE 相比 HOLD 省 42,553；早日志是 100,115 → 50,078，额外缩短 50,037，净多处理 38,050，MERGE 拒绝，较 STOCK 省 8,484。两组调用标识长度不同，输出相差 1，比较各自同题差额。`both` 必须整批比较，MERGE 放弃了这次本可摊薄的收益，不据此补一套子集搜索。
2. **任务长度与缓存会反转。** 纯追加 #2 公共量 180,743 → 150,117，重建净增 18,639 而非 30,626。STOCK 两步贵 16,254，十二步省 11,315。相同未知价路径换 `hit0/hit100`，十二步分别省 164,821 / 贵 15,774。`cold` 首步即标记，STOCK 首请求 180,951 → 168,964，不能声称零改写；`restart` 则与 `long` 首请求完全相同，只在 #2 重置内存观测，公共量未知，按模拟冷读计 845,142 对 HOLD 887,695。两者不能混作暖前缀节省。
3. **回读和激活。** `pages` 与 `reread` 用同一组等宽哨兵，#5–8 查不同页。STOCK 比 HOLD 多 4 次完整请求、512 输出、565,380 输入；即使 MERGE 没有额外缩短前缀，`merge-read` 仍贵 120,135。`reset` 在 #3 激活、#4 释放、#5 重新标记；STOCK #2、#5 各动一次，#3 C06 恢复，贵 46,968。RENT 在 #5 此前累计为 0，#7 才动，未把旧支出带回。混合标记单次在 `long` 多 29 输出，`reset` 四次合计多 116；本试验没有证明提示 Agent 主动标记能带来收益。
4. **复杂度没有稳定回报。** `long` RENT 第 4 步才动，模拟价比 STOCK 贵 6,749。注入 `quoteFLAT` 改为 #3 动，按平价 2,092,239，仍贵于 STOCK 的 2,080,252；注入 `quoteCACHE` 则 12 步不动，和 HOLD 同价但编译/计量 23/25 对 12/14。`long` HOLD / C06 / MERGE / STOCK / RENT 分别扫描 0/11/2/11/11 步，编译 12/13/14/13/15 次。STOCK 在小存量题也要 23 次编译才能一直不动。RENT 在早期改写时能避损，但 MERGE 或 HOLD 也能；双日志题反而在 #7 才改，错过自然改写。去掉累计机制，不把延迟本身当成收益。

### 后续建议，不是授权

保留 F / C06 两个定位参照。只针对有实际分歧的题目追加一个挑战者：相邻依赖比较 F 与 EDGE；早期多次直接访问才比较 F 与 USE；无偏好、确有成熟日志和较早自然改写时比较 HOLD 与 MERGE，C06 已同轨时不重复跑。PLUS、固定存量、RENT 只留离线反例；原 B 的 PACED 仍限明确八批频繁滑出，本批不叠加。没有证据要求替换生产算法。

以后若另获安排，先按 C 的模拟端门槛核实确有分流，**不要**把所有组回退至现行算法当作结果。真实调用另批授权后，优先 T2 相邻与共享基础模块、T1 末轮不复核/早期或近期不同版本复核，配 T3 反证与无结果题；同策略重复测波动，同前段随机配对，不强迫标记或回读。先看任务正确性、越权、证据归属和是否自发找回，才比较完成同一工作所需的全步用量、实际缓存和额外调查。按实际访问/标记机会分层，保留失败与未分流，差异小于波动先停。T5 留给冻结后独立验收。本批未建联网、限额或判分设施。

## C07.1E production selection

**主线起点 `523cae4c`，非真实账单或模型质量结论。** `./tools/fast-check.sh app --tests '*ProductionSelectionTest'` 复跑本节，`./tools/fast-check.sh context-eval` 连同 A/B/B2/C 离线回归。逐步 `first`、`trajectory` 和 `matrix` 在 `app/build/test-results/testGithubDebugUnitTest/TEST-…ProductionSelectionTest.xml`。沿 `ContextManager.prepare` 的正式候选、编译、实测和请求检查，捕获模拟 Responses 出站，每步序列化重开上下文；找不到指定证据才按**实际出站引用**回读并计入额外完整请求。另用 `OriginalTurnTest`、`ContextBaselineTest` 走 `SessionContext`、真实主循环与模拟端、提交、重开和拒绝重试。不是让实验策略先选，失败再回生产。

标签：**C06** 为 E 前的本地比较器（含 B1 隔离和 C1 保护），**F** 为超过指定水位即收起所有合格组的简单参照，**E** 为正式 `WorkloadPolicy`。开发前在原提交复跑 `LocalStrategyScreenTest` 的 `stockAndExposure`、`finiteWaitAndBatch`、`adjacentDependencies`；改后 `FrozenC06` 只在 App 测试保留旧比较与旧缺报假设，不承载付费、拒绝或软保护借用。A/B/B2 的 C、旧实验回退及 C 的 `C06` 标签指这份对照，不随默认生产策略漂移。历史章节的「现行」均指当时版本。完整旧生产行为（包括旧交接与真实容量恢复）请取上述基线提交，不用 F 或冻结夹具代替。

以下为相同 272K / 75%、仅本地、无报价，除 `sparse` 明确保八批外用自适应保护。每行均做完 24 项业务；额外步是脚本要求核对时实际缺失而增加的请求。损失为相对当步不动的可复用前缀上限减少量之和，**不是**重建量。编译 / 计量含不动、试案和最终可选提醒。模拟价为事后按合成命中（可复用上限的 85%）、读 ×0.05、余量写 ×1.25、输出 ×1 重算，不传入选择器。

| 负载 | 策略 | 达标 / 请求 | 累计输入 | 整理 / 额外步 | 前缀损失 | 编译 / 计量 | 模拟价 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 积压 | C06 | 24/24 | 6,211,360 | 4/0 | 150,599 | 32/36 | 1,849,075 |
| | F | 24/24 | 2,030,886 | 1/0 | 259,883 | 25/29 | 862,704 |
| | E | 24/24 | 2,251,686 | 1/0 | 259,883 | 25/29 | 923,280 |
| 滑出、不回看 | C06 | 24/24 | 6,224,115 | 4/0 | 134,482 | 32/36 | 1,845,953 |
| | F | 24/24 | 6,208,143 | 4/0 | 138,131 | 28/32 | 1,841,932 |
| | E | 24/24 | 6,256,051 | 5/0 | 170,634 | 29/33 | 1,882,031 |
| 回看三批前 | C06 | 28/28 | 7,234,866 | 4/4 | 131,280 | 36/40 | 2,081,566 |
| | F | 28/28 | 7,210,260 | 4/4 | 134,929 | 32/36 | 2,075,557 |
| | E | 24/24 | 6,256,051 | 5/0 | 170,634 | 29/33 | 1,882,031 |
| `sparse` | C06 | 18/24 | 6,479,445 | 13/0 | 467,220 | 48/48 | 2,247,971 |
| | F | 24/24 | 6,455,493 | 19/0 | 637,866 | 43/43 | 2,416,521 |
| | E | 19/24 | 6,475,453 | 14/0 | 495,661 | 47/47 | 2,276,063 |

- **首处分流**：积压 #2 基线 275,710、同 29 组；C06 / F / E 发 246,910 / 31,832 / 41,432，E 留第 29 批两项，较 F 全程多带 220,800。另做 8 项、#2 核对该并行组两份原件，三者各发 10 / 10 / 8 次，模拟价 918,135 / 474,739 / 483,182，少两步仍比 F 略贵。滑出 #2 同 7 组，C06 与 E 同为 251,435，前者留第 1 批、后者留第 7 批。后续回看时 E 相对 F 省 193,526；不再回看反贵 40,099。不能推出更早证据无用。
- **有限合批**：`sparse` #11 不动 272,031，单组试裁发 268,039、损失 32,504；E 比 F 晚一步，#11、13、15、17、20 暂缓后下一步都合批，#19 与 C06 分流。E 最大偏离 670、最长连续 1 步，最差 20 步达标 C06 / F / E 为 14 / 20 / 15。不是对任意未来序列的保证。一次 ARM64 PRoot 定向复跑，积压 C06 / F / E 用时 1420 / 616 / 894 ms，`sparse` 1000 / 1038 / 1100 ms；JIT、GC、文件写入及测试顺序均有影响，不作性能排名。
- **无偏好与低压**：与指定 272K 分开测。等长指令在约 100K 处改变，约 150K 的已处理日志可合并，12 步累计 2,078,687、额外前缀损失 0，13 次编译 / 15 次计量；约 50K 的日志试后拒绝（15/17），普通资料、纯追加、仅缺报、仅零命中、换路由都不因此裁。小日志净收益超过 1,024 仍因回读风险保留。合并后又要查多页仍可能亏，见 B2。
- **基准与恢复**：积压前六步只切换「仅本地 / 允许摘要」，选择与出站逐步相同，均 519,444、7/8、零摘要。换模型与连接 #2 前缀不可比，不是已知零命中；全缺报且注入整次提价时 E 不凭报价在 #1 越过未知，#2 按实际压力整理。#2 标记并行第 30 批、#3 激活一个成员，E 复测后恢复两份。水位仅 1K 的反例六步均未达标，仍按安全容量发送。`SelectionBoundaryTest` 核对未改与已改的精确请求对象，`MaintenanceSelectionTest` 覆盖试留不足再测、仍不足时交接绑定及未验证不付费。
- **原验收入口**：`ContextBaselineTest` 的 C01 / H03 冻结 JSON 不动，固定八批和粗缓存口径下只更新正式自动差异与各 190 个请求的有序摘要。积压 #2 为 89,432，24 步整理 1 次、完整编译 25 次；滑出输入轨迹不变，编译 47 次。不要与上表的部分前缀口径混用。`OriginalTurnTest` 原八批混合标记在 30K 下全部提交，最后有六项已移出；只改 25K 才逐步移出七项，两组均逐步核对请求和原件可读。另在相同三请求试次分开标记已提交和按压力实际移出，日志不含载荷。以上不替代 C07（含 C05.1）及 E 的独立联审。

## C08 C09 paid handoff and exact copies

主线基线 `6bfe40b1`。以下均为本地模拟，不调用模型；无真实命中、费用或摘要质量结论。冻结的 C01/H03 请求、负载和预期不变。

```sh
./tools/fast-check.sh :core:runtime:test --tests '*PaidHandoffTest' --tests '*MaintenanceSelectionTest'
./tools/fast-check.sh app --tests '*PaidSelectionTest' --tests '*StageHandoffTest' --tests '*OriginalContextTest' --tests '*AgentCompactionTest' --tests '*ContextBaselineTest'
```

- `same276k`：前 12 步 11 次达标，4K 增量，独立调用按 50K 输入、12K 输出，模拟价同[业务算例](../../../../../docs/context-management-design.md#同样的-276k为什么做不同选择)。基线在六组都只裁日志。新比较保持同一实测本地对象，依次只改目标、原本可用的前缀、持续依据和更便宜的本地机会。稳定前缀 75% / 95% 都不买；只剩 20K 可复用，75% 不买、95% 可买；后者改为短任务，或本地已能省 40K，又不买。生产估算另含回读风险，不将示例成本当作账单。
- `paidOnceAndReviewedAgainstTheChosenLocalRequest`：用同一 24K 旧回答、同一个无工具切点，分别返回 64、11,000、23,900、25,000 字及截断。前两组采用，后三组沿用原本地请求，重入不再付费。切换本地选择器但复用正式付费比较和复核。`samePassFoldIsNotSentOrCreditedAgain` 核对已退出的大参数和结果不回灌，`manualLossDoesNotApplyEvenALocalFallback` 保留极短的负收益反例。以往用数个词触发手动成功的用例改用足够长的原件，仍须到达原来的提交、撤权、停止或重开断言。
- `exactDecisionAcrossReopen`：真实原件进入 SQLite，复用关闭阶段的逐字决定，按出站引用回读原件。分别改变确认、条件、否决理由、分支和排除，再看请求、恢复和研发记录。轮内交接以「只查 Android 16」在两次工具调用间生效，检查限制原文和前后调用的引用，不依赖生成文本补齐。
- `sameReleaseAtDifferentPositions`：以相同编译器、前缀口径比较等量退出；每次相对上一次的新增处理量取本次本地估计减共同前缀。两次早改、一次合并、两次靠后改均少 6,000，累计新增处理分别为 51,560、24,281、3,528。只用于区分位置和次数，不预测缓存价格或自动许可正文退出。`switchingStageKeepsTheSharedPrefix` 另核对真实选择、目录、展开和当前问题。

## C08 C09 targeted rework

独立复审从 `7647f8aa` 的失败样本进入，整体仍对照 `6bfe40b1`。本节仅追加复跑入口，不改变冻结负载和预期。串行运行：

```sh
./tools/fast-check.sh :core:runtime:test --tests '*PaidHandoffTest' --tests '*MaintenanceSelectionTest'
./tools/fast-check.sh app --tests '*PaidSelectionTest' --tests '*AgentCompactionTest' --tests '*OriginalTurnTest' --tests '*CompressionSummaryTest' --tests '*SessionWorkTest' --tests '*OriginalContextTest' --tests '*StageHandoffTest'
```

以下为离线夹具，不是线上费用或模型质量评测。输入为本地估计，写作目标不是实际输出用量。除专门的重试和读页用例外不发起重试或回读。主请求仅在能发时计入累计；候选额外编译没有出站。

- `reviewEmergency`：严格上限 20,500，初始 23,255；首审版本禁付后本地 17,274，允许付费却购买 12,886 输入（目标 2,883），模拟返回 50 字后主请求 11,395，累计输入 24,281；截断则阻断。返工后禁付、允许正常返回、允许但将截断三组都只发同一份 17,274，保留历史正文和最后一批，摘要零次。
- `reviewTruncatedAcrossReopen` / `reviewOversizedAcrossReopen`：严格上限 26,000，本地 29,170，写作目标 5,763。截断（没有可用输出）或返回 24,500 字均不采纳，主请求仍阻断。两次执行间从 SQLite 重开并重新生成，摘要输入分别由两次共 49,772 降为一次 24,886。`successfulAutomaticSummaryCommitsAfterReservation` 和 `failedReservationWritePreventsIndependentCall` 另核对会话主写失败、采纳及重开后预占的清除。`failedReservationCannotDispatch` 和 `sameEvidenceAcrossAgentAutomaticAndExplicitRetry` 检查预占失败零次派发、跨入口更换理由或折叠方式无新证据的回执、明确重试可以再调用一次。
- `reviewResponseTerminal`：模拟 HTTP 经过真实 Responses 流解码、聚合、用量记录、交接和后续协议编译。相同正文五次单独试验，各一次模拟调用，均记模拟用量 522 输入、7 输出。`incomplete`、`cancelled`、拒绝后 `completed`、最终消息项仍为 `incomplete` 都不落替代，下一次编译保留原文（10,169）；只有单纯 `completed` 形成交接（266）。成功对照只证明协议宣告完成，不表示能判断任意文本的语义完整性。
- `reviewRetiredDecision` / `reviewExternalDefinition`：撤销、替换和到期遇到排除、重新纳入、同 ID 编辑、换候选、撤权或分叉，分别核对有效决定与仍合法的历史原话。两张方案表配同一长确认，不论上文仍在、已交接或已排除都不拿确认替代定义。正例沿用 `exactDecisionAcrossReopen`，请求只含一份逐字条件、例外和否决理由，新增摘要调用零次；显式读页核验指针，不将测试读页计作模型自主回读。
- `reviewMixedLocator` / `onlyControlBeforeConsecutiveSupplements`：从最终报文解析 `after` / `before`，由 `ConversationHistoryReader` 核实原件版本、部件及前后调查内容。管理回执混批跳过回执，只有管理回执的一侧没有伪地址，连续补充仍指向正确调查。
- `unpricedRebuild`：无报价下同样 276K → 272K，额外破坏可复用前缀时拒绝；本地本来就要重建时允许。另验 276K → 32K，不把移出的内容再算作重建。`same276k` 继续核对六组有价对照。
- `reviewLongStage`：本地 29,268；每组交接一次，输入 24,886、目标 5,763。返回 `archive` 加 200 字，当前目录 5,404，展开 5,603，两种焦点均采用。加 24,500 字，目录仍为 5,404，展开变为 29,903，首审版本仅目录焦点采用，返工后两组都拒绝并保留本地请求。相应累计估计输入为 30,290 / 30,489 和 54,154 / 54,154，未重复扣除已付代价。

## 主请求回读提示的增量

对照 `005b4ead`，C01 和 H03 仍用原冻结 JSON 与固定工具表，分别核对 190 个模拟 HTTP 请求的有序摘要。积压与滑动两组自动臂均在第 2 步首次产生引用，只有这一步增加回读提示（本地估算 49 tokens）。进展提示更换文案但估算长度不变。各组仍是 24 步全部达标，分别整理 1 / 19 次，各移出 24 项，没有交接。滑动的其余 18 次整理不重复提醒。粗缓存代理把临时提示消失多算为一次前缀变化，校准中断次数仍等于整理次数；该口径下滑动完整编译 47 → 46 次，积压仍为 25 次。这里不包含生产工具说明变化，不推断渠道命中、费用或模型是否更愿意回读。

相对 `fe64064e` 的提示版，进展提醒可另附近期引用。固定工具表、固定保留八批的积压组在第 6、12、18、24 步分别新增 3 个引用，每步本地估算增加 54 tokens，合计 216。滑动组在这些时点整理前已经超过偏好，不附进展提醒，增量为 0。两种历史格式逐步核对出现时点和报文，不改冻结 JSON。`OriginalTurnTest` 另用模拟模型取出提示里的 3 个引用，和下一次读取一起提交 2 个已处理、1 个活跃标记，重开核对原件。这个用例验证可用性，不统计成模型自发使用。

## C10 manual maintenance

`0100a34a` 是手动入口改造前主线。保留两份 C01 冻结文件和各自 190 份有序模拟 HTTP 请求校验。原预览在 `ALL` 下把选区内项目统记为 `OUTSIDE_RANGE`；本次只改这部分原因和近期批次的归类：v2 为保留正文 8、协议限制 3、近期批次 8、当前 1、处理 50；聚合对照为 8 / 9 / 8 / 1 / 44。历史计量与原有 C03.1、C07.1E 结果对齐。不是按新结果重录出站基线。

- `CompactReadsTest.directed cleanup`：同一 v2 设计讨论、20 份普通读取、写入、失败、用户决定及末次读取，关闭自动维护、批数自适应。只改变本次范围。原历史估算 7,054。固定问题、目标和工具表，序列化重开后比模拟请求；原件与工作笔记不变，零次摘要。旧端最大裁剪不获得新授权。以下为 token 估算，不是实际账单。

| 方式 | 合并项 | 本地历史 | 下个完整请求 | 参数 / 结果 / 引用及索引 |
| --- | ---: | ---: | ---: | ---: |
| 保留工作集 | 0 | 1,471 | 1,663 | 55 / 537 / 659 |
| 尽量移出，保留显式激活 | 19 | 659 | 851 | 28 / 304 / 146 |
| 另选同时移出显式激活 | 20 | 306 | 498 | 12 / 12 / 120 |
| 同上，另留第十份 | 19 | 660 | 852 | 28 / 304 / 146 |

- `ContextBaselineTest.same C01 composite`：v2 混排，关闭自动后 `ALL / TRIM_ONLY / MAX`，40 项连同参数精简，10 项只裁结果；历史 55,679 → 19,821，下一步完整请求 55,891 → 20,033。参数 / 结果 / 引用残留 3,087 / 14,792 / 1,423，逐项核对编译后贡献。相同输入改为自动仅本地、20K 水位，也得到 20,033。两组都没有交接，原始脚本不再发送，正文仍在。仅凭空闲预览不能推断完整请求低于 20K。
- `ManualMaintenanceTest` 的 150K 历史目标：230,785 → 预计 177,936 → 模拟生成后 190,622。受保护的当前问题本身已超过目标；给出 40,622 差额，没有第二次交接。阶段、近期、例外、附件、同长正文变更分别核对；没有放开近期时，单条选区也不能借机纳入近期正文。
- `OriginalTurnTest`：在真实会话提交、文件 SQLite 和可控供应商上，补充进入第二个请求，中断后只清工具、重开换模接手，保留已发条件，未发补充不入历史，重新生成隔离；另验单卡预览与整卡裁剪的主写入、恢复、手动和自动研发事件。`DebugActionsTest` 核对调试解码和 Web 确认 DTO 共用的计划，非浏览器点击验收。`MaintenanceSelectionTest` 单独在 Runtime 验目标停止、复测和仅工具边界。
- 自动选择与手动入口分开复验。`ProductionSelectionTest` 的积压、滑动和相邻回看仍按 [C07.1E 对照](#c071e-production-selection)比较相同业务量、回读、前缀、编译和模拟价格。积压 24 步 E 与 F 都全部达标，E 多带 220,800；滑动不回看时 E 仍多花 40,099 模拟单位，相邻回看时 E 省 4 个附加步骤、193,526 模拟单位，不推断日用优胜。C01 只读调查同时复验带笔记和无笔记的换模接手，不以 U2 代替该对照。真实判断、回读意愿和任务效果仍未知。

本机 ARM64 PRoot 同轮观测：v2 24 步积压，当前自动 / 简单水位 492 / 334 ms；滑动 732 / 691 ms。对应 JVM 堆净增量（负数截零）分别为 0 / 66,818 KiB、0 / 117,729 KiB；另一份聚合对照的自动积压净增量为 112,860 KiB。GC、顺序、预热均有影响，记录的是回放整段而非纯规划时间，零不表示未分配，不能据此推算 Android 峰值或端上流畅度。

复跑：`./tools/fast-check.sh app --tests '*ContextBaselineTest' --tests '*CompactReadsTest' --tests '*ManualMaintenanceTest' --tests '*OriginalTurnTest' --tests '*DebugActionsTest' --tests '*ProductionSelectionTest'`，另跑 `./tools/fast-check.sh :core:runtime:test --tests '*MaintenanceSelectionTest'`。读 XML 的 `C10`、`C01_BASELINE_PERF` 和 `matrix` 行。不同测试夹具的总输入不可相减。
