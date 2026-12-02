# Atoms and atom domains

Every eve value lives in an atom, and every atom lives in an **atom domain**: a set of slab regions plus a root
region that holds the domain's atoms. A domain is in-process memory or files on disk that processes of any host map
and mutate together. This page covers both, and the domain API (`eve.atom`). It replaces 0.1.0's
`persistent-atoms.md`.

Every sample below was run as written on babashka 1.13.226 and on the JVM (JDK 21.0.12, Clojure 1.12.0) on
2026-10-20 ET, against this tree (see [getting-started.md](getting-started.md) for the classpaths).

## A domain is itself an atom

A domain's root region holds its registry and the atoms made before FORMAT-DECISIONS §13; every atom made since is a
block of the domain's slab (§13, 2026-12-02).

- **Slot 0 is the domain's own value**: its registry of member names, `{"ns/name" atom}`. An `MmapAtomDomain`
  derefs, swaps and resets slot 0 like any atom.
- **An atom is a block** (`src/eve/atom.cljc`, *Where an atom's root pointer lives*): one class-0 (32-byte) block of
  the domain — `+0` the kind byte `0x21`, `+4` the root pointer (the word a swap CASes; NIL `-1` an atom holding
  nil), `+8` the FNV-1a hash of its name (0 for an anonymous atom), `+12` reserved, written 0. A value references
  it as `[0xEE 0xDB 0x21][block]`, a slab pointer like a map's, so an atom can be stored in another atom's value
  and read back out as the same atom. The registry holds a named atom by that reference.
- **Who keeps an atom alive** is the tally (`eve.tally`), as for any block: every value that references it, the
  registry for a named atom (for good), and the handle for an anonymous one — one count, let go when the host's GC
  collects the handle (`eve.gc`; on a host with no GC hook the count is kept for the domain's life). At zero the
  flush frees the block and lets its value go.
- **No pointer leaks between domains**: a store refuses another domain's atom ("An Eve value allocated in a
  different slab domain cannot be put in this one").
- **Slots 1–255** of a domain written before §13 stay readable and writable as they were; a slot atom is the
  domain's root, never a value (storing one is refused by name).

Creating a named member makes its block holding its value, then registers its name with one swap of slot 0. If two
processes create the same name at once, exactly one registration wins and the loser's block is let go. Nothing
bounds a domain's atoms but its slab: a test makes 100,000 named in-process atoms in one domain
(`test/eve/atom_block_test.cljc`).

## In-process and disk domains

| You write | You get |
|---|---|
| `(e/atom v)` | an anonymous atom in this process's one default in-process domain (inside a `swap!`'s function: in that swap's domain) |
| `(e/atom ::name v)` or `(e/atom {:id ::name} v)` | a named in-process atom in the same default domain: the id names the atom, never a domain, so two named atoms share pointers (`(swap! b conj (first (:maps @a)))` shares, not copies) |
| `(e/atom {:id ::name :persistent "path/db"} v)` | a named atom in the disk domain at `path/db` (`:persistent true` uses the default domain `./eve/`) |
| `(eve.atom/persistent-atom-domain "path/db")` | the disk domain itself; opens it, or creates it when absent, cached by path |
| `(e/atom-domain v)` | a fresh in-process domain: slot 0 holds `v` (a map, or nil) with the entry `"__atom-domain__/root" 1` added, and member slot 1 holds `v`. It reads no options |

In process, the regions are the heap regions of the host's region adapter (`make-heap-region`: a heap `ByteBuffer`
on the JVM), and on ClojureScript the module's SharedArrayBuffers. On disk they are memory-mapped files
(`open-mmap-region`); in a browser, files in the origin private file system (`eve.region.opfs`, one io worker owning
every file's sync handle, a page's tabs one owner and its followers; see [hosts/browser.md](hosts/browser.md), *Disk
domains: the OPFS tier*). The format, the journal and recovery are the same.

### `persistent-atom-domain`

```text
(persistent-atom-domain base-path & {:keys [capacities lustre? durable? journal-batch
                                             journal-window-ms jlog-slots
                                             coalesc-descriptors mem-budget segment-bytes]})
```

- `:capacities` — a map from class index to bytes: each class's initial size.
- `:lustre? true` uses the fcntl byte-range-lock region, for file systems without cross-node atomics.
- `:durable?` (default true) — durable commits. `false` is the non-durable comms form: no journal, no
  forces, `sync!` is the caller's explicit barrier.
- The disk tier is journaled whenever it is durable (see *Journal durability*, below): `:journal-batch` (default 1:
  every commit durable when `swap!` returns) and `:journal-window-ms` batch the journal's forces; `:jlog-slots` (a power
  of two, default 1024) sizes the log when the domain is created.
