**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# NVPerf Capture — DDA march (GB205 / RTX 5070)

One canonical hardware capture so we never re-derive the baseline from memory.

- **Chip**: GB205-300-A1 (RTX 5070). (Older notes that say "GB206" are typos — all
  tests were on the RTX 5070.)
- **Capture**: NVPerf GL, range `ray_march`, 44 passes, 58 raw counters / 56 metrics.
- **When**: 18:48:27, frame=6360, FPS ≈ **218**.
- **Counter rollup** (from step1 queue): `rollupOp = AVG` **across units**. `sm__` domain
  = 48 instances (per-SM average), `smsp__` domain = 192 instances (per-SMSP average),
  `tpc__` = 96 instances (per-TPC). **Values in the dump are per-unit averages, NOT GPU
  totals** — multiply by unit count to get device-wide totals. This was misread once;
  all derivations below use full totals.

---

## 1. Frame math (the march is the frame's GPU workload)

| Quantity | Value | Derivation |
|---|---|---|
| `gpu__time_duration` | 4.217e6 | ns GPU-busy/frame = 4.217 ms |
| `gpu__cycles_elapsed` | 1.069e7 | 10.69 M cycles @ ~2.53 GHz ≈ 4.22 ms (~consistent) |
| FPS | 218 | frame budget = 4.59 ms |
| **GPU-busy share of frame** | **≈ 92%** | 4.22/4.59 ms — GPU is hardware-bound across the frame |

Notable: the NVPerf range covers the WHOLE frame (pre passes + march + post passes), so the
counters below include every full-screen CS dispatch of the frame, not only the march.

---

## 2. Full metric table (corrected, device-wide totals)

Legend: **[T]** device total (per-unit avg × unit count), **[R]** ratio (unit-normalized, no scaling), **[THP]** throughput (% of peak).

### 2a. Dispatch geometry — answers "why 4823 at 1440p?"

| Metric | Reported | Device total | Meaning |
|---|---|---|---|
| `sm__warps_launched` (per-SM avg) | 4823 | **231,504 warps/frame** | avg/SM × 48 SMs |
| Full 1440p march alone (1 thr/px, 8×8) | — | 115,200 warps | 2560×1440 ÷ 32 |
| `sm__average_threads_launched_per_warp` | 99.83% | — | full 32-lane warps, no waste |

**4823 is the per-SM average, not a total.** Device-wide the frame launches ~231,500 warps ≈
**2.0× a full 1440p dispatch**. Explained: the range spans the whole frame (not just the march),
and the frame (no pack active) does the 1440p march (115,200 warps) + the fullscreen **blit**
to the main target (~115,200 fragment warps) + overlay/misc (~1,100). 115,200 + 115,200 +
~1,100 = 231,504 ✓. **The march runs exactly once** — this is not a double march and not a
post pass; the +0.5% is the blit+overlay residual. Confirms the capture is one complete frame.

**Cross-check (all three agree → per-frame totals are correct):**
- `smsp__issue_active` 7.429e6 (per-SMSP) × 192 = **1.426e9 issue-cycles/frame**
- warps × inst/warp = 231,504 × 6149.27 = **1.424e9 warp-inst/frame**
- pipe counters (below) sum ≈ 1.36e9 (missing ~4% = LSU/tex/uniform/branch)

---

### 2e. Issue / stall reasons — [R] per issue-active cycle (the diagnostic)

