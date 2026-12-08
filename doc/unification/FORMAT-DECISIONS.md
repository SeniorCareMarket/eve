# EVE on-disk format — the decisions the unification made

Status authority for the bytes every host writes and reads. The protocol
oracle is the coop scenario (`test/coop/`: its round-trip and contention
scenarios run the JVM, Node, bb and the wasm host on one set of files):
`.slab0–.slab6`, `.slabN.bm`, `.root`, `.rmap` and the CAS protocol stay
byte-compatible. Every addition below lives in bytes that were zero before.
Dates are US Eastern.

## 1. The root header: the exclusive-hold words (2026-10-15)

`eve.deftype-proto.data` `ROOT_HOLD_OFFSET` 24, `ROOT_INFLIGHT_OFFSET` 28 —
two i32 words in the 64-byte `.root` header that every earlier writer left
at zero.

A host whose root region has no atomic read-modify-write takes part in the
CAS protocol through them. Measured on babashka 1.13.226 (JDK 25.0.4):
`java.lang.invoke.MethodHandles` does not resolve (so no VarHandle CAS),
`sun.misc.Unsafe` has no reachable methods, `MemorySegment/ofBuffer` does
not resolve, `AtomicIntegerArray` is absent. What bb has is `MappedByteBuffer`
plain loads and stores, `FileChannel.lock` (released by `.close`), and a
lock-prefixed `AtomicInteger.incrementAndGet` that serves as a full fence.

* A **lock-free host** (VarHandle, Node's native addon, Atomics) brackets
  every write to the domain — a swap attempt, a worker-slot claim, an atom
  slot claim — with `-add-i32!` on `ROOT_INFLIGHT` before and `-sub-i32!`
  after. Having added, it loads `ROOT_HOLD`; if the hold is set it subtracts
  again, waits for the hold to clear, and retries.
* A **lock-only host** takes an exclusive byte-range file lock on the four
  bytes at `ROOT_HOLD` (serialising against its own kind; POSIX record locks
  are per process, so an in-process lock guards its own threads), stores
  `1 + its worker slot` into `ROOT_HOLD` (the store is fenced), waits until
  `ROOT_INFLIGHT` reads 0, runs its whole write with plain loads and
  stores, and stores 0. A joining participant that has no slot yet holds
  with `HOLD_JOINING` (257).
* Why it is correct: both sides write their word with a full fence before
  reading the other's, so of any lock-free write and any held write, at
  least one sees the other and yields; the lock-free side yields by
  subtracting and waiting, so the two never wait on each other.
* A dead holder: a hold whose holder's heartbeat is `HEARTBEAT_TIMEOUT_MS`
  (30 s) old, or a joining hold watched that long, is cleared by the waiter
  with a CAS.
* Cost to a lock-free host: two atomic adds and one load per write — on
  the `.root` header line, which the epoch counter already shares.
* The gap: a participant that implements neither word races a lock-only
  participant and nothing else. At the time of writing `vs.eve-disk` (the
  wasm host) is such a participant; it must add the two words to share a
  domain with bb. It is already safe with the JVM and Node, whose root CAS
  is unchanged.

MEASURED 2026-10-15: the coop scenario's `contention-bb-only`
(4 bb processes) and `contention-eve-only` (2 JVM threads + 2 Node + 2 bb
processes), unpatched eve: 0 failures; see UNIFICATION-REPORT.md for the
tally.

## 2. Flat collections: tags 0xED, 0xEF and 0xEE, in canonical order

A value that is a collection is written either as a pointer to a slab
collection (tags 0x10 map, 0x11 set, 0x12 vector, 0x13 list, 0x1C array) or
flat, self-contained in its bytes:

    FLAT_MAP  [0xEE 0xDB 0xED][count:i32LE] ([k-len:i32LE][k-bytes][v-len:i32LE][v-bytes])*
    FLAT_SET  [0xEE 0xDB 0xEE][count:i32LE] ([e-len:i32LE][e-bytes])*
    FLAT_VEC  [0xEE 0xDB 0xEF][count:i32LE] ([e-len:i32LE][e-bytes])*

The flat tags are the header type-ids of the slab collections they mirror
(`EveHashMap-type-id` 0xED, `EveHashSet-type-id` 0xEE), with 0xEF for a
vector — the format's own history: the JVM codec (`eve.mem`) has written
sets as 0xEE since its flat encoding existed (`TAG-FLAT-SET`), and
`vs.eve-disk` writes 0xEE. The CLJS codec (`eve.deftype-proto.serialize`)
wrote a set inside a flat collection as a 0xEF vector and could not read
0xEE at all (round 2, K1: Node read a set key as nil). That was a gap in
the CLJS codec, not a second design; the asymmetry is fixed on the CLJS
side.

**Canonical order.** A flat set's elements are written in ascending order
of their encoded bytes, and a flat map's entries in ascending order of their
encoded key bytes — unsigned, lexicographic, a shorter prefix first
(`eve.deftype-proto.data/compare-bytes`, one definition for every host). Two writers that encode the same value produce the
same bytes, so the same key bytes and the same hash, on every host. Before
this, each writer used its own iteration order (round 2, K3: the JVM wrote
`#{1 2 3}` as `1 3 2`, VS as `2 3 1`, and neither could find the other's
set key). A reader accepts any order.

## 3. Keys: a collection used as a key is flat on every host

A HAMT entry's key bytes are what the map hashes (`key-hash`, the int32 fold
of XXH3-128 over the bytes; Murmur3_x86_32 until 2026-12-08) and compares. They must therefore be a pure
function of the key's value. The JVM and bb codec encoded a collection key
flat; the CLJS codec encoded it as a slab pointer, so a Node-written vector
key could be found by nobody, Node included (round 2, K1). Keys are flat on
every host now; a collection used as a value is still a pointer (lazy,
shared, path-copied).

