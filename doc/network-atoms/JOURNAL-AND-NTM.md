# The broker is the journal; NTM is eve.stm over network atoms (validation plan)

*Written 2026-12-05 (ET). A plan of checks, not a report: every row's status is NOT VERIFIED until its check has run
here and its result line is quoted beside it.*

## 0. The operator's words (2026-12-05, verbatim)

> "if you're going to use the tigris blob store like a disk blob store … If you didn't impl all that, it wouldn't be the
> same, right? Anything other than that is fake."
>
> "the atom broker is essentially acting as the 'journal' in this case. You'll need to validate that all our parallel
> semantics that our journal work over atoms covers is also covered in the network scenario, using the atom broker.
> You'll also need to validate that our STM semantics that work over multiple disk atoms at once also work in the
> network case across multiple network broker atoms running on CF. And that scenario will need to demonstrate the sense
> in which different peers are achieving STM (actually we're coining NTM here) over the group of network atoms in a
> leaderless way, just like clojure threads. And just like STM over disk atoms. And for that to all work, the exact same
> disk semantics must be replicated over the network semantics."

## 1. The correspondence

The store is the slab; the broker is the journal and the root table. The broker arbitrates the root pointer (`cas-root`)
and distributes each new root and its skeleton to the peers over the watch socket (WIRE §6); it never serves a block.
Every peer fetches the blocks it reads from the store itself, by SHA (operator, 2026-12-05: "The atom broker is mostly
just for arbitrating the root pointer and distributing root pointer and skeleton updates via websocket"). A block's
hash is XXH3-128 everywhere (eve, VSv1 and VSv2); a 32-bit hash is only a truncated view of it, kept for cohost (eve's
disk tries navigated by Murmur3 until 2026-12-08 — §5 D11). Sources: `doc/jlog-redo-spec.md` (§ numbers
below), `doc/atom-domains.md`, `doc/network-atoms/WIRE.md`.

| disk (eve domain + jlog v2) | network (store + atom broker) |
|---|---|
| a block at a slab offset | a blob under its SHA (one block, one blob; WIRE §7) |
| W1: the new value's blocks, written before the root CAS | the changed-path blocks, PUT (HEAD-deduplicated) before `cas-root` |
| §3.3 reserve the slot after reading the old root: log order extends happens-before | `cas-root` compares `old_key`: the broker's epoch order extends happens-before |
| §3.4 the root CAS + epoch bump | `cas-root` → `root_key := new_key`, `epoch + 1` |
| §3.4 a lost CAS writes ABORT and frees what the attempt allocated | a 409: the loser's uploaded blobs that no root reaches are queued for collection (WIRE §2 `retired_keys`) |
| §3.5 an acknowledged commit is durable | `cas-root` answers 200 only after the row is durable (a Durable Object's storage write) |
| §3.6 the old root is dropped only after the commit is durable | `retired_keys` queued at the new epoch, after the row is stored |
| reader pins + `minSafeEpoch`: nothing is freed below a pinned epoch | reader leases: nothing is deleted below the lowest leased epoch (WIRE §2) |
| §4 a dead writer's slot is voided after its heartbeat goes stale (30 s) | a dead writer's blobs without a root are garbage; a dead reader's lease expires (60 s) |
| §5 the ANCHOR: the whole atom table | the broker's rows (one per atom) |
| §6 recovery: the prefix folded over the anchor | a broker restart (DO eviction) reads its rows; no acknowledged CAS is lost |
| the domain's registry (slot 0) | the domain's atom rows (`/v1/domains/:did`) |
| `eve.net.gateway`: a network write is one eve swap on the disk atom | the same: disk writers and network writers are atomic against each other |

## 2. Journal parity checks (each a test that passes on disk today and is run on the network)

Each row names the disk test, and the network run: the stand-in broker (`test/eve/net/stand_in.cljc`), then the
Durable Object broker under workerd (`valuescript test/hosts/workerd/`), then the deployed broker.

| # | semantic | disk test | network check |
|---|---|---|---|
| J1 | concurrent writers on one atom lose no update | the contention shootout (`scripts/perf-doc-inputs.sh`, `doc/performance.md`): every host pair, then all together | N peers × M `(swap! a update :n inc)` across hosts → final `:n` = N·M; every 409 retried |
| J2 | happens-before | §3.3 | a peer that read B's root commits at a later epoch than B (epochs logged per commit) |
| J3 | a lost CAS leaks nothing reachable and keeps nothing unreachable | `reclaim_test.cljc`, `swap_intermediate_reclaim_test.clj` | after J1, the store's blobs = the blocks the current root reaches + blobs queued in `retired_keys` not yet collected (an exact count) |
| J4 | no reachable block is freed | `vec_retire_test.cljc`, `jvm_atom_retire_test.clj` | a reader leasing an old epoch walks its whole value while writers churn; every GET answers |
| J5 | kill -9 of a writer at each step | `scripts/jlog-crash.sh`, `jlog_crash.cljc` | kill a peer (a) mid-upload, (b) after upload before `cas-root`, (c) after `cas-root` before its answer → every acknowledged commit is in the root; no root names a missing blob |
| J6 | a restart loses no acknowledged commit | `jlog_domain_test.clj`, `durability_crash_*` | restart the broker (workerd process kill; DO eviction) mid-run → J1's count holds |
| J7 | torn or hostile writes are refused | `jlog_fuzz_test.clj` | a blob whose bytes do not hash to its key is refused by every reader (WIRE §7); a `cas-root` whose `new_key` names an absent blob is caught by the first reader |
| J8 | disk and network writers on one atom | `eve.net.gateway` (network-atoms README) | J1 with half the peers on the disk domain and half through the gateway |
| J9 | a read never sees part of a commit | a single atom's deref cannot tear (`doc/stm.md`) | a reader's value is exactly one epoch's root (its blocks are all from that root's tree) |
| J10 | the graft is the region | — | every swap's `branch`/`retired` lists equal the blocks the pruned diff enters (U2-REGION-OPENING §2a) |

## 3. NTM: eve.stm over network atoms, leaderless

`eve.stm` is written against deref / CAS / own-domain atoms only (`doc/stm.md` §"Contention domains are tiered"); its
disk seating moves the clock into a shared atom (`seat-clock!`) and each ref's cell and commit lock into its own domain
(`make-ref :seat`). NTM is the same seating on network atoms: the clock is a network atom; each ref's cell and its lock
are network atoms, each ref on its own broker (its own Durable Object). There is no coordinator: every peer runs the
same lock / validate / claim / install code against the atoms, as threads do against refs. Each peer reads a ref's cell
by fetching its blocks from the store; it learns new roots and skeletons from the brokers' watch pushes (a peer without
a socket derefs). An earlier STM-over-network run in this campaign was locally simulated, "probably using the fake network semantics"
(operator, 2026-12-05; not yet located and re-derived); the N checks are built on the store-fetching peers and replace it.

| # | semantic | disk/memory test | network check |
|---|---|---|---|
| N1 | the stock STM contract | `test/eve/stm/portable.cljc`, `stm_write_test.cljc` | the same tests with every ref and the clock seated on network atoms (stand-in broker, then workerd) |
| N2 | no jagged transaction | `doc/stm.md` §Jagged transactions | two peers transfer between refs on different brokers; a third reads all refs in one `dosync` → the sum is invariant in every read |
| N3 | write skew guarded by `ensure` | portable.cljc | the same across peers and brokers |
| N4 | `commute` folds at commit | portable.cljc | N peers `commute` one counter ref → exact total |
| N5 | leaderless, many hosts | the ants demo (`docs/stm-ants/`): JVM, bb, jolt and jank in one world, audit clean | the ants world with every cell a network atom, spread over K brokers on Cloudflare; peers on the JVM, bb, Node, ValueScript and the browser; final audit clean (every ant and every food accounted for) |
| N6 | a peer dies holding commit locks | **to measure on disk first**: `try-lock!` (`src/eve/stm.cljc:714-731`) CASes the meta-atom to the attempt id and nothing visible there releases a dead holder's lock | kill -9 a peer between `lock!` and `unlock!` → the other peers continue (a lock carries its holder's liveness, as the domain's worker slots do on disk; if disk has the same gap, it is fixed in eve.stm for both tiers) |
| N7 | lock and clock latency | `doc/stm.md` (1 ms backoff for seated locks) | transactions per second against the deployed brokers, measured, against the disk seating |

## 2a. J results (run 2026-12-06, ET)

The checks are `apps/network-atoms/test/eve/net/journal_net_test.clj` (the driver) over
`apps/network-atoms/test/eve/net/journal_net.clj` (the roles). Every role is its own OS process: a store
(`eve.net.store`, one file per blob), a broker (`eve.net.broker` over an eve disk atom, `eve.net.broker-disk`, its
`:on-retire` collector issuing a presigned DELETE per retired key), peers on babashka and the JVM that fetch every
block from the store themselves (`eve.net.atom`), and readers that walk roots. The broker ran on the JVM
(`JN_JVM_CP`; why: §5 D1). Run:

    JN_TMP=<scratch> JN_JVM_CP=<classpath> nice -n 10 bb -cp "$(bb classpath bb):test:apps/network-atoms/test" \
      -m eve.runner.bb-main test eve.net.journal-net-test

"Before" lines are the same checks against this branch's base (`1da61638`: `eve.net.atom`, `eve.net.broker` and
`eve.net.wire` as they were); "after" lines are the run over the fixes of §5 (2026-12-06 00:00–00:20 ET, log
`jn-after1.log`). Each line is quoted as the run printed it; a `…` inside a reader list stands for the same message
repeated by the bb and JVM readers.