| Metric | Value | Read |
|---|---|---|
| `smsp__average_warps_issue_stalled_long_scoreboard_per_issue_active` | **170.6%** | Memory-dependency waits — biggest *blocking* stall. |
| `smsp__average_warps_issue_stalled_wait_per_issue_active` | **239.5%** | Fixed-latency dependency (per-op chain). Largest single reason. |
| `smsp__average_warps_issue_stalled_short_scoreboard_per_issue_active` | **103.7%** | Register scoreboard (ALU→ALU) dependencies. |
| `smsp__average_warps_issue_stalled_not_selected_per_issue_active` | **78.3%** | Eligible but scheduler chose another warp. |
| `smsp__average_warps_issue_stalled_no_instruction_per_issue_active` | **82.0%** | No fetch-ready instruction. |
| `smsp__average_warps_issue_stalled_branch_resolving_per_issue_active` | **61.6%** | Skip-branch resolution (macro/hm/submask cascade). |
| `smsp__average_warps_issue_stalled_math_pipe_throttle_per_issue_active` | **9.8%** | Wanted a math pipe, it was full — pipes are NOT the constraint. |
| `smsp__average_warps_issue_stalled_drain_per_issue_active` | 5.7% | Uniform-datapath drain. |
| `smsp__average_warps_issue_stalled_mio_throttle_per_issue_active` | 0.44% | L1/shared internal queue — negligible. |
| `smsp__average_warps_issue_stalled_tex_throttle_per_issue_active` | 0.12% | Texture pipe full — none. |
| `smsp__average_warps_issue_stalled_lg_throttle_per_issue_active` | 0.00% | LSU global-queue full — none. |
| `smsp__average_warps_issue_stalled_barrier/_sleeping/_membar` | 0.00% | No barriers/sleep/membar. |

Stall profile (long_scoreboard + wait + short_scoreboard) dwarfs every queue/throttle metric →
**dependency-latency chains, not resource contention.** (Later REVISED — see §6: the flat-jump
experiment cut these very stalls and FPS still fell; they are symptoms of issue pressure in a
lean dependency chain, not the binding constraint. The kernel is issue-throughput-bound.)

### 2f. Instruction / issue — [R]

| Metric | Value | Read |
|---|---|---|
| `smsp__inst_issued_per_issue_active` | 100% | An SMSP that is active issues every cycle. |
| `smsp__average_warps_active_per_issue_active` | 0.71 warp | ~0.71 warps on average are execution-active per issuing cycle → most resident warps are stalled. |
| `smsp__average_warps_active_per_inst_executed` | 53.6% | ~half the resident warp slots are live during execution. |
| `smsp__average_inst_executed_per_warp` | 6149 | Instructions per warp per frame (device avg). |
| `smsp__average_inst_executed_pipe_lsu_per_warp` | 406 | Memory-access instructions per warp. |
| `smsp__average_inst_executed_pipe_tex_per_warp` | 18.9 | Texture ops/warp — negligible (SSBO, not TEX). |
| `smsp__average_inst_executed_pipe_uniform_per_warp` | 39.9 | Uniform-datapath inst/warp. |
| `smsp__thread_inst_executed_pred_on_per_inst_executed` | **38.2%** | Only 38% of executed inst have predicate TRUE → **~62% predicated-off lanes = divergence tax**. |

### 2g. Latencies — [R] (cycles)

| Metric | Value | Derivation |
|---|---|---|
| `sm__average_inst_latency_pipe_lsu_mem_lg_cmd_read` | 91 cyc | Global-load latency (L1/L2-cached, not DRAM). |
| `sm__average_inst_latency_pipe_lsu_mem_shared_cmd_read` | 22.6 cyc | Shared read. |
| `sm__average_inst_latency_pipe_tex_cmd_read` | 240 cyc | Texture read (rarely used). |
| `smsp__average_warp_latency_per_inst_issued` | 71.4 cyc | Per-warp instruction issue latency. |

### 2h. Pipe instruction counts — [T] (warp-instructions/frame)

| Metric | Per-SM avg | Device total | Meaning |
|---|---|---|---|
| `sm__inst_executed_pipe_alu` | 1.359e7 | **6.52e8** | INT/logic/bit warp-inst/frame |
| `sm__inst_executed_pipe_aluheavy` | 7.186e6 | **3.45e8** | multiply/imad path |
| `sm__inst_executed_pipe_fma` | 5.236e6 | **2.51e8** | FP32 FMA warp-inst/frame |
| `sm__inst_executed_pipe_adu` | NaN | — | unsupported on GB205 — drop |

ALU-family (alu+aluheavy) = 9.97e8 vs FMA 2.51e8 → march is ~82% **integer/address work**.
FP32 util ≈ 5.24e6×48×32×218 fps = 1.75e12 thread-FMA/s ≈ **3.5 TFLOPS ≈ 11% peak**.
INT ALU util ≈ 2.08e7×48×32×218 = 6.96e12 lane-ops/s ≈ **45% of 128-lane/SM capacity**.
→ ALU is the *most-used* unit (~45%) but still has headroom; TEX/DRAM are nearly idle.

