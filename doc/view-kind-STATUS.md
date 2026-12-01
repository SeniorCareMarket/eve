# The view kind: status of `release/eve-view-type`

What this branch is, what it deliberately leaves out, what was run where, and what is known to be open. Written for
whoever takes the branch next. Times are US Eastern, 2026-12-01; the base is `main` at `6f52953`.

## What is in

`eve-deftype` generates a third kind of a type, `Type__View` (`doc/data-structures.md` has the table). The rule it
implements, in the operator's words (2026-12-01): "Anywhere inside an atomic transaction, we treat things as
persistent. On the edges, at disk and io boundaries, we convert to flat. It's basically between atoms and io
boundaries that we need this third representation to be active." and "Between io and atoms, we'll do the same check
to see if we're in a transaction and, if not, we always use the view type."

| door        | where in the code                                                                                         |
| ----------- | --------------------------------------------------------------------------------------------------------- |
| constructor | `eve.deftype-proto.sio/eve-type` and `eve.types-js`: outside a swap `eve.flat.sister/construct-view`       |
| store       | `eve.atom/resolve-new-ptr` (a view as the root); the byte-array, js and jank codecs (a view nested)        |
| read        | `eve.view/deftype-view` over `SlabSource`; one field in place by `eve.flat.sister/field-value`             |
| IO edge     | `eve.flat.sister/view->typed-rep` and `instance->typed-rep`'s view arm (the packer's handlers)             |
| generation  | `eve.deftype-proto.sio/view-type`, `eve.deftype.macros`, `eve.deftype-proto.emission/view-forms`           |

A host takes part by defining `view-type` in its `eve.types`. With one: jvm (jolt shares it), bb, js (ClojureScript on
Node and in a browser), nbb (scittle shares it), glojure, jank, clr, basilisp. Without one — unchanged, the flat sister
everywhere: beam (clojerl), dart, letgo, squint, vs.

### The built-in collections' constructors (added 2026-12-01, after the first push)

The operator's correction, on reading that eve's own ClojureScript unit tests failed with "Eve data must be
constructed inside a swap!": "Those rules applied before we just added these two new types." The throw was the
2026-11-11 construction law's last remnant, and `main` still pinned it in `eve.construction-law-test`.

- `eve.map/hash-map`, `empty-hash-map`, `into-hash-map`; `eve.vec/eve-vec`, `empty-vec`; `eve.set/hash-set`,
  `empty-hash-set`; `eve.sorted/sorted-map`, `sorted-map-by`, `sorted-set`, `sorted-set-by`: inside a `swap!` (or
  with `d/*domain-sio*` bound, or given an sio) the persistent kind, as before. With no domain bound they answer the
  collection's view — `eve.view`'s `ViewMap` / `ViewVec` / `ViewSet`, the types a read out of an atom answers — over
  the values given (`eve.deftype-proto.data/values-view`, which `eve.view` registers). Nothing is pinned and nothing
  is packed; `assoc`, `conj`, `dissoc`, `disj`, `pop`, `with-meta` and `empty` on it answer a view again; a store
  writes it as the plain collection it reads; the IO edge packs it. Where no view layer is loaded (Basilisp) the
  constructor answers the values given, as a host collection, and so it does on Glojure, whose reads out of an atom
  answer its own vectors and sets rather than these view types (MEASURED 2026-12-01 on `main`; there `ViewVec`
  answered `nth` with a field entry and neither `contains?` nor `conj`). The sorted constructors' view reads the host's own
  sorted map or set, and is on for hosts that read `:clj` or `:cljs` (the JVM, babashka, jolt; ClojureScript, nbb):
  every other host's sorted constructors are as on `main`, so no host this box cannot run meets a new core name.
- `eve.list/eve-list` and `empty-list` with no domain bound answer the values given as a host list: a list has no
  view type.
- `eve.tensor/tensor?` wraps the generated `NDBuffer?`. It was `(instance? NDBuffer x)`, true for the persistent
  class alone, so a tensor read out of an atom was not a tensor.

