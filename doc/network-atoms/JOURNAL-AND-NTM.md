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
hash is XXH3-128 everywhere (eve, VSv1 and VSv2); a 32-bit hash is only a truncated view of it, kept for cohost. Sources: `doc/jlog-redo-spec.md` (§ numbers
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

## 4. Order

1. The network tier as the disk's tier (one block, one blob; the fetch at the block-read seam; skeleton; graft = the
   path blocks). J1–J10 need it.
2. J1–J10 on the stand-in broker, then workerd, then deployed.
3. N6 measured on disk; fixed in eve.stm if the gap is real.
4. N1–N4, then N5 (the ants world on Cloudflare), then N7.