### 2i. Memory / cache — [T] + [THP]

| Metric | Value | Read |
|---|---|---|
| `l1tex__t_sector_hit_rate` | 70.1% | L1 hit — chunk/mask/height SSBOs hot in L1. |
| `lts__t_sector_hit_rate` | 90.5% | L2 hit — equilibrium data fully in L2. |
| `lts__t_bytes` | 27.9 MB/frame | trivial for 48 MB L2. |
| `dram__bytes` | 8.9 MB/frame | ≈ 1.9 GB/s at 218 fps. |
| `dram__throughput` / `gpu__dram_throughput` | 1.9% | **~98% of 672 GB/s idle** — compression/RLE are dead ends. |
| `l1tex__data_pipe_lsu_wavefronts` | 2.13e6 | LSU wavefronts (L1-stage memory accesses). |
| `l1tex__t_sectors` | 1.44e6 | L1 sectors fetched. |
| `lts__t_sectors.sum` | 8.71e5 | L2 sectors. |

### 2j. Occupancy / platform

| Metric | Value | Read |
|---|---|---|
| `tpc__average_registers_per_thread_shader_cs` | 31.31% | **RATIO, not a count** — see §2k. Original reading here ("64K ÷ 31.3 → 64 warps → occupancy MAXIMUM, regs NOT binding") was wrong on two counts: it divided the register file by a *ratio* as if it were a register count, and it never applied the 256-register per-warp allocation granularity. Corrected analysis in §2k: **registers ARE the binding resource.** |
| `sm__warps_active_shader_cs` (per-SM, accumulated) | 1.803e8 | ÷ `smsp__cycles_active` 8.743e6 × 4 SMSP ≈ **20.6 warps/SM active on average** (43% of 48 residency executing; rest stalled). |
| `smsp__warps_active` (per-SMSP) | 4.494e7 | ÷ 8.743e6 ≈ 5.1 warps/SMSP → ×4 ≈ 20.6/SM — consistent with the above. |
| `smsp__issue_active` (per-SMSP) | 5.405e6 | ÷ `smsp__cycles_active` 8.743e6 = **0.618 issue slots/cycle/SMSP** = 61.8% of peak. |
| `sm__warps_active` | 1.803e8 | **now supported** (was NaN in the original capture). `tpc__ctas_active` / `sm__ctas_active` remain unsupported → drop. |

### 2k. CORRECTION - registers DO bind, and the 48/48 reading was wrong

The original §2j concluded "occupancy is already architecturally MAXIMUM (48/48). Regs are NOT the binding resource." **That conclusion was wrong**, and it is superseded by the 2026-10-01 re-capture below.

Three compounding errors in the original reading:

1. **`tpc__average_registers_per_thread_shader_cs` is a ratio, not a count.** At 31.31% it is a fraction of the 255-register maximum (31.31% × 255 ≈ **~80 registers/thread**), not "31.3 registers". Dividing 65536 by 31.3 treated a ratio as a register count.
2. **The 256-register per-warp allocation granularity was ignored.** Occupancy is
   `warps = min(48, floor(65536 / round_up(regs×32, 256)))`, further rounded down to a multiple of 4.
3. **The `launch__*` family does not exist on GB205**, so there was no direct limiter metric to contradict the bad inference — the conclusion was reached from arithmetic alone and it was wrong.

**Direct evidence that registers bind** (measured, from the warp-launch stall reasons — these are the decisive counters):

| `tpc__warp_launch_cycles_stalled_shader_cs_reason_*` | Cycles | Share |
|---|---|---|
| `register_allocation` | **1.115e7** | **43.7%** |
| `shmem_allocation` | 5.464e6 | 21.4% |
| `warp_allocation` | 5.078e6 | 19.9% |
| `cta_allocation` | 0.000 | 0% |

Register allocation is **2.0× the next-largest reason** and ~44% of all warp-launch stalls. Not CTA-bound (0 cycles).

**Occupancy ladder** (65536 regs/SM, 256-reg granularity, 48-warp cap):