| # | status | result line |
|---|---|---|
| J1 | VERIFIED (stand-in broker) | `JN J1 PASS {:peers 4, :m 25, :hosts [:bb :jvm], :final-n 100, :acked 100, :conflicts 17, :exits [0 0 0 0]}` |
| J2 | VERIFIED (stand-in broker) | `JN J2 PASS {:commits 100, :violations 0, :epochs-1..N·M true, :row-epoch 100}` |
| J3 | VERIFIED after fix D3 | before: `JN J3 FAIL {:store 409, :reachable 212, :queued 0, :leaked 195, :missing 0}` · after: `JN J3 PASS {:store 214, :reachable 212, :queued 0, :leaked 0, :missing 0}` (214 = the 212 blocks the root reaches + its root blob + its graft) |
| J4 | VERIFIED (stand-in broker) | `JN J4 PASS {:leased-epoch 1, :epoch-after-churn 31, :old-blocks 368, :old-only-blocks 6, :walk :every-GET-answered, :kept-while-leased true, :collected-after-release 6, :exits [0 0 0]}` |
| J4 (revival) | VERIFIED after fix D2 | before: `JN J4-revival FAIL {:commits 100, :root-walks 32, :holes 6, :first-hole [7 "Blob fetch failed: 5bb193cb9b2f72f5… -> 404"], :final :every-GET-answered, :collected 691, :exits [0 0 0 0]}` · after: `JN J4-revival PASS {:commits 100, :root-walks 46, :holes 0, :first-hole nil, :final :every-GET-answered, :collected 935, :exits [0 0 0 0]}` |
| J5 (a) mid-upload | VERIFIED (stand-in broker) | `JN J5-put PASS {:stopped-at {:stopped "put", :commit 5}, :acked 28, :final-n 28, :lost-acked 0, :in-flight-landed false, :root-walk :every-GET-answered, :exits [0 0]}` |
| J5 (b) before cas-root | VERIFIED (stand-in broker) | `JN J5-cas PASS {:stopped-at {:stopped "cas", :commit 5}, :acked 28, :final-n 28, :lost-acked 0, :in-flight-landed false, :root-walk :every-GET-answered, :exits [0 0]}` |
| J5 (c) before its answer | VERIFIED (stand-in broker) | `JN J5-ack PASS {:stopped-at {:stopped "ack", :commit 5}, :acked 28, :final-n 29, :lost-acked 0, :in-flight-landed true, :root-walk :every-GET-answered, :exits [0 0]}` |
| J6 | VERIFIED (stand-in broker; kill -9 of the broker process) | `JN J6 PASS {:killed-after-commits 25, :final-n 90, :acked 90, :row-epoch 90, :lost-acked 0, :root-walk :every-GET-answered, :exits [0 0 0]}` |
| J7 tampered block | VERIFIED (stand-in broker) | `JN J7-tampered-block PASS {:hostile-put 200, :readers [[:driver :error "blob hash mismatch: asked for 443215c824b45e8ff6815ed80420f0…"] [:bb :error …] [:jvm :error …]]}` (every reader refuses) |
| J7 root blob not its key | VERIFIED after fix D4 | before: `JN J7-root-blob-not-its-key FAIL {:cas "ok", :readers [[:driver :ok {:n 1000}] [:bb :ok nil] [:jvm :ok nil]]}` · after: `JN J7-root-blob-not-its-key PASS {:cas "ok", :readers [[:driver :error "eve.net.atom: the root blob does not hash to its key 02612a5…"] [:bb :error …] [:jvm :error …]]}` |
| J7 absent block | VERIFIED (stand-in broker) | `JN J7-absent-block PASS {:cas "ok", :readers [[:driver :error "Blob fetch failed: f1f2b39e5060ca63… -> 404"] [:bb :error …] [:jvm :error …]]}` |
| J7 absent root | VERIFIED after fix D4 | before: `JN J7-absent-root FAIL {:cas "ok", :readers [[:driver :ok {}] [:bb :ok nil] [:jvm :ok nil]]}` (an empty value, silently) · after: `JN J7-absent-root PASS {:cas "ok", :readers [[:driver :error "Blob fetch failed: 5ad38304b535c298… -> 404"] [:bb :error …] [:jvm :error …]]}` |
| J8 | VERIFIED (gateway over a disk domain) | `JN J8 PASS {:disk-writers 2, :network-writers 2, :hosts [:bb :jvm], :m 15, :final-n 60, :acked 60, :lost 0, :not-read+1 0, :exits [0 0 0 0]}` |
| J9 | VERIFIED (stand-in broker) | `JN J9 PASS {:reads 750, :distinct-epochs 53, :torn 0, :errors 0, :first-error nil}` |
| J10 | VERIFIED (stand-in broker) | `JN J10 PASS {:swaps 10, :mismatched [], :branch-retired-sizes [[:seed 22 0] [:assoc-in 7 3] [:grow-vec-past-32 5 2] [:grow-vec-past-1024 36 3] [:set-entry 5 4] [:dissoc 0 5] [:nested-map 9 0] [:pop 2 2] [:scalar-for-coll 0 40] [:replace-all 57 27]]}` |