## What is deliberately not in

- **ValueScript's `view-type`.** It was written and never run (eve's own vs runner does not run eve/deftype tests),
  so it is left out and `adapters/types/vs` is byte for byte `main`'s.
- **The view on a Basilisp read.** With it enabled the three-kinds test passed and a reference-field read went
  197,509 -> 8,056 ns, but one of three full runs of the view's workloads hung at the reference-field read until its
  40-minute limit (five isolated runs of that workload did not). `eve.atom/view-read-fn` keeps `:lpy` off and says so.
  The constructor's and the store's view are on there.
- **A collection view over a pinned version** (what a read answers) is as on `main`: lookups in place, a consuming
  operation packs the subtree to flat once. Only the view over the values given does not pack.
- **Typed arrays, datasets, tensors, `eve.obj` values and lists outside a transaction have no view type.** With no
  domain bound `eve-array` and `dataset` still pack flat (`main`'s 2026-11-14 behaviour: the elements as a flat
  vector with the subtype as metadata, which on ClojureScript does not answer `IFn`, loses its subtype in `=`, and
  shows the subtype as `meta`); the tensor and `eve.obj` constructors still throw `:no-domain-context`; a list is a
  host list. By the operator's rule each should be a view. None is built: an array's view over the values given
  needs a type of its own (its elements are not fields).
- **A transient of a view.** None, as for a read's view on `main`: a transient edits in place and belongs to a
  transaction. **`java.util.List` on `ViewVec`**: not implemented (`ViewMap` has `java.util.Map`, `ViewSet`
  `java.util.Set`), so the JVM's `List` face is the persistent vector's alone.

## What changes for code that uses eve

