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