Rerun 2026-12-07 (ET) over the merge of eve's main (`3fbae4f4`) and §5 D8 (the domain's holders, and its cost fix):
every line above PASSes again, `Ran 8 tests containing 46 assertions. 0 failures, 0 errors.` (log `jn-after3.log`),
J6's `JN J6 PASS {:killed-after-commits 25, :final-n 90, :acked 90, :row-epoch 90, :lost-acked 0, :root-walk
:every-GET-answered, :exits [0 0 0]}` among them. Between the two, one run with the holders map but before its cost fix
failed J4 (§5 D8).

Under workerd (the Durable Object broker) and against the deployed broker: NOT VERIFIED — §5 D7.

What each check asserts, beyond the plan's column: J1 counts acknowledged commits per peer log and the final `:n`;
J2 checks every peer's commits against the broker's commit log (a commit's epoch above every epoch it read); J3
compares the store's files with the blocks the final root reaches plus the broker's queued retirements; J4 holds a
lease at epoch 1, churns 30 commits, walks the epoch-1 tree block by block from the store, then releases and checks
exactly the epoch-1-only blocks are collected; J4 (revival) toggles one entry between two values whose blocks
recur, with a reader walking every new root while the collector deletes; J5 stops a peer inside `put`, `cas` or
`ack` of its fifth commit (an in-process stop at the step, then kill -9) and checks every acknowledged commit landed
and every block of the final root answers; J6 kill -9s the broker after 25 commits and restarts it on its disk rows;
J7 writes hostile data with the api key and has the driver, a bb and a JVM reader read it; J8 runs disk writers
(`eve.host/swap!` on the domain atom) beside network writers through `eve.net.gateway`; J9 checks every value a
racing reader saw against the value's own invariants; J10 decodes each swap's graft from the store and compares its
branch and retired lists with an independent pruned diff of the old and new trees.

## 3a. N results (run 2026-12-06, ET)

The checks are `apps/network-atoms/test/eve/net/ntm_test.clj` (the driver) over
`apps/network-atoms/test/eve/net/ntm.clj` (the peer roles) and `apps/network-atoms/src/eve/net/cell.cljc` (a ref's cell
and lock as network atoms). The world is one store process and k + 1 broker processes (the clock's broker, then one
per ref; brokers on the JVM with `JN_JVM_CP`, each collecting in its own key space of the store, §5 D8); every peer is
its own process on babashka or the JVM and runs `eve.stm` against the atoms, fetching every block from the store. N1
runs `test/eve/stm/portable.cljc` with every ref and the clock seated on network atoms; N6 runs on the disk seating
first and then on the network, each twice: once with the waiter's staleness bound pushed past the run (`JN_STALE_MS`
3,600,000 — the old behaviour, the gap measured) and once with `eve.stm`'s own bound. Run:

    JN_TMP=<scratch> JN_JVM_CP=<classpath> nice -n 10 bb -cp "$(bb classpath bb):test:apps/network-atoms/test" \
      -m eve.runner.bb-main test eve.net.ntm-test

Lines from the run over the fixes of §5 (D8–D10), 2026-12-06 00:24–01:17 ET, logs `jn-n6-dead-lock-holder.log`,
`jn-n2-no-jagged-reads.log`, `jn-n3-n4-skew-and-commute.log` and `jn-n1-portable-contract.log`. "Before" lines are the
same checks with only part of the fixes in: before D8, before D9 and before the clock's printed-id keys. N2 and N6
were run again on 2026-12-07 (ET) over the merge of eve's main (`3fbae4f4`) and D8's cost fix (log
`jn-chain3.log`); their "after" lines below are that run's (the 2026-12-06 run passed with the same counts:
`JN N2 PASS {:transfers 60, :audits 60, :jagged 0, :distinct-snapshots 14, …}`, `JN N6-net PASS {… :resolved
"finished 3 transfers in 71015 ms" …}`). N1, N3 and N4 are the 2026-12-06 run's.

| # | status | result line |
|---|---|---|
| N1 | VERIFIED (stand-in brokers, 4) | `JN N1 PASS {:summary "PROBE-STM-PORTABLE: ALL 15 CHECKS PASS", :seated-refs 7, :fails [], :brokers 4}` (the portable suite's 8×200 commutes and 4×500 transfers among them; the JVM peer, about 37 min) |
| N2 | VERIFIED after fixes D8, D10 (codec) | before: `JN N2 FAIL {:transfers 0, :audits 25, :jagged 0, :distinct-snapshots 1, :final-accts [1000 1000 1000 1000], :hosts [:bb :jvm], :exits [1 1 1]}` · after: `JN N2 PASS {:transfers 60, :audits 60, :jagged 0, :distinct-snapshots 43, :final-accts [978 995 1018 1009], :hosts [:bb :jvm], :exits [0 0 0]}` |
| N3 | VERIFIED (stand-in brokers) | `JN N3 PASS {:x 40, :y 10, :x+y 50, :decrements 50, :exits [0 0]}` |
| N4 | VERIFIED (stand-in brokers) | `JN N4 PASS {:counter 60, :commutes 60, :peers 3, :exits [0 0 0]}` |
| N6 (disk) | VERIFIED after fix D10 | the gap and its fix in one line: `JN N6-disk PASS {:old-wait "blocked 45211 ms on the dead holder's lock", :resolved "finished 3 transfers in 61362 ms", :final-accts [997 1004 999 1000], :sum 4000, :stale-locks-resolved 2}` |
| N6 (network) | VERIFIED after fixes D8, D10 | before D8: `JN N6-net FAIL {:old-wait "blocked 45231 ms on the dead holder's lock", :resolved "did not finish in 34178 ms", :final-accts nil, :sum nil, :stale-locks-resolved nil}` (a 404, §5 D8) · after: `JN N6-net PASS {:old-wait "blocked 45216 ms on the dead holder's lock", :resolved "finished 3 transfers in 68111 ms", :final-accts [997 1004 999 1000], :sum 4000, :stale-locks-resolved 2}` |

N1 ran its peer on the JVM, N2–N4 their peers on both hosts. N6's peers run on babashka: the holder is killed (kill -9)
once it holds its locks inside its commit, and `:old-wait` is the gap measured with resolution disabled.

N5 (the ants world on Cloudflare) and N7 (latency against the deployed brokers): NOT VERIFIED — both need deployed
brokers, and this unit's rules forbid deploys (§5 D7).

## 4. Order

1. The network tier as the disk's tier (one block, one blob; the fetch at the block-read seam; skeleton; graft = the
   path blocks). J1–J10 need it.
2. J1–J10 on the stand-in broker, then workerd, then deployed.
3. N6 measured on disk; fixed in eve.stm if the gap is real.
4. N1–N4, then N5 (the ants world on Cloudflare), then N7.

## 5. Defects the runs found (each re-derived, fixed in eve where it lives in eve, pinned by a test)

**D1 — eve's disk atom on babashka is slow for a value holding long strings (NOT fixed here; measured).** The first
full run stalled at J4: the broker on bb spent seconds per `cas-root`. Re-derived without the network: four
`eve.host/swap!`s on a persistent domain atom on bb take 328 ms for `{:s <6000 chars>}`, 15,826 ms for
`{"a" {:root_blob <6000 chars> :epoch i}}` (the broker row's shape), 27,566 ms with 20 retired keys beside it, 15,653
ms for a flat two-entry map with the same string, and 65 ms with a 100-character string and the 20 keys; the same
nested case on the JVM takes 1,593 ms. Through `eve.net.broker-disk/disk-rows` on bb, single-threaded: 7 CASes in 60 s
with a 6,000-character root blob against 30 CASes in 713 ms at 100 characters. The checks therefore run the broker on
the JVM (`JN_JVM_CP`); peers and readers still run on both hosts. The defect is eve's bb disk-atom path for long
strings inside nested maps, not the network tier; it is not fixed in this unit. Repro (bb, from the repo root):
`bb -cp "$(bb classpath bb):test" str_swap.clj <dir>` with the script
`(let [a (ea/lookup-or-create-mmap-atom! (ea/persistent-atom-domain d) "x" {})] (dotimes [i 4] (eve.host/swap! a (fn [_] {"a" {:root_blob (apply str (repeat 6000 (char (+ 97 i)))) :epoch i}}))))`
timed around the `dotimes`.

**D2 — a collected block could be revived and then deleted under a live root (FIXED: the broker's revival guard).**
The store holds a block once (its key is its content address), so a later value holding the same bytes names a key a
collection may be deleting. J4 (revival) toggles an entry between two values whose blocks recur: `collected.log` showed
key `5bb193…` DELETEd (204) at epochs 4, 6, 10, … and named again by the next root each time; 6 of 32 root walks hit a
404. The race: a writer's HEAD finds the block present, the collector DELETEs it, the writer's `cas-root` names it.
Fix (`eve.net.broker`, `eve.net.wire`, `eve.net.atom`, WIRE.md §2 "The revival guard"): a collecting broker answers
each deref with a `read_seq`; a CAS sends `blob_keys` (the blobs its new root reaches that its old did not) and the
`read_seq` it was cut from; the broker refuses it (409, `reason "collected <key>"`) when one of them is being collected
or was collected at or after that read, pins them while the CAS runs (never handed to the collector) and, when it
lands, takes them out of every batch still queued. Pinned by `eve.net.broker-test/a-collected-block-is-not-revived-by-a-stale-head`
(three cases: collected after the read, revived while queued, named while being deleted) and by J4 (revival).

**D3 — a swap leaked superseded grafts and a lost CAS's uploads (FIXED in `eve.net.atom`).** J3 before the fix:
195 blobs held that no root reached and no queue named — 132 grafts, 33 VSNP root blobs and the blocks of lost
attempts (133 vec roots, 137 vec nodes, 33 nodes, 33 map roots, classified by decoding each). A swap now retires the
graft of the root it replaces with that root, and the blobs an attempt PUT whose CAS lost are kept as the handle's
orphans and retired by its next landing CAS (minus what the new value holds): the disk's "a lost CAS frees what its
attempt allocated" (jlog §3.4). Pinned by J3 (exact count, above).

**D4 — readers believed a root they could not check (FIXED in `eve.net.atom`).** Before: a `cas-root` whose
`root_blob` does not hash to `new_key` was read by every reader as the blob's value (`{:n 1000}`), and a root key with
no root blob anywhere read as `{}`. WIRE §2 puts this check on the reader. `load!` now checks the root blob a deref
carries against its key, and fetches (checked) a root the deref names without its blob; either failing throws. Pinned
by J7. Two unit fixtures relied on the old leniency — `remote-atom-test`'s racer wrote a bare string `"racer"` as the
row's root key with no blob, which is exactly J7's hostile write — and now race with real roots (a second handle's
values); `conflict-retries-then-wins` therefore expects the retry to land on the racer's value
(`{:racer 0 :n 1}`), its assertion of one 409 and one backoff unchanged.

**D5 — the SHA in use is SHA-256, not XXH3-128 (NOT changed; a correction to §1).** §1 says a block's hash is
XXH3-128 everywhere. At this pin a network block's key, the root key and the graft key are the SHA-256 hex of the
bytes (`eve.net.atom` `(b/hex (prim/sha256 blob))`, `eve.net.blobs/address-ok?`; WIRE.md §5 specifies SHA-256), and
XXH3-128 is used only for the snapshot's sort key (`sk`). Moving the address to XXH3-128 is a WIRE change shared with
atom.broker's broker; it is not made here. **Decided 2026-12-07 and made as WIRE.md's v2 (§5, §7, §9):** a blob is
ADDRESSED by XXH3-128 (the store key, 32 hex) and SEALED by SHA-256 (its body's, the 32 bytes every slot image, graft
and claim already carry); the address lives in the stored blob's route trailer, so no seal and no kernel layout
moved, and an atom's root key is a reference (address ‖ seal, 96 hex).

**D6 — a short key crashed a fetch error's message (FIXED in `eve.net.blobs`).** `(subs k 0 16)` threw
StringIndexOutOfBounds for a key under 16 characters, hiding the real 404. Measured in `remote-atom-test` once D4's
check fetched the racer's `"racer"` root.

**D7 — the workerd and deployed legs did not run (NOT VERIFIED; blocker).** The plan runs J1–J10 on the stand-in
broker, then under workerd (atom.broker's Durable Object broker), then deployed. The task's rules forbid deploys and
keep credentials in atom.broker's CLAUDE.md, so the deployed leg is not run. The workerd leg needs atom.broker's
bundle (`atom.broker test/broker/watch_push_workerd.py` builds and serves it) and an S3-compatible store that accepts
its SigV4-presigned URLs (`broker.worker/store-config` reads `TIGRIS_ENDPOINT`); `eve.net.store` accepts only its own
HMAC presign, and no SigV4-accepting local store was set up in this unit. Read from source, NOT run: the DO broker
is eve's passive broker over SQLite (`atom-broker/services/atom-broker/src/broker/coordinator/core.vs:32-35`) with its
own collector (`coordinator/gc.vs`): retired keys are tombstoned below the lowest leased epoch and DELETEd after a
300 s grace (`GRACE-PERIOD`, `EVE_GC_GRACE_S`), and nothing removes a revived key from `retired_keys`. D2's race is
therefore open there, with a 300 s window rather than a request's: a value that holds again within the grace a block
it let go (J4 (revival)'s toggle, or two atoms of one domain holding the same bytes) loses the block to the GC.
The guard of D2 needs the same three moves in that collector (answer `read_seq`, refuse on `blob_keys`, delete
revived keys from `retired_keys` when the CAS lands). Not edited here (atom.broker's tree).

**D8 — a block another atom still held was collected (FIXED in `eve.net.broker` within a domain; a store two
collecting brokers share must be split by key space).** The store keys a block by its content, so two atoms whose
values hold the same bytes name the same blobs: in NTM two refs' locks both free (`nil`), or two cells with equal
balances. The collector deleted what one atom let go while another still named it. Measured in N6 (network) and N2
before the fix: N6's surviving peer hit `Blob fetch failed: 13164f… -> 404` — broker b3 collected the block when
`acct-2-lock` moved off root `8115…` at epoch 2, while `acct-3-lock` on broker b1 still stood at root `8115…`; N2's
peers all exited 1 on `Blob fetch failed: 8b0347… -> 404`. Two separate holes:

- *within one broker's domain*: retirement was per atom. Fix: the domain keeps one holders map (`eve.net.broker`
  `HOLDERS`, `holders-step`, `row-step`) — each blob key to the atoms whose current root holds it, updated from the
  CAS's `blob_keys` (born) and `retired_keys` in the same rows step as the CAS — and `tick!` hands the collector no key
  an atom still holds. Pinned by `eve.net.broker-test/a-block-another-atom-holds-is-not-collected` and
  `eve.net.broker-disk-test/the-domain-holders-live-in-the-disk-rows`. Its cost: the map holds one entry per block of
  the domain's live values, so its step must touch only the CAS's own keys. The first version did not: `disk-rows`
  converted the whole rows map (`eve->clj`) on every `-cas!` and `-row`, and wrote it all back, and `tick!` read the
  whole map through `-row`. Measured on the JVM, 30 disk-rows CASes, each with 12 born and 6 retired keys:
  `BENCH no-holders 6486 ms` · `BENCH holders 25108 ms` · `BENCH no-holders-again 3915 ms` · `BENCH holders-again
  22840 ms`, and J4 failed on it (its churn outlived the reader's 60 s lease: `JN J4 FAIL {… :walk "Blob fetch
  failed: f73349adeccad331… -> 404", :kept-while-leased false …}`). Fix: `disk-rows` steps the eve map in place (the
  swap assocs the changed entries; a read converts only the entry asked for), and `IAtomRows` gained `-holders [rs
  ks]`, so `tick!` reads only the keys of the batches it is about to hand over. After (same bench, 2026-12-07 ET, over the merge of main):
  `BENCH no-holders 3537 ms` · `BENCH holders 2974 ms` · `BENCH no-holders-again 2299 ms` · `BENCH holders-again
  2672 ms` — the holders step within noise of none, and the plain CAS itself faster than before, since no CAS converts
  the whole map any more.