A set's elements are keys in the same sense: the set hashes and compares
their bytes. The CLJS codec encoded them through the value encoder (a
nested collection became a pointer) and so did the JVM codec (`eve.set`
called `value+sio->eve-bytes`), so `#{[1 2]}` could not find its own element
on either host. Fixed on both: `eve.set` encodes elements with the key
encoder (`serialize-key` / `value->eve-bytes`) on every host.

## 4. Scalars (unchanged, now pinned by fixtures)

    0x01 false · 0x02 true · 0x03 int32 LE · 0x04 float64 LE · 0x0F int64 LE
    0x05 string ≤255 bytes [len:u8][utf-8] · 0x06 string [len:i32LE][utf-8]
    0x07/0x08 keyword short/long · 0x09/0x0A ns-keyword short/long
    0x0B UUID (16 bytes, big-endian) · 0x0C symbol · 0x0D ns-symbol
    0x0E date (float64 ms) · 0x14 character [utf16:u16LE] (2026-10-16: the
    JVM had no encoding for one; the fixture row `\a` pins it on the JVM, bb
    and VS's eve participant, which reads and writes it too.
    2026-10-23, decided on D7: a char is a distinct scalar on every
    host, and char and string never normalize into each other over round
    trips. Text denotes a char with the tagged literal #char "a": the JVM
    reads a java.lang.Character; ClojureScript, which has no char type,
    reads the codec's EveChar — a value equal only to a char of the same
    code, hashed by the HAMT hash of the char's key bytes, and printing as
    #char "a", so read ∘ print holds there too. ClojureScript's \a stays
    the one-character string "a", and a char key and the string of the
    same code are distinct keys in one map. The fixture row for #char "a"
    carries the same bytes as the `\a` row and runs on ClojureScript too)

A symbol's name and namespace each carry a one-byte length (tags 0x0C/0x0D
have no long form): a segment past 255 UTF-8 bytes has no encoding, and both
codecs refuse it (they wrote `len mod 256` before — corrupt bytes on every
host, seam map L-40). The fixture suite pins the refusal.

An integer in `[-2^31, 2^31)` is int32, else int64. A CLJS number is a
double: an integral double and `-0.0` go out as int32 and an integer past
±2^53 as float64 (round 2, C2) — that is the host's number model, not the
format; the fixtures pin the bytes each host must write for the values it
can represent.

Atom names in the registry are hashed with FNV-1a over the name's UTF-16
code units masked to 8 bits (`eve.atom/fnv-1a-hash`) on every host; the
wasm host must match. For ASCII names this is FNV-1a over the bytes.

## 5. The fixture suite

`eve/test/eve/fixtures/eve-bytes.edn` holds `{:value v :bytes "hex" :note
…}` rows: the value and the bytes every host must write for it (and read
back). `eve.eve-bytes-fixture-test` (a `.cljc`) runs them on the JVM
(`clojure -M:jvm-test`), on bb (`bb -cp src:<hosts.edn :bb roots>:test -e "(require
'eve.eve-bytes-fixture-test) (clojure.test/run-tests
'eve.eve-bytes-fixture-test)"`) and on Node (`node target/eve-test/all.js
fixtures`). A host that cannot represent a value (bb/JVM have no typed
arrays at the codec level; CLJS has no int64 past 2^53) skips that row by
its `:hosts` set, and the skip is counted and printed.

