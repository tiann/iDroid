// SPDX-License-Identifier: GPL-3.0-or-later

//go:build cgo

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// The probe asks only the cores the inherited affinity allows: a process pinned off the cores
// that fault (taskset 3f on the Exynos 990's M5, tiann/iDroid#1961) keeps them out of the
// answers too. This test re-execs its own binary pinned to the first core the machine reports
// online in sysfs, so it assumes nothing about which cores a machine has: wherever there is
// more than one online core, no core but the pinned one may answer, and on a machine with one
// the probe still has to answer on it. The child lists the cores the probe asks in a file of
// its own. cgo is not available in _test.go files, so the pinning is done by re-exec, not by
// calling sched_setaffinity here. Nothing skips: a run that cannot restrict the probe fails,
// so a passing job is a run that covered.
func TestPacgaByCoreMasked(t *testing.T) {
	const marker = "FWPREP_PACGA_TEST_OUT"
	if out := os.Getenv(marker); out != "" {
		// The pinned child of the test below: write the cores the probe asks, one per line.
		pacgaOnAllCPUs = os.Getenv(marker+"_ALL") != ""
		var lines strings.Builder
		for _, c := range pacgaByCore() {
			lines.WriteString(strconv.Itoa(c.cpu))
			lines.WriteByte('\n')
		}
		if err := os.WriteFile(out, []byte(lines.String()), 0o600); err != nil {
			t.Fatalf("cannot write the probe's answers: %v", err)
		}
		return
	}
	taskset, err := exec.LookPath("taskset")
	if err != nil {
		t.Fatalf("no taskset to restrict the probe with: %v", err)
	}
	// The first online core, from the standard sysfs list ("0-7", "0-3,5-7", ...), and the hex
	// mask for it alone: util-linux reads a bare mask as hex, and busybox and toybox lack the
	// -c list form.
	online, err := os.ReadFile("/sys/devices/system/cpu/online")
	if err != nil {
		t.Fatalf("cannot read the online cores: %v", err)
	}
	first := -1
	for _, part := range strings.Split(strings.TrimSpace(string(online)), ",") {
		lo, _, _ := strings.Cut(part, "-")
		n, err := strconv.Atoi(lo)
		if err != nil {
			t.Fatalf("cannot parse the online cores %q: %v", online, err)
		}
		first = n
		break
	}
	if first < 0 || first >= 64 {
		t.Fatalf("no core the probe can ask in %q", online)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	// What the probe asks, started on the first core alone.
	ask := func(every string) []int {
		answers := filepath.Join(t.TempDir(), "cores")
		cmd := exec.Command(taskset, fmt.Sprintf("%x", uint64(1)<<uint(first)), exe, "-test.run=^TestPacgaByCoreMasked$")
		cmd.Env = append(os.Environ(), marker+"="+answers, marker+"_ALL="+every)
		var stderr strings.Builder
		cmd.Stderr = &stderr
		b, err := cmd.Output()
		if err != nil {
			t.Fatalf("the pinned probe failed: %v\nstdout: %s\nstderr: %s", err, b, stderr.String())
		}
		file, err := os.ReadFile(answers)
		if err != nil {
			t.Fatalf("the pinned probe left no answers: %v\nstdout: %s", err, b)
		}
		var asked []int
		for _, line := range strings.Split(string(file), "\n") {
			if line == "" {
				continue
			}
			cpu, err := strconv.Atoi(line)
			if err != nil {
				t.Fatalf("unexpected probe answer %q", line)
			}
			asked = append(asked, cpu)
		}
		if len(asked) == 0 {
			t.Fatalf("no core answered on cpu %d", first)
		}
		return asked
	}
	for _, cpu := range ask("") {
		if cpu != first {
			t.Errorf("cpu %d answered although only cpu %d is allowed", cpu, first)
		}
	}
	// With -all-cpus the one core it was started on is no limit, where this process has more.
	others := 0
	for _, c := range pacgaByCore() {
		if c.cpu != first {
			others++
		}
	}
	asked := 0
	for _, cpu := range ask("1") {
		if cpu != first {
			asked++
		}
	}
	if asked < others {
		t.Errorf("%d cores beside cpu %d answered with every core asked, %d here", asked, first, others)
	}
}
