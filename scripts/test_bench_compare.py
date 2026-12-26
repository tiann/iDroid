# SPDX-License-Identifier: GPL-3.0-or-later

from __future__ import annotations

import contextlib
import importlib.util
import io
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parent / "bench-compare.py"
SPEC = importlib.util.spec_from_file_location("bench_compare", SCRIPT)
bench_compare = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = bench_compare
SPEC.loader.exec_module(bench_compare)


class SummarizeTest(unittest.TestCase):
    def test_odd_samples_median_and_fastest(self):
        median, fastest = bench_compare.summarize("op", [3, 1, 2])
        self.assertEqual(median, 2)
        self.assertEqual(fastest, 1)

    def test_even_samples_average_the_two_middles(self):
        median, fastest = bench_compare.summarize("op", [4, 1, 3, 2])
        self.assertEqual(median, 2.5)
        self.assertEqual(fastest, 1)


class RunTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)

    def script(self, body):
        p = self.dir / "fake"
        p.write_text("#!/bin/sh\n" + body, encoding="utf-8")
        p.chmod(p.stat().st_mode | stat.S_IXUSR)
        return p

    def test_parses_timings(self):
        exe = self.script(
            "echo 'copy 1.25 ms\nread 2.0 ms\ndone'\n"
        )
        times = bench_compare.run(str(exe), "/root", "/scratch")
        self.assertEqual(str(times["copy"]), "1.25")
        self.assertEqual(str(times["read"]), "2.0")

    def test_expect_mismatch_exits(self):
        exe = self.script("echo 'copy 1.0 ms\ndone'\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch", {"copy": 1, "read": 1})
        self.assertIn("timings of", str(cm.exception.code))

    def test_nonzero_exit_exits(self):
        exe = self.script("echo 'copy 1.0 ms\ndone'\nexit 3\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch")
        self.assertIn("exit status 3", str(cm.exception.code))

    def test_missing_done_exits(self):
        exe = self.script("echo 'copy 1.0 ms'\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch")
        self.assertIn("did not finish", str(cm.exception.code))

    def test_duplicate_timing_exits(self):
        exe = self.script("echo 'copy 1.0 ms\ncopy 2.0 ms\ndone'\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch")
        self.assertIn("two timings", str(cm.exception.code))

    def test_nonpositive_timing_exits(self):
        exe = self.script("echo 'copy 0 ms\ndone'\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch")
        self.assertIn("finite and positive", str(cm.exception.code))

    def test_no_timings_exits(self):
        exe = self.script("echo 'done'\n")
        with self.assertRaises(SystemExit) as cm:
            bench_compare.run(str(exe), "/root", "/scratch")
        self.assertIn("no timings", str(cm.exception.code))


class CliTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "root" / "usr" / "local" / "bin").mkdir(parents=True)

    def make_kernel(self, name, timings):
        p = self.root / name
        lines = "".join(f"echo '{op} {ms} ms'\n" for op, ms in timings.items())
        p.write_text("#!/bin/sh\n" + lines + "echo done\n", encoding="utf-8")
        p.chmod(p.stat().st_mode | stat.S_IXUSR)
        return p

    def call(self, base, head, *extra):
        summary = self.root / "summary.md"
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), "--rounds", "1", "--summary", str(summary), *extra,
             str(self.root / "root"), str(base), str(head)],
            capture_output=True,
            text=True,
        )
        return proc, summary

    def test_no_regression_passes(self):
        base = self.make_kernel("base", {"copy": "10.0", "read": "5.0"})
        head = self.make_kernel("head", {"copy": "10.1", "read": "5.0"})
        proc, summary = self.call(base, head)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("nothing slower by more than 15%", proc.stdout)
        self.assertIn("| operation |", summary.read_text())

    def test_regression_both_median_and_fastest_fails(self):
        base = self.make_kernel("base", {"copy": "10.0"})
        head = self.make_kernel("head", {"copy": "20.0"})
        proc, summary = self.call(base, head)
        self.assertEqual(proc.returncode, 1)
        self.assertIn("slower by more than 15%: copy", proc.stdout)
        self.assertIn("slower", summary.read_text())

    def test_bad_limit_is_rejected(self):
        base = self.make_kernel("base", {"copy": "10.0"})
        proc, _ = self.call(base, base, "--limit", "nan")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("finite", proc.stderr)

    def test_zero_rounds_is_rejected(self):
        base = self.make_kernel("base", {"copy": "10.0"})
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), "--rounds", "0", str(self.root / "root"), str(base), str(base)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("at least 1", proc.stderr)


if __name__ == "__main__":
    unittest.main()
