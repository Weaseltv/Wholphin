# Local title ranking on 20,000 synthetic entries

December 15, 2026 · [Navigation plan, phase 5](weaselplex-navigation-performance.md)

The cancellable ranking path used by `SearchSection` saved roughly **0.9 to 1.9 ms at the median** on these nonblank terms. The empty-string fast path varied by microseconds. These observations alone cannot explain or resolve a multi-second search delay.

The [standalone comparison](../scripts/bench-fuzzy-rank.py) compiled two copies of `FuzzySearch.kt` in separate packages. The baseline from `fd26406d` matches the file in frozen tree `21ace60a` (blob `9a8ec6fa`). The measured candidate was blob `d5fdb4b1`. Both ran in one OpenJDK 17 JVM on `srv1160496` with one active processor, a 700 MiB maximum heap and reduced scheduling priority. The worker was busy with other tasks. JVM compilation, garbage collection and scheduling can influence individual samples.

The fixture cycles through movie, series and box-set types with deterministic IDs and repeated names. Each round used the same terms, alternating which implementation went first between rounds. Eight warmup rounds preceded ten measured pairs per case. Both versions returned the same ID sequence for the entire direct-match list and the entire typo list on all 60 measured pairs. Separate untimed checks also verified each type independently and checked the candidate’s default call without the cancellation callback. There were zero failures.

| Query | Matches + typos | Baseline median (range), ms | Candidate median (range), ms |
| --- | ---: | ---: | ---: |
| `lighthouze` | 100 + 30 | 8.091 (6.585–13.369) | 6.186 (5.500–9.348) |
| Corrected to `lighthouse` | 150 + 30 | 6.932 (5.980–11.742) | 6.027 (5.362–13.807) |
| Repeat `lighthouse` | 150 + 30 | 7.027 (6.177–9.343) | 5.844 (5.032–8.145) |
| `amelie` including exact normalized `Amélie` | 150 + 0 | 4.946 (4.491–9.909) | 3.792 (3.453–4.427) |
| No hit, `xqzvjk` | 0 + 0 | 4.429 (3.623–5.946) | 3.502 (2.600–5.002) |
| Empty string | 0 + 0 | 0.00737 (0.00350–0.08926) | 0.01001 (0.00402–0.02804) |

The fixture deliberately includes the misspelled title, so the first query mixes exact and typo matches. Each repeated term ranks the full in-memory index again. Timing surrounds only `rank`. The candidate checks an active coroutine scope, with no actual cancellation. The measurement excludes index creation, debounce, server results, verification and rendering. It cannot predict Shield latency or the 95th percentile.

## Individual observations

Milliseconds in observation order, rounded to three decimals except the blank input.

| Query | Version | Ten observations |
| --- | --- | --- |
| Typo | Baseline | 6.585, 13.369, 8.357, 10.391, 6.715, 9.153, 6.782, 9.376, 7.071, 7.825 |
| Typo | Candidate | 6.342, 7.358, 8.756, 9.348, 5.500, 5.850, 6.318, 5.795, 5.900, 6.053 |
| Corrected | Baseline | 6.970, 11.742, 9.113, 6.225, 6.075, 5.980, 6.550, 6.895, 7.078, 7.666 |
| Corrected | Candidate | 6.029, 13.807, 7.118, 5.651, 5.915, 5.758, 5.362, 6.025, 8.920, 6.123 |
| Repeat | Baseline | 6.806, 8.288, 9.343, 7.231, 7.632, 6.279, 6.177, 6.669, 8.095, 6.823 |
| Repeat | Candidate | 8.145, 7.936, 6.492, 5.032, 5.358, 5.555, 5.810, 6.365, 5.542, 5.878 |
| Exact | Baseline | 9.909, 7.300, 5.183, 4.583, 4.794, 5.004, 4.783, 4.491, 4.889, 5.234 |
| Exact | Candidate | 4.427, 3.511, 3.882, 3.610, 4.424, 4.370, 3.582, 4.315, 3.702, 3.453 |
| No hit | Baseline | 4.911, 4.637, 4.666, 4.220, 4.023, 3.632, 3.623, 5.029, 5.946, 4.021 |
| No hit | Candidate | 5.002, 3.929, 4.045, 4.211, 3.197, 3.681, 2.600, 3.210, 3.319, 3.323 |
| Blank | Baseline | 0.01837, 0.00356, 0.00913, 0.00395, 0.01054, 0.00370, 0.00726, 0.08926, 0.00747, 0.00350 |
| Blank | Candidate | 0.00667, 0.01703, 0.00520, 0.02014, 0.00402, 0.01334, 0.00542, 0.02804, 0.00452, 0.01747 |

Run `nice -n 10 python3 scripts/bench-fuzzy-rank.py` from a checkout with that baseline commit and the Kotlin 2.3.21 compiler and dependency jars already cached locally. The script reads the current checkout for its candidate, compiles under a temporary directory in `~/work` and removes that directory on exit. It uses no Gradle command or network calls.