- `:mem-budget` — bytes: caps the domain's total region growth (see *Tiers and the memory budget*).
- `:segment-bytes` — a power of two (default 256 MiB): the region mapping window (see *Segmentation*).
- Which process **creates** a domain is decided by one atomic exclusive create of `<base>.root`
  (`eve.process/create-exclusive!`). It is never an existence check followed by a create, which two processes opening a
  fresh domain together would both pass (`atom.cljc:797-813`). Every other process joins.
- `join-atom-domain` is the same call under another name.

### A disk domain's files

| File | Size | What it holds |
|---|---|---|
| `<base>.root` | 8,320 bytes | header, 256 worker slots, the registry's slot and the slots of atoms made before §13 (`data.cljc`) |
| `<base>.rmap` | 262,144 bytes | the reader map (`atom.cljc:56`) |
| `<base>.slab0` … `<base>.slab5` | grows on demand | the six fixed size classes: 32, 64, 128, 256, 512 and 1024 bytes |
| `<base>.slab0.bm` … `<base>.slab5.bm` | grows with its slab | each class's allocation bitmap |
| `<base>.slab6` | grows on demand | the overflow class, for blocks over 1024 bytes |
| `<base>.keyring` | — | only for a domain opened through `eve.keyring/open-encrypted-domain!` (see [SECURITY.md](../SECURITY.md)) |

A run of the getting-started disk sample left exactly `db.root db.rmap db.slab0 … db.slab5 db.slab0.bm … db.slab5.bm
db.slab6` [ran].

### Segmentation: domains past 2 GiB

On the JVM seat a region is a `FileChannel.map` mapping, and one mapping cannot pass 2^31 bytes:
a domain that grew past ~2.1 GB was stranded — it could no longer be mapped whole. Segmentation is
below the protocol: pointer formats never encode within-slab offsets, so the region keeps a **segment
table** and maps the domain file as a table of segment windows instead of one mapping. Every
operation decomposes its absolute offset (segment = offset >>> shift, the offset within the segment
the remainder); no operation can straddle a segment boundary (the segment size is a multiple of
4096). Growth maps only the delta — the new segments — never the whole file again, and a domain
stranded by the old ceiling **re-opens in place**: open it on a segmented seat and it continues; no
copy, no conversion.

The window is `:segment-bytes`, an open-time parameter (a power of two, 4096..2^30; default
256 MiB). It is presentation, not format — stored nowhere in the domain's files — so processes may
join the same domain with different windows.

### Journal durability

