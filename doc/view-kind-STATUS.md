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

## The goose pass (2026-12-01, 5:20-7:30 PM ET, branch `claude/tender-knuth-rtvu66`)

**REVERTED (`d3494c2`, 2026-12-01 evening): `a9aec23` (the in-place reduce) and `8f64f52` (the shared store).** The
operator: "I never gave any permission for these views to be leaking open read pins into an eve host's heap space. If
that happened, all of the decisions downstream of that decision need to be reversed." Both acted only where a read
holds a pin of its own until the host GC collects its last view (read-end B). B became the default in `cd9cf63`
(2026-11-19, an agent session) although the plan it implemented made it a spike behind a go/no-go
(`docs/ds-in-eve/EVE-FIX-PLAN.md` X10 step 2: "B ships only if Eve's throughput and slab growth are not bounded by the
host GC's schedule — the numbers decide, recorded here") whose numbers were never recorded; no operator ruling approves
it. The rows of the tables below for reduce over a read and for `(reset! a @a)` describe the reverted code. What else
rests on B (on `main`, and this branch's read door) is listed in open item 12. The fixes of this pass that involve no
pin stand (`432425a`, `82c7ed6`, `c97d6d9`, `efb49fc`).


The operator's direction for the view on eve's hosts: goose-like, allocation-free between an atom and an IO edge,
transducers over views without intermediate allocation (ValueScript's `docs/binary-native.md` §5.2 is the plan it
follows there). Five commits over `d9e7d25`; every number below is the JVM on this box (4 cores, 16 GB) unless named.

**What changed.**

| commit    | change |
| --------- | ------ |
| `a9aec23` | A reduce over a collection view a READ answered (`reduce`, `reduce-kv`, and so `transduce`, `into`, `run!`) walks the pinned persistent value in place under the read's pin, wrapping each element as a read answers it. Before, it packed the whole subtree to flat first. Only where the read holds its own pin (B, or inside `$`); C keeps the packed path (a child view would end at the next commit). A map of scalars hands out its stored entries. |
| `8f64f52` | A view of a pinned version stored as a root in its own domain is held by its pointer: one tally count (`eve.deftype-proto.data/shared-value`, registered by `eve.view`; `eve.view/IView` gains `-shared`). Before, a deftype view was rebuilt field by field and a collection view packed and rewritten. B only; C, another domain and a view over the values given take the old path. |
| `432425a` | A deftype view's first field read bound `record-context/*slab-values*` on every host; only babashka's and Glojure's `reader-of` read that var. It is bound on `:bb`/`:glj` only. `sister/field-value` finds the field by index (no closure, no seq). |
| `82c7ed6` | FIX (main's): `chunk/root-handle?` read a batch ROW (`FlatRow`) as its chunk's root when the batch was the root, so the store's embed wrote the WHOLE chunk where one row was stored: `(swap! b conj (first (seq (get @a :maps))))` read back as the whole vector of maps (MEASURED on `main` `6f52953` and `d9e7d25`). A row handle is never the root now. FIX (main's, babashka): a nested collection read through a view was a host `PersistentVector` of the source domain's raw eve maps, and storing one into another atom threw; reads under a view bind `*slab-values*` on `:bb`, the reducing fn runs under the caller's binding. `eve.construction-law-test`'s `stored?` gains the `:bb` arm (babashka reads a nested collection inside a `swap!` as its host's own, MEASURED on `main` with plain data: the row failed on bb at `d9e7d25`). |
| `972a551`, `8d7e574` | Test rows: the parked-block interleaving (`eve.tally/count-of` 0 before the store, 1 after), a reduce's elements stored into another atom, a packed element stored as itself; the share rows reuse a read across a commit only under B (under C that throws by design: the row errored with `EVE_READ_END=commit`). |

**Measured** (`eve.perf-view/run!`, three fresh JVMs a side, interleaved, one job on the box; median ns/op (range),
bytes/op by the thread's allocation counter; base = the commit before each change):

| workload | base | after | base bytes | after bytes |
| --- | --- | --- | --- | --- |
| reduce, a 1,000-long vector read | 1,671,875 (1.56-1.74 M) | 104,980 (95-116 k) | 2,732,831 | 287,504 |
| transduce map+filter, same | 1,552,734 (1.42-1.98 M) | 108,276 (104-122 k) | 2,741,707 | 296,717 |
| reduce stopped at the first element | 1,317,382 (1.15-1.33 M) | 2,948 (2.7-3.6 k) | 2,462,887 | 1,568 |
| reduce-kv, a 1,000-entry map read | 3,029,296 (2.92-3.23 M) | 135,864 (128-149 k) | 6,055,697 | 359,736 |
| into {} with a filter, same | 3,140,625 (3.10-3.35 M) | 181,884 (181-207 k) | 6,057,591 | 394,184 |
| reduce over 100 deftype elements | 1,256,835 (1.17-1.27 M) | 181,884 (171-212 k) | 1,610,411 | 249,744 |
| `(reset! a @a)`, a deftype root | 35,522 (33.3-36.7 k) | 13,328 (13.2-13.5 k) | 47,605 | 21,608 |
| `(reset! a @a)`, a 1,000-entry map root | 11,140,625 (11.0-12.7 M) | 18,463 (17.0-20.3 k) | 19,652,323 | 39,912 |

The deftype field-read change, by a direct split (one process, 200,000 ops after 200,000 warm): one deftype element
wrapped as its view (the factory reads its two cached fields) 2,008 -> 352 bytes, 1,073 -> 385 ns; a reduce over a
100-element deftype vector read 2,381 -> 741 bytes an element. Of what is left, 314 bytes an element is the persistent
vector's own element read (`slab/read-bytes` copies each element's bytes before `codec/decode`): the next allocation
to take out, in the codec, on every host's reads inside a swap as well.

**The closing receipt: `d9e7d25` (the handoff tip) -> `14d697a` (this pass's tip)**, the whole `perf-view` table, JVM,
6:33-6:40 PM ET, load 0.02-1.5 (one job), three fresh JVMs a side interleaved, `-Xmx4g`, budget 1,000 ms, bytes/op over
1,000 ops by the thread's allocation counter (`pv-jvm.sh`: `eve.perf-view/run!` with `:alloc-fn`). Median ns/op (range):

| workload | `d9e7d25` | `14d697a` | bytes `d9e7d25` | bytes `14d697a` |
| --- | --- | --- | --- | --- |
| deftype-construct-outside-swap | 91 (83-93) | 87 (73-99) | 144 | 144 |
| deftype-construct-nested-outside-swap | 108 (98-127) | 125 (124-136) | 152 | 152 |
| deftype-primitive / serialized / reference / field-of-reference read | 4 / 4 / 16 / 16 | 3 / 4 / 16 / 16 | 0 | 0 |
| deftype-store-and-read | 26,275 (24,993-27,450) | 23,864 (23,254-26,000) | 38,921 | 34,978 |
| view-vec-reduce | 1,581,054 (1,424,804-1,581,054) | 95,336 (85,021-106,384) | 2,732,835 | 287,501 |
| view-vec-transduce | 1,306,640 (1,291,992-1,490,234) | 108,093 (100,036-114,746) | 2,741,522 | 296,717 |
| view-vec-reduced-first | 1,354,492 (1,266,601-1,367,187) | 3,480 (2,643-3,730) | 2,462,789 | 1,568 |
| view-map-reduce-kv | 3,134,765 (2,882,812-3,390,625) | 141,113 (131,347-159,667) | 6,055,665 | 359,736 |
| view-map-into | 3,140,625 (3,027,343-3,515,625) | 184,082 (179,443-212,158) | 6,057,479 | 394,221 |
| view-store-read-deftype | 34,408 (31,951-38,391) | 12,168 (11,268-12,374) | 49,805 | 16,624 |
| view-store-read-map | 10,945,312 (10,718,750-11,187,500) | 17,669 (17,318-19,027) | 19,437,279 | 38,796 |
| view-vec-deftype-reduce | 1,230,468 (1,204,101-1,406,250) | 121,582 (119,384-135,009) | 1,610,484 | 71,344 |

The deftype construction and field-read rows' ranges overlap: no difference is shown either way. Every collection
and store row's ranges are disjoint.

**The fleet on the tip** (`8d7e574`, or as noted; reds compared against `d9e7d25` and `main` on this box):

| host | what ran | result | against the base |
| --- | --- | --- | --- |
| JVM | the six view/law namespaces + jvm-atom | 77 tests, 421 assertions, 0 failures, 0 errors | |
| JVM | the same + the flat suites (chunk, chunk-node, container, place, transfer, list, image, tally-count, contract, chunk-parity) | 93 tests, 1,200 assertions, 10 failures, 0 errors | nine (`place-exact-on-loss-and-throw`, `transfer-in-process` x2, `written-counts-*` x6) identical on `main` `6f52953` and `d9e7d25`; `image-read-speed` is a timing row |
| JVM | eve.view-kind-test, `EVE_READ_END=commit` / `gc` | 10/63/0/0 · 10/72/0/0 | |
| ClojureScript, Node | `eve-test all` | 507 tests, 35,427 assertions, 7 failures, 0 errors | the same four numeric tests as `d9e7d25` (whose run here also had a pool-termination timeout in `thread-fold-test`, not recurring) |
| ClojureScript, Node | `view-kind-test` · `flat-sister-test` builds | 10/71/0/0 · 4/30/0/0 | |
| babashka | view-kind, flat-sister, construction-law | 25 tests, 187 passes, 0 failures, 0 errors (`c97d6d9`) | `d9e7d25`: the construction-law failure (fixed above) |
| jolt | the same three | 25 tests, 189 passes, 0 failures, 0 errors | |
| nbb | the same three | 23 tests, 173 passes, 1 failure (`sister-fingerprint-mismatch`) | as on `main` |
| Basilisp 0.5.1 | view-kind, construction-law | 19 tests, 126 passes, 0 failures, 0 errors (`c97d6d9`) | before `c97d6d9`: 1 failure, 3 errors, identical on `d9e7d25` with the same test file — open item 9, fixed |
| jank | view-kind, construction-law | 19 tests, 130 passes, 0 failures, 2 errors (`c97d6d9`) | the two errors are open item 8 (MEASURED on `d9e7d25`); the reduce deftest took 103 s there |
| Glojure | view-kind, construction-law | 19 tests, 128 passes, 1 failure, 3 errors (`c97d6d9`) | the `(vec x)` row as on `main`; the two store rows: open item 8 |
| ClojureCLR | `bb test:cljr` view-kind, construction-law, flat.sister, record (Perf-C's box, it has dotnet; `timeout 300`) | `efb49fc`: 10/72/0/0, 9/73/0/0, 4/29/1/0, 9/77/0/0 | `d9e7d25`: 6/33/0/0, 9/73/0/0, 4/29/1/0, 9/77/0/0 — the one failure `sister-fingerprint-mismatch` on both (and `main`). From `b7416bf` to `c97d6d9` view-kind HUNG: open item 10, fixed |

**Downstream, `eve.db.ds`** (`c11fdbc`, its suite `clojure -M:ds-suite -m contract.ds-suite` with eve overridden by
`:local/root`), over `d9e7d25` and over `60d14aa`: 36 namespaces, 180 tests, 997 passes, 40 failures, 94 errors on
both, IDENTICAL namespace for namespace (36 result lines diffed). (The handoff's run had 92 errors on both trees; this
box answers 94 on both.)

jank needed the `en_US.UTF-8` locale on this box (`localedef -i en_US -f UTF-8 en_US.UTF-8`); without it jank aborts
at start. let-go is not run: it has no test task and no `flat-type`/`view-type` in its `eve.types` (unchanged, the
flat sister everywhere).

## Known open items

1. The Basilisp read hang above: not reproduced in isolation, cause not determined.
2. `SlabSource` keeps a field once read in a volatile map. Two threads reading different fields of one view at the
   same moment can lose one of the two entries, which costs a second read of that field (and a second child view for a
   reference field); it never answers a wrong value. (Its cost after `432425a` is small: a first read is the decode
   plus one map assoc.)
3. A store of a view CONSTRUCTED outside a swap builds the persistent kind field by field (JVM 26 us, 38 KB for a
   two-field type, unchanged). A view a READ answered is shared by its pointer since `8f64f52`.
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
8. **jank and Glojure: an element of a read, stored into another atom, throws** "An Eve value allocated in a
   different slab domain cannot be put in this one". Their reads answer a nested collection as the host's own (by
   design, status above), holding the source domain's raw eve values; the codec refuses a foreign raw value nested in
   a store. MEASURED on `d9e7d25` on jank (`persistent_vector` of `eve.map/EveHashMap`; scratch probe
   `eve.store-probe`), the same shape babashka had before `82c7ed6`. Not fixed: it needs either those hosts' reads
   to answer eve's types (Glojure's view types were measured misbehaving) or the codec to copy a foreign nested value
   instead of refusing it (a change to every host's store). The operator's decision; the two rows that show it
   (`the-elements-a-reduce-hands-out-store-into-another-atom`, `a-packed-element-of-a-read-stores-as-itself`) stay
   red there rather than skipped.
9. FIXED in `c97d6d9` — **Basilisp** (its reads answer the flat kind): a `reduce` over a read ignored `reduced`
   (answered `Reduced(value=99)`), and storing an element of a read into another atom raised `KeyError([:a 1])`.
   Identical on `d9e7d25`. Causes: `chunk/pg-reduce`, the reduce of every flat handle on bb, Basilisp, Glojure,
   let-go and jank, never checked `reduced`; Basilisp's flat map handles (`IPersistentMap`, so Python `Mapping`s)
   iterated their entries, where a `Mapping` iterates its keys (basilisp's own `PersistentMap` does), so the mixin's
   `items()` indexed the map with an entry (the plain packer's `to_ir`).
10. FIXED in `efb49fc` (VERIFIED by Perf-C on ClojureCLR) — **every flat value stored in an atom on the CLR was
    written as zeros, and reading it back hung.** ClojureCLR's `eve.encoding/typed-aset!` was a stub ("Never reached
    here") that wrote nothing; `eve.flat.freeze`'s `put-u8!`/`put-i32!` build every frozen chain's header and segment
    words through it. The stored header read tag 0, total 0, first segment 0, and the chain read cycled 0 -> 18 -> 0.
    `main`'s: the same zeros and hang on `6f52953` with a packer-made `{:a 1 :b [1 2]}` stored, no views. Found
    because this branch's rows were the first CLR test to store a flat value and read it back (the hang Perf-C bisected
    to `b7416bf`). After `efb49fc`: header tag 32, total 120, one segment ending at -1, `eve->clj` answers the value.
11. **babashka: a stored flat value answers `nil` to `get` and keywords.** It reads back as `eve.flat.freeze`'s
    `FrozenValue`, which answers `eve.core`'s protocols, not `clojure.lang.ILookup` (sci admits that on a map-mode
    type only). MEASURED on `main` and `d9e7d25` with a packer-made `{:a 1 :b [1 2]}` stored: `(:a x)` nil,
    `eve->clj` right. The two rows that read a key out of a stored flat element skip `:bb`, the measurement beside them.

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
| Basilisp | 73, 0 | 25, 0 after the store change (a run that overlapped the edits errored on `outside-a-swap-a-read-answers-the-view`; rerun on the finished tree, it passed) | |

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
12. **What rests on read-end B (views holding read pins in the host heap until its GC), not approved by the operator.**
    On `main`: `cd9cf63` (B the default; EVE_READ_END), `e9a3786` (views outside `$` released by the GC), `ce24729`
    (views on every host). On this branch's line: the view kind's READ door — a deftype read out of an atom answering
    `Type__View` over a `SlabSource` whose cell holds the read's pin (`eve.view/deftype-view`), and the collection views
    a read answers. Not resting on B: a constructor's view outside a swap (it reads the values given; no pin), the
    store's and the IO edge's handling of views, and `$` (its pins end deterministically at its exit). The plan's own
    no-go branch is whole-value delivery per deref outside `$`, which the operator ruled against on 2026-11-19 ("not
    going to work"); read-end C (no pin of its own; a read ends at its domain's next commit) is the other existing mode.
    The operator's decision.