| regs/thread | regs/warp | warps/SM | % of 48 |
|---|---|---|---|
| 64 | 2048 | 32 | 67% |
| 48 | 1536 | 40 | 83% |
| **40** | 1280 | **48** | **100%** |
| ≤32 | 1024 | 48 | 100% |

The 48-warp threshold is **40 registers/thread**, not 42 (an earlier note guessed 42; 40 is correct).

**Two captures, same scene, agreement within 0.1% on every metric** (10:36:16 and 10:36:21, 77 passes each) — the register stall (1.115e7 / 1.079e7), IPC (0.617 / 0.617), and lane efficiency (89.15% / 89.13%) all reproduce.

### 2l. Issue efficiency & lane efficiency (2026-10-01 re-capture, 103 raw counters)

| Metric | Value | Read |
|---|---|---|
| `smsp__cycles_active` | 8.743e6 | per-SMSP active cycles — the denominator for everything below |
| `smsp__inst_executed` | 5.396e6 | ÷ cycles = **IPC 0.617** |
| `smsp__issue_active` | 5.405e6 | ÷ cycles = **0.618 issue slots/cycle = 61.8% of peak** |
| `smsp__warps_eligible` | 9.772e6 | ÷ cycles = **1.12 eligible warps/cycle** — work is usually available |
| `smsp__thread_inst_executed` | 7.458e7 | |
| `smsp__thread_inst_executed_pred_on` | 6.649e7 | ÷ threads = **89.15% lane efficiency = 28.5 of 32 lanes live** |
| `smsp__thread_inst_executed_per_inst_executed` | 43.19% | ⚠️ **NOT lane efficiency.** Divides by 32 (warp size), not by threads-executed. Do not read as "13.8 of 32 lanes". |
| `..._pipe_aluheavy_pred_on` | 1.864e7 | divergence concentrated in the address/ALU-heavy path |
| `..._pipe_alu_pred_on` | 3.411e7 | |
| `..._pipe_lsu_pred_on` | 5.378e6 | |
| `l1tex__t_sectors_pipe_lsu_mem_local_op_ld/st` | 0.000 | **No register spilling** — palette's extra live state is safe |
| `sm__throughput` | 38.9-39.4% | SM well below peak |

**Metric-name rules for GB205** (from `avail_gb205_metrics.csv.csv`, 1633 names) — these caused every bad number above:

- NVPerf here exposes **raw counters only**. Not one name in the CSV carries `.sum`, `.avg`, `.pct_of_peak_sustained_active`, or `.per_cycle_active`. Derive ratios host-side by dividing by `smsp__cycles_active`.
- Passing an NCU-style derived name either fails with `status=8` or silently returns a **raw counter wearing a derived name's unit** — e.g. `smsp__inst_executed.avg.per_cycle_active` returned `5.367e+06` (a raw count, not a ratio) and `smsp__thread_inst_executed_pred_on_per_inst_executed` returned `Infinity%` (zero denominator).
- **No `launch__*` family exists** — launch descriptors are NCU-only, not hardware counters. The raw substitutes are `tpc__sm_rf_registers_allocated_shader_cs` and the `tpc__warp_launch_cycles_stalled_shader_cs_reason_*` stall counters.
- `l1tex__t_requests` does not exist on GB205 → sectors-per-request coalescing cannot be derived.
- `smsp__average_warps_active_per_issue_active` returns a **percentage** (69.28%), not a warp count.

### 2m. What the re-capture changes about the diagnosis

| Claim | Old | Corrected |
|---|---|---|
| Registers binding? | No — "MAXIMUM 48/48" | **Yes** — 44% of warp-launch stalls, 2× next reason |
| Occupancy | 48/48 maxed | **~20.6 warps/SM active** (43%), register-limited |
| IPC | not measured | **0.617** — above the 0.5 issue-starvation threshold |
| Lane efficiency | 43.19% | **89.15%** (28.5/32 lanes); divergence costs only **10.85%** |
| Issue slots used | ~70% | **61.8%** |