- *across brokers*: two brokers (two domains) collecting in one store by bare key cannot see each other's holders. The
  world must give each collecting domain its own key space, as production does with a bucket per domain. The N world
  does it with a key prefix per broker (`JN_KEY_PREFIX`, applied inside the broker's presign, so peers never see it).
  atom.broker (read, NOT run): `TIGRIS_BUCKET_<DOMAIN>` gives a domain its own bucket, but a domain without one falls
  back to the shared `TIGRIS_BUCKET` with bare keys, and its GC (`coordinator/gc.vs`) checks neither another atom of
  the domain nor another domain before its DELETE — the within-domain hole above is open there, and the cross-domain
  one is open for every domain on the shared bucket. Not edited here (atom.broker's tree).

**D9 — two seated processes took each other's commit locks (FIXED in `eve.stm`).** A seated lock holds its holder's
attempt id, and every process numbered its attempts 1, 2, … from the same start, so a peer whose attempt id equalled a
dead peer's read the dead peer's lock as its own. The first N6 run passed falsely this way: the surviving peer "held"
the killed peer's locks. Fix: seating gives the process a unique tag (`ensure-process-tag!`,
`src/eve/stm.cljc:558`) that prefixes its attempt ids; `seat-process-tag!` replaces it with one claimed from a shared
counter. With it, the old-bound N6 runs show the gap (below).

**D10 — a peer that died holding seated commit locks blocked every other peer forever (FIXED in `eve.stm`, both
tiers).** §3 N6's question, measured on disk first, as the order asks: with resolution disabled (the waiter's bound
pushed past the run) the surviving peer waited 45 s on the dead holder's lock and did not finish, on disk and on the
network alike (§3a N6 lines, `:old-wait`). Fix (`src/eve/stm.cljc`, doc/stm.md §Disk-tier seating): a seated commit
claims its point in the seated clock as a record `{:point :tx {attempt {:cp :writes}} :aborted [...]}`
(`claim-point!`, `:302-340`); a waiter that watches one holder keep a lock past `*seated-lock-stale-ms*` (30 s,
`watch-holder`) decides it there (`resolve-stale-lock!`, `:953`): a holder whose claim is in the record committed, and
its write of the ref is rolled forward at its point (`roll-forward!`, `:937`; an install already at or past that point
is skipped, so twice installs once); a holder with no claim is refused in `:aborted`, so a claim it makes later fails
(retry cause `:lock-taken`). Claim and refusal are both CASes on the clock, so the dead holder's transaction is
installed whole or not at all. The clock record's `:tx` is keyed by the attempt id printed (`tx-key`): a vector key is
refused by the network codec (`codec: a key that is not a string, keyword, symbol or number`, N2's first run).
Pinned by `test/eve/stm_stale_lock_test.cljc` (never-claimed holder refused; claimed holder rolled forward whole;
refused-before-claim retries once) and by N6 on both seats.

**D11 — eve's disk tries navigated by Murmur3, not XXH3-128 (FIXED in eve, 2026-12-08 ET; a correction to §1).** §1
says a block's hash is XXH3-128 everywhere. Re-derived at `c122cbcf`: eve's map and set computed each key's trie hash
as `portable-hash-bytes` — Murmur3_x86_32, the only definition (`src/eve/hamt_util.cljc:44-99`) — at every lookup and
write (`map.cljc` `key-bytes+hash`, `:1453`, `:1463`, `:1672`, `:2187`; 15 call sites in `set.cljc`) and wrote it into
the node's 32-bit hash column; the sorted treap's priority, a record's hash and a binary's hash were the same Murmur3.
`xxh3-128-bytes`, `key-hash-bytes` and `fold-hash-int` existed and navigated nothing. Operator, 2026-12-07: "Murmur
doesn't wait for me. Murmur is a facade for clojure only. We use xxh3-128 everywhere except shim like compat." Fix: one
definition, `eve.hamt-util/key-hash` = `(fold-hash-int (key-hash-bytes kb))`, the int32 fold of XXH3-128 over the key's
EVE bytes, at every one of those sites (and the flat builder's and the ClojureScript/squint char's). The node format is
unchanged byte for byte; what its hash column holds changed, so a disk domain now carries root magic V3 (`0x524F4F56`)
and a V2 domain is refused by name at open (`:eve.atom/murmur-domain`), before any slab is mapped, without writing a
byte — never misread, no migration. Murmur3 remains only as Clojure's own collection hash (`hash-ordered-coll` /
`hash-unordered-coll`, `Murmur3/hashLong` in `eve.numeric`'s hasheq) and in `portable-hash-bytes`, which no eve source
calls. ValueScript's `vs.base.atom` (VS's eve disk participant) still hashes with Murmur3 and writes V2, so the two
refuse each other's domains until it moves; VS's kernel tries (`hamt.vs`) already navigate by XXH3-128 (a 16-byte hash
column, a different node format). Pinned by `test/eve/atom_block_disk_test.clj`
(`a-murmur-domain-is-refused-by-name-and-left-untouched`, over the V2 fixture `test/fixtures/main-slot-domain`),
`test/eve/eve_bytes_fixture_test.cljc` (`key-hash-fixtures`, every host) and `apps/network-atoms/test/eve/net/
crypto_test.cljc` (`the-trie-hash-is-this-adapters-xxh3-128`); the fixture hashes, the two collision-key sets and the
sorted treap's `(range 16)` tree were recomputed from the definition by an independent model over the reference
`xxhash` library (Python), 14/14 rows equal. **Cost (measured; FIXED on the JVM and babashka the same day):** at the switch eve's XXH3-128 was the portable one
(a u64 as two u32 limbs) on every host. JVM, the 10,000 keywords `:k0`..`:k9999` (5-9 key bytes), lightly loaded box:
Murmur3 33 ns/key, XXH3-128 + fold 8,094 ns/key; 10,000 string keys on a loaded box: 0.17 µs vs 19.8 µs/key, so
10,000 `get`s went from 48 ms to 220 ms (median of 5); babashka 14 µs vs 431 µs/key. The fix is the xxh3 feature
(`eve.xxh3`, adapters/README.md): `adapters/xxh3/jvm` (XXH3-128 over 64-bit longs; babashka interprets the same file) is
on the `:jvm` and `:bb` rows, `adapters/xxh3/portable` (nil) on every row; eve.hamt-util registers the root's
`xxh3-128-over` of its own secret through `register-xxh3-128-impl!` at load, and `xxh3_kat_test.cljc`'s
`registered-impl-is-the-portable-digest` holds it to the portable digest byte for byte at 51 lengths (every path's
edges, multi-block) on two contents. Measured in one process per host, the slot flipped between arms (box load ~8 on 4
cores, best of 5): JVM, 10,000 `"key-N"` strings — key-hash 191 ns/key native vs 11,032 portable (Murmur3 49), 10,000
`get`s 19.8 ms vs 123.8 ms; babashka, 1,000 keys — 10.6 µs vs 172 µs/key (Murmur3 5.0), 1,000 `get`s 160 ms vs 364 ms.
The other hosts still run the portable XXH3 (ClojureScript has no 64-bit integer; ValueScript's kernel has its own
`xxh3_128`, which its `eve.xxh3` root can name in the next valuescript landing).
