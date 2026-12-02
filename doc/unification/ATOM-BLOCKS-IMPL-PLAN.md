# Implementation plan: an atom is a block (FORMAT-DECISIONS §13)

Written 2026-12-02 (US Eastern) for the agent who builds it. Branch: `SeniorCareMarket/eve`
`claude/tender-knuth-rtvu66` (off `release/eve-view-type`); never push `main`. Read first, in order:
`doc/unification/FORMAT-DECISIONS.md` §11 (the tally), §12 (the slot table that grows), §13 (this design, the
operator's words, the frozen change list); `doc/memory-model.md`; `src/eve/tally.cljc`'s header.

## Why (measured, not inferred)

- Every eve domain caps at **255 atoms**. MEASURED 2026-12-01 on `main`'s atom code (JVM): the 256th `(e/atom v)`
  throws `mmap-atom: no free atom slot`; `ea/atom-domain` takes 254 named members.
- Where the cap lives (all derived from `d/MAX_ATOM_SLOTS` 256, `src/eve/deftype_proto/data.cljc:428`):
  1. the root's byte length: `ROOT_FILE_SIZE_V2` = `ATOM_TABLE_START + 256 × 8` = 8,320 (`data.cljc:434`) →
     `ROOT_BYTES` (`src/eve/atom.cljc:76`); in process `(region/make-heap-region ROOT_BYTES)` (`atom.cljc:1327`), on
     disk `(region/open-mmap-region … ".root" ROOT_BYTES …)` (`atom.cljc:1283`). The slot table is the root's last
     part: 256 slots of 8 bytes fit.
  2. `claim-atom-slot!` (`atom.cljc:2690-2717`) scans to `(min cap MAX_ATOM_SLOTS)`.
  3. `jlog/TABLE_BYTES` = 256 × 8 (`src/eve/jlog.cljc:55`): the log records and recovers slots 0–255.
- History: the operator asked 2026-10-24 (atom.broker `docs/port-gap-closure/lanes/L24-STATUS.md`, 2:16 PM ET "at least
  … tens of thousands … the more the better", 6:36 PM ET "let's make that so and ensure it's fully scalable"). That
  night atom.broker `d9c62066dc` grew the table in VS's `eve_disk.vs` (§12); `38e0eb5146` gave eve's cljc only the
  read half (the claim reads word 20 and refuses past its 8,320-byte region). It was never finished in eve.
- Also, in process: `e/atom` with an `:id` opened a heap domain PER id (`resolve-heap-domain (:id opts)`,
  `atom.cljc:2931`, since eve's first commit), so two named atoms could share nothing. §13 puts every in-process atom in
  the one default heap domain (`resolve-heap-domain nil`). The patch of exactly that line plus the operator's case as a
  test (passed on the JVM, 20 tests / 150 assertions, NOT shipped — alone it would cap every process at 255 in-process
  atoms): `doc/unification/atom-blocks-default-domain.patch`, applied with `git apply` once the blocks land.

## The design (§13, restated as code)

An atom is one class-0 (32-B) slab block of its domain:

| offset | width | field |
| --- | --- | --- |
| +0 | u8 | `0x21` (the block kind; every eve block's header tag is byte 0) |
| +4 | i32 | the root pointer: the CAS word (NIL −1 an atom holding nil) |
| +8 | u32 | FNV-1a of the atom's name (0 anonymous) |
| +12 | 20 B | reserved; written 0 at creation (rule 12: the builder initialises every field — never rely on a zeroed block) |

A value references it as `[0xEE 0xDB 0x21][block:i32LE]` (7 bytes, like 0x10–0x13). Holders: the registry for a named
atom (one count taken at creation, never dropped — "kept alive forever"), the host object for an anonymous atom (one
count, dropped by eve.gc when the host GC collects the handle), every value that references it (the tally counts it as
any block). At 0 the flush frees it and drops its root.

## The key mechanism: the root word's location

Every read and CAS of an atom's root pointer today is `(mem/-load-i32 root-r (d/atom-slot-offset slot
d/ATOM_SLOT_PTR_OFFSET))` / `(mem/-cas-i32! root-r ptr-off …)`. A block's word is reached the same way through
`(alloc/-sio-mem-region sio block 4)` → `[region byte-off]` (`src/eve/deftype_proto/alloc.cljc:218-224`, JVM impl
`:451-456`; ClojureScript `adapters/slab/module/src/eve/process_slab.cljs:983`; keyring `src/eve/keyring.cljc:343`).
So introduce ONE function, `(ptr-cell ds loc)` → `[region off]`: a slot answers `[root-r (atom-slot-offset slot
PTR)]`, a block answers `(-sio-mem-region sio block 4)`. Compute it per access (a slab region can be replaced when its
class grows — never cache the pair across calls). Then replace the 14 sites that compute the slot offset (grep
`ATOM_SLOT_PTR_OFFSET` in `atom.cljc`: 378 init, 1720/1779/1800/1803/1820/1845 reads and `answer-epoch`, 2167
`mmap-swap!`'s `ptr-off`, 2304/2313/2335 `read-pinned`, 2708 the claim, 2817 `version`, 2834 `seal`) and thread
`[region off]` where `ptr-off` is threaded today (`mmap-swap!` → `swap-attempt!` / `swap-attempt-vals!`,
`answer-epoch`). The CAS protocol itself does not change: `tally/hold-root!` before the CAS, a won CAS drops the old
root, a lost one the new — those calls take the root pointer, not the slot.

**The loc.** `MmapAtom [domain-state atom-slot-idx]` keeps its shape; `atom-slot-idx` becomes a loc: a slot index ≥ 0,
or a block. A practical encoding that leaves every map key, watch registry and printer working: a block is the
negative int `(- -1 block)` (atom blocks are class 0, so the slab-qualified offset is < 2^29 and positive; assert
`(zero? (alloc/decode-class-idx block))` at creation). Write `(block-loc? loc)` / `(loc-block loc)` and use them in
`ptr-cell` and wherever a slot index is assumed (`registered-name`, the printer, `jlog-note-claim!`, anything indexing
the root table). Grep `atom-slot-idx` (84 uses) and `slot-idx` and read each.

## The change list (frozen; one build)

1. **serialize** (`src/eve/deftype_proto/serialize.cljc`): `FAST_TAG_ATOM 0x21`; a type constructor registered for
   0x21 (`register-type-constructor!`, `:304`) that answers the atom handle for `(sio, block)`. A handle needs its
   domain-state: keep a process map from a domain's sio root (`alloc/sio-root`) to its domain-state, filled where
   `make-domain-state` builds one (`atom.cljc`), read by the constructor.
2. **codecs**: the 0x21 arm where each codec decodes pointer tags — `adapters/codec/byte-array/src/eve/codec.cljc`
   (JVM, bb, jolt, ClojureCLR, Basilisp, Glojure, let-go; the 0x20 frozen arm at `:358` is the model),
   `adapters/codec/js/src/eve/codec.cljs` (ClojureScript, nbb, scittle, cherry), `adapters/codec/jank/src/eve/codec.jank`,
   `adapters/codec/squint/src/eve/codec.cljs`. ENCODING needs no codec arm if the block atom satisfies `d/IEveRoot`
   (`-root-header-off` → the block) and `d/IEveSio`: the codec's IEveRoot arm (`codec.cljc` ~`:770`) writes
   `[0xEE 0xDB <header tag> off]` reading the tag from byte 0 (0x21) and refuses another domain's block with "An Eve
   value allocated in a different slab domain…" — exactly §13's no-leak rule. A SLOT atom must not satisfy it (throw a
   named error if one is stored: a slot atom is a domain root, not a value).
3. **eve.atom**: `ptr-cell`; `create-block-atom!` (alloc 32 B in the domain's sio, write all 32 bytes: 0x21, NIL,
   hash, zeros; `tally/hold!` the block as `:atom`; then `mmap-swap!` the initial value); `e/atom`: named → a block in
   the default heap domain, registered name → loc (the registry map is slot 0's value, unbounded), the creation's
   count is the registry's; anonymous → a block whose count the handle holds through `eve.gc/token` (release:
   `tally/drop!` the block); inside a swap (`d/*domain-sio*` bound) → the block in that swap's domain. Disk
   `persistent-atom` and `lookup-or-create-mmap-atom!`: blocks too ONLY after item 6; until then they keep slots (and
   their 255) — say so in the doc.
4. **eve.tally** (`src/eve/tally.cljc`): `root-kind` (`:114`) `0x21 :atom`; `tag-kind` (`:131`) `(== tag 0x21) :atom`;
   `refs` (`:270`) `:atom` → `(let [r (slab/read-i32 sio off 4)] (if (live? r) [[r (root-kind sio r)]] []))`;
   `readable?` (`:222`) true for `:atom`; `kind-code`/Chez tables on jolt if they enumerate kinds (grep `tk-kinds`).
5. **eve.view / eve.flat.freeze / d/eve->clj**: an atom handle is a reference, never a value to view or pack —
   `eve.view/wrap` answers it as itself (before its `slab?` arm), `d/eve->clj` answers it as itself, and the IO edge
   (`chunk/pack`, the wire) refuses it with a named error (an atom does not cross an IO edge; out of §13's scope).
6. **eve.jlog** (disk only; can follow 1–5 in a second commit): a block atom's commit is an in-place CAS into a block
   its writer did not allocate — today that takes the forced fallback with a delta-only record keyed by SLOT
   (`jlog-commit! … atom-slot-idx old new`). Add a delta keyed by block (a record kind or a flag; `doc/jlog-redo-spec.md`
   §§ on records) and recovery's replay onto the block's +4 word; then disk atoms become blocks too.
7. **ValueScript**: `eve_disk.vs` reads/writes 0x21 and swaps through blocks — Perf-C's (session
   `session_01SZEb4E1m9dp55yC6khFJds`, told 2026-12-02); `test/coop` proves eve and VS agree. Do not edit VS from eve.
8. **Docs**: `doc/atom-domains.md` (the "Each `:id` gets its own heap domain" row and the 255 note),
   `doc/architecture.md:72`, `doc/api-guide.md:54`, `doc/data-structures.md:11`, CHANGELOG [Unreleased], §13 from
   DRAFT to landed.

## Tests (the done bar; write them first, run them last)

All in a portable `.cljc` (e.g. `test/eve/atom_block_test.cljc`) so every host runs them:
- 100,000 named in-process atoms created and each read back (`(e/atom (keyword "ab" (str "a" i)) i)`).
- The operator's case: `(def a (e/atom ::a {:maps [{:x 1}]})) (def b (e/atom ::b [])) (swap! b conj (first (:maps
  @a)))` — no throw; `(identical? (ea/atom-sio a) (ea/atom-sio b))`; b holds `{:x 1}`.
- An atom stored in an atom: `(swap! parent assoc :child child)`; `(tally/count-of sio block)` rises by 1; deref of
  `(:child @parent)` is the same atom (swap! through it is seen by both); dissoc it and drop the child's handle → the
  block is freed after the flush (`alloc/allocated?` false).
- An anonymous atom freed after the host GC (JVM: `System/gc` + `eve.gc/sweep!`, as `eve.view` does).
- An atom refused in another domain's value (an `ea/atom-domain` member) with the named error.
- A domain written by `main` (slot atoms) opened and swapped by this build (disk: a fixture domain dir).
- After item 6: a disk block atom's commit survives a kill (`scripts/jlog-crash.sh` shape).
- Existing suites must not move: `eve.tally-test`, `eve.jvm-atom-test`, `eve.jvm-atom-retire-test`,
  `eve.jvm-atom-lost-attempt-test`, `eve.read-region-test`, `eve.construction-law-test`, `eve.view-kind-test`,
  `eve.flat.tally-count-test` (nine of its/place/transfer failures are `main`'s — identical on `6f52953`).

## Running the hosts on this box (measured 2026-12-01)

- JVM: `clojure -J-Xmx4g -M:jvm-test -n <ns> …` (≤ 8 namespaces a JVM; the whole suite OOMs).
- ClojureScript: `npm ci && npx node-gyp rebuild`, then `clojure -M:node-test -m shadow.cljs.devtools.cli compile
  eve-test mmap-worker` and `node target/eve-test/all.js all` (507 tests; 7 known numeric failures); a new test ns
  needs a `:node-test` build in `shadow-cljs.edn` like `:view-kind-test`.
- babashka / jolt / nbb / Basilisp / jank / Glojure: `bb test:<bb|jolt|nbb|lpy|jank|glj> <ns> …`. nbb: put
  `node_modules/.bin` on PATH. jank: the box needs the `en_US.UTF-8` locale (`localedef -i en_US -f UTF-8
  en_US.UTF-8`), ~6 min for two namespaces. Glojure builds `target/glj-eve` with Go on first run.
- ClojureCLR: not on this box (no dotnet) — Perf-C runs it.
- Compare every red against the same namespaces at the branch's parent before calling it a regression; re-derive
  (tree, tools, fresh state) before fixing (eve's `CLAUDE.md`-equivalent rules in atom.broker's root `CLAUDE.md`,
  "Phantom defects").
- Rules that bind this work: never zero reused memory (initialise every field); no arenas; reclamation is the tally's
  (no scan, no collector); one build per unit; commits carry no model identifiers.