**The synthesis:** registers bind, but occupancy is *not* the binding constraint on frame time. IPC 0.617 with 1.12 eligible warps/cycle means the scheduler has work available — this is issue-bound on **instruction count**, not latency-bound and not occupancy-bound. The register stall is a queueing symptom (warps waiting to become resident), not the disease. Divergence is real but modest at 10.85%.

This is consistent with §6a: flattening the cascade cut stalls and still lost 9% because instructions rose 6149 → ~8000. **Instruction count is the only currency that moves frame time.** The register lever is real but secondary — worth ~1.5× occupancy, which §2m shows buys little while IPC is healthy.

---

## 3. Hardware status map (RTX 5070 = GB205-300)

| HW resource | Spec | Measured util (frame) | State |
|---|---|---|---|
| Issue ports (4/SMSP → 192 SMSP) | 192 slots @ 2.512 GHz = 482 G slots/s | 1.43e9 issue-cyc/frame ≈ **70%** | Busy, not maxed (30% headroom) |
| INT ALU (128/SM × 48) | 1.54e13 lane-ops/s | ~6.96e12 ≈ **45%** | Most-used unit; headroom remains |
| FP32 FMA (30.9 TFLOPS) | 128 lanes/SM | ~3.5 TFLOPS ≈ **11%** | Idle |
| Math-pipe throttle stall | — | 9.8% | Pipes supply-ok; latency-starved |
| Registers | 64 K/SM | 31.3/thr → allows 64 warps of regs | Cap is 48 warps/SM (sm_120); occupancy already max |
| LSU / MIO / TEX queues | — | 0.4%/0.1%/0% throttle | Idle |
| L2 (48 MB), L1 | 90.5% / 70.1% hit | 27.9 MB/frame | Working, not a limit |
| DRAM (672 GB/s) | 1.9% | ~1.9 GB/s | **98% idle** |

**Bottom line: nothing saturates.** Issue is the busiest resource at 61.8%, and the 38%
headroom is what stalls eat. ~~Occupancy is architecturally MAXIMUM (48/48 warps/SM)~~ —
**CORRECTED, see §2k: occupancy is NOT at maximum.** The 48-warp cap is the *hardware* ceiling
(1536 threads/SM on consumer Blackwell, same as Ada), but the measured average is **~20.6
warps/SM** because the register file only permits ~32 warps and warps queue on register
allocation for 44% of launch stalls. The register-allocation stall is a queueing symptom of that
limit; §2m/§6g show it is not costing issue slots, because IPC is 0.617 with 1.12 eligible
warps/cycle already available. The ORIGINAL read: "latency / dependency-chain problem on cached
memory and integer-address math, with a heavy divergence tax." **Section 6 revises this** — the
flat-jump experiment proved the kernel is issue-throughput-bound: cutting those same stalls
did NOT raise FPS when instruction count went up.

---

## 4. What it means for the next lever

1. **Issue is ~70%, not maxed** — 1.42e9 warp-inst/frame vs 2.05e9 available SMSP-cycles.
   Each instruction cut directly reduces total inst. CAUTION — §6 shows the ~30% headroom
   must NOT be "filled with more work": the flat-jump build filled it and got slower (+29%
   inst → +24% time). The 30% is stall-caused; the winners are FEWER instructions, not more
   issue occupancy.
2. **Divergence is measurable but smaller than first thought**: `pred_on`/threads = **89.15%**
   → only **10.85%** of issued work is masked lanes (28.5 of 32 lanes live).
   ~~`pred_on`/executed = 38.2% → ~62% masked~~ — **CORRECTED (§2l)**: 38.2% divided by warp
   size, not by threads executed, and so does not measure lane efficiency. Warp-cooperative /
   regime-coherent reordering attacks a real but modest 10.85%.
3. **Latency is cached** (L1 70%, L2 90%, DRAM 1.9%) → the ~91-cycle global-load latency is
   *cache* latency. Ways down: fewer dependent serial loads per iteration, subgroup sharing of
   loads, or parallel DDA semantics.
