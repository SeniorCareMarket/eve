# The network atom's wire

The protocol between a network atom (`eve.net.atom`, on ValueScript too: `vs.atom/at`'s `:net` rung) and a broker: the
routes, their bodies and answers, the blob formats, and the rules for the object store the blobs live in. Every client
and every broker in eve tests against it. Its executable form on eve's side is `eve.net.broker` (§3), wrapped with an
in-process object store by `test/eve/net/stand_in.cljc` and driven by `test/eve/net/wire_test.cljc` and
`test/eve/net/broker_test.cljc`. A field in `(…)` with `?` is present only when it has a value; a client reads an
absent field as nil.

## 1. Transport

* Every data-plane call is `POST {endpoint}/v1/domains/:domain-id/…` with `Authorization: Bearer <credential>` (an
  API key, or a token from signing in) and a JSON body. A missing or invalid credential is 401.
* Blob bodies in JSON (`root_blob`, `skeleton_blob`, `freelist_blob`) are base64 text.
* Blobs themselves never cross this wire: a client PUTs and GETs them at the object store by presigned URL (§8).
  A broker has no `/blob/<sha>` route.

## 2. Routes

| route | request body | 200 body | other statuses |
|---|---|---|---|
| `atoms/:a/create` | `{atom_id, initial_root_key?}` | `{status "ok", epoch}` — an existing atom answers its epoch, a new one 0 | — |
| `atoms/:a/deref` | — | `{root_key, epoch, lease_id, lease_ttl 60, root_blob?, skeleton_blob?, skeleton_sha?, freelist_sha?, freelist_blob?, root_count?, graft_sha?, read_seq?}` | 404 `{status "not-found"}` |
| `atoms/:a/cas-root` | `{atom_id, old_key, new_key, retired_keys, root_blob, skeleton_blob, skeleton_sha, freelist_sha, freelist_blob, root_count, graft_sha?, blob_keys?, read_seq?}` | `{status "ok", epoch}` | 409 `{status "conflict", current_key, current_epoch, root_blob?, skeleton_blob?, skeleton_sha?, freelist_sha?, freelist_blob?, graft_sha?, reason?}` · 403 `{status "denied", reason, detail}` |
| `release-reader` | `{lease_id}` | `{status "ok"}` | — |
| `renew-lease` | `{lease_id}` | `{status "ok", lease_ttl 60}` | 404 `{status "not-found"}` |
| `atoms/:a/watch` (WebSocket) | — | 101; pushes §6 | 400 `{error "Missing atom_id parameter"}` |
| `presign` | `{keys [hex…], mode "read"\|"write"\|"head"\|"delete", ttl?}` | `{urls {hex url…}, ttl}` | 503 `{error "Domain bucket not provisioned"}` |
| `credentials` | `{}` | `{endpoint, bucket, region, expires_in}` — never a key or a secret | 503 `{error "No bucket provisioned"}` |

An atom id is one path segment: an atom's registered name with each `/` written `%2F`. A broker may add a
`_server_timing` field to any answer; a client ignores fields it does not know.

What the key fields hold (§5): `root_key`, `old_key`, `new_key`, `current_key` and `graft_sha` are REFERENCES (a
blob's XXH3-128 address and its SHA-256 seal, 96 hex); `retired_keys`, `blob_keys`, `delta_keys` and `presign`'s
`keys` are ADDRESSES (32 hex: object-store keys); `skeleton_sha` and `freelist_sha` are the SHA-256 hex of the blob
the same message carries inline (never fetched from the store).

Semantics the shapes carry:

* **cas-root** compares `old_key` with the atom's `root_key` (`nil` = `nil` for an empty atom); an unknown atom is
  created at `old_key` and then CASed. On success the atom's `root_key` becomes `new_key`, `root_blob`,
  `skeleton_*`, `freelist_*`, `root_count` and `graft_sha` are stored, `epoch` increments by one, and each of
  `retired_keys` is queued for collection at the new epoch. A broker need not check that `new_key` is a content address
  of `root_blob`; a reader does (§7).
* **The revival guard.** An object-store key is the blob's content address (§5), so the store holds a block once and a
  later value holding the same bytes names a key a collection may be deleting: its writer's HEAD can find the block
  present just before the DELETE, skip the PUT, and land a root that reaches a hole (measured: JOURNAL-AND-NTM.md J4).
  A broker that collects answers each deref with a `read_seq` from its own sequence; a writer sends `blob_keys` — the
  blobs its new root reaches that its old root did not, the root blob and graft among them — and the `read_seq` of
  the read it was cut from. The broker refuses the CAS with a 409 (`reason "collected <key>"`) when one of
  `blob_keys` is being collected or was collected at or after that read, and with `reason "read-too-old"` for a read
  older than the collections it remembers; the writer retries from a fresh read, whose HEAD sees the absence and
  PUTs the block again. While the CAS runs its `blob_keys` are pinned (never handed to the collector), and when it
  lands they leave every retired batch still queued. A broker that deletes nothing ignores both fields; a CAS without
  `blob_keys` is not guarded.
* **deref** takes a reader lease `{lease_id, atom_id, epoch, expires_at = now + 60 s}`. A broker that collects
  retired blobs never deletes one below the lowest leased epoch. A client holding a value derived from a deref holds
  the lease (renews it before 60 s) and releases it when done.
* **403** is the broker's write policy refusing the move; a client throws and does not retry.
* **409** carries the winner's root and, when it has one, its graft (§7): a loser can retry without a second deref.

## 3. What a broker serves

A broker must serve `create`, `deref`, `cas-root`, `presign`, `release-reader` and `renew-lease`. `watch` and
`credentials` are optional: a client that finds no watch polls with deref.

eve has a broker of each kind. `eve.net.broker` is passive, as production's is: it compares root keys, stores root
blobs, keeps leases that expire (`renew-lease` moves the expiry), queues each CAS's `retired_keys` at its epoch and
hands them to an `:on-retire` hook once no lease is below that epoch (it deletes nothing itself), presigns through a
`:presign` function, and refuses with a 403 what its `:validate` hook names. Its rows sit behind a row store — in memory,
or in one eve disk atom so the broker survives a restart. It never reads a value.

`eve.net.gateway` is a member serving its own domain: it serves the required routes over the atoms of an eve disk domain, its store an object
store it presigns for (`eve.net.store`, or any S3-compatible store). It holds no blob, answers every request from the
domain's own atoms, keeps no lease past a request, and deletes nothing from the store.

## 4. The skeleton blob (`SKEL`)

Bytes: `"SKEL"` (0x53 0x4B 0x45 0x4C) · version u32 **little-endian** (2) · prior-count u32 LE · branch-count u32 LE ·
prior references · branch references, each 48 bytes: the block's 16-byte address then its 32-byte seal (§5). (Version
1, before the 2026-12-07 break, listed 32-byte SHAs; a v2 reader reads a version-1 skeleton as naming nothing.)

A writer sends one with every cas-root (`skeleton_blob`, base64, and `skeleton_sha`, its SHA-256 hex); the broker
stores it with the root, answers it on deref and 409, and pushes it on watch (§6). Its branch SHAs are the value's
BRANCH blocks, breadth first from the entries' roots: a map or set root and its HAMT nodes, walked into (the
collections they hold included); a vector's or a list's root, named and not walked into (their nodes are read as they
are used); never a value block; at most 128 references (6 KB). The swap's CHANGED PATH comes first — the blocks of the
graft's branch list (§7) this walk reaches through blocks of that list — then the rest, the top levels first, to the
cap; a reset's changed path is its whole tree, so its skeleton is the plain breadth-first one. A reader takes them in
ahead of use — one presigned GET each, the batch at once (VSv1's phase 4: every branch resident, each leaf one batch
away) — so a peer that takes a push in reads the entry the swap changed with no GET. (MEASURED before, 2026-12-07,
valuescript net_tree_test over pair a3acd7b36129c1e8: breadth first alone, a 1,000-entry map's push named 128 keys and
the changed entry's two lowest blocks were past them — `(get users "u1")` cost 2 GETs after the push.)

## 5. Keys — a blob is ADDRESSED by XXH3-128 and SEALED by SHA-256

Operator decision, 2026-12-07 (verbatim, the option chosen): "XXH3 address + SHA-256 seal — Every block is addressed
and fetched by XXH3-128, as you ruled. Each block also keeps its SHA-256 in its header, and signed claims bind the
SHA-256 of the roots. The broker checks SHA-256, so forged blocks can't pass. Costs one SHA-256 per block written."
The reason for keeping the seal: XXH3 has no adversarial collision resistance (a colliding pair is built by hand in
`apps/network-atoms/test/eve/net/route_test.cljc`), so whatever decides that a blob IS the block a root names must check SHA-256.

* **The seal** of a blob is the SHA-256 of its BODY (§7) — 32 bytes; a set root's XOR 0xEE… (§7). It is the 32 bytes
  v1 used as the key, unchanged for every block: a parent's slot image carries the child's seal (the kernel slot's
  bytes 32..63, FORMAT.md §2.1, unchanged), a graft lists seals, the kernel's SHA table and read Bloom are keyed by
  seals, and a signed claim binds the seals of the roots (aegis FORMAT.md §2.9). No digest changed at the break.
* **The address** of a blob is the XXH3-128 (default secret, seed 0; the kernel's `xxh3_128`, `eve.crypto/xxh3-128`:
  16 bytes, big-endian hi then lo) of the WHOLE STORED BLOB — body and route trailer (§7). It routes and nothing else:
  it names the object in the store, and no reader believes a body because of it.
* **An object-store key** is the blob's address as 32 lowercase hex (a domain on a shared bucket: the broker signs it
  under `<domain-id>.`, §8; the client names the bare key). A 64-hex key is v1's: a v2 client never names or serves one
  (§9).