## 6. The HAMT trie index: bits of the hash's 32-bit pattern (2026-10-16)

A map or set node at shift `s` indexes its children by `mask-hash`: bits
`[s, s+5)` of the key hash's **32-bit pattern**, so the last level (shift 30)
has two bits — slots 0–3 — on every host (`eve.hamt-util/mask-hash`, pinned
by `test/eve/hamt_util_test.cljc` on the JVM, bb and Node).

Measured before this decision (box 3, `ports/` at `1fb9cbca`): the `:clj` arm shifted the
hash as a sign-extended long, so at shift 30 a negative hash read three
sign bits as well. `(mask-hash -430950298 30)` was 31 on the JVM and bb and
3 on the CLJS arm (nbb) and in VS's eve participant (`vs.eve-disk`, whose
namespace compiles under 32-bit bit rows; measured 2026-10-16, pinned by
VS's `test/vs/eve_disk_test.vs`). The wasm kernel's own HAMT
(VS's `src/vs/kernel/wasm/hamt.vs`) indexes a 16-byte digest, not this hash.
Two keys reach a shift-30 node when their hashes share their low 30 bits —
the int keys 371 and 53312 do (hashes 642791526 and -430950298) — and a
map `{371 :A 53312 :B}` written by the JVM answered `nil` for 53312 when
read with the CLJS arm's `mask-hash` (simulated on the JVM: the CLJS build
cannot be compiled on that box). By the birthday bound a map of about
46 000 keys holds such a pair on average. Every shallower level (shift
0–25) was already identical on every host.

**Decision:** the 32-bit pattern, which is what CLJS and VS's participant
already do and what a 32-bit hash means. The `:clj` arm masks the hash to
32 bits before shifting.