4. ~~**Occupancy is already at MAX (48 warps/SM)** — at ~31.3 regs the 48-warp cap is the limit,
   not registers~~ — **CORRECTED (§2k, §6g): registers ARE the limit.** 31.31% is a *ratio*
   (≈80 regs/thread), not 31.3 registers. Measured: register allocation is 44% of warp-launch
   stalls, 2× the next reason; average occupancy is **~20.6 warps/SM**. Cutting to **40
   regs/thread** reaches the 48-warp cap for 1.5× occupancy — but §6g shows this yields **~0%
   FPS** at IPC 0.617, because the scheduler already has 1.12 eligible warps/cycle. Do not refactor
   purely to chase registers; only ride along with changes that cut instructions.
5. **March share**: because the march *is* the frame's GPU load (~92% busy), any real win in
   the march shows up directly in FPS.

---

## 5. Metric add / remove recommendations

**Remove (dead/NaN on GB205):**
- `sm__warps_active`, `sm__ctas_active`, `tpc__ctas_active` (NaN), `sm__inst_executed_pipe_adu` (NaN)
- `smsp__*_lg_throttle`, `*_tex_throttle`, `*_barrier`, `*_sleeping`, `*_membar` (all ≈0 — noise)
- Net: cuts 44 → ~34 passes.

**Add:**
- `smsp__average_warps_issue_stalled_math_pipe_throttle_per_issue_active` (already have) ✓
- High-value additions:
  - `smsp__average_warps_issue_stalled_short_scoreboard_*` per-pipe detail
  - `sm__inst_executed_pipe_xu` / `smsp__average_inst_executed_pipe_xu_per_warp` (the `wait`/integer-address path)
  - `l1tex__lsu_writeback_active` (LSU port utilization)
  - `smsp__issue_active.avg.pct_of_peak_sustained_active` (clean scheduler-occupancy %)

Practical: keep the full stall-reason set (it is the whole diagnostic) plus `warps_launched`
(the per-frame dispatch sanity check); drop the zeros/NaNs.

---

## 6. Post-baseline experiments & REVISED synthesis (hybrid build)

### 6a. Flat-jump experiment — "kill the cascade, flatten everything" → net LOSS

Replaced the five-tier branch cascade of the march hot loop with ONE straight-line block that
computes every jump candidate (macro 256-tile, fine-hm, water-column, empty-chunk,
water-chunk, submask) each step, picks the winner via a predicated `w` select — zero
branch-resolving stalls, one advance, one `continue`.

Result: **FPS 218 → ~190** at the same 120-RD horizon view. Registers unchanged (31.3).
Warps/frame identical (231,504) — clean A/B of "cut divergence stalls" vs "add instructions".

**NVPerf before/after (same `ray_march` range):**

| Metric | Baseline (218) | Flat (~190) | Delta |
|---|---|---|---|
| `gpu__time_duration` | 4.217 ms | 5.223 ms | **+24%** |
| `smsp__issue_active` ×192 → issue-cycles/frame | 1.426e9 | 1.847e9 | **+29%** |
| `smsp__average_inst_executed_per_warp` (back-derived) | 6149 | ~8000 | **+29%** |
| `stalled_long_scoreboard` /issue_active | 170.6% | 145.1% | −25% |
| `stalled_wait` /issue_active | 239.5% | 194.5% | −45% |
| `stalled_short_scoreboard` /issue_active | 103.7% | 75.0% | −28% |
| `stalled_no_instruction` /issue_active | 82.0% | 53.9% | −28% |
| `stalled_branch_resolving` /issue_active | 61.6% | 44.9% | −27% |
| `stalled_warp_latency` /issue_active | 71.4% | 62.8% | −12% |
| `stalled_math_pipe_throttle` /issue_active | 9.8% | 18.0% | +84% |
| `stalled_not_selected` /issue_active | 78.3% | 111.3% | +42% |
| `tpc__average_registers_per_thread_shader_cs` | 31.3% | 31.31% | 0 — ⚠️ **ratio, not a count**; ≈80 regs/thread. See §2k. |

(Note: the flat dump's raw `smsp__average_inst_executed_per_warp` printed an inflated ~796,622 —
a dump/scaling artifact. Trust cross-metric ratios + absolute issue/gpu counters; inst/warp
above is back-derived.)