* **A reference** is an address followed by a seal — 96 lowercase hex (32 + 64). The wire names a blob by reference
  where no parent's trailer routes it: an atom's root key (`root_key` / `old_key` / `new_key` / `current_key`), the
  graft (`graft_sha`), a skeleton entry (§4, as 48 bytes). A broker stores and compares a reference as an opaque
  string, so its CAS compares seals as well as addresses.
* **A list of store objects** — `retired_keys`, `blob_keys`, `delta_keys`, `presign`'s `keys` — holds addresses.

## 6. The watch push

`{type "root-changed", atom_id, root_key, epoch, delta_keys [], root_blob? (when its base64 is ≤ 4096 characters),
skeleton_blob?, skeleton_sha?, freelist_sha?}`, sent to every socket watching the atom after a successful cas-root. A
client may send `{type "ping"}`. A peer takes the pushed skeleton in (eve.net.atom/on-push!; ValueScript's
vs.atom/net-on-push!): the branch blocks it lacks are fetched from the store before its next deref. The broker never
serves a block: every peer fetches the blocks it reads from the store itself.

## 7. The blob wire

* **A stored blob** (every object in the store: a block, a value child, the snapshot, the graft) is
  `body ‖ routes ‖ count ‖ version`: the BODY is exactly the bytes the bullets below give for it (v1's bytes,
  unchanged); ROUTES is one 16-byte address per DISTINCT seal the body names, in first-appearance order — a block's in
  the order `eve.net.codec/child-keys` reads them (by position in the image; an inline scalar is not a seal and has no
  route), a snapshot's its collection entries' root seals in entry order, a value child's and a graft's none; COUNT
  is the number of routes, u32 LE; VERSION is one byte, 2. The seal is SHA-256(body), the address XXH3-128(the whole
  blob) (§5): the trailer is routing, outside every seal, and the address covers it, so a blob whose trailer lies is
  another object, never the honest one.
