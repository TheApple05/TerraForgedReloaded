"""Run preset creation and ZIP publication checks against a packaged loader JAR."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PROBE = ROOT / "tests/client/PresetIoProbe.java"
PROBE_CLASS = "raccoonman.reterraforged.client.gui.screen.presetconfig.PresetIoProbe"
RESULT_MARKER = "PRESET_IO_QA_JSON="


def run_java(executable: Path, arguments: list[str], workspace: Path) -> subprocess.CompletedProcess[str]:
    # Keep loader classpaths off the Windows process command line.
    argfile = workspace / (executable.stem + ".args")
    argfile.write_text("".join(json.dumps(argument, ensure_ascii=False) + "\n" for argument in arguments),
                       encoding="utf-8")
    return subprocess.run([str(executable), "@" + str(argfile)], cwd=workspace, capture_output=True,
                          encoding="utf-8", errors="replace", timeout=120)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--production-jar", type=Path, required=True)
    parser.add_argument("--classpath-file", type=Path, default=ROOT / "build/qa/target/compile-classpath.txt")
    parser.add_argument("--report", type=Path, default=ROOT / "build/qa/preset-io/report.json")
    parser.add_argument("--scratch-root", type=Path, help="Existing directory for temporary test files")
    parser.add_argument("--require-case-insensitive", action="store_true")
    args = parser.parse_args()

    production = args.production_jar.resolve(strict=True)
    original_hash = hashlib.sha256(production.read_bytes()).hexdigest()
    dependency_paths = args.classpath_file.read_text(encoding="utf-8").strip().split(os.pathsep)
    classpath = os.pathsep.join([str(production), *(str(Path(path).resolve()) for path in dependency_paths if path)])
    scratch = (args.scratch_root or ROOT / "build/qa/preset-io").resolve()
    if args.scratch_root is None:
        scratch.mkdir(parents=True, exist_ok=True)

    suffix = ".exe" if os.name == "nt" else ""
    java = args.java_home.resolve() / "bin" / ("java" + suffix)
    javac = args.java_home.resolve() / "bin" / ("javac" + suffix)
    report = {
        "status": "fail",
        "schemaVersion": 1,
        "runAtUtc": datetime.now(timezone.utc).isoformat(),
        "productionJar": str(production),
        "productionSha256": original_hash,
        "probeSha256Lf": hashlib.sha256(PROBE.read_bytes().replace(b"\r\n", b"\n")).hexdigest(),
        "scratchRoot": str(scratch),
        "caseInsensitiveRequired": args.require_case_insensitive,
    }
    with tempfile.TemporaryDirectory(prefix="probe-", dir=scratch) as work:
        workspace = Path(work)
        classes = workspace / "classes"
        classes.mkdir()
        compile_run = run_java(javac, ["--release", "25", "-proc:none", "-encoding", "UTF-8", "-cp", classpath,
                                       "-d", str(classes), str(PROBE)], workspace)
        report["compileExit"] = compile_run.returncode
        log = compile_run.stdout + compile_run.stderr
        if compile_run.returncode == 0:
            files = workspace / "files"
            files.mkdir()
            run = run_java(java, ["-cp", str(classes) + os.pathsep + classpath, PROBE_CLASS,
                                 str(files), str(production), str(args.require_case_insensitive).lower()], workspace)
            log += run.stdout + run.stderr
            report["processExit"] = run.returncode
            for line in run.stdout.splitlines():
                if line.startswith(RESULT_MARKER):
                    report.update(json.loads(line.removeprefix(RESULT_MARKER)))
            if run.returncode:
                report["status"] = "fail"
    report["artifactUnchanged"] = hashlib.sha256(production.read_bytes()).hexdigest() == original_hash
    if not report["artifactUnchanged"]:
        report["status"] = "fail"
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.with_suffix(".log").write_text(log, encoding="utf-8")
    args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    if report["status"] != "pass":
        print(log[-9000:], file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