**Compatibility:** a JVM- or bb-written map or set that holds a shift-30
node with a negative-hash key, written before this change, keeps that key 28
slots up (30/31 for 2/3). Every host reads, replaces and removes it there:
`eve.hamt-util/node-bit` resolves the bit in an existing node — the 32-bit
pattern's slot, or, at shift 30 for a negative hash when that slot is empty
and the one 28 up is set, that one — and a new key takes the pattern's slot.
CLJS, the JVM and bb use it through `map.cljc` and `set.cljc`, VS's
`vs.eve-disk` has its own `node-bit`, and the Clojerl port carries it.
Measured 2026-10-16 with the pre-fix `:clj` arm writing `{371 :a 53312 :b}`:
without `node-bit` the JVM's `get` of 53312 was `nil`, `conj` added a second
53312 to a set, and VS's `get-in*` answered `nil` while its `assoc-in!` left
a map of header count 3 holding 53312 twice; with it, every read finds the
key and every write keeps one entry (`test/eve/jvm_legacy_index_test.clj`,
the `node-bit` rows of `hamt_util_test.cljc` and of
VS's `test/vs/eve_disk_test.vs`). Nothing else moves: hashes are unchanged
(the 54 fixture rows pass), and every node at shift 0–25 is laid out as
before.

## 7. eve-deftype type ids: from the type's name (2026-10-16)

An eve-deftype instance's block starts `[type-id:u8][name-hash:u24 LE]`,
and the type-id byte is also the pointer tag that names the type inside a
serialized value (`[EE DB type-id offset:i32]`). Both come from the type's
namespace-qualified name (`"my.ns/MyType"`), through `hash`, which Clojure
and ClojureScript define alike for a string (measured 2026-10-16: the same
values on the JVM, bb and nbb):

    type-id    0x40 + (hash key) mod 173      0x40–0xEC
    name-hash  (hash key) & 0xFFFFFF          header bytes 1–3

`eve.deftype.registry/type-id-of` and `name-hash-of`. Before this, type ids
counted up from 64 in load order, so a process that loaded its types in a
different order, or loaded different types, gave the same type a different
id. `eve.deftype.type-id-test` asserts the ids as literals on every host.

173 values are few: two types can share a type-id (the test's Grape and
Apricot do). When a value is read back, the shared type-id's constructor
reads the block's name hash and calls that type's
(`eve.deftype-proto.serialize/register-deftype-constructor!`). A type-id
held by one type in the process skips that read. Two types in one process
that share both the type-id and the name hash are refused at expansion
(`claim-type-id!`).

0x00–0x3F stay eve's pointer and fast tags, 0xED–0xEF the HAMT map and set
headers and the flat vector, and 0xF0–0xFF are reserved (§9: a runtime's
process-private block kinds). Header bytes 1–3 were padding before this
change.

## 8. The numbers past a fixed width: BIGINT 0x16, RATIO 0x17, BIGDEC 0x18 (2026-10-18)

VS's values
include big integers, ratios and big decimals, and eve had no bytes for them
(the JVM codec threw `unsupported type`; ClojureScript's wrote empty bytes, a
value read back as `nil`). Three tags, each a format fact pinned by
`eve-bytes.edn` rows:

    BIGINT  [0xEE 0xDB 0x16][len:u32LE][two's complement, big-endian, minimal]
    RATIO   [0xEE 0xDB 0x17][len:u32LE][numerator][len:u32LE][denominator]
    BIGDEC  [0xEE 0xDB 0x18][scale:i32LE][len:u32LE][unscaled]

A big integer's bytes are those of `java.math.BigInteger/toByteArray`:
two's complement, most significant byte first, the fewest bytes that hold the
sign (0 is `[00]`, 128 is `[00 80]`, -129 is `[ff 7f]`).

**Canonical by value, because a key's bytes are a function of its value (§3).**
The rule is Clojure's own equality, measured on the JVM 2026-10-18:
`(= 5 5N)` with one hash, `(= 1.5M 1.50M)` with one hash, `(= 0M 0.0M)`; but
`(= 1 1M)` false, `(= 1/2 0.5)` false. So:

* An integer is written by its magnitude, whatever its host type: INT32 in
  `[-2^31, 2^31)`, INT64 in `[-2^63, 2^63)`, BIGINT past that. `5N` is
  `eedb0305000000`, the bytes of `5`; it reads back as the host's fixed-width
  integer. A BIGINT reads back as the host's big integer (`BigInt` on the JVM
  and bb, `int` on basilisp, `BigInt` in JavaScript).
* A ratio is in lowest terms with a positive denominator (Clojure keeps it so;
  a ratio whose denominator is 1 is an integer and never a RATIO).
* A decimal's trailing zeros are stripped down to scale 0, and a negative
  scale is raised to 0: `1.50M` writes `1.5M`'s bytes, `1E+2M` writes
  `100M`'s, zero is unscaled 0 at scale 0.

**Hosts.** The bytes are laid out by the codecs; what a host's numbers are is
its `eve.encoding` adapter's (`big-integer?`, `integer->twos`,
`twos->integer`, `ratio?`, `ratio-parts`, `make-ratio`, `bigdec?`,
`bigdec-parts`, `make-bigdec`), so shared code names no host. The JVM, bb and
jolt have all three (`clojure.lang.BigInt` / `java.math.BigInteger`,
`clojure.lang.Ratio`, `java.math.BigDecimal`); basilisp has all three (`int`
past 64 bits, `fractions.Fraction`, `decimal.Decimal`); ClojureCLR's adapter
has all three (written, not run on this box); clojerl has big integers only.
ClojureScript writes and reads a JavaScript `BigInt` by the same magnitude
rule and has no ratio or decimal. A host without the number refuses its bytes
loudly on read — never a double — and its rows are skipped by `:hosts`
(counted). `eve.net.codec` (the wire, the kernel's own format) still refuses
all three (`:unencodable`), as `vs.eve-disk` does: neither is this format.

## 9. References: tag 0x15, and 0xF0–0xFF as process-private block kinds (2026-10-18)

EM5's EVM-11c / EVM-11c′. A value eve has no bytes for — a fn or closure, a
regex, a var, a volatile, an atom, a host object — is stored **by reference**:

    REF  [0xEE 0xDB 0x15][realm:u32LE][handle:u32LE]

The handle names the value in this process's reference table
(`eve.deftype-proto.serialize`: `ref->handle!`, `handle->ref`); one object is
one handle, looked up by identity under the host's identity hash
(`eve.process/identity-hash`: a host object may answer no hash of its own —
basilisp's volatile — or an equality of its own). The realm is 32 random bits the process draws once
(`eve.process/random-bytes`), so another process's handles are refused, never
misread as this one's; a handle this process never issued is refused too. A
reference reads back as the same object, by identity, in the process that
wrote it — a sorted map's comparator (EVM-11a) rides this way. The bytes are
process-local by definition, so no fixture pins them; the layout is pinned by
`eve.reference-tag-test`. A referenced value lives as long as the process: eve
memory may hold its handle anywhere, and nothing can know when the last copy
goes.

**Never in a shared domain (C3).** A shared domain is one whose files another
process maps — an mmap domain (`eve.deftype-proto.alloc/shared-domain?`: a
`JvmSlabCtx` with file paths; ClojureScript's module slab while it holds an
mmap domain's files). Writing a value that holds a reference into one throws,
in every position: a value written with that domain's slab I/O, a key or
element at any depth of a host collection written there (the codec binds
`*shared-write*` around that write, and the key encoder, which takes no slab
I/O, refuses through it), and a reference encoded while the running `swap!`'s
domain (`d/*domain-sio*`) is shared. `eve.net.codec` refuses a reference as it
refuses anything without an image. Before this, the JVM codec threw for these
values everywhere and ClojureScript's wrote empty bytes (a value silently
read back as `nil`).

**0xF0–0xFF as the first byte of a slab block** are reserved for a runtime's
own block kinds (VS's: its closures' captures, its argument vectors —
`process-private-kind?`), never written to a shared domain. eve assigns none:
its type ids are 0x40–0xEC (§7), its headers end at 0xEF.

## 10. Big values out of line: tag 0x19 (2026-10-18)

Measured 2026-10-18: an `assoc` into a 500-key map whose values are 1 KB strings costs eve 1.52× its small-value
figure on the JVM (a replace 2.31×) — every path copy copies every sibling's inline bytes — while the kernel's is
flat (~80 µs either way: its values are out of line), and eve on VS cannot run the 1 KB rows at all. So a map
entry's value whose encoding is longer than 64 bytes is written **out of line**:

    VALUE_BLOCK  [0xEE 0xDB 0x19][block:i32LE][len:u32LE]   → a scalar block [0x01][EVE bytes, len of them]

The node holds the 11-byte pointer; a path copy copies it, never the value. The block is an ordinary scalar block
(type-id 0x01, the layout an atom's scalar root already has); the pointer carries the length, so a block of the
overflow class (whose size the slab header does not give) reads back exactly. 64 bytes keeps a short string, a
keyword, a number and a small flat collection inline (a read with no second block). Keys stay inline: their bytes
are what the HAMT hashes and compares. The threshold is a format fact — every host decides it the same way, on the
same canonical encoding.

**Reclamation is the walk's, and it is not here yet.** A superseded value block is freed by the retire walk's
data-value arm — VSv1's "a scalar value block that changed is a superseded leaf" (VS's `docs/memory-model.md`
§THE WALK) — which eve's walk lacks (EVM-1, EM2's work: the diff functions are EM2's files). Until that arm exists
the writer is not wired into `encode-val`, because every overwrite of a big value would leave its block behind; the
codecs read 0x19 on every host, and the writer is `eve.codec/encode-val-out-of-line`. EM2's arm and the one-line
switch of `encode-val` to it land together.

## 11. The tally: the count on the block's descriptor row (2026-10-22)

The tally rule: every holder of a block is counted, and a block is freed only
when its count reaches zero. The count lives on the block itself — as decided, confirmed
2026-10-22: the descriptor table has a region showing whether a block was used; inc/dec how many members
(holders) it has there; at zero it's unused and freed. This supersedes the count-pages design this section first
recorded (a directory rooted at byte 32 of the `.root` header, 512 u16 counts to a page): that word is retired
with it — reserved, never written, and a domain whose header carries one has it ignored. `eve.tally`; the memory
model's statement is VS's `docs/reclaim/atom-domains.md` §0.

* **Where.** Every block of a bitmap class has a descriptor: eve's 28-byte row, the same row as class 6's
  coalescing table and the ValueScript kernel's. The count is the u32 at +8 (the row's DATA_LENGTH word, which
  nothing read): 0 unused, −1 held forever (a permanent root's), −2 claimed by a flush, −3 saturated (kept from
  then on). The count's flags ride the LOCK_OWNER word at +20: bit 0 is the coalescer's lock, bits 1–8 the
  count's. Every change is one CAS on one word of the block's own row; a free resets the freed block's row.
  Heap and SAB slabs carry the table between the bitmap and the data; an mmap domain carries it in a
  `{base}.slabN.desc` file beside the `.bm` (a domain written before the tables opens with a virgin, all-zero
  one). Class 6's rows are its coalescing descriptors.
* **Who counts.** A store counts what it stores (`eve.tally` hold!/drop!/store!): an atom slot holds its new root
  before the CAS that publishes it and lets the old one go after; a reference an eve-deftype writes in place is
  counted by the store rule (the new reference held, then the old let go); every block a dropped value held is
  let go in turn. A hold descends only through blocks it newly counts — reaching a parent node you walked the
  branch, so you know it's not at 0 members. Same-domain references are tallied; a cross-domain plain reference
  is an error (`$` materializes a crossing).
* **Freeing.** Never on the spot: a block whose count reaches 0 is parked on its domain's zero queue under the
  epoch, and the flush frees it once no pinned reader can see it, claiming it by CAS (0 → −2) so a hold racing
  in is refused.
* **The gap.** A participant that does not read counts frees a piece another place still holds when it drops one
  of its places. A domain shared with one must not hold a piece at two places. (The wasm participant counts
  through `eve.tally` — `eve_disk.vs`'s hand-copy walk is deleted.)


## 12. The atom slot table grows: root words 20 and 36 (2026-10-24)

The requirement (2026-10-24): "at least tens of thousands … the more the better … make
that so and ensure it's fully scalable." The named-atom registry at slot 0 was already a map (name → slot, path-copied
under CAS, unbounded); what bounded a domain to 256 atoms was the slot table: 256 × 8-byte slots laid out in the
`.root` header (`ATOM_TABLE` 6272, `MAX_ATOM_SLOTS` / `MAX_ATOMS` 256, the claim throwing "no free atom slot").

* **Where.** Slot *i* lives at `ATOM_TABLE + 8 i` for every *i*: the 256 the header holds are followed, past
  `ROOT_BYTES` (8320), by as many as the `.root` file holds. Nothing else in the file moves.
* **Root word 20** (`ROOT_ATOM_TABLE_CAPACITY`, written 256 by every earlier writer) is the capacity: the number of
  slots the file holds. A claim that finds every slot below it taken doubles it by CAS (cap → 2 cap); the writer whose
  CAS won extends the file to `ATOM_TABLE + 8 · 2 cap` bytes; a writer whose CAS lost, and any participant that reads a
  capacity past its file's size, extends to the word's value. The bytes a file gains are zero, and a **zero ptr word is
  a slot never claimed: free** (NIL −1 is an atom holding nil, CLAIMED −2 a claim in flight). A domain written before
  this decision reads as capacity 256 and grows on its first claim past it.
* **Root word 36** is the next-free hint: a claim starts its scan there and stores *i* + 1 after claiming *i*. It is a
  hint, never a bound: a stale value only costs a scan, and 0 reads as 1 (slot 0 is the registry).
* **Bounds.** The format's bound is the file system's (the on-disk domain's 4 PiB: 2^49 slots). Each participant maps
  the root through a window: eve-disk's is `VS_EVE_ROOT_MB` (1 MiB by default, 130,000 slots; a claim or a read past
  the window throws, naming the variable), as a class's is `VS_EVE_WINDOW_MB`.
* **Who.** VS's `src/vs/eve_disk.vs` (`claim-atom-slot!`, `grow-slots!`, `ensure-root-capacity!`, `slot-capacity`) and
  `eve/src/eve/atom.cljc` / `deftype_proto/data.cljc` (`claim-atom-slot!`, `init`) — the same words, the same
  formula; `test/coop-atom` is where the participants prove they agree. Since §13 (2026-12-02) eve makes no new slot: every atom it makes is a block, and
  its `claim-atom-slot!` is gone; it still reads and writes slots 1–255 of a domain that has them. ValueScript's
  participant likewise since its §13 port (`src/vs/base/atom.vs`, was `eve_disk.vs`: `claim-atom-slot!` and
  `grow-slots!` gone; every slot its domain's capacity names stays readable and writable).

## 13. An atom is a block: tag 0x21 (2026-12-02; built 2026-12-02 on `claude/cool-knuth-wto9wc` — see *As built* at the end)

The operator (2026-12-01/02 ET), verbatim: "What if we let you — when you create an atom within another atom (unless
specifying a new atom domain) — we let you store that 8 bytes in the actual atom. And the root pointer and everything
else would be stored in the blob store with everything else. That we can store infinitely many. And the idea of
storing atoms in atoms and passing them around between each other becomes more fluid. We need to ensure we don't
break things though... We don't allow pointers to leak between domains." · "If … a user … does `(e/atom ::blah
{:stuff :k})` … It's being kept alive by a slot in the default atom domain. So those are kept alive forever." ·
"'ephemeral atoms' that have no id, we could open the option of gc'ing those … they would die when the host gc lets go
of them, unless you store them in some atom in some domain somewhere, that keeps them alive." · "Atom value references
will live in atoms like other references and be allocated and reclaimed the same ways and nothing needs special
treatment."

Why: §12's table lives in the `.root` header, and eve's participant opens that header at a fixed 8,320 bytes
(`ROOT_BYTES` = `ATOM_TABLE_START` + 256 × 8): 255 atoms a domain (MEASURED 2026-12-01 on `main`'s code: the 256th
`(e/atom v)` throws "mmap-atom: no free atom slot"). §12's growth landed in VS's `eve_disk.vs` only.

* **The block.** An atom is a slab block of its domain, allocated where the atom is created (the bound swap's domain,
  else the default heap domain in process): `+0` u8 `0x21` (the block kind, at byte 0 as every eve block's header
  tag), `+4` i32 the root pointer — the CAS target a slot's bytes 0–3 are today (NIL −1 an atom holding nil), `+8`
  u32 the FNV-1a hash of its name (0 anonymous), `+12` reserved. One class-0 (32-B) block.
* **The reference.** `[0xEE 0xDB 0x21][block:i32LE]`, a slab pointer like a map's or a deftype's: it is one of the
  domain's pointers, so the store's same-domain check refuses it in another domain's value (no pointer leaks between
  domains). Read, it answers the atom (a handle over the domain and the block), never its value.
* **The tally.** A new kind, `:atom`: an atom block references exactly one thing, its root (by the root's own header
  tag, as an atom slot's root is read today). It is held like any block: by each value that references it, by the
  registry for a named atom, by the host object for an anonymous one (one count, dropped when the host GC collects the
  handle — eve.gc, the adapters every host has). At 0 it is parked and flushed as any block; its flush drops its root.
* **Writes.** `swap!` / `reset!` / `compare-and-set!` on a block atom are the slot protocol on the block's `+4` word:
  the new root held before the CAS, a won CAS drops the old root, a lost one the new; pins are the domain's.
* **Names.** A named atom is a block the registry (slot 0's map, already unbounded) holds: name → `0x21` reference.
  The registry keeps it alive for good. Slots 1–255 of an existing domain stay readable and writable as they are;
  every atom created after this is a block. Nothing bounds the count but the slab.
* **The commit log.** A block atom's commit is an in-place CAS into a block its writer did not allocate, so its record
  names the block offset where a slot commit names the slot (a delta keyed by block); recovery replays it onto the
  block's `+4` word. The anchor's atom table keeps slots 0–255 only.
* **ValueScript.** `eve_disk.vs` reads and writes `0x21` and swaps through blocks, the same words; `test/coop-atom`
  proves the two agree.

**Change list (rule 22: frozen before the build).**
1. `deftype_proto/serialize.cljc`: `FAST_TAG_ATOM 0x21`; every host's codec (byte-array, js, jank, squint, vs…)
   encodes an atom handle as the reference and decodes the reference as a handle.
2. `eve.atom`: an atom block (create, read root, CAS root); `MmapAtom` over a slot or a block; `e/atom` creates a
   block — named: registered in the default heap domain (in process) or the disk domain; anonymous: held by the host
   object through eve.gc; created inside a swap: in that swap's domain.
3. `eve.tally`: the `:atom` kind (`refs` = its root), in `kind-of-tag`, `readable?`, the flush.
4. `eve.jlog`: the block-keyed delta record; recovery.
5. Tests, every host this box runs and ClojureCLR via Perf-C: 100,000 named in-process atoms in one domain; the
   operator's case (`(swap! b conj (first (:maps @a)))` shares, does not throw); an atom stored in an atom, held and
   freed by counts; an anonymous atom freed after the host GC; an atom refused in another domain's value; a disk
   domain's block-atom commit recovered after a kill; a domain with slot atoms opened and written by this build.
6. Docs: atom-domains.md, architecture.md, api-guide.md, data-structures.md, CHANGELOG.

**As built (2026-12-02 ET; eve `claude/cool-knuth-wto9wc` off `release/eve-view-type` 5fd292e).** Items 1–6 of the
change list; ValueScript's side (item 7 of the plan) is its `vs.base.atom` (was `eve_disk.vs`), the last bullet below.
Where the build fills in what the list above left open:

* **The block's bytes.** `+0` is written as the i32 `0x00000021` (bytes 1–3 zero); `+12`…`+31` are written 0. A block
  is made by `create-block-atom!` (`src/eve/atom.cljc`): every field written, one count taken (the registry's for a
  named atom — the creation's count is let go once the name's `0x21` reference is in the registry's map, which then
  holds it — or the handle's for an anonymous one), then the initial value swapped in.
* **The loc.** `MmapAtom [domain-state atom-slot-idx gc-token]`: a slot index ≥ 0, or a block as `(- -1 block)`;
  `ptr-cell` answers the root word's `[region off]`, computed per access.
* **Handles.** A handle read out of a value (the `0x21` constructor) of an anonymous atom holds a count of its own
  while the host keeps it (`counted-handle`): a handle outlives the read it was made in, and the atom must not be
  freed under it. A named atom's handles hold none (the registry holds the block for good). Where the host has no GC
  hook (`eve.gc/available?` false) an anonymous atom's count is never let go: it lives as long as its domain.
* **The no-leak rule.** The codecs' same-slab check refuses another slab's atom; a swap attempt's own domain is
  checked as well (`*store-domain*`), for a host whose in-process domains share one slab (ClojureScript's module
  slab). A slot atom (slots 1–255) is never a value: storing one is refused by name. On ClojureScript each
  in-process domain has its own slab I/O identity over the shared module slab (`DomainSlabIO`, an `IWrappedSio`:
  `sio-root` stops at it, `domain-root` reaches the module slab), so a value of another domain is told apart as on
  every other host: a view of it stored here is copied, a persistent value of it refused (`eve.domain-isolation-test`;
  before, both shared the other domain's blocks, 2026-12-02).
* **Delivery.** A read answers an atom as its handle (`eve.view/wrap`, `d/eve->clj`, `deliver-flat`); the packer
  refuses one (`:eve.flat.chunk/atom-ref`: it does not cross an IO edge), so a deref whose value holds an atom is
  delivered as host data whose atoms are their handles. The `0x21` constructor finds the handle's domain by the read
  that decodes it (`*reading-domain*`), the swap running, else the slab's open domain; on ClojureScript, whose
  in-process domains share the module slab, a view carries its read's domain and binds it for each access.
* **The commit log.** A block atom's commit is an ordinary redo commit (one device flush); its delta's slot word is
  `(- -1 block)` (negative: the anchor's fold skips it). A block atom's making on a journaled disk domain is a COMMIT
  keyed by the block (old CLAIMED −2, new NIL) whose redo is the block's 32 bytes, durable before use (on a durable
  domain without a log, the block is forced). Recovery sets a block's `+4` to its delta's new, in log order, only
  after its newest making record and only where the block still reads as that atom (`replay-block-delta!`).
  Every ANCHOR also states each live block atom's word (`BLK1` after the request ids: `[loc root hash]` each), and
  recovery lays those words down before the prefix replays, so a word no prefix delta names is the anchor's, never
  one a commit past the prefix left in the slab (`doc/jlog-redo-spec.md` §2; closed 2026-12-02).
* **ValueScript** (`vs.base.atom`, ValueScript `claude/cool-knuth-wto9wc` 787ae757a5, 2026-12-02 ET). Its participant
  resolves a registry entry that is a `0x21` reference (a slot index still resolves to its slot), derefs and swaps a
  block atom through its `+4` word with the slot protocol, makes every new atom a block as `create-block-atom!` does —
  named, or anonymous (`new-atom`; a host with no GC hook, so the maker's count is kept) — reads a `0x21` in a value,
  or an atom block that is a root, as the atom's handle of the reading domain, and writes a handle back, refusing a
  slot atom, another domain's atom, and an atom as a key or a set element. Its tally walk is ValueScript's vendored
  eve.tally (eve 0.9.3.2), which has no `:atom` kind: an atom as another atom's whole value is counted either way (the
  root's hold is one increment of a counted block), but a `0x21` written inside a collection is refused by name until
  ValueScript re-vendors this tally and re-mints its eve records (a landing step there, its docs/procedure.md §1.5).
  Until then a collection that participant frees lets none of its atoms go (a leak), and a node it path-copies hands
  its atom references to the copy uncounted — exact while the node has one holder; for a node another value shares,
  eve's free of it can let the atom go once more than it is held. It writes no jlog record, for a block atom's making
  or commits as for a slot's: on a journaled domain a recovery (an open no live process holds) replays the log's view
  over them. `test/coop` (`coop.orchestrator/an-atom-in-an-atom-across-eve-and-wasm`) is where the two agree.