* **A stamped root** (2026-12-08, the coordinator's ruling on the aegis chat atom's root header) is a root block with
  its ExtCID v3 OWN HEADER (aegis FORMAT.md §2.1: the 256-byte header the kernel's `root-stamp!` writes — VERSION,
  FLAGS, its SHA band, PREV_ROOT, EPOCH, SPEC_ID, EVALUATOR) as a defined region of its blob:
  `header ‖ body ‖ routes ‖ count ‖ 3` — the same trailer, its kind byte 3 instead of 2, the 256 header bytes leading
  the blob. The kind byte is the whole rule: a reader learns the region from the blob itself (`eve.net.route/parts`:
  `{:header :body :routes}`; `split` answers body and routes of either kind; `header-of` the header, nil at kind 2), so
  no reader carries a header-length rule of its own. The seal is SHA-256(body) as at kind 2 — the header is OUTSIDE
  the seal (a root is stamped after it is sealed, as the kernel does: R₁ is SHA-256 of the image, and the header's SHA
  band names it) — and INSIDE the address (XXH3-128 of the whole blob), so a reference names one header. The header
  carries no trust of its own: a reader that relies on a field re-checks it (atom.broker's Coordinator re-checks every
  field — PREV_ROOT, EPOCH n+1, SPEC_ID, EVALUATOR, the SHA band = R₁ = the reference's seal — against the claim and
  its row: aegis `claim/root-header`). Only a ROOT is stamped: a root blob is named by a reference, never by a parent's
  trailer, so no child route ever lands on a kind-3 blob it did not expect (and if one did, `split` reads it). Written
  by `eve.net.atom`'s block root when its cfg names `:stamp` (the header for the new root); read back by
  `(eve.net.atom/root-header ra)` from the root blob the deref carried or the store answered.