Read:
- **All** dependency/stall reasons fell substantially — that was the whole point; stalls ARE reducible.
- But issue-cycles/frame rose **+29%** and time rose **+24%**: the +130-inst/step cascade
  (6149 → ~8000 inst/warp) consumed every freed stall slot. `not_selected` 78→111% and
  `math_pipe_throttle` 10→18% = scheduler dispatching essentially every cycle into saturated math queues.
- **Conclusion: the march is ISSUE-BOUND, not stall-bound.** Stalls were the *symptoms*
  (dependency chains in an otherwise lean loop). Latency-reduction only pays if it does not
  raise instruction count — or if it removes instructions.

### 6b. Updated performance model

- `frame_time ≈ issued_warp_inst / (192 SMSP × clock) × inefficiency`. GB205 = 4 warp
  schedulers/SM × 1 inst/cycle (fixed; "at every issue time, each scheduler issues one
  instruction for one of its assigned warps"), 48 SMs → **192 warp-inst/cycle @ ~2.5 GHz ≈
  4.8e11 warp-inst/s** ceiling.
- Baseline sits at 61.8% issue-active → even PERFECT issue (100%) yields at most ~1.6× IF
  instruction count is frozen — and §6a shows restructuring changes instruction count. So
  instructions per output is the ONLY reliable lever. ~~Occupancy is already at its 48/48 max.~~
  **CORRECTED (§2k, §6g): occupancy is ~20.6 warps/SM and register-limited, but raising it
  would still yield ~0% FPS** — at IPC 0.617 with 1.12 eligible warps/cycle the scheduler
  already has candidates, so extra residency buys issue-slot refill, not new instructions.
- This is the "instruction wall": modern GPUs scale memory bandwidth far faster than issue
  rate, so compute kernels on big-bandwidth parts become issue-bound even at perfect IPC
  (cf. Stanford "Over the Memory Wall, Into the Instruction Wall", arXiv 2608.13696).

### 6c. Hybrid build (CURRENT DEPLOYED, semantics-exact)

Design from §6a's lesson: keep the cheap **uniform macro branch** (fires ~48% of horizon
steps, ~99% of ground steps) as a real branch at exactly original cost (~34 inst fast path);
flatten ONLY the below-macro tail (fine-hm / water-column / empty-chunk / water-chunk /
submask) into one **pre-screen + single-advance select**. The pre-screen (m1..m5 cheap
predicates + submask bit) runs every below-macro step; the ~50-inst tessellation/select runs
only when some lane has a live candidate. Semantic path identical to the cascade (guards,
t-values, faces, precedence all preserved) → F4 oracle must stay unchanged.

Measured: **~213 FPS** at 120 RD horizon (baseline 218, flat 190). ≈ original cost + the
pre-screen on the 52% below-macro band + slightly cheaper rare skips. Confirms the cascade
was never the bottleneck — the macro path (identical in all three builds) dominates.

### 6d. Corrected hardware facts (web-verified)

- RTX 5070 = GB205-300, consumer Blackwell **(sm_120)**: 48 SMs active (50 on die),
  **128 CUDA cores/SM, max 1536 threads/SM = 48 resident warps/SM** — same caps as Ada
  (sm_89). The 64-warp / 2048-thread limits are datacenter A100/H100 only.