A disk domain carries `<base>.jlog` (the disk tier is journaled by design): the commit log, `eve.jlog`
(`src/eve/jlog.cljc`), one implementation on every host. It is a fixed-size file mapped like the root (the same
`region/open-mmap-region`, the same native binding per host) — a header page, a reservation state per slot, and a
ring of 4 KiB record slots — and it is coordinated only by CAS on mapped words, as the atom table is: no file lock.
It is a **redo log** (version 2, `doc/jlog-redo-spec.md`): a commit forces no slab file. It reserves its log seq
after reading the old root and before its CAS (so log order extends happens-before), CASes the root and bumps the
epoch, writes one record — the delta (atom slot, old and new root) and the redo of what it wrote: its new blocks'
bytes, their bitmap bits, flags and pointer columns, and the rows its holds touched, CRC-32 checked — then waits
until the log's prefix watermark passes it. The watermark's msync is the commit point and the commit's one device
flush; concurrent commits share it (group commit). Only then is the old root let go, so no block a durable state
reaches is ever freed. A redo past one 4 KiB slot is written over a run of consecutive slots, forced by the same
one msync. A commit whose redo would pass a quarter of the ring, that allocates in the coalesced class, or that wrote
in place into a block it did not allocate (an eve-deftype field inside the swap) forces its blocks before its CAS
instead and writes a delta-only record.

A block atom's commit (FORMAT-DECISIONS §13) is an ordinary redo commit whose delta is keyed by the block, not a slot:
the record's slot word is `(- -1 block)`, negative, which the anchor's table (slots 0–255) skips. Recovery replays it
in log order, after the redo of the records before it, onto the block's `+4` word — as a slot's delta sets its slot
in the table's fold, whatever the word held. A block atom's making is a record too: a COMMIT keyed by the block (old
CLAIMED, new NIL) whose redo is the block's 32 bytes, durable before the atom is used. Recovery writes a block's
deltas only after its newest making record and only where the block still reads as that atom (kind byte `0x21`, its
name hash), so a freed block handed out again is never written (`replay-block-delta!`).

Recovery (an open no live process holds) takes the root's hold word as its recovery hold, reads the newest anchor
record and the consecutive valid records after it (the prefix: a missing or torn record ends it — no commit after
it was acknowledged), folds their deltas over the anchor's table, replays their redo, pins every row a replayed
record names (count := held for ever: a count may err high, a leak, never low), forces the domain, installs the
table, voids the records past the prefix and appends a fresh anchor. A waiter that finds a dead writer's unwritten
slot at the watermark forces the whole domain and writes a VOID there. A checkpoint (`sync!`, close, half the ring
past the newest anchor) waits for the watermark, forces the whole domain and appends an anchor folded from the
ring; nothing is truncated. A domain written by a pre-jlog build (`<base>.journal`, EVJ1) is migrated by the first open
no other process holds: its newest record (by epoch, a legacy record never older than the root) is installed, and
the file is renamed `<base>.journal.migrated`. The design and its proof: `doc/jlog-redo-spec.md` (it follows eve.db.ds
`doc/perf/eve-mmap-journal-plan.md`, whose snapshot log it replaces).

Reclamation needs no pin beyond the readers': an old root is let go only after the commit that replaced it is
durable, so no block a recoverable state reaches is ever freed.

### Tiers and the memory budget

Every atom is tiered. A disk domain's atom has an in-memory tier over its on-disk tier: the in-mem
tier is a cache over the lower tier — resident data reads at heap speed, and with more tiers the
in-mem tier is an LRU over the tiers beneath it. The journal belongs to the disk tier only (above);
an in-memory atom is unjournaled.

`:mem-budget` (bytes) caps a domain's total region growth. Growth past the budget is refused with a
named error that names the budget — never the host's hard out-of-memory. The defaults are
per-target and developer-settable, not limits compiled into the allocator: `MEM-BUDGET-DESKTOP`
2 GB, `MEM-BUDGET-BROWSER` 1 GB, `MEM-BUDGET-WORKERD` 48 MB (the platform's ~64 MB envelope leaves
the runtime its share). Pass your own byte count to `persistent-atom-domain` to set a domain's.

## The domain API