* **A record** (2026-12-08, the coordinator's ruling on the aegis chat's attested records) is an ATTESTED record block
  (aegis FORMAT.md §2.6: a map or vector root whose digest is SHA-256(image ‖ band), the band its own header's bytes
  64..191 — EPOCH ‖ SPEC_ID ‖ GROUP_ROOT ‖ PRINCIPAL_COMMIT ‖ EVALUATOR) with that band as a defined region of its blob:
  `image ‖ band ‖ routes ‖ count ‖ 4` — the same trailer, its kind byte 4, the 128 band bytes between the image and the
  routes. The band is INSIDE the seal: the seal is SHA-256(image ‖ band), the record's digest — the 32 bytes its
  parent's slot carries — and the address is XXH3-128 of the whole blob, as at every kind. The kind byte is the whole
  rule: `eve.net.route/parts` answers `{:body :band}` by it (the body the image alone), so the image handed on — to
  `eve.net.codec/child-keys`, to a kernel's adopt — never carries a band read as slots (a vector record's 81-byte root
  image ‖ band would read as a node), and `sealed` is the bytes every seal check hashes (the body; a record's image ‖
  band). A band edited is another digest: the parent's seal refuses it. Written by every writer that holds a record —
  eve's own encode (the attestation an image carries, `eve.net.codec/attest`) and a host's `:encode` (`:bands`, the
  band of each record it cut: ValueScript's tree reads the kernel block's own header); read back by `eve.net.blobs`
  (`fetch-block-parts` answers the band beside the image; `fetch-blocks` the image carrying the attestation the band
  names, `eve.net.codec/band-attestation`). A claim's region opening gives a record the bytes its seal covers.
