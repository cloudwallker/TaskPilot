"""Recompile the identical conversation probe against one or two self-contained Maven jars."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PROBE = ROOT / "checks" / "ConversationProbe.java"


def benchmark(label, jar, out):
    jar = jar.resolve(strict=True)
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-cp", jar,
                        "-d", classes, PROBE], check=True)
        run = subprocess.run(["java", "-cp", os.pathsep.join([classes, str(jar)]),
                              "dev.taskpilot.ConversationProbe"], stdout=subprocess.PIPE,
                             check=True, text=True, timeout=90)
    lines = run.stdout.splitlines()
    if len(lines) != 122 or not lines[0].startswith("round,offer,") or not lines[-1].startswith("# admitted="):
        raise RuntimeError("Incomplete benchmark output")
    csv = out / (label + ".csv")
    csv.write_text("\n".join(lines[:-1]) + "\n", encoding="utf-8")
    print(label, lines[-1], flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, help="Optional shaded jar built from commit 5575262")
    parser.add_argument("--current", type=Path, default=ROOT / "target" / "taskpilot.jar")
    parser.add_argument("--out", type=Path, default=ROOT / "checks" / "evidence")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    if args.baseline:
        benchmark("baseline", args.baseline, args.out)
    benchmark("current", args.current, args.out)
