# The vanilla shape museum, on eve

ValueScript's museum (`johnmn3/valuescript` `bench/museum`, `specs/museum/README.md`) is plain idiomatic Clojure
probes of allocation shapes. `eve/museum.cljc` is its atom probes (c05 disk→atom, c06 atom→socket, c16 unshared atom)
with `clojure.core/atom` replaced by an eve atom, input generated in memory from each probe's own LCG, and the socket or
file write replaced by the string the probe would write (or eve's IO edge, `chunk/pack` → bytes); plus
`atom_to_io_edge`, the shape the museum leaves out (held atom state read, filtered, packed for the wire). Each probe
prints the museum's line: `#museum probe P units U allocs A ns T result-hash H` (allocs: bytes, JVM only).

    bench/museum-eve/run-jvm.sh  <eve-tree> <n> [probe]
    bench/museum-eve/run-host.sh <bb|jolt|nbb|lpy|jank|glj> <eve-tree> <n> [probe]

`io_atom_bench.clj` is six IO↔atom workloads (export, aggregate, find-first, typed records, atom→atom snapshot,
ingest), run as `clojure -M` with `test` and this directory on the path (`-e "(load-file ...)"`).

## Results, 2026-12-01 (US Eastern), handoff tip `d9e7d25` → release `5fd292e8`

4-core box, load 0.8–1.7, three fresh processes a side interleaved; median (range); every probe's result hash equal on
both trees.

**IO ↔ atom (JVM, `io_atom_bench.clj`, 10:49–10:52 PM ET):** export the active users of a 5,000-user atom to IO 592 ms
→ 15.7 ms (38×; 1.09 GB → 24 MB a run); revenue by customer from 5,000 orders 72.1 → 6.3 ms (11×); find the first match
in 5,000 users 547 ms → 0.067 ms (8,200×); filter 2,000 deftype orders to IO 29.4 → 3.45 ms (8.5×); snapshot a
2,000-SKU inventory into another atom of the domain 155 → 0.018 ms (8,700×); ingest 2,000 users off IO into an atom
8.3 → 8.7 ms (no change: ranges overlap, run alone).

**The museum probes (ns per unit, 11:17–11:30 PM ET):** `atom_to_io_edge` JVM 40,500 → 26,000 (1.56×, disjoint),
jolt 102,500 → 84,500 (1.21×, disjoint); every other probe on JVM, jolt, babashka, nbb and Glojure within noise (the
three disjoint slowdowns of the full run did not reproduce alone, fresh processes: Glojure `atom_vec_conj` 292/311 →
285/274 ms, babashka 52/53/52 → 56/53/51 ms; Glojure `atom_counter` 0.96× not re-run). The museum's atom probes spend
their time in `swap!` loops (unchanged by the view work) and read back through `seq` (`vals`, `sort-by`, `for`), which
still packs the subtree: a `seq` over a read that walks in place is the next optimization with reach here.
Basilisp: the handoff tip fails the first probe (`KeyError: ["w0" 2]`, the flat-map `Mapping` bug fixed in `c97d6d9`);
the release runs all eight. jank: both trees fail the first probe (a pack meeting `nil` in the `seq` read-back:
`-rep of IFlatHandle … nil`) — jank's, open.

## The seq change, 2026-12-01/02 (US Eastern), release `5fd292e8` → `a3901cab`

`a3901cab`: a `seq` over a read walks it in place (what `first`, `map`, `filter`, `sort-by`, `for`, `doseq`, `keys`,
`vals` consume). Three fresh processes a side interleaved, 11:50–11:57 PM ET, load 1.2; ns per unit; result hashes
equal. `snapshot_to_sink` (its read-back is a `sort-by` over the read, then `for`): babashka 9.54 M → 2.48 M (3.85×,
disjoint), jolt 173,000 → 125,500 (1.38×, disjoint), JVM 77,000 → 47,500 (1.62×, ranges overlap; 85 → 77 KB a unit),
nbb 1.31 M → 1.15 M (1.14×, overlap). The six IO↔atom workloads: unchanged (they consume through `reduce`/`into`,
already in place). Every other probe within noise; the two disjoint slowdowns of the full run did not reproduce alone
(JVM `atom_vec_conj` 93/49/58 → 74/54/52 ms; babashka `events_to_sink` 277/287/271 → 266/314/289 ms).