* **A packed block** (kind 5, eve.net.route `packed-blob`; 2026-12-09; GAPS "the gap to mirror9's counts is the wire
  format": a message `{:ts :author :text}` is its map block plus a text blob plus an author blob, two GETs or more a
  message, where mirror9 stored one) is a block whose small value children ride in its own blob:
  `body ‖ entries ‖ entries-len u32 LE ‖ count u32 LE ‖ 5`. ENTRIES replaces ROUTES one for one — one entry per DISTINCT seal the body names, in
  the same first-appearance order — and each entry is either `00 ‖ address(16)` (a route, as at kind 2) or
  `01 ‖ address(16) ‖ len u32 LE ‖ the value child's canonical bytes` (INLINE: its route, and its bytes). ENTRIES-LEN is the entries' byte length (an inline entry's length varies, so a reader finds the body's end from it);
  COUNT is the number of entries. The rule is fixed,
  never the writer's choice: a VALUE CHILD (the bullet below) whose canonical bytes are at most 256 is always inline;
  a block child, and a value child past 256 bytes, is a plain route. An inline child is STILL stored as its own blob,
  under the address its entry names, so every seal keeps a route (a snapshot root, a stamped root or a later writer
  that names it by address finds it); the inline copy is what saves the reader its GET. So one body has one blob. Nothing sealed changes: the body is kind 2's body,
  the seal is SHA-256(body), the child's seal is SHA-256(its canonical bytes) — the trailer stays outside every seal
  and inside the address. A reader takes entry i as the i-th distinct seal and believes an inline child iff
  SHA-256(its bytes) is that seal (the same check (3) below makes of a fetched child), then adopts it as if fetched,
  learning its route as well: no GET. A kind-5 blob that names no inline child is written as kind 2. The kernel does not change (its slot keeps
  the child's seal). A writer remembers the children it carried inline (eve.net.blobs: `cfg :inline`, learned as it
  writes and as it believes a packed parent), so a later swap that keeps one carries it inline again. A 32-message click becomes 32 GETs for its messages plus the path to them, mirror9's count.
* **Routing a child.** A reader holding a child's seal takes its address from the trailer of the parent whose body
  named it (or from the reference that named it: the root key, the graft key, a skeleton entry), GETs that address and
  believes the blob iff (1) XXH3-128(blob) is the address, (2) it ends in version 2 with a count that fits, and (3)
  SHA-256(body) — a record's SHA-256(image ‖ band) — is the seal (a set root's: XOR 0xEE…). (3) is the trust; (1) only refuses a misfiled object early. A
  reader keeps the route of each seal a believed body names (eve.net.blobs: the handle's route index, `cfg :routes`;
  the first route learned for a seal is kept). The trailer is outside the seal, so a blob whose trailer lies can only
  misroute a child, and that child then fails its own seal check: a misroute is refused, never believed.
* **Writing.** Bodies are routed bottom-up: a child's address is known before its parent's trailer is cut. A child the
  writer did not cut (kept from the value it replaces) is routed by the index — it was believed or written by this
  handle; a seal with no route is a thrown `:no-route`, never a guess.
* **The kernel does not change.** The ExtCID slot keeps the child's seal at 32..63 and its head 0..31 (slab
  addressing) is never imaged; a block's own header is unchanged; a deferred slot never reaches the wire (a body is cut
  from a sealed block, its deferred images resolved by the seal: eve.vs `_ser_deferred`). The address is a property of
  the stored blob, which only the network tier builds: the kernel's SHA table, its by-content fault
  (`eve_slot_resolve`) and its read Bloom stay keyed by seal, and ValueScript's block tier (vs.base.net.tree) asks
  eve.net.blobs for a seal, which routes it.
