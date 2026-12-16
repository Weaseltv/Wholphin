#!/usr/bin/env python3
"""Compare index construction and ranking against a navigation baseline offline on one JVM."""
import argparse
import csv
from pathlib import Path
import os
import statistics
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = "app/src/main/java/com/github/damontecres/wholphin/util/FuzzySearch.kt"
BASE = "fd26406dd84d3b2c299dc9cb7c9bd33bc8b782d1"
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"


def jar(name, version):
    found = list(CACHE.glob(f"*/{name}/{version}/*/{name}-{version}.jar"))
    if len(found) != 1:
        raise SystemExit(f"Missing unique cached {name} {version}")
    return str(found[0])


TEST = r"""
import baseline.FuzzySearch as Before
import candidate.FuzzySearch as After
import java.util.UUID
import java.util.Random
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val rng = Random(17)
    val kinds = Before.TYPES.toList()
    val words = "Night Coast Red River Moon City Train Bay West Harbor Last Echo Stone Glass".split(" ")
    fun word() = words[rng.nextInt(words.size)]
    val original = List(20_000) { i ->
        val title = when (i % 200) {
            0 -> "Amélie"
            1 -> "Lighthouse"
            2 -> "The Lighthouse: ${word()}"
            3 -> "Light House & ${word()}"
            4 -> "Lighthorse ${word()}"
            5 -> "Lighthouze ${word()}"
            6 -> "Amelie: ${word()}"
            else -> "${word()} ${word()} ${word()} ${i % 83}"
        }
        Before.Entry(UUID(1L, i.toLong()), title, kinds[i % kinds.size], 1970 + i % 55)
    }
    val current = original.map { After.Entry(it.id, it.name, it.type, it.year) }
    // The saved index stores the raw fields. Time just the reconstruction needed on a disk read.
    for (round in -8 until 10) {
        var oldTime = 0L
        var newTime = 0L
        fun old(): List<Before.Entry> {
            val start = System.nanoTime()
            val entries = original.map { Before.Entry(it.id, it.name, it.type, it.year) }
            oldTime = System.nanoTime() - start
            return entries
        }
        fun new(): List<After.Entry> {
            val start = System.nanoTime()
            val entries = original.map { After.Entry(it.id, it.name, it.type, it.year) }
            newTime = System.nanoTime() - start
            return entries
        }
        val (a, b) = if (round % 2 == 0) old() to new() else {
            val candidate = new()
            old() to candidate
        }
        check(a.size == b.size && a.indices.all {
            a[it].key == b[it].key && a[it].wordStarts.contentEquals(b[it].wordStarts)
        }) { "Index reconstruction changed the search key or word boundaries" }
        if (round >= 0) println("index ${a.size} 0 $oldTime $newTime")
    }
    val cases = linkedMapOf("typo" to "lighthouze", "corrected" to "lighthouse",
                            "repeat" to "lighthouse", "exact" to "amelie",
                            "no_hit" to "xqzvjk", "blank" to "")
    fun Before.Ranked<Before.Entry>.ids() = listOf(matches, typos).map { it.map { e -> e.id } }
    fun After.Ranked<After.Entry>.ids() = listOf(matches, typos).map { it.map { e -> e.id } }
    for (q in cases.values.distinct()) {
        val expected = Before.rank(original, q).ids()
        check(After.rank(current, q).ids() == expected)
        for (kind in kinds) {
            val a = original.filter { it.type == kind }
            val b = current.filter { it.type == kind }
            val wanted = Before.rank(a, q).ids()
            check(After.rank(b, q) { ensureActive() }.ids() == wanted)
            check(After.rank(b, q).ids() == wanted)
        }
    }
    for (round in -8 until 10) {
        for ((label, q) in cases) {
            var oldTime = 0L
            var newTime = 0L
            fun old(): List<List<UUID>> {
                val start = System.nanoTime()
                val result = Before.rank(original, q)
                oldTime = System.nanoTime() - start
                return result.ids()
            }
            fun new(): List<List<UUID>> {
                val start = System.nanoTime()
                val result = After.rank(current, q) { ensureActive() }
                newTime = System.nanoTime() - start
                return result.ids()
            }
            val first = if (round % 2 == 0) old() else new()
            val second = if (round % 2 == 0) new() else old()
            check(first == second) { "Rank mismatch for $label" }
            if (round >= 0) println("$label ${first[0].size} ${first[1].size} $oldTime $newTime")
        }
    }
}
"""


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", default=BASE, help="Git revision with the earlier FuzzySearch.kt")
    parser.add_argument("--csv", type=Path, help="New file for the individual paired observations")
    options = parser.parse_args()
    kotlin = "2.3.21"
    runtime = [jar("kotlin-stdlib", kotlin), jar("kotlinx-coroutines-core-jvm", "1.10.2"),
               jar("jellyfin-model-jvm", "1.7.1"), jar("kotlinx-serialization-core-jvm", "1.8.1")]
    compiler = runtime + [jar("kotlin-compiler-embeddable", kotlin), jar("kotlin-script-runtime", kotlin),
                          jar("kotlin-reflect", kotlin), jar("annotations", "13.0"),
                          jar("trove4j", "1.0.20200330")]
    blob = subprocess.check_output(
        ["git", "rev-parse", "--verify", "--end-of-options", f"{options.baseline}:{SOURCE}"],
        cwd=ROOT, text=True,
    ).strip()
    old = subprocess.check_output(["git", "cat-file", "blob", blob], cwd=ROOT, text=True)
    current = subprocess.check_output(["git", "hash-object", SOURCE], cwd=ROOT, text=True).strip()
    print(f"Source blobs {blob} -> {current}")
    with tempfile.TemporaryDirectory(dir=Path.home() / "work", prefix="rank-") as directory:
        work = Path(directory)
        for package, source in [("baseline", old), ("candidate", (ROOT / SOURCE).read_text())]:
            (work / f"{package}.kt").write_text(f"package {package}\n" + source.split("\n", 1)[1])
        (work / "Trial.kt").write_text(TEST)
        jvm = ["java", "-XX:ActiveProcessorCount=1", "-Xmx700m", f"-Djava.io.tmpdir={work}", "-cp"]
        subprocess.run([*jvm, os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-classpath", os.pathsep.join(runtime),
                        "baseline.kt", "candidate.kt", "Trial.kt", "-d", "classes"], cwd=work, check=True)
        output = subprocess.check_output([*jvm, os.pathsep.join(["classes", *runtime]), "TrialKt"], cwd=work, text=True)
    results = {}
    for line in output.splitlines():
        case, matches, typos, before, after = line.split()
        results.setdefault((case, matches, typos), []).append((int(before), int(after)))
    if {case for case, _, _ in results} != {"index", "typo", "corrected", "repeat", "exact", "no_hit", "blank"}:
        raise SystemExit("Missing cases")
    for (case, matches, typos), pairs in results.items():
        if len(pairs) != 10:
            raise SystemExit("Incomplete pair")
        print(f"index: {matches} entries" if case == "index" else f"{case}: {matches} matches, {typos} typo matches")
        for name, observations in zip(("baseline", "candidate"), zip(*pairs)):
            ms = [t / 1e6 for t in observations]
            print(f"{name} {statistics.median(ms):.6f} [{min(ms):.6f}, {max(ms):.6f}] ms",
                  ", ".join(f"{v:.6f}" for v in ms))
    if options.csv:
        with options.csv.open("x", newline="", encoding="utf-8") as out:
            writer = csv.writer(out, lineterminator="\n")
            writer.writerow(("case", "pair", "baseline_blob", "candidate_blob", "baseline_ns", "candidate_ns"))
            for (case, _, _), pairs in results.items():
                for i, (before, after) in enumerate(pairs, 1):
                    writer.writerow((case, i, blob, current, before, after))


if __name__ == "__main__":
    run()
