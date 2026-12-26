// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of cpufreq list parsing and big.LITTLE perflevel classification.
//   scripts/test-host.sh
#include <cstdio>
#include <initializer_list>
#include <thread>

#include "../../kernel/cpu_topo.h"
#include "../../kernel/home_cores.h"

namespace idroid {
void logf(const char*, ...) {}
}  // namespace idroid

namespace cpu_topo = idroid::cpu_topo;
namespace home_cores = idroid::home_cores;

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

static cpu_topo::Policy make_policy(long max_khz, const char* list) {
  cpu_topo::Policy p{};
  p.max_khz = max_khz;
  CPU_ZERO(&p.mask);
  p.count = 0;
  cpu_topo::parse_cpu_list(list, &p.mask, &p.count);
  return p;
}

static bool has_exact_cpus(const cpu_set_t& set, std::initializer_list<int> want) {
  if (CPU_COUNT(&set) != static_cast<int>(want.size())) return false;
  for (int c : want) {
    if (!CPU_ISSET(c, &set)) return false;
  }
  return true;
}

int main() {
  {
    check(!home_cores::before_clone().owns_lock(), "no placement lock without a watcher");
    home_cores::Placement state;
    home_cores::owner = &state;
    check(!home_cores::needs_watcher(false) && !state.enabled, "exec of a different image disables placement");
    check(!home_cores::needs_watcher(true) && state.enabled, "reuse the watcher on exec");
    check(home_cores::before_clone().owns_lock(), "serialize main thread creation with placement");
    home_cores::owner = nullptr;
  }
  // 1. parse_cpu_list: spaces, ranges, commas, duplicates, empty/whitespace
  {
    cpu_set_t s;
    CPU_ZERO(&s);
    int count = 0;
    cpu_topo::parse_cpu_list("  ", &s, &count);
    check(count == 0 && CPU_COUNT(&s) == 0, "parse_cpu_list empty");

    cpu_topo::parse_cpu_list("0 2-4,3, 6-7\n", &s, &count);
    check(count == 6 && has_exact_cpus(s, {0, 2, 3, 4, 6, 7}),
          "parse_cpu_list ranges spaces duplicates");
  }

  // 2. Exact 10% inclusive separation threshold (2,000,000 vs 2,200,000 kHz)
  {
    const cpu_topo::Policy p[] = {
        make_policy(2000000, "0-3"),
        make_policy(2200000, "4-7"),
    };
    const cpu_topo::Info r = cpu_topo::classify(8, p, 2);
    check(r.total == 8 && r.heterogeneous && r.p_cpus == 4 && r.e_cpus == 4,
          "exact 10% separation -> 2 levels");
    check(has_exact_cpus(r.e_mask, {0, 1, 2, 3}) && has_exact_cpus(r.p_mask, {4, 5, 6, 7}),
          "exact 10% masks");
  }

  // 3. Just below 10% separation (2,000,000 vs 2,199,999 kHz) -> single perflevel
  {
    const cpu_topo::Policy p[] = {
        make_policy(2000000, "0-3"),
        make_policy(2199999, "4-7"),
    };
    const cpu_topo::Info r = cpu_topo::classify(8, p, 2);
    check(r.total == 8 && !r.heterogeneous && r.p_cpus == 8 && r.e_cpus == 0,
          "below 10% separation -> 1 level");
    check(CPU_COUNT(&r.p_mask) == 0 && CPU_COUNT(&r.e_mask) == 0 &&
              has_exact_cpus(r.all_mask, {0, 1, 2, 3, 4, 5, 6, 7}),
          "below 10% fallback masks");
  }

  // 4. Exact 5% E-cluster tolerance (1,000,000 and 1,050,000 grouped together as E)
  {
    const cpu_topo::Policy p[] = {
        make_policy(1000000, "0-1"),
        make_policy(1050000, "2-3"),
        make_policy(2000000, "4-7"),
    };
    const cpu_topo::Info r = cpu_topo::classify(8, p, 3);
    check(r.heterogeneous && r.e_cpus == 4 && r.p_cpus == 4 &&
              has_exact_cpus(r.e_mask, {0, 1, 2, 3}) && has_exact_cpus(r.p_mask, {4, 5, 6, 7}),
          "exact 5% tolerance groups both E clusters");
  }

  // 5. Just above 5% (1,000,000 vs 1,050,001) -> 1,050,001 treated as Performance
  {
    const cpu_topo::Policy p[] = {
        make_policy(1000000, "0-1"),
        make_policy(1050001, "2-3"),
        make_policy(2000000, "4-7"),
    };
    const cpu_topo::Info r = cpu_topo::classify(8, p, 3);
    check(r.heterogeneous && r.e_cpus == 2 && r.p_cpus == 6 &&
              has_exact_cpus(r.e_mask, {0, 1}) && has_exact_cpus(r.p_mask, {2, 3, 4, 5, 6, 7}),
          "above 5% splits middle cluster to P");
  }

  // 6. Exynos 2400e 4-cluster 10-core layout (SM-S731N)
  {
    const cpu_topo::Policy p[] = {
        make_policy(1959000, "0 1 2 3"),
        make_policy(2592000, "4 5 6"),
        make_policy(2900000, "7 8"),
        make_policy(3207000, "9"),
    };
    const cpu_topo::Info r = cpu_topo::classify(10, p, 4);
    check(r.total == 10 && r.heterogeneous && r.p_cpus == 6 && r.e_cpus == 4,
          "Exynos 2400e 4-cluster -> 6 P / 4 E");
    check(has_exact_cpus(r.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(r.p_mask, {4, 5, 6, 7, 8, 9}),
          "Exynos 2400e exact E/P masks");
  }

  // 7. Fallbacks: 0 policies, 1 policy, incomplete partition, overlapping policies
  {
    const cpu_topo::Info r0 = cpu_topo::classify(8, nullptr, 0);
    check(r0.total == 8 && !r0.heterogeneous && r0.p_cpus == 8 && r0.e_cpus == 0,
          "0 policies -> homogeneous fallback");

    const cpu_topo::Policy p1[] = {make_policy(2400000, "0-7")};
    const cpu_topo::Info r1 = cpu_topo::classify(8, p1, 1);
    check(r1.total == 8 && !r1.heterogeneous && r1.p_cpus == 8 && r1.e_cpus == 0,
          "1 policy -> homogeneous fallback");

    const cpu_topo::Policy pinc[] = {
        make_policy(1800000, "0-3"),
        make_policy(2600000, "4-5"),
    };
    const cpu_topo::Info rinc = cpu_topo::classify(8, pinc, 2);
    check(rinc.total == 8 && !rinc.heterogeneous && rinc.p_cpus == 8 && rinc.e_cpus == 0 &&
              CPU_COUNT(&rinc.p_mask) == 0 && CPU_COUNT(&rinc.e_mask) == 0,
          "incomplete partition -> homogeneous fallback");

    const cpu_topo::Policy pov[] = {
        make_policy(1800000, "0-3"),
        make_policy(2600000, "3-7"),
    };
    const cpu_topo::Info rov = cpu_topo::classify(8, pov, 2);
    check(rov.total == 8 && !rov.heterogeneous && rov.p_cpus == 8 && rov.e_cpus == 0 &&
              CPU_COUNT(&rov.p_mask) == 0 && CPU_COUNT(&rov.e_mask) == 0,
          "overlapping partition -> homogeneous fallback");
  }

  // 8. Live host/device init() invariants
  {
    const cpu_topo::Info& live = cpu_topo::info();
    check(live.total >= 1 && live.p_cpus + live.e_cpus == live.total,
          "live p_cpus + e_cpus == total");
    check(CPU_COUNT(&live.all_mask) == live.total, "live all_mask count == total");
    if (live.heterogeneous) {
      check(live.p_cpus > 0 && live.e_cpus > 0 &&
                CPU_COUNT(&live.p_mask) == live.p_cpus &&
                CPU_COUNT(&live.e_mask) == live.e_cpus,
            "live heterogeneous counts match masks");
    } else {
      check(live.p_cpus == live.total && live.e_cpus == 0 &&
                CPU_COUNT(&live.p_mask) == 0 && CPU_COUNT(&live.e_mask) == 0,
            "live homogeneous fallback invariants");
    }
    printf("cputopotest: live total=%d heterogeneous=%d p=%d e=%d\n", live.total,
           live.heterogeneous ? 1 : 0, live.p_cpus, live.e_cpus);
  }

  // 9. qos_max_parallelism (BSDTHREAD_CTL_QOS_MAX_PARALLELISM)
  {
    const cpu_topo::Policy p26[] = {
        make_policy(3628800, "0-5"),
        make_policy(4608000, "6-7"),
    };
    const cpu_topo::Info het = cpu_topo::classify(8, p26, 2);
    cpu_set_t fast{}, allowed = het.all_mask;
    check(home_cores::choose(het, allowed, &fast) && has_exact_cpus(fast, {6, 7}),
          "Home first frame uses both allowed faster cores");
    CPU_CLR(6, &allowed);
    check(!home_cores::choose(het, allowed, &fast), "never pin the Home thread to a single CPU");
    check(!home_cores::choose(het, het.p_mask, &fast), "no affinity change when already confined");
    check(!home_cores::remaining(0, UINT32_MAX) && !home_cores::remaining(4, 5) &&
              !home_cores::remaining(5, 5) && home_cores::remaining(5, UINT32_MAX) == 6,
          "Home placement deadline handles cancellation, expiration and wrap");
    check(cpu_topo::qos_max_parallelism(het, 0, 0x3) == 2,
          "het 2P+6E realtime returns p_cpus");
    check(cpu_topo::qos_max_parallelism(het, 0, 0x2) == 2,
          "het 2P+6E realtime physical returns p_cpus");
    check(cpu_topo::qos_max_parallelism(het, 0, 0x6) == -2 &&
              cpu_topo::qos_max_parallelism(het, 0, 0x7) == -2,
          "het 2P+6E realtime cluster-shared returns ENOTSUP (-2)");
    check(cpu_topo::qos_max_parallelism(het, 1, 0x1) == 6 &&
              cpu_topo::qos_max_parallelism(het, 2, 0x1) == 6,
          "het 2P+6E maintenance/background return e_cpus");
    check(cpu_topo::qos_max_parallelism(het, 3, 0x1) == 8 &&
              cpu_topo::qos_max_parallelism(het, 4, 0x1) == 8 &&
              cpu_topo::qos_max_parallelism(het, 5, 0x1) == 8 &&
              cpu_topo::qos_max_parallelism(het, 6, 0x1) == 8,
          "het 2P+6E utility..user_interactive return total");
    check(cpu_topo::qos_max_parallelism(het, 2, 0x5) == -2 &&
              cpu_topo::qos_max_parallelism(het, 3, 0x5) == -2 &&
              cpu_topo::qos_max_parallelism(het, 6, 0x4) == -2,
          "het 2P+6E cluster-shared returns ENOTSUP (-2)");

    const cpu_topo::Info hom = cpu_topo::classify(8, nullptr, 0);
    cpu_set_t target{};
    check(!home_cores::choose(hom, hom.all_mask, &target), "no Home affinity on a homogeneous CPU");
    check(cpu_topo::qos_max_parallelism(hom, 0, 0x3) == 8 &&
              cpu_topo::qos_max_parallelism(hom, 1, 0x1) == 8 &&
              cpu_topo::qos_max_parallelism(hom, 6, 0x1) == 8 &&
              cpu_topo::qos_max_parallelism(hom, 6, 0x5) == -2,
          "hom 8-core returns total and cluster-shared ENOTSUP (-2)");

    check(cpu_topo::qos_max_parallelism(het, 0, 0x8) == -1 &&
              cpu_topo::qos_max_parallelism(het, 1, 0x2) == -1 &&
              cpu_topo::qos_max_parallelism(het, 0, 0x1) == -1 &&
              cpu_topo::qos_max_parallelism(het, 7, 0x1) == -1,
          "invalid flags or qos return -1");
  }

  // 10. Real 8-core layouts (3-cluster 4+3+1, 2+6, 1+3+2+2) and hotplugged-offline cores
  {
    auto make_mask = [](const char* list) {
      cpu_set_t s;
      CPU_ZERO(&s);
      int n = 0;
      cpu_topo::parse_cpu_list(list, &s, &n);
      return s;
    };

    // 3-cluster 4E + 3M + 1P (typical Snapdragon 8 Gen 1 / 8+ Gen 1)
    const cpu_topo::Policy p431[] = {
        make_policy(1804800, "0-3"),
        make_policy(2496000, "4-6"),
        make_policy(3000000, "7"),
    };
    const cpu_topo::Info r431 = cpu_topo::classify(8, p431, 3);
    check(r431.total == 8 && r431.heterogeneous && r431.p_cpus == 4 && r431.e_cpus == 4 &&
              has_exact_cpus(r431.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(r431.p_mask, {4, 5, 6, 7}),
          "3-cluster 4+3+1 -> 4 P / 4 E");

    // 3-cluster with hotplugged-offline prime core (policy7 vanished, online 0-6)
    const cpu_set_t online_0_6 = make_mask("0-6");
    const cpu_topo::Info r431_off = cpu_topo::classify(8, p431, 2, &online_0_6);
    check(r431_off.total == 8 && r431_off.heterogeneous && r431_off.p_cpus == 4 &&
              r431_off.e_cpus == 4 && has_exact_cpus(r431_off.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(r431_off.p_mask, {4, 5, 6, 7}) &&
              has_exact_cpus(r431_off.all_mask, {0, 1, 2, 3, 4, 5, 6, 7}),
          "3-cluster with offline prime CPU 7 preserves 4 P / 4 E and full masks");

    // 2P + 6E layout (Snapdragon 8 Elite / Oryon) with one P-core offline
    const cpu_topo::Policy p26_off[] = {
        make_policy(3532800, "0-5"),
        make_policy(4320000, "6"),
    };
    const cpu_topo::Info r26_off = cpu_topo::classify(8, p26_off, 2, &online_0_6);
    check(r26_off.total == 8 && r26_off.heterogeneous && r26_off.p_cpus == 2 &&
              r26_off.e_cpus == 6 && has_exact_cpus(r26_off.e_mask, {0, 1, 2, 3, 4, 5}) &&
              has_exact_cpus(r26_off.p_mask, {6, 7}),
          "2+6 with offline CPU 7 preserves 2 P / 6 E");

    // 1+3+2+2 layout (Snapdragon 8 Gen 3 / SM8650: 2 E + 2 M + 3 B + 1 Prime)
    const cpu_topo::Policy p1322[] = {
        make_policy(2265600, "0-1"),
        make_policy(2956800, "2-3"),
        make_policy(3148800, "4-6"),
        make_policy(3302400, "7"),
    };
    const cpu_topo::Info r1322 = cpu_topo::classify(8, p1322, 4);
    check(r1322.total == 8 && r1322.heterogeneous && r1322.p_cpus == 6 && r1322.e_cpus == 2 &&
              has_exact_cpus(r1322.e_mask, {0, 1}) &&
              has_exact_cpus(r1322.p_mask, {2, 3, 4, 5, 6, 7}),
          "1+3+2+2 -> 6 P / 2 E");

    // 1+3+2+2 with offline prime CPU 7
    const cpu_topo::Info r1322_off = cpu_topo::classify(8, p1322, 3, &online_0_6);
    check(r1322_off.total == 8 && r1322_off.heterogeneous && r1322_off.p_cpus == 6 &&
              r1322_off.e_cpus == 2 && has_exact_cpus(r1322_off.e_mask, {0, 1}) &&
              has_exact_cpus(r1322_off.p_mask, {2, 3, 4, 5, 6, 7}),
          "1+3+2+2 with offline CPU 7 preserves 6 P / 2 E");

    // Missing an ONLINE CPU still falls back to homogeneous even when online mask is passed
    const cpu_set_t online_all = make_mask("0-7");
    const cpu_topo::Info r_miss_online = cpu_topo::classify(8, p431, 2, &online_all);
    check(!r_miss_online.heterogeneous && r_miss_online.p_cpus == 8 && r_miss_online.e_cpus == 0 &&
              CPU_COUNT(&r_miss_online.p_mask) == 0 && CPU_COUNT(&r_miss_online.e_mask) == 0,
          "missing online CPU -> homogeneous fallback");

    // Offline E-core via affected_cpus fallback stays out of e_mask
    const cpu_set_t online_no_3 = make_mask("0-2,4-7");
    const cpu_topo::Policy p_aff[] = {
        make_policy(1800000, "0-2"),
        make_policy(2600000, "4-7"),
    };
    const cpu_topo::Info r_aff = cpu_topo::classify(8, p_aff, 2, &online_no_3);
    check(r_aff.total == 8 && r_aff.heterogeneous && r_aff.e_cpus == 3 && r_aff.p_cpus == 5 &&
              has_exact_cpus(r_aff.e_mask, {0, 1, 2}) &&
              has_exact_cpus(r_aff.p_mask, {3, 4, 5, 6, 7}),
          "offline E-core uncovered by affected_cpus stays out of e_mask");
  }

  // 11. Out-of-range policies (>= ncpu) are ignored and freq sources are never mixed
  {
    // Policy with CPUs all >= ncpu must not skew min_khz/max_khz.
    const cpu_topo::Policy p_oor_lo[] = {
        make_policy(1800000, "0-3"),
        make_policy(2800000, "4-7"),
        make_policy(500000, "8-9"),
    };
    const cpu_topo::Info r_oor_lo = cpu_topo::classify(8, p_oor_lo, 3);
    check(r_oor_lo.heterogeneous && r_oor_lo.e_cpus == 4 && r_oor_lo.p_cpus == 4 &&
              has_exact_cpus(r_oor_lo.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(r_oor_lo.p_mask, {4, 5, 6, 7}),
          "out-of-range low-freq policy (>= ncpu) ignored in min_khz/max_khz");

    const cpu_topo::Policy p_oor_hom[] = {
        make_policy(2000000, "0-3"),
        make_policy(3500000, "4-7"),
    };
    const cpu_topo::Info r_oor_hom = cpu_topo::classify(4, p_oor_hom, 2);
    check(!r_oor_hom.heterogeneous && r_oor_hom.p_cpus == 4 && r_oor_hom.e_cpus == 0,
          "out-of-range high-freq policy (>= ncpu) does not trigger false heterogeneous split");

    auto make_raw = [](long ci_khz, long sc_khz, const char* list) {
      cpu_topo::RawPolicy rp{};
      rp.cpuinfo_khz = ci_khz;
      rp.scaling_khz = sc_khz;
      CPU_ZERO(&rp.mask);
      rp.count = 0;
      cpu_topo::parse_cpu_list(list, &rp.mask, &rp.count);
      return rp;
    };

    // Uniform cpuinfo_max_freq preferred over throttled scaling_max_freq.
    const cpu_topo::RawPolicy raw_ci[] = {
        make_raw(1800000, 1200000, "0-3"),
        make_raw(2800000, 1300000, "4-7"),
    };
    cpu_topo::Policy resolved[16]{};
    int n = cpu_topo::resolve_policy_freqs(8, raw_ci, 2, resolved, 16);
    check(n == 2 && resolved[0].max_khz == 1800000 && resolved[1].max_khz == 2800000,
          "resolve_policy_freqs uses cpuinfo_max_freq uniformly when available");

    // Partial cpuinfo_max_freq falls back uniformly to scaling_max_freq (no mixing).
    const cpu_topo::RawPolicy raw_partial[] = {
        make_raw(1800000, 1500000, "0-3"),
        make_raw(0, 2400000, "4-7"),
    };
    n = cpu_topo::resolve_policy_freqs(8, raw_partial, 2, resolved, 16);
    check(n == 2 && resolved[0].max_khz == 1500000 && resolved[1].max_khz == 2400000,
          "resolve_policy_freqs falls back uniformly to scaling_max_freq without mixing");

    // All cpuinfo_max_freq missing -> uniform scaling_max_freq.
    const cpu_topo::RawPolicy raw_sc[] = {
        make_raw(0, 1800000, "0-3"),
        make_raw(0, 2800000, "4-7"),
    };
    n = cpu_topo::resolve_policy_freqs(8, raw_sc, 2, resolved, 16);
    check(n == 2 && resolved[0].max_khz == 1800000 && resolved[1].max_khz == 2800000,
          "resolve_policy_freqs uses scaling_max_freq when cpuinfo_max_freq unavailable");

    // Disjoint sources (one only cpuinfo, one only scaling) must never be mixed.
    const cpu_topo::RawPolicy raw_disjoint[] = {
        make_raw(1800000, 0, "0-3"),
        make_raw(0, 2800000, "4-7"),
    };
    n = cpu_topo::resolve_policy_freqs(8, raw_disjoint, 2, resolved, 16);
    const cpu_topo::Info r_disjoint = cpu_topo::classify(8, resolved, n);
    check(n == 1 && !r_disjoint.heterogeneous,
          "resolve_policy_freqs never mixes disjoint cpuinfo/scaling sources");

    // Out-of-range scaling-only policy (CPUs 8-9 on an 8-CPU host) must be excluded
    // before voting so throttled scaling_max_freq does not override cpuinfo_max_freq.
    const cpu_topo::RawPolicy raw_oor_sc[] = {
        make_raw(1800000, 1200000, "0-3"),
        make_raw(2800000, 1200000, "4-7"),
        make_raw(0, 3200000, "8-9"),
    };
    n = cpu_topo::resolve_policy_freqs(8, raw_oor_sc, 3, resolved, 16);
    const cpu_topo::Info r_oor_sc = cpu_topo::classify(8, resolved, n);
    check(n == 2 && resolved[0].max_khz == 1800000 && resolved[1].max_khz == 2800000 &&
              r_oor_sc.heterogeneous && r_oor_sc.e_cpus == 4 && r_oor_sc.p_cpus == 4 &&
              has_exact_cpus(r_oor_sc.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(r_oor_sc.p_mask, {4, 5, 6, 7}),
          "out-of-range scaling-only policy does not tip freq source away from cpuinfo");

    // Partially out-of-range policy has bits >= ncpu stripped.
    const cpu_topo::RawPolicy raw_span[] = {
        make_raw(1800000, 1200000, "0-3"),
        make_raw(2800000, 1200000, "4-9"),
    };
    n = cpu_topo::resolve_policy_freqs(8, raw_span, 2, resolved, 16);
    const cpu_topo::Info r_span = cpu_topo::classify(8, resolved, n);
    check(n == 2 && resolved[1].count == 4 && has_exact_cpus(resolved[1].mask, {4, 5, 6, 7}) &&
              r_span.heterogeneous && r_span.e_cpus == 4 && r_span.p_cpus == 4,
          "partially out-of-range policy strips CPU bits >= ncpu");
  }

  // 12. Commpage cluster count and CPU-to-cluster map consistency
  {
    const cpu_topo::Policy p_het[] = {
        make_policy(1800000, "0-3"),
        make_policy(2800000, "4-7"),
    };
    const cpu_topo::Info het = cpu_topo::classify(8, p_het, 2);
    uint8_t map[256];
    memset(map, 0xFF, sizeof map);
    cpu_topo::fill_cpu_to_cluster(het, map, sizeof map);
    bool het_ok = cpu_topo::cluster_count(het) == 2;
    for (int c = 0; c < 256; ++c) {
      const uint8_t want = (c >= 4 && c < 8) ? 1 : 0;
      if (map[c] != want) het_ok = false;
    }
    check(het_ok, "heterogeneous 4E+4P cluster map assigns E=0, P=1, tail=0");

    // Non-default ordering (P-cores first) still separates clusters cleanly.
    const cpu_topo::Policy p_rev[] = {
        make_policy(3200000, "0-1"),
        make_policy(1800000, "2-7"),
    };
    const cpu_topo::Info rev = cpu_topo::classify(8, p_rev, 2);
    memset(map, 0xFF, sizeof map);
    cpu_topo::fill_cpu_to_cluster(rev, map, sizeof map);
    bool rev_ok = cpu_topo::cluster_count(rev) == 2;
    for (int c = 0; c < 256; ++c) {
      const uint8_t want = (c < 2) ? 1 : 0;
      if (map[c] != want) rev_ok = false;
    }
    check(rev_ok, "heterogeneous P-first cluster map assigns P=1, E=0, tail=0");

    // Homogeneous host reports 1 cluster and zeros the entire table.
    const cpu_topo::Info hom = cpu_topo::classify(8, nullptr, 0);
    memset(map, 0xFF, sizeof map);
    cpu_topo::fill_cpu_to_cluster(hom, map, sizeof map);
    bool hom_ok = cpu_topo::cluster_count(hom) == 1;
    for (int c = 0; c < 256; ++c) {
      if (map[c] != 0) hom_ok = false;
    }
    check(hom_ok, "homogeneous cluster map reports 1 cluster and all zeros");

    // Truncated table length clamps safely without writing past len.
    uint8_t small_buf[6];
    memset(small_buf, 0xAA, sizeof small_buf);
    cpu_topo::fill_cpu_to_cluster(het, small_buf, 5);
    check(small_buf[0] == 0 && small_buf[3] == 0 && small_buf[4] == 1 && small_buf[5] == 0xAA,
          "fill_cpu_to_cluster respects buffer length");

    // What the guest reads as TPIDR_EL0: the CPU's number, its cluster from bit 12.
    check(cpu_topo::cpu_register(het, 0) == 0 && cpu_topo::cpu_register(het, 3) == 3 &&
              cpu_topo::cpu_register(het, 4) == 0x1004 && cpu_topo::cpu_register(het, 7) == 0x1007 &&
              cpu_topo::cpu_register(rev, 1) == 0x1001 && cpu_topo::cpu_register(hom, 7) == 7,
          "cpu_register packs the CPU and its cluster");
    // Threads started one after the other alternate between the clusters, whichever is the
    // larger, and in each go through all its CPUs.
    auto alternates = [](const cpu_topo::Info& t) {
      uint32_t cpus = 0;
      for (uint32_t n = 0; n < 16; ++n) {
        const uint32_t cpu = cpu_topo::thread_cpu(t, n);
        if (cpu >= 8 || !CPU_ISSET(cpu, n % 2 == 0 ? &t.p_mask : &t.e_mask)) return false;
        cpus |= 1u << cpu;
      }
      return cpus == 0xFF;
    };
    check(alternates(het) && alternates(rev), "consecutive threads alternate between the clusters");
    uint32_t cpus = 0;
    for (uint32_t n = 13; n < 21; ++n) cpus |= 1u << cpu_topo::thread_cpu(hom, n);
    check(cpus == 0xFF && cpu_topo::thread_cpu(het, UINT32_MAX) < 8, "one cluster: every CPU in turn");
  }

  // 11. 3-cluster host topology (xring_o3_asic, SM8735, Exynos 2400e, 2-cluster fallback,
  //     near-tier collapse, vanished offline CPU, and 2 guest-visible perflevels).
  {
    const cpu_topo::Policy xring[] = {
        make_policy(3148800, "0-3"),
        make_policy(3686400, "4-7"),
        make_policy(4358400, "8-9"),
    };
    const cpu_topo::Info t3 = cpu_topo::classify(10, xring, 3);
    check(t3.heterogeneous && t3.three_cluster && t3.e_cpus == 4 && t3.mid_p_cpus == 4 &&
              t3.prime_cpus == 2 && t3.p_cpus == 6,
          "xring_o3_asic classifies 4E + 4 Mid-P + 2 Prime (6 total P)");
    check(has_exact_cpus(t3.e_mask, {0, 1, 2, 3}) &&
              has_exact_cpus(t3.mid_p_mask, {4, 5, 6, 7}) &&
              has_exact_cpus(t3.prime_mask, {8, 9}) &&
              has_exact_cpus(t3.p_mask, {4, 5, 6, 7, 8, 9}),
          "xring_o3_asic masks match 0-3, 4-7, 8-9, and p_mask 4-9");
    uint8_t map[256];
    memset(map, 0xFF, sizeof map);
    cpu_topo::fill_cpu_to_cluster(t3, map, sizeof map);
    bool two_guest = cpu_topo::cluster_count(t3) == 2;
    for (int c = 0; c < 10; ++c) {
      if (map[c] != (c >= 4 ? 1 : 0)) two_guest = false;
    }
    check(two_guest && cpu_topo::qos_max_parallelism(t3, 2, 0x1) == 4 &&
              cpu_topo::qos_max_parallelism(t3, 0, 0x3) == 6 &&
              cpu_topo::qos_max_parallelism(t3, 4, 0x1) == 10,
          "xring_o3_asic keeps 2 guest-visible perflevels (E=4, P=6, total=10)");

    cpu_set_t mask{};
    check(cpu_topo::resolve_tier_mask(t3, cpu_topo::Tier::kE, t3.all_mask, &mask) &&
              has_exact_cpus(mask, {0, 1, 2, 3}),
          "Tier::kE resolves to 0-3");
    check(cpu_topo::resolve_tier_mask(t3, cpu_topo::Tier::kEMidP, t3.all_mask, &mask) &&
              has_exact_cpus(mask, {0, 1, 2, 3, 4, 5, 6, 7}),
          "Tier::kEMidP resolves to 0-7 (zero Prime)");
    check(cpu_topo::resolve_tier_mask(t3, cpu_topo::Tier::kMidP, t3.all_mask, &mask) &&
              has_exact_cpus(mask, {4, 5, 6, 7}),
          "Tier::kMidP resolves to 4-7 (zero Prime)");
    check(cpu_topo::resolve_tier_mask(t3, cpu_topo::Tier::kP, t3.all_mask, &mask) &&
              has_exact_cpus(mask, {4, 5, 6, 7, 8, 9}),
          "Tier::kP resolves to 4-9");
    cpu_set_t single{};
    CPU_SET(4, &single);
    check(!cpu_topo::resolve_tier_mask(t3, cpu_topo::Tier::kMidP, single, &mask),
          "resolve_tier_mask refuses single-CPU pin");

    // 4-policy SM8735 and Exynos 2400e.
    const cpu_topo::Policy sm[] = {
        make_policy(2020000, "0-1"),
        make_policy(2800000, "2-3"),
        make_policy(3000000, "4-6"),
        make_policy(3210000, "7"),
    };
    const cpu_topo::Info tsm = cpu_topo::classify(8, sm, 4);
    check(tsm.three_cluster && has_exact_cpus(tsm.e_mask, {0, 1}) &&
              has_exact_cpus(tsm.mid_p_mask, {2, 3, 4, 5, 6}) &&
              has_exact_cpus(tsm.prime_mask, {7}),
          "SM8735 splits into 2E + 5 Mid-P + 1 Prime");

    // 2-cluster fallback: three_cluster=false, mid_p_mask=p_mask, prime_mask empty.
    const cpu_topo::Policy two[] = {
        make_policy(1800000, "0-3"),
        make_policy(3200000, "4-7"),
    };
    const cpu_topo::Info t2 = cpu_topo::classify(8, two, 2);
    check(t2.heterogeneous && !t2.three_cluster && t2.mid_p_cpus == 4 && t2.prime_cpus == 0 &&
              has_exact_cpus(t2.mid_p_mask, {4, 5, 6, 7}) && CPU_COUNT(&t2.prime_mask) == 0,
          "2-cluster SoC keeps three_cluster=false with empty prime_mask");

    // Near-tier collapse (within 5% of max_khz) collapses cleanly to 2 tiers.
    const cpu_topo::Policy near[] = {
        make_policy(1800000, "0-3"),
        make_policy(2600000, "4-6"),
        make_policy(2700000, "7"),
    };
    const cpu_topo::Info tn = cpu_topo::classify(8, near, 3);
    check(tn.heterogeneous && !tn.three_cluster && tn.prime_cpus == 0 &&
              has_exact_cpus(tn.p_mask, {4, 5, 6, 7}),
          "Mid-P within 5% of max_khz collapses cleanly to 2 tiers");

    // Vanished offline core goes into prime_mask (never e_mask or verified mid_p_mask).
    const cpu_topo::Policy xring_off[] = {
        make_policy(3148800, "0-3"),
        make_policy(3686400, "4-7"),
        make_policy(4358400, "8"),
    };
    cpu_set_t online{};
    for (int c = 0; c <= 8; ++c) CPU_SET(c, &online);
    const cpu_topo::Info toff = cpu_topo::classify(10, xring_off, 3, &online);
    check(toff.three_cluster && has_exact_cpus(toff.mid_p_mask, {4, 5, 6, 7}) &&
              has_exact_cpus(toff.prime_mask, {8, 9}) && has_exact_cpus(toff.e_mask, {0, 1, 2, 3}),
          "vanished offline CPU 9 stays out of e_mask and verified mid_p_mask");

    // Safe Home touch burst with separate allowed, resting, and burst masks.
    cpu_set_t burst{}, rest_07{}, rest_47{}, rest_49{}, rest_89{}, allowed_08{};
    CPU_ZERO(&rest_07); for (int c = 0; c <= 7; ++c) CPU_SET(c, &rest_07);
    CPU_ZERO(&rest_47); for (int c = 4; c <= 7; ++c) CPU_SET(c, &rest_47);
    CPU_ZERO(&rest_49); for (int c = 4; c <= 9; ++c) CPU_SET(c, &rest_49);
    CPU_ZERO(&rest_89); for (int c = 8; c <= 9; ++c) CPU_SET(c, &rest_89);
    CPU_ZERO(&allowed_08); for (int c = 0; c <= 8; ++c) CPU_SET(c, &allowed_08);

    check(home_cores::choose_burst(t3, t3.all_mask, rest_07, &burst) &&
              has_exact_cpus(burst, {8, 9}),
          "Home burst from resting 0-7 targets Prime 8-9");
    check(home_cores::choose_burst(t3, t3.all_mask, rest_47, &burst) &&
              has_exact_cpus(burst, {8, 9}),
          "Home burst from resting 4-7 targets Prime 8-9");
    check(home_cores::choose_burst(t3, t3.all_mask, rest_49, &burst) &&
              has_exact_cpus(burst, {8, 9}),
          "Home burst from resting 4-9 targets Prime 8-9");
    check(!home_cores::choose_burst(t3, t3.all_mask, rest_89, &burst),
          "Home burst does not widen when already resting on Prime 8-9");
    check(home_cores::choose_burst(t3, allowed_08, rest_07, &burst) &&
              has_exact_cpus(burst, {4, 5, 6, 7, 8}),
          "Home burst falls back from single Prime core 8 to allowed P 4-8");
    check(home_cores::choose_burst(t3, allowed_08, rest_47, &burst) &&
              has_exact_cpus(burst, {4, 5, 6, 7, 8}),
          "Home burst from 4-7 with 0-8 allowed uses 4-8");

    // Helper reset mask slot works independently of setpriority.
    home_cores::clear_helper_reset_mask();
    check(!home_cores::has_helper_reset(), "helper reset disabled when cleared");
    home_cores::set_helper_reset_mask(rest_07);
    check(home_cores::has_helper_reset(), "helper reset enabled once set");
    home_cores::clear_helper_reset_mask();

    // MaskSlot store/clear/load correctness and concurrent stress (no torn masks across words).
    home_cores::MaskSlot slot;
    cpu_set_t mask_a{}, mask_b{}, out_mask{};
    CPU_ZERO(&mask_a);
    CPU_ZERO(&mask_b);
    for (int c : {0, 1, 2, 3, 64, 65, 126, 127}) {
      if (c < CPU_SETSIZE) CPU_SET(c, &mask_a);
    }
    for (int c : {4, 5, 6, 7, 68, 69, 120, 121}) {
      if (c < CPU_SETSIZE) CPU_SET(c, &mask_b);
    }
    check(!slot.load(&out_mask), "MaskSlot initially empty");
    slot.store(mask_a);
    check(slot.load(&out_mask) && CPU_EQUAL(&out_mask, &mask_a), "MaskSlot round-trips multi-word mask A");
    slot.store(mask_b);
    check(slot.load(&out_mask) && CPU_EQUAL(&out_mask, &mask_b), "MaskSlot overwrites with multi-word mask B");
    slot.clear();
    check(!slot.load(&out_mask), "MaskSlot clear resets valid flag");

    std::atomic<bool> stop{false};
    std::atomic<int> bad_reads{0};
    auto writer = [&](const cpu_set_t& m, int iters) {
      for (int i = 0; i < iters; ++i) {
        slot.store(m);
        if ((i & 3) == 0) slot.clear();
      }
    };
    auto reader = [&] {
      cpu_set_t cur{};
      while (!stop.load(std::memory_order_acquire)) {
        if (slot.load(&cur) && !CPU_EQUAL(&cur, &mask_a) && !CPU_EQUAL(&cur, &mask_b))
          bad_reads.fetch_add(1, std::memory_order_relaxed);
      }
    };
    std::thread r1(reader), r2(reader);
    std::thread w1(writer, mask_a, 20000);
    std::thread w2(writer, mask_b, 20000);
    w1.join();
    w2.join();
    stop.store(true, std::memory_order_release);
    r1.join();
    r2.join();
    check(bad_reads.load() == 0 && (slot.seq.load() & 1u) == 0,
          "MaskSlot concurrent multi-writer/reader stress yields zero torn masks and even final seq");
  }

  printf("cputopotest: %s\n", failures == 0 ? "PASS" : "FAIL");
  return failures == 0 ? 0 : 1;
}