* **A block's body** is the block's seal image exactly as
  the kernel seals it (ValueScript's `src/vs/kernel/wasm/eve.vs`, THE SEAL IMAGE; ExtCID v3, FORMAT.md §2.6):
  `[type-tag:1][payload]` with every inner child slot — the kernel's 64-byte slot, the ExtCID v3 core (FORMAT.md
  §2.1: page-CID 0..15, inner offset 16..21, VERSION @22, FLAGS @24, SHA-256 @32..63) — replaced by its 32-byte image,
  its bytes 32..63 (§2.4 E: a slot's head 0..31 is addressing, never imaged); a deferred-seal slot's image filled from
  its child, a T_VEC node cut at its last occupied slot. A reader ADOPTS a body: it expands the image to the block's
  layout, rebuilds the block — its type CID @0 from the tag, its own offset @16, VERSION 3, ACTIVE, the root's meta
  words — writes every child slot as a REFERENCE BY CONTENT (CID 0, inner 0, VERSION 3 @22, FLAGS ACTIVE @24, the
  child's seal @32), answered through its SHA table once the child is adopted, else faulted by seal, and re-seals the
  rebuilt block against the seal. Every block of a collection is its own blob: the tree structure is the chunking
  (VSv1's per-node layout, atom.broker 0621c9989).
* **A set root** is a map root block (tag 0xED) whose set-ness is a flag byte outside the sealed payload; its parent
  slot carries the root's SHA XOR 0xEE (32 bytes): its seal. A seal equal to a body's SHA XOR 0xEE…EE therefore names a
  set root: the reader adopts the body as a map root with the set flag. The address is not XORed — a map root and a
  set root with one body and one trailer are one object in the store, named by two seals.
* **Scalar children** ride inline in the slot's image (slot bytes 32..63, the 32 bytes the image carries:
  `[type-CID 16][payload][zeros]`): nil, booleans, int32, the 8-byte kinds, and a number's FLOAT64 box — a double (8
  payload bytes) or a long (16: the double and the exact i64).
* **A value child** — a string (one leaf), keyword, symbol, char, bigint, bigdec or ratio — is a blob: its value
  block's CANONICAL bytes `[CID or typekey 16][count u32 @16][word u32 @20][count bytes @24]`, every head byte that is
  not content written as zero (a string leaf's index word @20; a flat value's bytes 4..15, and its word @20 unless it
  is a char's code point). The band and the seal are the SHA-256 of those bytes; its blob has no routes.
* **Not portable** (a writer refuses the value naming it): a string past one leaf (a rope), a function, an atom, a
  regex or a big-integer box (a band holding a local offset), a list holding a collection (the list copies the child
  root inline: no child block), a sorted map.
* **The snapshot** (`root_blob`): `VSNP` — magic u32 LE 0x56534E50, entry count u32 LE, then per top-level entry
  `[klen u32 LE][key bytes][vlen u32 LE][value bytes]`: a key and a scalar value as their canonical trunk bytes
  (eve.codec/value->eve-bytes: nil empty, `[0xEE 0xDB][tag][payload]` else — an integer outside int32 under the INT64
  tag 0x0F, its 8 bytes little-endian two's complement); a COLLECTION value as the kernel's own 64-byte slot naming
  its root block by content — exactly the slot `eve.vs` serialize_value writes for a collection: 22 zero bytes (CID,
  inner offset), `03` (VERSION) @22, `00` @23, `01 00 00 00` (FLAGS ACTIVE) @24, 4 zero bytes, the root block's key
  @32..63 (a set root's: its SHA XOR 0xEE…). There is no kind byte: the root block's own tag says what it is. Entries
  are ordered by their key bytes' XXH3-128. The snapshot is the body; `root_blob` is its stored blob (§7's first
  bullet: the routes of its entries' root seals, entry order), and `root_key` is that blob's reference — its address
  ‖ SHA-256 of the VSNP body. A 256-byte reference (the whole-image reference of the Nov 14 fold, or the band root
  before it) is refused: an atom written so restarts at genesis.
* **The graft**: `GRFT` V3 — magic u32 LE 0x47524654, version u8 3, flags u8 0, epoch u32 LE, timestamp u64 LE (lo,
  hi), 6 reserved, old root SHA (32), new root SHA (32), three u32 LE counts, branch SHAs, new blob SHAs, retired SHAs.
  Every SHA in it is a seal (the roots' are the seals of the VSNP bodies), so the kernel's read Bloom tests it
  unchanged. It is the body of a blob with no routes, named by its reference, which is `graft_sha` on cas-root; the
  broker stores it with the root and echoes it on 409 as `graft_sha`. A loser fetches the winner's graft by that
  reference and retries at once when its READ BLOOM holds
  none of the winner's branch and retired keys. The read Bloom is 512 bytes (4,096 bits); a key's four positions are
  the u32 LE at its bytes 0, 4, 8 and 12, each mod 4,096; bit h is bit h & 31 of the LE word h >> 5. A reader marks
  the node each map lookup ends in, by that node's key.
* **Encryption** (optional, default on for network atoms): the stored bytes are the blob under AES-256-CTR with the
  per-blob HKDF key (`eve.net.crypto`; its nonce the 16-byte address); the address and the seal are the plaintext's.

**The codec fold (trunk consolidation, Nov 14 2026).** Its one wire change, inside the root blob's entry forms:
**scalar entries are the trunk's canonical scalar bytes** (eve.codec/value->eve-bytes), not the hand-copied fast-tag
forms. Byte forms change for: nil (was [0xEE 0xDB 0], now empty), keyword and symbol (dedicated trunk tags
0x07–0x0D), and integers outside int32 (trunk INT64 tag 0x0F; the old hand copy used tag 7 with the same 8-byte
little-endian payload). int32, double, string, boolean and char forms are byte-identical to before.

Trust: a fetched blob is believed iff its body's SHA-256 is the seal that named it — its parent's slot image, or the
reference's seal (a set root's XOR 0xEE…); its XXH3-128 matching its address is checked too, and proves nothing about
content. A reader that decodes a tree (eve.net.atom's own read) checks it canonical first (MD-2's rule, eve.net.codec
CANON-REASONS) — anything else is refused `:non-canonical`; a kernel reader re-seals each adopted block against its
seal.

## 8. Credentials

Clients never hold the domain's object-store secret. `POST …/presign` is the only way to a blob URL: a client batches
≤ 100 addresses per call, `mode "read"` for GET, `"write"` for PUT, `"head"` for the HEAD a client makes before a PUT (the
dedup: a presigned URL signs its method, so a HEAD needs its own URL), `"delete"`; `ttl` ≤ the broker's cap (300 s
default, 3600 s max). `POST …/credentials`, where a broker serves it, answers `{endpoint, bucket, region,
expires_in}` and nothing else: no answer of any route carries the store's secret or access key id.

## 9. The format break — v2, XXH3-128 addresses (2026-12-07)

**What changed and what did not.** Every store key, every root key, the skeleton (§4, version 2) and every stored
blob (the route trailer, §7) changed. Every BODY did not: every block image, value block, VSNP snapshot and GRFT V3
graft is v1's bytes, so every seal (SHA-256) is v1's key bytes — no kernel digest, golden or claim moved, and the
kernel's ExtCID core (aegis FORMAT.md §2.1) is unchanged. The break is one format version, detected three ways, so
an old key or blob is never misread: a v1 store key is 64 hex where v2's is 32; a v1 root key is 64 hex where a v2
reference is 96; a v2 blob ends in its version byte 2 (3: a stamped root, 4: a record, §7) and a count of routes that fits.

**Genesis.** A v2 reader refuses a root key that is not a 96-hex reference (`:type :old-format`, "restart this atom at
genesis"); `reset!` replaces it unread, as it replaces a 256-byte reference (eve.net.atom). There is no migration: an
atom written before the break restarts at genesis the first time a v2 client writes it: that write retires the old
root blob (its 64-hex key — the one v1 key a v2 client names), and the old tree's other v1 blobs stay in the store
under 64-hex keys no v2 root reaches (a collecting broker never sees them retired; a store lifecycle rule may expire
them).

**Cost per block written (measured 2026-12-08 ET, this box: 4 cores, load average 9–14 from other jobs, so read the
ratios, not the absolutes).** A v1 write hashed a block once (SHA-256 of its image); a v2 write hashes it twice —
SHA-256 of the body (the seal, unchanged) and XXH3-128 of the blob (the address, new). Per call, µs, by block size —
`eve.crypto/sha256` (the host's digest behind eve's byte vectors), `eve.crypto/xxh3-128` (eve's portable cljc XXH3:
the JDK has none), and the JDK's `MessageDigest` on a `byte[]` for scale:

| host | 37 B | 72 B | 300 B | 1,129 B | 4,096 B |
|---|---|---|---|---|---|
| JVM: SHA-256 (eve.crypto) | 23.3 | 27.4 | 50.5 | 53.0 | 145.3 |
| JVM: XXH3-128 (eve.crypto, portable) | 59.2 | 47.3 | 134.2 | 275.1 | 1,367.4 |
| JVM: SHA-256 (MessageDigest, byte[]) | 1.83 | 0.34 | 0.33 | 0.95 | 3.05 |
| babashka: SHA-256 (eve.crypto) | 15.8 | 25.8 | 83.8 | 180.7 | 224.8 |
| babashka: XXH3-128 (eve.crypto, portable) | 426 | 662 | 1,354 | 4,255 | 14,153 |
| ValueScript (wasmtime leg): XXH3-128 (eve.crypto's VS adapter → the portable eve.net.xxh3) | — | — | 6,400–7,000 | — | — |

So on the JVM and babashka the ADDRESS, not the seal, is the added cost: eve's portable XXH3 runs 2–9× (JVM) and
20–60× (babashka) the host SHA-256 call, because the host has a native SHA-256 and no native XXH3. The decision's
"costs one SHA-256 per block written" holds where both are native. On ValueScript the SHA-256 was already the kernel's
row (VS's adapter, `vs.core/rt-crypto-sha256`) but the XXH3 was eve's portable one: 611 ms for 100 calls, 6,365 ms for
1,000 and 69,932 ms for 10,000 on a 300-byte vector (the slab census flat across them, 277 → 278 pages: a cost, not a
leak). The kernel holds XXH3-128 (`xxhash.vs`); its binary row `vs.core/rt-crypto-xxh3-128` (valuescript 79c3c5bb9a5)
rides the next kernel landing, and the VS adapter's `xxh3-128` moves onto it in the eve landing after it. A host adapter with a native XXH3 (a JVM byte[] implementation) would close the
JVM gap; eve's portable one is the reference every adapter is held to (the KATs in `eve.net.xxh3-test`).

**Who switches, in one break.** The break lands where the format is: eve.net (`eve.net.route` — the trailer, the
address, the reference — `eve.net.blobs`, `eve.net.snapshot`, `eve.net.atom`, `eve.net.gateway`). ValueScript's
network atom is eve's (`vs.atom/at`'s `:net` rung runs `eve.net.atom` with `vs.base.net.tree` as its `:tree`, whose
block tier fetches through `eve.net.blobs` by seal), so it switches when valuescript's `vendor/eve` moves to the eve
commit carrying the break (or under `VS_EVE_ROOT`). A broker compares references as opaque strings (§2) and presigns
whatever keys it is given (§8): atom.broker's Coordinator, eve.net.broker and the stand-in change no code, only
their tests' key shapes (`d1.<32 hex>` store keys, 96-hex root keys). The aegis gate's opening and its seal check are
aegis FORMAT.md §2.9's (the "Addressing" paragraph there): an aegis root key stays the SHA-256 seal of the root image
(the claim binds it, the gate recomputes it, the row holds the stamped root block), and the chat writer's cas-root
carries a SKEL v2 `skeleton_blob` naming the root block's own reference, the route a reader enters the tree by
(atom.broker `src/aegis/chat/publish.vs`). Live atoms that restart at genesis when their clients are
redeployed on v2 — every deploy is the operator's: every network atom on the deployed brokers (eve-db2's
clojurians-mirror and script-broker domains, chat01's chat atoms). NOT VERIFIED here which of those atoms hold data:
no deployed broker was read.