```clojure
(require '[eve.atom :as ea] '[eve.alpha :as e])

(def base (first *command-line-args*))
(def d (ea/persistent-atom-domain (str base "/db")))        ; open, or create when absent

;; member atoms: blocks of the one domain, by name
(def users (ea/lookup-or-create-mmap-atom! d "app/users" {}))
(def jobs  (ea/lookup-or-create-mmap-atom! d "app/jobs" []))
(swap! users assoc :ada {:role :admin})

(println @(ea/domain-lookup d :app/users))                  ; {:ada {:role :admin}}
(println (ea/registered-name jobs))                         ; app/jobs
(println @d)                                                ; the domain is an atom too: its registry of names

;; a meta-atom: coordination state kept beside an atom, in the same domain
(def m (ea/meta-atom users {:owner "worker-1"}))
(println @m (ea/registered-name m))                          ; {:owner worker-1} eve.meta/app/users

;; versions and seals
(def v0 (ea/version users))
(swap! users assoc :bob {:role :user})
(println (= v0 (ea/version users)))                         ; false: a commit moved it
(println (= (ea/seal users) (ea/seal users)))               ; true: one stored version, byte for byte

;; e/$ — a read region: @ answers the stored value in place, held until the region exits; its result leaves plain
(println (e/$ (e/count @users)))                            ; 2

;; compare-and-set! on every host (ClojureScript's core one is for its own atoms)
(println (ea/compare-and-set!* jobs [] [:first]) @jobs)    ; true [:first]

(ea/close-atom-domain! d)
```

Output, the same on babashka and the JVM [ran]:

```
{:ada {:role :admin}}
app/jobs
{app/jobs 2, app/users 1}
{:owner worker-1} eve.meta/app/users
false
true
2
true [:first]
```

