(ns eve.tally
  "THE COUNT — how many use a block, kept by the writer on the block's descriptor row, with deferred release.

   Decided: 2026-10-20, \"you have to tally it\" (VS's docs/reclaim/atom-domains.md §4.1); 2026-10-21
   and 2026-10-22, every block has a descriptor row — eve's 28-byte row, the count a u32 at +8, the flags beside the
   coalescer's lock at +20 (doc/unification/FORMAT-DECISIONS.md §11). This namespace is the one implementation:
   eve's shared code, read as-is by every host and by ValueScript's kernel (\"What I want is for the vs2wat to be
   able to read the eve-cljc impls as is, written in cljc, in the kernel\", 2026-10-18).

   WHAT A COUNT IS. A block's count is its number of holders: an atom's slot (it holds the atom's current value) and
   every other block that references it. 0 means unused; all ones (CPERM) is held for ever; CDEAD is a block a flush
   has claimed. The flags: PUB (a holder took it, so its own references are held: a block at 0 with PUB is parked,
   waiting for the flush), QUEUED (its one entry is on the zero queue), LEAF (held as a leaf: its bytes are never
   read as references), TAKEN (taken back while its entry was queued: that entry's epoch is older than the block's
   next zero). Bits 3-6 (LOGGED, LOGHELD, KEPT, SIDE) are ValueScript's runtime domain's; eve never sets them. A
   fresh block's words are 0: the free that came before reset them. Every change is one atomic on one word of the
   block's own row.

   THE OPERATIONS.
     hold: a holder gains a block. Counted: +1 (a parked 0 is TAKEN BACK to 1). Uncounted: it becomes counted at 1
       and every block it references is held in turn — storing a fresh tree counts its references once; storing a
       block another holder has costs one increment. Nothing reads a counted block's references again.
     drop: a holder lets a block go. k -> k-1; 1 -> 0 parks it on the zero queue at the current epoch. Not descended.
     flush: an entry whose epoch no pinned reader can still see is taken off the queue; a block whose count is STILL
       0 is claimed (0 -> CDEAD, one CAS: a hold racing in is refused), its references read, the block freed, and
       only then its references dropped — a child reaching 0 is parked at the epoch then (a reader may have reached
       it through another holder that let go meanwhile). With no reader pinned the flush runs again over what it
       parked, so a dropped tree is freed whole.
     a write: the slot holds the new root before its CAS; a won CAS drops the old root, a lost one the new.
     store: a reference written in place into a counted block (an eve-deftype's set! or cas!) — hold new, then drop
       old; an uncounted block holds nothing yet (its publish counts what it holds then).

   WHAT A BLOCK REFERENCES (one level, by the kind its holder names — a HAMT node or a vector node does not say what
   it is, so the kind travels with the reference and with the queue entry): a collection root header (map, set,
   vector, list) also references its digest-cache side block when one is stamped (eve.digest, layout B-prime: the
   pointer lives in the POINTER column of the header's descriptor — coalesc/DESC_DIGEST_PTR — and is validated on every read here); a map header its root node, a HAMT node
   its children and the slab pointers among its values, a set header its root, a set node its children (a set's
   elements are flat: FORMAT-DECISIONS.md §3), a vector header its trie root and its tail, a trie node the live slots
   its count and shift make live (a slot past them holds stale bytes: never read), a vector element's block the
   pointer it may be, a list header its head, a list node its next and the pointer its value may be. A slab pointer
   is [0xEE 0xDB tag offset:i32]: tags 0x10-0x13 a map, set, vector or list header; 0x1C-0x1E an array or obj block
   (one block); 0x21 an atom's block (FORMAT-DECISIONS §13: it references its root, at +4); 0x1F an eve value array (its pointer slots and block slots, eve.deftype.array — written once, while
   it is new); 0x40-0xEC an eve-deftype instance. A value block [0xEE 0xDB 0x19 block len] is one block. A scalar
   root block, an array, an obj and a value block are leaves. An eve-deftype instance (DEFTYPE) references what its
   type's fields name — a ^:MyEveType field another instance, a serialized field its [len][EVE bytes] block — as
   eve.deftype.macros registers them for every eve-deftype it expands (eve.deftype-proto.serialize/type-refs); a
   reference field written in place (set!, cas!) keeps its counts by the store rule (store!). An instance whose type
   is not loaded in this process, and any block of a kind not read here (OPAQUE), is held as a leaf and never freed
   here — leak over use-after-free, the kernel's rule (tally.vs, the flush's gate): at 0 its count goes back to 0.

   RULE 12. Nothing in a block: the count and the flags are the row's, out of band. Nothing zeroed on reuse: a free
   resets the freed block's row (its management record), never its bytes. The zero queue is the domain state's own
   queue, as eve's retire queue was: each process's holds what it parked, freed behind the pins every process
   publishes; the rows are in the domain's files, so every process sees one count."
  ;; :clje — eve.hamt-util/popcount32 carries a ^long return tag that clojerl resolves as a symbol in
  ;; the CALLER's ns (clojerl has no JVM `long` coercion); take eve.host's `long`, as hamt_util itself does.
  ;; locking likewise: the F5 block below locks its registration atom,
  ;; and the name is eve.host's on every host (cljd's core has none —
  ;; an isolate is one thread, so its locking runs the body), as in
  ;; eve.atom / eve.mem / eve.deftype-proto.alloc.
  (:refer-clojure :exclude [unsigned-bit-shift-right volatile! vswap! locking #?@(:clje [long])])
  (:require [eve.host :refer [unsigned-bit-shift-right volatile! vswap! locking #?@(:clje [long])]]
            [eve.slab-io :as slab]
            [eve.deftype-proto.alloc :as alloc]
            [eve.deftype-proto.serialize :as ser]
            [eve.hamt-util :refer [popcount32]]
            [eve.int32 :as i32]
            #?(:jolt [eve.region :as region])
            #?(:jolt [jolt.scheme :as scheme])))

;; ---------------------------------------------------------------------------
;; The descriptor's two words (its COUNT and FLAGS column entries: the handle
;; [[count-region count-off] [flags-region flags-off]] from alloc/desc-of)
;; ---------------------------------------------------------------------------

(def ^:const CPERM -1)      ;; the count all ones: held for ever
(def ^:const CDEAD -2)      ;; claimed by a flush (being freed): a hold of it is refused
(def ^:const CMAX -3)       ;; the last count a hold raises by one; the next hold makes it permanent
(def ^:const F_PUB 2)       ;; bit 1: a holder took it — its references are held
(def ^:const F_QUEUED 4)    ;; bit 2: its entry is on the zero queue
(def ^:const F_LEAF 128)    ;; bit 7: held as a leaf
(def ^:const F_TAKEN 256)   ;; bit 8: taken back while its entry was queued

(defn- cnt [row] (slab/region-load-i32 (nth row 0) (nth row 1)))
(defn- ccas [row old new] (slab/region-cas-i32! (nth row 0) (nth row 1) old new))
(defn- flags [row] (slab/region-load-i32 (nth row 2) (nth row 3)))
(defn- fcas [row old new] (slab/region-cas-i32! (nth row 2) (nth row 3) old new))

(defn- set-flag!
  "f set on the row's flags (the word's other bits, the coalescer's lock among them, kept): true when it was set
   already, false when this call set it."
  [row f]
  (loop []
    (let [t (flags row)]
      (cond (not (zero? (bit-and t f))) true
            (== t (fcas row t (bit-or t f))) false
            :else (recur)))))

(defn- clear-flags!
  "fs cleared on the row's flags, every other bit kept."
  [row fs]
  (loop []
    (let [t (flags row)]
      (when-not (== t (fcas row t (bit-and t (bit-not fs))))
        (recur)))))

;; a block's offset: NIL (-1), an atom slot's CLAIMED sentinel (-2) and every other offset of class 7 name no block
(defn- live? [off] (< (alloc/decode-class-idx off) alloc/SENTINEL_CLASS_IDX))

;; ---------------------------------------------------------------------------
;; Kinds and references
;; ---------------------------------------------------------------------------

(defn root-kind
  "The kind of the root value block at off (an atom slot's value), from its header's type-id byte."
  [sio off]
  (case (int (slab/read-u8 sio off 0))
    0xED :map
    0xEE :set
    0x12 :vec
    0x13 :list
    0x01 :leaf      ;; a scalar root block
    0x1D :leaf      ;; an array
    0x1E :leaf      ;; an obj
    0x1F :varray    ;; an eve value array (eve.deftype.array)
    0x20 :frozen    ;; a frozen flat chunk chain header (eve.flat.freeze)
    0x21 :atom      ;; an atom held as another atom's whole value (FORMAT-DECISIONS §13)
    (let [t (int (slab/read-u8 sio off 0))]
      (if (and (>= t 0x40) (<= t 0xEC)) :deftype :opaque))))

(defn- tag-kind
  "The kind of the block a slab pointer with this tag names, or nil for a tag that names no block."
  [tag]
  (cond (== tag 0x10) :map
        (== tag 0x11) :set
        (== tag 0x12) :vec
        (== tag 0x13) :list
        (and (>= tag 0x1C) (<= tag 0x1E)) :leaf
        (== tag 0x1F) :varray
        (== tag 0x20) :frozen
        (== tag 0x21) :atom
        (and (>= tag 0x40) (<= tag 0xEC)) :deftype
        :else nil))

(defn- value-ref
  "[offset kind] when the len value bytes at pos of block blk are a slab pointer or a value block, else nil."
  [sio blk pos len]
  (when (and (or (== len 7) (== len 11))
             (== 0xEE (slab/read-u8 sio blk pos))
             (== 0xDB (slab/read-u8 sio blk (+ pos 1))))
    (let [tag (slab/read-u8 sio blk (+ pos 2))
          k (if (== len 11)
              (when (== tag 0x19) :leaf)
              (tag-kind tag))]
      (when k [(slab/read-i32 sio blk (+ pos 3)) k]))))

(defn- varray-refs
  "An eve value array (eve.deftype.array: [0x1F][pad 3][n][kind:u8 x n][tag:u8 x n][pad to 4][payload:i32 x n],
   written once while new): a pointer slot (kind 2) its tagged value, a block slot (kind 4) its [len][EVE bytes]
   block."
  [sio off]
  (let [n (slab/read-i32 sio off 4)
        base (bit-and (+ 8 (* 2 n) 3) (bit-not 3))]
    (loop [i 0 acc []]
      (if (>= i n)
        acc
        (let [kind (slab/read-u8 sio off (+ 8 i))
              p (slab/read-i32 sio off (+ base (* 4 i)))
              r (cond (== kind 2) (when-let [k (tag-kind (slab/read-u8 sio off (+ 8 n i)))] [p k])
                      (== kind 4) [p :vval]
                      :else nil)]
          (recur (inc i) (if (and r (live? p)) (conj acc r) acc)))))))

(defn- kv-refs
  "acc with the slab pointers among the n key/value pairs from pos of block off ([klen][key][vlen][value] each)."
  [sio off pos n acc]
  (loop [i 0 pos pos acc acc]
    (if (>= i n)
      acc
      (let [klen (slab/read-i32 sio off pos)
            vpos (+ pos 4 klen)
            vlen (slab/read-i32 sio off vpos)
            r (value-ref sio off (+ vpos 4) vlen)]
        (recur (inc i) (+ vpos 4 vlen) (if r (conj acc r) acc))))))

(defn- children
  "acc with the n child offsets from byte 12 of node off, each of kind k. A child slot may be NIL with its bit still
   set (eve's own walkers skip it: map.cljc collect-tree-diff-offsets, set.cljc collect-hamt-offsets) — MEASURED
   2026-10-22, eve.thread's meta-atom: a bitmap node with one child bit and the child -1."
  [sio off n k acc]
  (loop [i 0 acc acc]
    (if (>= i n)
      acc
      (let [c (slab/read-i32 sio off (+ 12 (* 4 i)))]
        (recur (inc i) (if (live? c) (conj acc [c k]) acc))))))

(defn- hamt-refs
  "A map's HAMT node: a bitmap node's children and its values' pointers; a collision node's values' pointers."
  [sio off]
  (let [t (slab/read-u8 sio off 0)]
    (cond
      (== t 1) (let [dc (popcount32 (slab/read-i32 sio off 4))
                     nc (popcount32 (slab/read-i32 sio off 8))]
                 (kv-refs sio off (+ 12 (* 4 nc) (* 4 dc)) dc (children sio off nc :hamt [])))
      (== t 3) (kv-refs sio off 8 (slab/read-u8 sio off 1) [])
      :else [])))

(defn- shamt-refs
  "A set's HAMT node: a bitmap node's children (its elements are flat)."
  [sio off]
  (if (== 1 (slab/read-u8 sio off 0))
    (children sio off (popcount32 (slab/read-i32 sio off 8)) :shamt [])
    []))

(defn- type-layout
  "The reference fields [[field-offset kind] …] of the eve-deftype instance at off (its header: type-id, then the
   name hash's three bytes), or nil when its type is not loaded in this process."
  [sio off]
  (ser/type-refs (slab/read-u8 sio off 0)
                 (bit-or (slab/read-u8 sio off 1)
                         (bit-shift-left (slab/read-u8 sio off 2) 8)
                         (bit-shift-left (slab/read-u8 sio off 3) 16))))

(defn- readable?
  "True when this process reads what a block of kind at off references (an eve-deftype's type loaded here; never
   an opaque block)."
  [sio off kind]
  (case kind
    :opaque false
    :deftype (some? (type-layout sio off))
    true))

(defn- tail-offset
  "How many elements a vector of cnt elements keeps in its trie (the rest are its tail's)."
  [cnt]
  (if (< cnt 32) 0 (bit-shift-left (unsigned-bit-shift-right (dec cnt) 5) 5)))

(defn- live-slots
  "How many slots of the trie node at shift sh covering the elements from base are live in a trie of toff."
  [toff base sh]
  (let [n (- toff base)]
    (if (<= n 0)
      0
      (let [w (bit-shift-left 1 sh)]
        (min 32 (quot (+ n (dec w)) w))))))

(defn- slot-refs
  "acc with the live slots 0..n-1 of vector node off, each [slot (kind-of i)] (a NIL slot is a nil element)."
  [sio off n kind-of acc]
  (loop [i 0 acc acc]
    (if (>= i n)
      acc
      (let [c (slab/read-i32 sio off (* 4 i))]
        (recur (inc i) (if (live? c) (conj acc [c (kind-of i)]) acc))))))

(defn- cache+
  "acc with block off's digest-cache side block (eve.digest: the pointer in
   the POINTER column of off's descriptor — the desc-row's last two entries),
   when the word names a live, allocated block. The side block is held as a
   leaf: it references nothing.
   The word is only ever 0, -1 (no cache) or a stamped offset; a stale word
   (its block freed and the offset reused) fails the allocated? check or the
   reader's own validation (eve.digest re-checks magic + back-pointer)."
  [sio off acc]
  (if-let [row (alloc/desc-row sio off)]
    (let [p (slab/region-load-i32 (nth row 4) (nth row 5))]
      (if (and (not (zero? p)) (not (== p alloc/NIL_OFFSET)) (live? p) (alloc/allocated? sio p))
        (conj acc [p :leaf])
        acc))
    acc))

(defn- refs
  "The [offset kind] pairs block off of kind references, one level."
  [sio off kind]
  (let [k (if (vector? kind) (nth kind 0) kind)]
    (case k
      :map   (let [r (slab/read-i32 sio off 8)] (cache+ sio off (if (live? r) [[r :hamt]] [])))
      :hamt  (hamt-refs sio off)
      :set   (let [r (slab/read-i32 sio off 8)] (cache+ sio off (if (live? r) [[r :shamt]] [])))
      :shamt (shamt-refs sio off)
      :vec   (let [cnt  (slab/read-i32 sio off 4)
                   sh   (slab/read-i32 sio off 8)
                   root (slab/read-i32 sio off 12)
                   tail (slab/read-i32 sio off 16)
                   tl   (slab/read-i32 sio off 20)
                   toff (tail-offset cnt)]
               (cache+ sio off
                       (cond-> []
                         (and (pos? toff) (live? root)) (conj [root [:vnode sh 0 toff]])
                         (live? tail) (conj [tail [:vleaf tl]]))))
      ;; a trie node at shift sh covering the elements from base: a leaf's (sh 0) live slots are element blocks
      :vnode (let [[_ sh base toff] kind
                   w (bit-shift-left 1 sh)]
               (slot-refs sio off (live-slots toff base sh)
                          (if (zero? sh) (fn [_] :vval) (fn [i] [:vnode (- sh 5) (+ base (* i w)) toff]))
                          []))
      :vleaf (slot-refs sio off (nth kind 1) (fn [_] :vval) [])
      :vval  (let [r (value-ref sio off 4 (slab/read-i32 sio off 0))] (if r [r] []))
      :list  (let [h (slab/read-i32 sio off 8)] (cache+ sio off (if (live? h) [[h :lnode]] [])))
      :lnode (let [nx (slab/read-i32 sio off 0)
                   r (value-ref sio off 8 (slab/read-i32 sio off 4))]
               (cond-> [] (live? nx) (conj [nx :lnode]) r (conj r)))
      :varray (varray-refs sio off)
      ;; a frozen chunk (eve.flat.freeze): the header references
      ;; its first payload segment; a segment references the next.
      ;; The payload bytes are never pointer-interpreted (the
      ;; value is closed) — the chain is the whole graph.
      :frozen (let [seg (slab/read-i32 sio off 8)] (if (live? seg) [[seg :frozen-seg]] []))
      :frozen-seg (let [nx (slab/read-i32 sio off 0)] (if (live? nx) [[nx :frozen-seg]] []))
      ;; an atom (FORMAT-DECISIONS §13): one reference, its root at +4 — read by the root's own header tag, as an atom
      ;; slot's root is (root-kind). A won swap holds its new root and lets the old one go (hold-root! / drop-root!),
      ;; so the word read here is the root the block holds; the flush that frees the block lets that root go.
      :atom (let [r (slab/read-i32 sio off 4)] (if (live? r) [[r (root-kind sio r)]] []))
      :deftype (into [] (keep (fn [[foff fk]]
                                (let [c (slab/read-i32 sio off foff)] (when (live? c) [c fk]))))
                     (type-layout sio off))
      [])))

;; ---------------------------------------------------------------------------
;; hold / drop
;; ---------------------------------------------------------------------------

(def ^:dynamic *touches*
  "When bound to an atom of offsets, hold!/drop!/store! conj every block
   offset whose descriptor row they mutate (and store!'s containing
   block) into it. eve.atom's swap attempt binds it to collect the
   commit's touched set for the ranged durability force
   (eve.deftype-proto.alloc/sync-touched!); unbound — the default —
   it costs one nil check per mutation."
  nil)

(defn- note-touch! [off]
  (when *touches* (swap! *touches* conj off))
  nil)

(defn- hold-one!
  "One holder gains block off: :new when this hold made it counted (its references are the caller's to hold),
   :held, :norow (the block has no row: its references are held on every hold, and it is never freed here — a
   leak, never a use-after-free), or nil (a dangling reference: the block is free, or a flush has claimed it)."
  [sio off leaf?]
  (if-let [row (alloc/desc-row sio off)]
    (loop []
      (let [t (flags row)]
        (if-not (zero? (bit-and t F_PUB))
          (let [c (cnt row)]
            (cond
              (== c CPERM) :held
              (== c CDEAD) nil
              :else (do
                      ;; a parked 0 taken back: TAKEN goes on FIRST while its entry is queued, so a flush that sees
                      ;; it at 0 again (dropped since) queues the entry again at the epoch then
                      (when (and (zero? c) (not (zero? (bit-and t F_QUEUED))))
                        (set-flag! row F_TAKEN))
                      (if (== c (ccas row c (if (== c CMAX) CPERM (i32/i32 (inc c)))))
                        (do (note-touch! off) :held)
                        (recur)))))
          (when (alloc/allocated? sio off)
            ;; publish: whoever's CAS takes PUB holds the references; the count follows
            (let [nt (if leaf? (bit-or t F_PUB F_LEAF) (bit-or t F_PUB))]
              (if (== t (fcas row t nt))
                (do (note-touch! off)
                    (slab/region-add-i32! (nth row 0) (nth row 1) 1)
                    :new)
                (recur)))))))
    :norow))

;; jolt: the count's row protocol in Chez — hold-one! and drop-one!, hold!'s walk, the flush's look at one entry,
;; free-claimed! and free-unreached!'s test — for a block whose domain is a JvmSlabCtx (under any LoggingSlabIO
;; wrappers) with its words in JoltRegions on Linux x86-64 (region/chez-atomics?). The same words, the same seq-cst
;; loads (a MOV there, as -load-i32), CASes (eve-region-cas4, as -cas-i32!), stores and adds (libatomic's
;; __atomic_store_4 and __atomic_fetch_add_4, as -store-i32! and -add-i32!), in the same order, with the same
;; answers. The walk reads the kinds :map :hamt :set :shamt :leaf (codes 1-5; tag-kind's others are 6-10, which it
;; hands back): refs, kv-refs, children, value-ref and cache+ as above, the same references in the same order. A
;; touch (note-touch!, where *touches* is bound) is noted where the portable fns note it. -1 is every other case (a
;; class-6 or sentinel row, another domain or region kind, a kind it does not read), answered by the portable fns,
;; before any word is touched. Each step was a dozen dispatched calls a block (desc-row's vector, nth, the region
;; protocol, wrap64): the tally was ~30% of atom-swap-counter's time on jolt (profile q2, 2026-11-23 ET).
#?(:jolt
   (do
     (scheme/eval-string
      "(begin
         (define eve-tk-add4
           (and eve-region-libatomic (foreign-procedure \"__atomic_fetch_add_4\" (uptr integer-32 int) integer-32)))
         (define eve-tk-store4
           (and eve-region-libatomic (foreign-procedure \"__atomic_store_4\" (uptr integer-32 int) void)))
         (define-syntax eve-tk-ref
           (syntax-rules ()
             ((_ a i) (let ((v (jolt-array-vec a))) (if (fxvector? v) (fxvector-ref v i) (vector-ref v i))))))
         (define-syntax eve-tk-s32
           (syntax-rules ()
             ((_ x) (let ((u (bitwise-and x #xFFFFFFFF))) (if (>= u #x80000000) (- u #x100000000) u)))))
         (define-syntax eve-tk-ld
           (syntax-rules () ((_ b o) (#3%foreign-ref 'integer-32 b o))))
         (define-syntax eve-tk-u8
           (syntax-rules () ((_ b o) (#3%foreign-ref 'unsigned-8 b o))))
         (define-syntax eve-tk-cas
           (syntax-rules () ((_ b o e d) (eve-region-cas4 (fx+ b o) e d))))
         (define-syntax eve-tk-rbase
           (syntax-rules () ((_ r) (and r (not (eq? r jolt-nil)) (eve-region-base r)))))
         (define (eve-tk-live? o) (fx< (bitwise-arithmetic-shift-right (bitwise-and o #xFFFFFFFF) 29) 7))
         ;; block off's row in ctx for body: cb co (its COUNT word's base and offset), fb fo (FLAGS), pb po (POINTER;
         ;; pb #f where the class has no pointer column), bb bo bm (its bitmap word's base and offset, its bit), bi and
         ;; blocks (its index, the class's total); norow where the class carries no columns (ctx-desc-row's nil); -1
         ;; for a class-6 or sentinel offset, or where a word is not in a JoltRegion with a fixnum base
         (define-syntax eve-tk-row
           (syntax-rules ()
             ((_ ctx off (cb co fb fo pb po bb bo bm bi blocks) norow body)
              (if (not (fixnum? off))
                  -1
                  (let* ((u (bitwise-and off #xFFFFFFFF)) (ci (fxsrl u 29)) (bi (fxand u #x1FFFFFFF)))
                    (if (fx>= ci 6)
                        -1
                        (let* ((v (jrec*-vals ctx)) (dr (eve-tk-ref (vector-ref v 9) ci)))
                          (if (or (not dr) (eq? dr jolt-nil))
                              norow
                              (let* ((fr (eve-tk-ref (vector-ref v 10) ci)) (pr (eve-tk-ref (vector-ref v 11) ci))
                                     (off0 (eve-tk-ref (vector-ref v 12) ci)) (blocks (eve-tk-ref (vector-ref v 4) ci))
                                     (br (eve-tk-ref (vector-ref v 1) ci)) (boff (eve-tk-ref (vector-ref v 3) ci))
                                     (cb (eve-tk-rbase dr)) (fb (eve-tk-rbase fr)) (pb (eve-tk-rbase pr))
                                     (bb (eve-tk-rbase br)))
                                (if (and cb fb bb (fixnum? off0) (fixnum? blocks) (fixnum? boff))
                                    (let* ((co (fx+ off0 (fx* 4 bi)))
                                           (fo (fx+ (if (eq? fr dr) (fx+ off0 (fx* 4 blocks)) off0) (fx* 4 bi)))
                                           (po (fx+ (if (eq? pr dr) (fx+ off0 (fx* 8 blocks)) off0) (fx* 4 bi)))
                                           (bo (fx+ boff (fx* 4 (fxsrl bi 5))))
                                           (bm (fxsll 1 (fxand bi 31)))
                                           (x body))
                                      (keep-live dr)
                                      (keep-live fr)
                                      (keep-live pr)
                                      (keep-live br)
                                      x)
                                    -1))))))))))
         (define-syntax eve-tk-allocated?
           (syntax-rules () ((_ bb bo bm bi blocks) (and (fx< bi blocks) (not (fxzero? (fxand (eve-tk-ld bb bo) bm)))))))
         (define-syntax eve-tk-set-flag!
           (syntax-rules ()
             ((_ fb fo f)
              (let loop ()
                (let ((t (eve-tk-ld fb fo)))
                  (cond ((not (fxzero? (fxand t f))) #t)
                        ((= t (eve-tk-cas fb fo t (fxior t f))) #f)
                        (else (loop))))))))
         (define-syntax eve-tk-clear-flags!
           (syntax-rules ()
             ((_ fb fo fs)
              (let loop ()
                (let ((t (eve-tk-ld fb fo)))
                  (unless (= t (eve-tk-cas fb fo t (fxand t (fxnot fs)))) (loop)))))))
         ;; the JvmSlabCtx under sio (through LoggingSlabIO wrappers) for body as ctx; -1 for any other domain
         (define-syntax eve-tk-with-ctx
           (syntax-rules ()
             ((_ sio ctx ctag ltag cd ld body) (eve-alloc-unwrap sio ctx ctag ltag cd ld body -1))))
         ;; hold-one!: 0 nil, 1 :held, 2 :new, 3 :norow
         (define (eve-tk-hold-one ctx off leaf? touch)
           (eve-tk-row ctx off (cb co fb fo pb po bb bo bm bi blocks) 3
             (let loop ()
               (let ((t (eve-tk-ld fb fo)))
                 (if (not (fxzero? (fxand t 2)))
                     (let ((c (eve-tk-ld cb co)))
                       (cond ((fx= c -1) 1)
                             ((fx= c -2) 0)
                             (else
                              (when (and (fxzero? c) (not (fxzero? (fxand t 4))))
                                (eve-tk-set-flag! fb fo 256))
                              (if (= c (eve-tk-cas cb co c (if (fx= c -3) -1 (eve-tk-s32 (+ c 1)))))
                                  (begin (when touch (touch off)) 1)
                                  (loop)))))
                     (if (eve-tk-allocated? bb bo bm bi blocks)
                         (let ((nt (if leaf? (fxior t 130) (fxior t 2))))
                           (if (= t (eve-tk-cas fb fo t nt))
                               (begin (when touch (touch off)) (eve-tk-add4 (fx+ cb co) 1 5) 2)
                               (loop)))
                         0))))))
         ;; drop-one!: 0 nil, 1 :dropped, 2 :parked with its entry to queue, 3 :parked already queued
         (define (eve-tk-drop-one ctx off touch)
           (eve-tk-row ctx off (cb co fb fo pb po bb bo bm bi blocks) 0
             (if (fxzero? (fxand (eve-tk-ld fb fo) 2))
                 0
                 (let loop ()
                   (let ((c (eve-tk-ld cb co)))
                     (cond ((fx= c -1) 1)
                           ((or (fxzero? c) (fx= c -2)) 0)
                           ((not (= c (eve-tk-cas cb co c (eve-tk-s32 (- c 1))))) (loop))
                           ((not (fx= c 1)) (when touch (touch off)) 1)
                           (else (when touch (touch off)) (if (eve-tk-set-flag! fb fo 4) 3 2))))))))
         ;; ctx-free! of a bitmap-class block: #t freed, #f free already, -1 not here
         (define (eve-tk-ctx-free ctx off)
           (if (not (fixnum? off))
               -1
               (let* ((u (bitwise-and off #xFFFFFFFF)) (ci (fxsrl u 29)) (bi (fxand u #x1FFFFFFF)))
                 (if (fx>= ci 6)
                     -1
                     (let* ((v (jrec*-vals ctx)) (rg (eve-tk-ref (vector-ref v 0) ci)) (rb (eve-tk-rbase rg))
                            (br (eve-tk-ref (vector-ref v 1) ci)) (bb (eve-tk-rbase br))
                            (boff (eve-tk-ref (vector-ref v 3) ci))
                            (dr (eve-tk-ref (vector-ref v 9) ci)) (cols? (and dr (not (eq? dr jolt-nil)))))
                       (if (not (and rb bb (fixnum? boff)))
                           -1
                           (let ((reset
                                  (if cols?
                                      (eve-tk-row ctx off (cb co fb fo pb po bb2 bo bm bi2 blocks) -1
                                        (if pb
                                            (begin (eve-tk-store4 (fx+ cb co) 0 5) (eve-tk-store4 (fx+ fb fo) 0 5)
                                                   (eve-tk-store4 (fx+ pb po) 0 5) #t)
                                            -1))
                                      #t)))
                             (if (eq? reset -1)
                                 -1
                                 (let* ((wo (fx+ boff (fx* (fxsrl bi 5) 4))) (bp (fxand bi 31))
                                        (clear32 (fxxor (fxsll 1 bp) #xFFFFFFFF))
                                        (freed? (let loop ()
                                                  (let* ((cur (eve-tk-ld bb wo)) (cu (bitwise-and cur #xFFFFFFFF))
                                                         (nv (eve-tk-s32 (bitwise-and cu clear32))))
                                                    (if (= cur (eve-region-cas4 (fx+ bb wo) cur nv))
                                                        (not (zero? (bitwise-and (bitwise-arithmetic-shift-right cu bp) 1)))
                                                        (loop))))))
                                   (when freed? (eve-tk-add4 (fx+ rb 12) 1 5))
                                   (keep-live rg)
                                   (keep-live br)
                                   freed?)))))))))
         ;; block off's data address for body as b a (base and offset), or -1
         (define-syntax eve-tk-blk
           (syntax-rules ()
             ((_ ctx off (b a) body)
              (if (not (fixnum? off))
                  -1
                  (let* ((u (bitwise-and off #xFFFFFFFF)) (ci (fxsrl u 29)) (bi (fxand u #x1FFFFFFF)))
                    (if (fx> ci 6)
                        -1
                        (let* ((v (jrec*-vals ctx)) (r (eve-tk-ref (vector-ref v 0) ci)) (b (eve-tk-rbase r))
                               (dof (eve-tk-ref (vector-ref v 2) ci)) (bs (eve-tk-ref (vector-ref v 5) ci)))
                          (if (and b (fixnum? dof) (fixnum? bs))
                              (let* ((a (+ dof (* bi bs))) (x body)) (keep-live r) x)
                              -1))))))))
         (define (eve-tk-tag-kind tag)
           (cond ((fx= tag #x10) 1) ((fx= tag #x11) 3) ((fx= tag #x12) 6) ((fx= tag #x13) 7)
                 ((and (fx>= tag #x1C) (fx<= tag #x1E)) 5) ((fx= tag #x1F) 8) ((fx= tag #x20) 9)
                 ((and (fx>= tag #x40) (fx<= tag #xEC)) 10) ((fx= tag #x21) 11) (else #f)))
         ;; value-ref: the pair (offset . kind) or #f
         (define (eve-tk-value-ref b a pos len)
           (and (or (fx= len 7) (fx= len 11))
                (fx= #xEE (eve-tk-u8 b (+ a pos)))
                (fx= #xDB (eve-tk-u8 b (+ a pos 1)))
                (let* ((tag (eve-tk-u8 b (+ a pos 2)))
                       (k (if (fx= len 11) (and (fx= tag #x19) 5) (eve-tk-tag-kind tag))))
                  (and k (cons (eve-tk-ld b (+ a pos 3)) k)))))
         (define (eve-tk-pop x) (fxpopcount32 (bitwise-and x #xFFFFFFFF)))
         ;; refs, consed onto acc in reverse order (the last reference first); #f where this reads none (the
         ;; portable refs answers)
         (define (eve-tk-children b a n k acc)
           (let loop ((i 0) (acc acc))
             (if (fx>= i n)
                 acc
                 (let ((c (eve-tk-ld b (+ a 12 (fx* 4 i)))))
                   (loop (fx+ i 1) (if (eve-tk-live? c) (cons (cons c k) acc) acc))))))
         (define (eve-tk-kv-refs b a pos n acc)
           (let loop ((i 0) (pos pos) (acc acc))
             (if (fx>= i n)
                 acc
                 (let* ((klen (eve-tk-ld b (+ a pos))) (vpos (+ pos 4 klen)) (vlen (eve-tk-ld b (+ a vpos)))
                        (r (eve-tk-value-ref b a (+ vpos 4) vlen)))
                   (loop (fx+ i 1) (+ vpos 4 vlen) (if r (cons r acc) acc))))))
         (define (eve-tk-cache+ ctx off acc)
           (let ((x (eve-tk-row ctx off (cb co fb fo pb po bb bo bm bi blocks) 'norow
                      (if pb
                          (let ((p (eve-tk-ld pb po)))
                            (if (and (not (fxzero? p)) (not (fx= p -1)) (eve-tk-live? p))
                                (let ((pa (eve-tk-row ctx p (cb2 co2 fb2 fo2 pb2 po2 bb2 bo2 bm2 bi2 blocks2) -1
                                            (eve-tk-allocated? bb2 bo2 bm2 bi2 blocks2))))
                                  (cond ((eq? pa -1) -1) (pa (cons (cons p 5) acc)) (else acc)))
                                acc))
                          -1))))
             (cond ((eq? x 'norow) acc) ((eq? x -1) #f) (else x))))
         (define (eve-tk-refs ctx off k)
           (let ((x (eve-tk-blk ctx off (b a)
                      (case k
                        ((1 3) (let ((r (eve-tk-ld b (+ a 8))))
                                 (eve-tk-cache+ ctx off (if (eve-tk-live? r) (list (cons r (if (fx= k 1) 2 4))) '()))))
                        ((2) (let ((t (eve-tk-u8 b a)))
                               (cond ((fx= t 1)
                                      (let ((dc (eve-tk-pop (eve-tk-ld b (+ a 4)))) (nc (eve-tk-pop (eve-tk-ld b (+ a 8)))))
                                        (eve-tk-kv-refs b a (+ 12 (* 4 nc) (* 4 dc)) dc (eve-tk-children b a nc 2 '()))))
                                     ((fx= t 3) (eve-tk-kv-refs b a 8 (eve-tk-u8 b (+ a 1)) '()))
                                     (else '()))))
                        ((4) (if (fx= 1 (eve-tk-u8 b a))
                                 (eve-tk-children b a (eve-tk-pop (eve-tk-ld b (+ a 8))) 4 '())
                                 '()))
                        ((5) '())
                        (else #f)))))
             (if (eq? x -1) #f x)))
         ;; hold!'s walk from off of kind k: 0, its blocks held; more (o k) is called for an item this does not hold
         ;; (the portable walk from it), more-refs (o k) for a block held here whose references it does not read
         (define (eve-tk-hold ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off k touch more more-refs)
               (eve-tk-with-ctx sio ctx ctag ltag cd ld
                 (let loop ((work (list (cons off k))))
                   (if (null? work)
                       0
                       (let* ((o (caar work)) (k (cdar work)) (work (cdr work)))
                         (if (not (and (fx>= k 1) (fx<= k 5)))
                             (begin (more o k) (loop work))
                             (let ((r (eve-tk-hold-one ctx o #f touch)))
                               (cond ((eq? r -1) (more o k) (loop work))
                                     ((or (eq? r 2) (eq? r 3))
                                      (let ((rs (eve-tk-refs ctx o k)))
                                        (if rs
                                            (loop (append rs work))
                                            (begin (more-refs o k) (loop work)))))
                                     (else (loop work))))))))))))
         (define (eve-tk-hold-one* ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off leaf? touch) (eve-tk-with-ctx sio ctx ctag ltag cd ld (eve-tk-hold-one ctx off leaf? touch)))))
         (define (eve-tk-drop-one* ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off touch) (eve-tk-with-ctx sio ctx ctag ltag cd ld (eve-tk-drop-one ctx off touch)))))
         ;; the flush's look at one queued entry: 0 it leaves, 1 park it again, 2 it stays, 3 claimed (its flags
         ;; without LEAF), 4 claimed (with LEAF)
         (define (eve-tk-flush-entry ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off eligible?)
               (eve-tk-with-ctx sio ctx ctag ltag cd ld
                 (eve-tk-row ctx off (cb co fb fo pb po bb bo bm bi blocks) 0
                   (let ((t (eve-tk-ld fb fo)) (c (eve-tk-ld cb co)))
                     (cond ((or (fxzero? (fxand t 4)) (fx= c -2)) 0)
                           ((not (fxzero? c))
                            (eve-tk-clear-flags! fb fo 260)
                            (if (and (fxzero? (eve-tk-ld cb co)) (not (eve-tk-set-flag! fb fo 4))) 1 0))
                           ((not (fxzero? (fxand t 256))) (eve-tk-clear-flags! fb fo 256) 1)
                           ((not eligible?) 2)
                           ((not (fxzero? (eve-tk-cas cb co 0 -2))) 2)
                           (else (eve-tk-clear-flags! fb fo 6) (if (fxzero? (fxand t 128)) 3 4)))))))))
         ;; free-claimed! of a claimed block of kind k (leaf? its LEAF flag): its references read, the block freed
         ;; (here when sio is the context itself, else (free o)), then its references dropped ((park o k) for one
         ;; that reached 0, (drop o k) for one this does not drop); 1 freed, 0 not, -1 not here (nothing done)
         (define (eve-tk-free-claimed ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off k leaf? touch free park drop)
               (eve-tk-with-ctx sio ctx ctag ltag cd ld
                 (if (not (and (fx>= k 1) (fx<= k 5)))
                     -1
                     (let ((rs (if leaf? '() (eve-tk-refs ctx off k))))
                       (if (not rs)
                           -1
                           (let* ((f (if (eq? sio ctx) (eve-tk-ctx-free ctx off) -1))
                                  (freed? (if (eq? f -1) (free off) f)))
                             (for-each (lambda (r)
                                         (let ((x (eve-tk-drop-one ctx (car r) touch)))
                                           (cond ((eq? x 2) (park (car r) (cdr r)))
                                                 ((eq? x -1) (drop (car r) (cdr r))))))
                                       (reverse rs))
                             (if (and freed? (not (eq? freed? jolt-nil))) 1 0)))))))))
         ;; free-unreached!'s test of block off: 1 free it, 0 keep it, -1 not here
         (define (eve-tk-unreached ctag ltag)
           (let ((cd #f) (ld #f))
             (lambda (sio off)
               (eve-tk-with-ctx sio ctx ctag ltag cd ld
                 (eve-tk-row ctx off (cb co fb fo pb po bb bo bm bi blocks) 0
                   (if (and (fxzero? (fxand (eve-tk-ld fb fo) 2)) (eve-tk-allocated? bb bo bm bi blocks)) 1 0))))))
         #t)")
     (def ^:private tk-on? (and (region/chez-atomics?) (scheme/eval-string "(and eve-tk-add4 eve-tk-store4 #t)")))
     (def ^:private tk-touch
       ;; note-touch! for the Chez steps above, passed where *touches* is bound (else false)
       (fn [o] (note-touch! o)))
     (def ^:private tk-kinds [nil :map :hamt :set :shamt :leaf :vec :list :varray :frozen :deftype :atom])
     (defn- tk-code [kind] (case kind :map 1 :hamt 2 :set 3 :shamt 4 :leaf 5 nil))
     (def ^:private tk-hold*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-hold") c l)))
     (def ^:private tk-hold-one*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-hold-one*") c l)))
     (def ^:private tk-drop-one*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-drop-one*") c l)))
     (def ^:private tk-flush-entry*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-flush-entry") c l)))
     (def ^:private tk-free-claimed*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-free-claimed") c l)))
     (def ^:private tk-unreached*
       (let [[c l] (alloc/jolt-ctx-tags)] ((scheme/proc "eve-tk-unreached") c l)))))

#?(:jolt
   (defn- tk-hold-one!
     "hold-one! with its row protocol in Chez where the block's words allow (above); else hold-one!."
     [sio off leaf?]
     (case (if tk-on? (tk-hold-one* sio off (boolean leaf?) (if *touches* tk-touch false)) -1)
       0 nil
       1 :held
       2 :new
       3 :norow
       (hold-one! sio off leaf?))))

#?(:jolt
   (defn- hold-work!
     "hold!'s worklist from work, a vector of [offset kind] items: the walk below, each hold through tk-hold-one!."
     [sio work]
     (loop [work work]
       (when (seq work)
         (let [[o k] (peek work)
               work (pop work)
               leaf? (not (readable? sio o k))
               r (tk-hold-one! sio o leaf?)]
           (recur (if (and (not leaf?) (or (= r :new) (= r :norow)))
                    (into work (refs sio o k))
                    work)))))))

(defn hold!
  "A holder gains the block at off of kind, and through each block that hold makes counted, everything it
   references (a worklist: no recursion depth bound on a long list or a deep tree)."
  [sio off kind]
  (when (live? off)
    #?(:jolt (let [kc (when tk-on? (tk-code kind))]
               (when (or (nil? kc)
                         (== -1 (tk-hold* sio off kc (if *touches* tk-touch false)
                                          (fn [o k] (hold-work! sio [[o (nth tk-kinds k)]]))
                                          (fn [o k] (hold-work! sio (refs sio o (nth tk-kinds k)))))))
                 (hold-work! sio [[off kind]])))
       :default (loop [work [[off kind]]]
                  (when (seq work)
                    (let [[o k] (peek work)
                          work (pop work)
                          leaf? (not (readable? sio o k))
                          r (hold-one! sio o leaf?)]
                      (recur (if (and (not leaf?) (or (= r :new) (= r :norow)))
                               (into work (refs sio o k))
                               work))))))))

(defn hold-cache!
  "A digest-cache side block was just stamped onto the root header at hdr
   (eve.digest): when hdr is already counted (a holder took it), the root
   holds its cache from now — one hold here. When hdr is not counted yet,
   nothing is held: the publish walk that counts hdr reads its references
   then, and the stamped cache is among them (refs). A stamp racing that
   walk can in the worst interleaving hold the cache twice or not at all —
   a bounded 48-byte leak, never a use-after-free: a drop of an unheld
   block is a no-op, and a doubly-held cache simply stays."
  [sio hdr cache-off]
  (when-let [row (alloc/desc-row sio hdr)]
    (when (not (zero? (bit-and (flags row) F_PUB)))
      (hold! sio cache-off :leaf))))

(defn- drop-one!
  "One holder lets block off of kind go: :parked when its count reached 0 here (queued by park! unless its earlier
   entry still is), :dropped, or nil (a hold never taken: an uncounted block, a second drop of one hold)."
  [sio off kind park!]
  (when-let [row (alloc/desc-row sio off)]
    (when-not (zero? (bit-and (flags row) F_PUB))
      (loop []
        (let [c (cnt row)]
          (cond
            (== c CPERM) :dropped
            (or (zero? c) (== c CDEAD)) nil
            (not (== c (ccas row c (i32/i32 (dec c))))) (recur)
            (not (== c 1)) (do (note-touch! off) :dropped)
            :else (do (note-touch! off)
                      (when-not (set-flag! row F_QUEUED)
                        (park! off kind))
                      :parked)))))))

#?(:jolt
   (defn- tk-drop-one!
     "drop-one! with its row protocol in Chez where the block's words allow (above); else drop-one!."
     [sio off kind park!]
     (case (if tk-on? (tk-drop-one* sio off (if *touches* tk-touch false)) -1)
       0 nil
       1 :dropped
       2 (do (park! off kind) :parked)
       3 :parked
       (drop-one! sio off kind park!))))

(defn drop!
  "A holder lets the block at off of kind go. park! queues a block that reached 0: (park! off kind)."
  [sio off kind park!]
  (when (live? off)
    #?(:jolt (tk-drop-one! sio off kind park!) :default (drop-one! sio off kind park!))))

(defonce ^:private parkers
  ;; [domain-root park!] pairs, matched by identity: a domain root is a host slab context, an object no host's
  ;; map may be asked to hash (clojerl's maps hash their keys through IHash, which a slab context does not
  ;; implement) — and identity is the registry's meaning anyway: one park! per domain object.
  (atom []))

(defn register-parker!
  "Domain sio's park!: where a store into one of its blocks queues a block that reached 0 (eve.atom registers its
   domain's zero queue)."
  [sio park!]
  (let [root (alloc/domain-root sio)]
    (swap! parkers (fn [ps] (conj (filterv (fn [[r _]] (not (identical? r root))) ps) [root park!]))))
  nil)

(defn unregister-parker!
  "Domain sio's park! forgotten (the domain closed)."
  [sio]
  (let [root (alloc/domain-root sio)]
    (swap! parkers (fn [ps] (filterv (fn [[r _]] (not (identical? r root))) ps))))
  nil)

(defn- parker
  "Domain sio's park!, or one that queues nothing (no domain registered: a block reaching 0 there stays parked — a
   leak, never a use-after-free)."
  [sio]
  (let [root (alloc/domain-root sio)]
    (or (some (fn [[r p]] (when (identical? r root) p)) @parkers)
        (fn [_ _] nil))))

(defn store!
  "A reference written in place into block c (an eve-deftype's reference field, by set! or cas!): old out, new in
   (offsets; -1 nil), of kind. A counted c holds new, then lets old go; an uncounted c holds nothing yet (its publish
   counts what it holds then), nor does a c held as a leaf (its references were never counted)."
  [sio c old new kind]
  (when-not (== old new)
    (note-touch! c)
    (when-let [row (alloc/desc-row sio c)]
      (let [t (flags row)]
        (when (and (not (zero? (bit-and t F_PUB))) (zero? (bit-and t F_LEAF)))
          (hold! sio new kind)
          (drop! sio old kind (parker sio)))))))

;; ---------------------------------------------------------------------------
;; The count written at placement (fork F5, spiked behind *count-at-place*)
;;
;; The walk above discovers a new root's counts by reading the tree: per
;; block a flags CAS, a count add, a read of the block's references and a
;; swap! on a host set (MEASUREMENTS M6: ~1 µs a block, the whole cost of a
;; placed commit). An image's block table and relocation table already say
;; who holds whom (FORMAT-V1 §9: the relocation table is the in-degree of
;; every block, which is what the tally counts). When a placement registers
;; its tables, hold-root! writes the counts from them instead -- the same
;; words the walk would write, no mechanism beside the count: no journal,
;; no liveness scan, no new counter. Behind the flag the operator decides
;; on lane Z4's numbers (IMPL-PLAN §7 F5); flag off, nothing here runs.
;; ---------------------------------------------------------------------------

(def ^:dynamic *count-at-place*
  "Fork F5's flag: when true, a root whose placement was registered
   (register-placed!) has its counts written from the placement's tables
   by hold-root! instead of discovered by the walk. Default false: every
   root is walked, exactly as before, and register-placed! records
   nothing."
  false)

(defonce ^:private placed-registrations
  ;; [[domain-root root-off tables] ...], matched by identity on the domain
  ;; root, as parkers: a domain root is a host slab context no host's map
  ;; may be asked to hash. A registration is made by a placement inside a
  ;; swap attempt and consumed by that attempt's hold-root!; drop-root!
  ;; forgets any residue of its root.
  (atom []))

(defonce ^:private placed-write-counter (atom 0))

(defn placed-write-count
  "How many roots have had their counts written from placement tables in
   this process (the spike's instrument: the proof, in a test or a bench,
   that the written path ran and not the walk)."
  []
  @placed-write-counter)

(defn register-placed!
  "A placement (eve.flat.place, inside the swap function) has laid an
   image's blocks into sio's domain, unpublished. Record its tables for
   hold-root!: root-off is the placed root; blocks names every placed
   block once, {offset kind} with the kind the tally's reader names it by
   (the root's, its root kind); edges is the image's relocation table
   resolved to this domain's offsets, one [owner target] entry per
   pointer, duplicates kept -- a block pointed at twice is held twice.

   Answers true when the registration was taken (*count-at-place* bound);
   with the flag off it records nothing and answers false. The tables are
   validated by hold-root! against the domain's blocks before a single
   word is written from them; a registration that does not validate is
   dropped and the root is walked."
  [sio root-off blocks edges]
  (if *count-at-place*
    (let [root (alloc/domain-root sio)]
      (swap! placed-registrations
             (fn [rs]
               (conj (filterv (fn [[r o _]] (not (and (identical? r root) (== o root-off)))) rs)
                     [root root-off {:blocks blocks :edges edges}])))
      true)
    false))

(defn forget-placed!
  "Drop any registration for root-off in sio's domain without using it (a
   placement rolled back by its owner). Answers whether one was present."
  [sio root-off]
  (let [root (alloc/domain-root sio)]
    (locking placed-registrations
      (let [rs @placed-registrations
            kept (filterv (fn [[r o _]] (not (and (identical? r root) (== o root-off)))) rs)]
        (reset! placed-registrations kept)
        (< (count kept) (count rs))))))

(defn- take-placed!
  "The registration for (sio's domain, root-off), removed and answered, or nil."
  [sio root-off]
  (let [root (alloc/domain-root sio)]
    (locking placed-registrations
      (let [rs @placed-registrations
            hit (some (fn [[r o t]] (when (and (identical? r root) (== o root-off)) t)) rs)]
        (when hit
          (reset! placed-registrations
                  (filterv (fn [[r o _]] (not (and (identical? r root) (== o root-off)))) rs)))
        hit))))

(defn- fresh-placed-block?
  "The block at off is as a placement leaves it: allocated, rowed, and
   uncounted (no PUB, a zero count word). Anything else and the tables do
   not describe this domain's blocks -- a block another holder has counted
   fails here by construction, so written counts can never stomp a live
   count."
  [sio off]
  (and (live? off)
       (alloc/allocated? sio off)
       (boolean
        (when-let [row (alloc/desc-row sio off)]
          (and (zero? (bit-and (flags row) F_PUB))
               (zero? (cnt row)))))))

(defn- placed-counts
  "The counts the walk would write over a freshly placed tree, computed
   from its tables: {off count}. The propagation is hold!'s own shape,
   minus the CASes: from the root (the slot's hold) each arrival at a
   block raises its count once, and a block's edges are followed once,
   when it is first reached -- and only when the block is read here (a
   block held as a leaf is counted and not descended, as in hold!)."
  [sio root-off blocks edges]
  (let [out (reduce (fn [m [o t]] (update m o (fnil conj []) t)) {} edges)]
    (loop [work [root-off] counts {} descended #{}]
      (if (empty? work)
        counts
        (let [o (peek work) work (pop work)
              counts (assoc counts o (inc (get counts o 0)))
              down (and (not (contains? descended o))
                        (readable? sio o (get blocks o)))]
          (recur (if down (into work (get out o)) work)
                 counts
                 (if down (conj descended o) descended)))))))

(defn- write-placed-counts!
  "Write a freshly placed tree's counts from its registration's tables:
   true when the tables validated and the counts are written. The tables
   must name the root, keep every edge inside the table, and describe
   blocks this domain holds fresh (fresh-placed-block?); any failure and
   nothing is written -- the caller walks.

   Each counted block gets the walk's words: PUB (and LEAF when the walk
   would hold it as a leaf), its count stored, its row noted as touched,
   so a durable commit forces exactly the rows the walk's writes would.
   A block the propagation never reaches is left uncounted, as the walk
   leaves what it never reaches."
  [sio root-off {:keys [blocks edges]}]
  (and (contains? blocks root-off)
       (every? (fn [[o t]] (and (contains? blocks o) (contains? blocks t))) edges)
       (every? (fn [[off _]] (fresh-placed-block? sio off)) blocks)
       (let [counts (placed-counts sio root-off blocks edges)]
         (doseq [[off n] counts]
           (let [row (alloc/desc-row sio off)]
             (set-flag! row (if (readable? sio off (get blocks off))
                              F_PUB
                              (bit-or F_PUB F_LEAF)))
             (slab/region-store-i32! (nth row 0) (nth row 1) (int n))
             (note-touch! off)))
         (swap! placed-write-counter inc)
         true)))

(defn hold-root!
  "An atom slot's hold of root value ptr, taken BEFORE the CAS that publishes it: a write that won the slot after
   this one cannot drop ptr before it is counted. A lost CAS takes it back with drop-root!.

   With *count-at-place* bound and a placement of ptr registered
   (register-placed!), the hold is taken by writing the counts from the
   placement's tables when they validate against the placed blocks; any
   doubt and the walk decides, exactly as it does for every other root.
   Written state is indistinguishable from walked state, so a lost CAS
   and a won one are unwound and kept by the same drop and flush either
   way."
  [sio ptr]
  (when (live? ptr)
    (let [reg (when *count-at-place* (take-placed! sio ptr))]
      (when-not (and reg (write-placed-counts! sio ptr reg))
        (hold! sio ptr (root-kind sio ptr))))))

(defn drop-root!
  "An atom slot lets root value ptr go: the old value after a won CAS, the attempt's own new value after a lost one."
  [sio ptr park!]
  (when (live? ptr)
    (forget-placed! sio ptr)
    (drop! sio ptr (root-kind sio ptr) park!)))

(defn free-unheld!
  "A lost attempt's allocations freed: every block of offs no holder took (still uncounted). Answers how many."
  [sio offs]
  (reduce (fn [n off]
            (let [row (alloc/desc-row sio off)]
              (if (and row (not (zero? (bit-and (flags row) F_PUB))))
                n
                (if (slab/free! sio off) (inc n) n))))
          0 offs))

(defn free-unreached!
  "A WON attempt's allocations its new root does not reach, freed: every block of offs that has a row and that no
   holder took (no PUB) — the swap function's intermediates (the first of a two-key assoc's two maps, a transient's
   discarded nodes, the value a validator saw and f replaced). hold-root! has already counted everything the new
   root reaches, and another atom's hold of a block this attempt allocated set its PUB too, so a block still without
   PUB here is held by nothing: never published, no reader can hold it. A block with no row is kept — hold-one!
   answers :norow for such a block and holds it uncounted, so it may be part of the published tree (the leak
   direction, never a use-after-free). Answers how many."
  [sio offs]
  (reduce (fn [n off]
            (let [slow (fn []
                         (let [row (alloc/desc-row sio off)]
                           (if (and row (zero? (bit-and (flags row) F_PUB)) (alloc/allocated? sio off))
                             (if (slab/free! sio off) (inc n) n)
                             n)))]
              #?(:jolt (if tk-on?
                         (case (tk-unreached* sio off)
                           0 n
                           1 (if (slab/free! sio off) (inc n) n)
                           (slow))
                         (slow))
                 :default (slow))))
          0 offs))

(defn count-of
  "How many hold the block at off: -1 uncounted, 0 parked (or claimed by a flush), k, or 2147483647 (held for ever,
   or a count past 2^31 - 1)."
  [sio off]
  (if-let [row (alloc/desc-row sio off)]
    (if (zero? (bit-and (flags row) F_PUB))
      -1
      (let [c (cnt row)]
        (cond (== c CDEAD) 0 (neg? c) 2147483647 :else c)))
    -1))

;; ---------------------------------------------------------------------------
;; The flush
;; ---------------------------------------------------------------------------

(defn- free-claimed!
  "Block off, claimed at 0 (its flags t as read before the claim, row its row): its references read, the block freed,
   then its references dropped. A block held as a leaf has none read. A block whose references this process cannot
   read (opaque, an eve-deftype not loaded here) and that was not held as a leaf is never freed here: its claimed
   count goes back to 0, uncounted. Answers 1 freed, 0 not."
  [sio off kind row t park!]
  (if (or (= kind :opaque) (and (zero? (bit-and t F_LEAF)) (not (readable? sio off kind))))
    (do (slab/region-store-i32! (nth row 0) (nth row 1) 0) 0)
    (let [rs (if (zero? (bit-and t F_LEAF)) (refs sio off kind) [])   ;; read BEFORE the free hands the block back
          freed? (slab/free! sio off)]
      (doseq [[o k] rs] #?(:jolt (tk-drop-one! sio o k park!) :default (drop-one! sio o k park!)))
      (if freed? 1 0))))

#?(:jolt
   (defn- tk-free-claimed!
     "free-claimed! in Chez where the block's kind and words allow (above), row and t as free-claimed!'s (row nil:
      read here when free-claimed! needs it); else free-claimed!."
     [sio off kind row t park!]
     (let [kc (when tk-on? (tk-code kind))
           r (if kc
               (tk-free-claimed* sio off kc (not (zero? (bit-and t F_LEAF))) (if *touches* tk-touch false)
                                 (fn [o] (slab/free! sio o))
                                 (fn [o k] (park! o (nth tk-kinds k)))
                                 (fn [o k] (drop-one! sio o (nth tk-kinds k) park!)))
               -1)]
       (if (== r -1)
         (free-claimed! sio off kind (or row (alloc/desc-row sio off)) t park!)
         r))))

(defn flush!
  "One flush of zero queue q (an atom of a vector of [{:off :kind :epoch} …]).

   Entries stand in epoch order — every park stamps the epoch at park time
   and the restore below preserves the order — so the flush examines only
   the epoch-eligible PREFIX of the queue: the entries stamped below
   safe-epoch. When the head entry is already at or above safe-epoch
   (safe-epoch non-nil) no entry can pass the epoch test, and the flush
   answers 0 without draining the queue at all. (An entry stranded behind
   a disordered head simply waits for a later flush; a flush only ever
   delays a free.)

   Each prefix entry is looked at once, on its block's own two words:
   - no longer QUEUED, or claimed by another flush: it leaves (freed by another path, or served);
   - taken back and held: QUEUED and TAKEN go — a drop that zeroed it meanwhile saw QUEUED and queued nothing, so it
     is parked again here;
   - TAKEN (taken back and dropped again since the entry's epoch): queued again at the epoch now;
   - still 0, its epoch below safe-epoch (the oldest pinned reader's; nil: none pinned): claimed and freed;
   - else it stays.

   The restore writes the queue back as stays ++ unexamined suffix ++
   parks: stays carry the smallest stamps, the suffix keeps the order it
   had, and every park — this scan's, or a concurrent conj's — carries
   the epoch now, the largest stamp there is, so the queue stands in
   epoch order again for the next flush.

   (ep-fn) is the domain's epoch now, (safe-fn) its safe epoch, sampled
   once at entry: a pin registered after the sample carries an epoch at
   or above the sampled safe epoch (a pin is the root epoch its reader
   observed, and the root epoch never goes back), so sampling before the
   drain is never less conservative than sampling after it. With no
   reader pinned (safe-epoch nil) the whole queue is eligible, and the
   flush runs again over the blocks it parked, so a dropped tree is
   freed whole. Answers the blocks freed."
  [sio q ep-fn safe-fn]
  (let [safe (safe-fn)
        head (first @q)]
    (if (and (some? safe) (some? head) (not (< (:epoch head) safe)))
      0
      (loop [rounds 0 freed 0]
        (let [entries (loop [] (let [v @q] (if (compare-and-set! q v []) v (recur))))
              ;; the epoch-eligible prefix: the entries stamped below
              ;; safe (the whole queue when safe is nil)
              k (if (nil? safe)
                  (count entries)
                  (loop [i 0]
                    (if (and (< i (count entries))
                             (< (:epoch (nth entries i)) safe))
                      (recur (inc i))
                      i)))
              prefix (subvec entries 0 k)
              suffix (subvec entries k)
              parked (volatile! 0)
              park! (fn [o k] (vswap! parked inc) (swap! q conj {:off o :kind k :epoch (ep-fn)}))
              stay (volatile! [])
              n (reduce
                 (fn [n {:keys [off kind epoch] :as e}]
                   (let [slow (fn []
                                (let [row (alloc/desc-row sio off)
                                      t (if row (flags row) 0)
                                      c (if row (cnt row) CDEAD)]
                                  (cond
                                    (or (zero? (bit-and t F_QUEUED)) (== c CDEAD)) n
                                    (not (zero? c))
                                    (do (clear-flags! row (bit-or F_QUEUED F_TAKEN))
                                        (when (and (zero? (cnt row)) (not (set-flag! row F_QUEUED)))
                                          (park! off kind))
                                        n)
                                    (not (zero? (bit-and t F_TAKEN)))
                                    (do (clear-flags! row F_TAKEN) (park! off kind) n)
                                    (not (or (nil? safe) (< epoch safe)))
                                    (do (vswap! stay conj e) n)
                                ;; THE STILL-ZERO CHECK, one CAS: 0 -> CDEAD claims it (a hold racing in is refused)
                                    (not (zero? (ccas row 0 CDEAD)))
                                    (do (vswap! stay conj e) n)
                                    :else
                                    (do (clear-flags! row (bit-or F_QUEUED F_PUB))
                                        (+ n #?(:jolt (tk-free-claimed! sio off kind row t park!)
                                                :default (free-claimed! sio off kind row t park!)))))))]
                 ;; jolt: the same look in Chez (above), its claim's free-claimed! too
                     #?(:jolt (if tk-on?
                                (case (tk-flush-entry* sio off (or (nil? safe) (< epoch safe)))
                                  0 n
                                  1 (do (park! off kind) n)
                                  2 (do (vswap! stay conj e) n)
                                  3 (+ n (tk-free-claimed! sio off kind nil 0 park!))
                                  4 (+ n (tk-free-claimed! sio off kind nil F_LEAF park!))
                                  (slow))
                                (slow))
                        :default (slow))))
                 0 prefix)]
          ;; restore in epoch order: stays, then the unexamined
          ;; suffix, then whatever this scan (park!) or a concurrent
          ;; conj put on q since the drain — all stamped at the
          ;; epoch now, behind everything else
          (swap! q (fn [parks] (into [] (concat @stay suffix parks))))
          (if (and (nil? safe) (pos? @parked) (< rounds 4096))
            (recur (inc rounds) (+ freed n))
            (+ freed n)))))))