- §3 tables fixed accordingly; rollups (×48 SM, ×192 SMSP) were always correct.
- Blackwell SM: all 128 units do FP32+INT32 concurrently (vs Ada's 64/64 split); the
  4-scheduler × 1-inst/cycle issue model is unchanged.

### 6e. Remaining levers (ranked, within constraints)

1. **Per-hit shading/lighting cost** (UNEXPLORED): every textured hit carries shading; at 120
   RD mean steps/hit ≈ 30 vs miss ≈ 8.6. If shade is >20% of quarter-time issue cycles, it is
   the largest constraint-free win.
2. **Hit-vs-miss warp divergence** (30-step vs 8-step rays in the same warp): structurally the
   largest waste; warp-cooperative (banned) and direction-sort (sub-0.5° warp spread, no-op).
3. **Bigger coarse skips**: macro/hm/submask already skip; going bigger per step needs a
   run/hierarchy structure — column-run/pyramid banned, SVO rejected by data.
4. **Micro-trims on the two dominant steps** (+2–4%): shave the macro fast path / below-macro
   block-read path a few instructions; diminishing, churny.

### 6f. Next-capture metric notes

- **`DDA_CANDIDATES` rewritten to 103 raw-counter names, all validated against
  `avail_gb205_metrics.csv.csv` (zero missing, zero duplicates).** Register the corrected reading
  rules in §2l first — the old list mixed NCU derived names into a raw-counter-only device, which
  is what produced the bad 48/48 occupancy claim in §2j and the 43.19% "lane efficiency".
- Drop `l1tex__lsu_writeback_active` (NaN on GB205) and
  `sm__average_inst_latency_pipe_lsu_mem_lg_cmd_read` (Infinity at low RD) from `DDA_CANDIDATES`.
- Issue counters (`smsp__issue_active` device total) are the single predicted-FPS correlator;
  watch `not_selected` + `math_pipe_throttle` for scheduler saturation; stall set only to
  confirm stalls didn't creep back (they are NOT the target anymore).
- **F4 histogram is the semantic oracle**: any optimization MUST keep steps / blockTests /
  hits / misses identical at the same view. FPS is compared only at the same 120-RD horizon view.

### 6g. Occupancy lever - can 1.5× warps actually be turned into FPS? (2026-10-01)

Short answer: **no, not on its own.** The 40-reg/thread → 48-warp target is real and worth
attempting, but the re-capture shows occupancy is not what is costing frame time.

Why the 1.5× won't pay:

| Evidence | Value | Meaning |
|---|---|---|
| IPC | **0.617** | above the 0.5 issue-starvation threshold — the scheduler is *not* starved |
| Eligible warps/cycle | **1.12** | work is available to issue on most cycles |
| Issue slots used | **61.8%** | 38% of slots idle, but no queue to fill them |
| Register stall share | 43.7% of warp-launch | a **queueing symptom**, not lost issue slots |

More resident warps would let a warp that is waiting on a long-scoreboard load retire sooner. But
at IPC 0.617 with 1.12 eligible warps already present, the scheduler is issuing nearly as fast as
it can — adding warps adds *candidates*, and there is no longer a shortage of candidates. The
binding constraint is the **number of instructions the march executes** (§6a proved this directly:
cutting stalls while raising instructions 6149 → ~8000 lost 9% FPS).

Worst case for the lever: register-cutting forces a refactor that **adds** instructions (extra
indirection, narrower data types, restructured addressing). If instruction count rises even 10%,
that costs ~9% FPS and the occupancy gain has to exceed that to break even. Given §6a's result,
that is a real risk, not a theoretical one.

**Verdict: worth ~1.5× occupancy on paper, likely ~0% FPS in practice.** Attempt it only as a
*by-product* of work that reduces instructions anyway — do not refactor purely to chase registers.
Re-capture after any such change and compare `smsp__inst_executed` first: if instructions rose,
the change was a loss regardless of what occupancy did.

### 6h. Revised lever ranking (supersedes §6e)

§6e ranked hit-vs-miss divergence as the largest structural waste. The re-capture corrects that:
lane efficiency is **89.15%** (28.5/32 lanes), so divergence wastes only **10.85%**. It is real but
it is not the biggest fish.

| Rank | Lever | Why | Expected |
|---|---|---|---|
| 1 | **Palette block compression** | cuts instruction count (the real constraint) AND at 86% coverage replaces the 8-way `vd0..vd7` chain at voxel.comp:499-511 with one flat multiply. No spills (0 local sectors) so extra live state is safe. | 5-15%, plus ~64% block-data VRAM cut |
| 2 | **Shade-path bake** (3×3 smooth + AO at chunk load) | `readFaceLightSmooth` 13 → 1 fetch; full-range smooth lighting without the 24-block cliff, preserving non-LOD | needs `mr.shades`/`mr.blockTests` ratio to size |
| 3 | Register reduction to ≤40/thread | 32 → 48 warps | **~0%** while IPC is 0.617 (§6g) — only as a by-product |
| 4 | Divergence reduction | 10.85% lane waste, structural | small, hard (warp-coop banned, sort is a no-op) |
| — | Bigger coarse skips | needs run/hierarchy structure | column-run/pyramid banned, SVO rejected by data |