- `e/hash-map`, `e/empty-hash-map`, `e/hash-set`, `e/empty-hash-set`, `eve.vec/eve-vec` and the sorted constructors
  with no domain bound answer a view where they threw `:no-domain-context`. Nothing in `src` or `adapters` caught
  that throw. **A test of the persistent kind has to bind a domain** — a `swap!`, or `d/*domain-sio*` — because with
  none bound it now runs, and may pass, on the view. The tests this found and how each was changed:
  - `eve.construction-law-test` (it pinned the throw): rewritten to the law as it stands — outside a context the
    view, which owns no Eve memory, equals the plain value and answers a view again under `assoc` / `conj`; stored,
    the persistent kind; inside a swap, in a bound domain, or given an sio, the persistent kind.
  - ClojureScript `eve.map-test`, `eve.set-test`, `eve.list-test` (written for a process-wide slab): every body
    runs in both places, outside a transaction and inside a `swap!`, with a test of which kind each place answers.
  - ClojureScript `eve.array-test` (25 tests), `eve.obj-test` (24), `eve.batch2-validation-test` (2) and
    `eve.batch3-validation-test` (2): the bodies that write in place, use atomics, or are about the slab's own
    machinery run inside a `swap!`.
  - JVM `eve.jvm-conformance-test`, `eve.jvm-fuzz-test`, `eve.jvm-vec-test`, `eve.digest-cache-test` (the
    persistent kind's suites): each test runs with a heap domain of its own bound. `eve.identity-test` runs each
    test in both places. `eve.jvm-atom-test`'s foreign-domain row builds its foreign value in a second domain, and
    gains the row that a value made outside every transaction goes in.
  - `eve.tensor-test/mget-mset-test` wrote, in a second `swap!`, the value a first one had answered; it now writes
    inside the swap that builds the tensor.

- A deftype value constructed outside a `swap!`, or read out of an atom, is `Type__View` where it was `Type__Flat`.
  Field reads, protocol methods, `=`, `hash`, `pack`, the wire codec, `thaw`, a store and the generated `Type?`
  predicate answer as before (probed on the JVM against `main`, value for value). What does not: `(instance?
  Type__Flat x)`, `(satisfies? eve.flat.source/ISister x)` and `eve.flat.source/-sister-source` on such a value.
  `eve.flat.source/field-source` and `type-key-of` read either value-only kind.
- A deftype reached through a consuming read of a collection (a `seq` over a vector view, any read of a list) is
  still the flat sister: collections pack a subtree once to consume it, as on `main`. So one deref can hand out
  both kinds — the view where a value is read in place, the flat sister inside a packed subtree. They are equal.
- **Downstream, measured: `eve.db.ds`** (its commit `c11fdbc`, which pins another eve line) over `main` and over
  this branch, on the JVM. Its suite (`clojure -M:ds-suite -m contract.ds-suite`, eve overridden by `:local/root`) is
  identical on both: 36 namespaces, 180 tests, 997 passes, 40 failures, 92 errors, namespace for namespace. Its read
  workload (`scripts/ds_matrix.sh jvm runtime`) answers correctly on both. `pr-str` of a Datom overflows the stack on
  BOTH (its `print-method` for `Datom__Flat` does not take on this pairing), so that is not this branch's. What
  differs: a Datom built outside a swap is `Datom__View` where it was `Datom__Flat` (one read out of an index through
  a `seq` is `Datom__Flat` on both). By reading, not by a failing run: its `print-method` registrations and its
  API-surface test's class-name set name the `__Flat` classes only, and will want the `__View` twins when it moves to
  this line. Its read workload timed on a quiet box, three fresh processes a tree, interleaved (median ms, lowest-
  highest; `main` -> this branch): build 1,999 (1,661-2,002) -> 1,845 (1,771-1,900); create 85 (79-87) -> 87 (87-94);
  tx-single-100 253 (239-280) -> 245 (207-263); pull-1000 168 (145-175) -> 163 (145-168); find-1000 187 (178-223) ->
  172 (171-193); query-7 151 (136-154) -> 146 (143-161); seq 56 (55-64) -> 61 (51-63). Every row's two ranges
  overlap: no difference is shown either way.

## Known open items

1. The Basilisp read hang above: not reproduced in isolation, cause not determined.
2. `SlabSource` keeps a field once read in a volatile map. Two threads reading different fields of one view at the
   same moment can lose one of the two entries, which costs a second read of that field (and a second child view for a
   reference field); it never answers a wrong value.
3. A store of a view builds the persistent kind field by field. It is the smallest gain measured and still the
   slowest row (JVM 44-73 us for a four-field type holding another); nothing was done to it.
4. A view constructed outside a swap is not free on a managed host: on the JVM 144 bytes and 64-113 ns for a
   two-field type (the flat sister it replaces: about 16,100 ns and 30,400 bytes).
5. Against the plan this implements a part of (ValueScript's `docs/binary-native.md` §5.2 and §7.3, "B2: THE VIEW"):
   the generated view type is here, over two sources (a slab block, and the values a constructor was given). Not
   here: a view answered by the packed reader over a chunk (a value read from the IO edge is still the flat sister),
   a transducer pipeline over views whose sink is a flat builder, and B2's done bars.
6. Hosts that share changed code and were NOT run on this box (their toolchains are not installed here): clojerl,
   ClojureDart, squint, let-go, scittle, cherry, the browser builds, ValueScript. The shared changes they load:
   `eve.flat.source` (a protocol, a handful of functions and one plain `deftype`, `ValuesSource`), `eve.flat.sister`
   (`register-view!`, `construct-view`, `field-value`, one more nominal converter), `eve.atom/resolve-new-ptr` and
   `eve.view` (one kind test more, `eve.flat.source/view-kind?` — one `instanceof` on the JVM, `satisfies?`
   elsewhere), `eve.flat.freeze/plain-of` (a view arm), the byte-array codec (one more `fast-satisfies?` arm) and
   `eve.view`'s `SlabSource` (a fifth field).
7. Cost on values that are NOT deftypes. The view's handler at the IO edge is a nominal converter, so it is asked
   about every value a pack converts; it and the store's root test are one `instanceof` on the JVM. They were a raw
   `satisfies?` until this branch's last fix (a miss walks the class's supers). Before that fix, one run each on a
   loaded box had the downstream `pull-1000` at 218 ms on `main` and 622 ms here; after it, on a quiet box, 168 and
   163 (above). The tree before the fix was never timed on a quiet box, so what the fix bought is not measured.
   Re-measure any host whose `satisfies?` is slow.

## What was run

On one box (4 cores, 16 GB), 2026-12-01, each host on this branch's tree and on `main` (`6f52953`). "Nothing fails
only here" means the set of failing tests is the same on both trees; the failures both trees share are `main`'s and
this box's.

| host | what ran | this branch | `main` | fails only on this branch |
| --- | --- | --- | --- | --- |
| JVM | every namespace under `test/` (125), eight to a fresh JVM: `clojure -J-Xmx4g -M:jvm-test -n …` | 803 tests, 29,700 assertions, 29 failures, 115 errors | 798 tests, 29,665 assertions, 29 failures, 115 errors | one, since fixed: `eve.flat.own-type-delivery-test` asserted the old contract (a deref answers the flat sister) |
| JVM, again on the final tree | the 30 deftype / flat / view namespaces, the same way | 153 tests, 20,929 assertions | 147 tests, 20,889 assertions | nothing (`image-read-speed`, a timing test, failed on `main` only) |
| ClojureScript, Node | `shadow-cljs compile`, then `node target/eve-test/all.js all` and the flat builds | eve-test 504 tests, 31,583 assertions, 12 failures, 88 errors; flat-sister 30 assertions, 0 failures; view-kind 33, 0; flat-smoke 3 failures; flat-parity 3 failures | eve-test 504 tests, 31,556 assertions, 12 failures, 94 errors; flat-sister 30, 0; flat-smoke the same 3; flat-parity the same 3 | nothing |
| babashka | `bb test:bb eve.view-kind-test` · `eve.flat.sister-test` | 33 passes, 0 failures · 45, 0 | (the view test is new) · the same | nothing |
| jolt | `bb test:jolt` the same two | 33, 0 · 45, 0 | · the same | nothing |
| nbb | `bb test:nbb` the same two | 33, 0 · 29 passes, 1 failure (`sister-fingerprint-mismatch`) | · 29 passes, the same 1 failure | nothing |
| Glojure | `bb test:glj eve.view-kind-test` | 28 passes, 0 failures (its `=` does not reach an eve type: those rows are skipped there; the sister test loads on neither tree) | | nothing |
| jank | `bb test:jank eve.view-kind-test` | 29 passes, 0 failures (as Glojure) | | nothing |
| ClojureCLR | `bb test:cljr eve.view-kind-test` · `eve.flat.sister-test` · `eve.record-test` | 33 passes, 0 failures · 29 passes, 1 failure (`sister-fingerprint-mismatch`) · 77, 0 | · 29 passes, the same 1 failure · (not run) | nothing |
| Basilisp 0.5.1 | `bb test:lpy eve.view-kind-test` | 25 passes, 0 failures (its read door is off and `eve.flat.freeze` is not loaded there, so the read and thaw rows are not asked) | | nothing |
| babashka, its runner's namespaces | the first 30 of 47 names (the `bb_main` list without crypto, net and aegis, plus the sister and view tests), five to a process | 132 tests, 3,003 passes, 1 failure, 26 errors | the same, group for group | nothing |
| babashka, the next five | `eve.reference-tag-test` `eve.rrb-vector-test` `eve.sorted-coll-test` `eve.sorted-migration-test` `eve.tally-test` | 73 tests, 633 passes, 0 failures, 2 errors (`test-assoc`, `test-assoc!` of the rrb-vector test) | stopped inside the rrb-vector test, the same `test-assoc` error already printed | nothing seen; `main`'s side is incomplete |
| Glojure, its runner's namespaces | the first 10 of 29 names (the `glj_main` list, cut the same way), five to a process | 45 tests, 558 passes, 0 failures | the same | nothing (the next five load on neither tree: `eve/rrb_vector.cljc`, "reserved defrecord field: __hash") |
| downstream: `eve.db.ds` `c11fdbc`, JVM | its suite and its read workload over each eve tree | 36 namespaces, 180 tests, 997 passes, 40 failures, 92 errors; read workload correct | the same, namespace for namespace; correct | nothing |

**After the collections change** (the working tree of the second push, same box, same day; `main`'s columns are the
runs above):

| host | what ran | this branch | `main` | fails only on this branch |
| --- | --- | --- | --- | --- |
| JVM | every namespace under `test/` (125), eight to a fresh JVM — on the tree before its last two edits (a values view told by its cell; the sorted arm's host gate), which the next two rows ran | 814 tests, 31,878 assertions, 18 failures, 6 errors | 798 tests, 29,665 assertions, 29 failures, 115 errors | nothing; 74 tests that fail on `main` pass |
| JVM, the changed code again on the final tree | the 19 namespaces the change touches (the law, the views, the persistent kind's suites, sorted, record, sister) | 264 tests, 3,697 assertions, 0 failures, 0 errors | | nothing |
| ClojureScript, Node | `node target/eve-test/all.js all` | 507 tests, 35,427 assertions, 7 failures, 0 errors | 504 tests, 31,556 assertions, 12 failures, 94 errors (88 with the addon built) | nothing |

What the ClojureScript suite showed at the first push, and what it was. 54 errors "Eve data must be constructed
inside a swap!" and 28 "eve array: a flat array is a value; write it inside swap!", in the `.cljs` unit tests of the
collections (`eve.map-test`, `set-test`, `list-test`, `obj-test`, `array-test`) and two `batch` validation files.
The first note here called that the construction law at work. It was the reverse: tests written for a process-wide
slab meeting a throw that the flat and view kinds had made obsolete (the operator's correction, above). `main`'s 6
extra errors in that run were this box's setup: its checkout had no built mmap addon.

What ClojureScript still fails, the same on `main`, none of it about kinds — four tests, 7 assertions:

- `eve.array-hosts-test/ranges-through-an-atom`: a `:float64` array holding -1e300 and 1e300 reads back 0 and 0
  through an atom (every other subtype's range survives). Read, not probed: the flat chunk's ClojureScript
  `plain-integer?` (`src/eve/flat/chunk.cljc`) answers true for any finite integral JS number, so these two are
  written as integers although they are past int64.
- `eve.portable-surface-test/exact-sqrt`: `(= (math/sqrt -1.0) (math/sqrt -1.0))` is true there (NaN equal to NaN).
- `eve.numeric-tags-test/js-bigint-round-trips`: a `js/BigInt` past int64 reads back as eve's own big integer.
- `eve.numeric-test/print-and-read-clojure-tokens`: 9223372036854775807 prints as 9223372036854776000.

`README.md` lists the ClojureScript `all` suite as green at 482 tests; it is not, on `main` or here.

`eve.construction-law-test` and the view tests on the other hosts, 2026-12-01 4:40-5:05 PM ET (the tree of this
note's second push; the last store change — a nested collection view is written as the persistent kind, never
embedded flat — was rerun on the JVM, ClojureCLR and Basilisp only):

| host | `eve.construction-law-test` | `eve.view-kind-test` | `eve.flat.sister-test` |
| --- | --- | --- | --- |
| babashka | 73 passes, 0 failures | 33, 0 | 45, 0 |
| jolt | 73, 0 | 33, 0 | 45, 0 |
| nbb | 73, 0 | 33, 0 | 29, 1 (`sister-fingerprint-mismatch`, as on `main`) |
| Glojure | 72, 1 failure + 1 error: the explicit-domain `(vec x)` row, which `main`'s test fails there too | 28, 0 | does not load (as on `main`) |
| jank | 73, 0 | 29, 0 | does not load (as on `main`) |
| ClojureCLR | 73, 0 (after the store change; before it, `eve->clj` of a stored nested view errored there) | 33, 0 | 29, 1 (as on `main`) |
| Basilisp | 73, 0 | 20, 0 + 1 error (`outside-a-swap-a-read-answers-the-view`: "eve->clj: a persistent Eve value of no kind eve->clj knows", `VKWidget`) in a run that overlapped the last edits; 25, 0 on the first push's tree; rerun pending | |

Two host facts the law's test states rather than hides, both MEASURED on `main` with plain data stored: on jank and
Glojure a nested collection read inside a `swap!` is the host's own, not the persistent kind (`(persistent? (get
cur :v))` is false there on `main` too), so the stored-kind row asks for "not the view it was" on those two. And on
Glojure `(= [1 2 3] (vec (v/eve-vec [1 2 3])))` with a domain bound fails, the same assertion `main`'s version of the
test fails there.

The JVM's own whole-suite command (`clojure -M:jvm-test`) is not usable on this box: it runs out of heap at namespace
61 of 125 on both trees, so its failure count says nothing about what never ran. Each host's default task without
namespaces (`bb test:bb`, `bb test:jolt`) stops at a namespace this box cannot load, on both trees; the runs above
name their namespaces.

Not run here (no toolchain on this box): clojerl, ClojureDart, squint, let-go, scittle, cherry, the browser builds,
ValueScript.

Left for the fleet pass: each host's own runner namespaces beyond the view and sister tests were only started — the
rest of babashka's (12 names) and Glojure's (14), and all of jolt's, nbb's, jank's, ClojureCLR's and Basilisp's. The
two lanes that ran were stopped at the rows above (Glojure's fourth group of five was still running after 23
minutes on this box).

## Measured (ns an operation, base -> view; `eve.perf-view/run!`, three processes a side unless said)

Taken at the branch's earlier commits, before its last fixes (thaw, the kind tests); none of those is on a path this
table times except the store's root test, which got cheaper.

| host                              | construct outside a swap            | reference-field read             | store and read                           |
| --------------------------------- | ----------------------------------- | -------------------------------- | ---------------------------------------- |
| JVM                               | 15,994-16,106 -> 64-113 *           | 3,795-4,234 -> 9-11              | 76,293-86,181 -> 43,762-72,509           |
| babashka 1.13.230                 | 798,828-802,734 -> 8,956-9,521      | 158,691-187,500 -> 1,762-2,346   | 2,160,156-2,371,093 -> 822,265-1,597,656 |
| jolt                              | 250,000-295,898 -> 704-739          | 10,360-20,568 -> 259-277         | 513,671-622,070 -> 84,960-100,830        |
| ClojureScript (Node)              | 100,219-161,621 -> 513-664          | 11,474-14,678 -> 85-120          | 201,416-256,347 -> 85,815-144,775        |
| Glojure (two processes a side)    | 5,562,500-6,234,375 -> 39,306-40,283 | 597,656-625,000 -> 14,526-17,395 | 11,718,750-12,484,375 -> 5,671,875-5,843,750 |
| jank (two processes a side)       | 2,445,312-2,539,062 -> 4,585-5,203  | 100,097-100,463 -> 1,285-1,375   | 1.49-1.85 s -> 1.35-1.55 s               |
| Basilisp 0.5.1 (two processes)    | 10,093,750-10,218,750 -> 73,852-78,369 | unchanged (its read door is off) | 21,281,250 -> 24,375,000 (one process)   |

\* the JVM's construction row is a separate bench of a two-field type (50,000 a round, median of 9, three processes
a side): about 30,400 bytes a construction -> 144. Cached-field reads (a primitive or a serialized field) are unchanged
on every host. nbb and ClojureCLR were not timed (the CLR perf suite does not compile on `main` either:
`eve/wire.cljc:80:9`). The raw lines are kept with the ValueScript perf seat's receipts.