| Var | What it does |
|---|---|
| `(lookup-or-create-mmap-atom! domain "ns/name" init)` | the member atom by string name, created holding `init` when absent |
| `(domain-lookup domain :ns/name)`, `(domain-lookup domain k not-found)` | the member atom by keyword, or `not-found`. On hosts whose types take `ILookup`, `(:ns/name domain)` too |
| `(registered-name a)` | the name `a` is registered under (nil for the domain itself) |
| `(meta-atom a)`, `(meta-atom a init)` | a's meta-atom: the member registered as `"eve.meta/" + a's name`, created on first ask (exactly one process creates it). Its traffic never touches a's slot, so a's value, version and registry entry stay as they were (`atom.cljc:929-962`) |
| `(version a)` | `[domain-epoch root-pointer]`, epoch read first. Equal readings name one value of `a`; unequal readings say nothing (`atom.cljc:964-972`) |
| `(seal a)` | `{:ptr :name-hash :blocks :digest}`: an FNV-1a digest of every block a's stored version owns, read under a pin. Equal seals mean one version, byte for byte (`atom.cljc:976-1004`) |
| `(eve.alpha/$ & body)` | a read region: inside body, `@` of an eve atom answers its stored, slab-backed value, and every domain read stays pinned until the outermost `$` exits; body's result is materialized as it leaves. A `$` inside another joins it (`alpha.cljc:37`, `atom.cljc:556-568`, `read_region.cljc`) |
| `(read-pinned a f & args)` | `(f value & args)` with the stored value, under a pin released when f returns: eve's own bounded reads. **f's result must not keep the value** (`atom.cljc:696`) |
| `(compare-and-set!* a old new)` | CAS on every host |
| `(atom-sio a)` | the domain's slab I/O, to build a value in that domain outside `swap!` |
| `(close-atom-domain! d)` | releases this process's worker slot and stops its heartbeat. The domain's atoms are invalid afterwards |
| `(shared-atom? x)` | true for an eve atom or domain |

### Reads: deref materializes, except inside `$`

`@a` returns the value as the host's own collections, read under a pin (`atom.cljc:570-583`). Inside `eve.alpha/$`,
`@a` returns the stored eve value instead, lazy and slab-backed: `(e/$ (e/get (e/get @users :ada) :role))` reads one
branch of the atom and materializes nothing else. The region pins each domain it reads the first time it reads it and
holds every pin until the outermost `$` exits, so everything read in it stays readable, even past a `swap!` in the
same region; the region's result is materialized (`d/eve->clj`, a lazy seq realized) before the pins go, so no
slab-backed value leaves it. A network atom's deref inside `$` keeps its lease the same way, and the region releases
every lease it took as it exits (`net/atom.cljc`). Inside `swap!`'s function the value is slab-backed too, and must
not escape (see the 0.9 limitation on `swap!`'s return value in
[api-guide.md](api-guide.md#known-limitations-in-09)).

**Build eve collections inside `swap!`.** A collection such as an int-map, sorted map or RRB vector allocates where
it is built: in the running swap's domain, or else in this process's own slab. Storing one built elsewhere is
refused: "An Eve value allocated in a different slab domain cannot be put in this one; build it inside swap! (or with
the atom's domain sio, eve.atom/atom-sio)" [ran].

## Many processes on one domain

Run one script in two processes on the same path:

```clojure
;; counter.cljc — run it in two processes at once, on the same path
(require '[eve.alpha :as e])

(def path (first *command-line-args*))
(def c (e/atom {:id :demo/counter :persistent path} {:n 0}))
(dotimes [_ 200] (swap! c update :n inc))
(println @c)                                     ; the last process to finish prints {:n 400}
```

```bash
cd eve
bb counter.cljc /tmp/demo/db & bb counter.cljc /tmp/demo/db; wait
```

Ran with two babashka processes and with one JVM process plus one babashka process, started together on one fresh
path. The process that finished last printed `{:n 400}`, and a later reader saw `{:n 400}` [ran]. Every host in
`hosts.edn` uses the same on-disk format.

How writers coordinate:

- **Hosts with hardware atomics on a mapped file** (the JVM, Node through eve's N-API addon, ClojureCLR, basilisp,
  jolt, clojerl, glojure) CAS the atom's root pointer: lock-free — except a write that stores an existing piece at a
  second place (it raises a count, `eve.tally`): that write takes the domain's exclusive hold by CAS and waits for
  `ROOT_INFLIGHT` to drain (`with-held-write*`).
- **babashka** has no atomic read-modify-write on a mapped file. Its region (`adapters/region/jvm-nio-lock`) takes a
  `FileChannel` byte-range lock, and it writes under the domain's **exclusive hold**. The lock-free hosts count each
  write into `ROOT_INFLIGHT` and back off while `ROOT_HOLD` is set (`atom.cljc:178-295`). babashka is a full
  participant; its writes exclude the others' while they run. **One caveat for 0.9**: a lock-free process killed
  inside a write never takes its count back out of `ROOT_INFLIGHT`, and the next write that takes the hold — any
  babashka write, or any host's write that raises a tally count — then holds the domain waiting for it for ever,
  every other writer waiting behind the hold (measured for babashka). Where a
  lock-free writer of a shared domain can die — a crash, a `kill -9` — let babashka read the domain and
  write it through a gateway (`eve.net.gateway`, a network atom), as `capstone/eve-media` does.
- **Worker slots.** Each process that opens a domain claims one of 256 worker slots (`MAX_WORKERS`,
  `data.cljc:294`) and writes a heartbeat into it every 10 s (`atom.cljc:414`). A slot whose heartbeat is older than
  30 s (`HEARTBEAT_TIMEOUT_MS`, `data.cljc:314`) is stale: its pinned epoch no longer holds back reclamation, and a
  hold it left behind is cleared.

How a write reclaims the blocks it superseded is the subject of [memory-model.md](memory-model.md).

## Not in 0.9

- **Watches and validators.** No eve atom or domain implements them; `add-watch` on one throws.
- **`atom-domain` options.** `:sab-size` and `:max-blocks` (0.1.0) are gone; the function accepts options and reads
  none.
- The 0.1.0 SharedArrayBuffer atom (`eve.shared-atom`) is no longer what `e/atom` returns.
