(ns eve.deftype-proto.alloc
  "Slab-based allocator for EVE — shared CLJ/CLJS implementation.

   ARCHITECTURE:
   ═══════════════════════════════════════════════════════════════

   Multiple SharedArrayBuffers (CLJS) or mmap files (JVM) — one per size
   class — each with:
   - Fixed-size blocks (no coalescing)
   - Bitmap free-tracking (SIMD-accelerated on CLJS, IMemRegion CAS on JVM)
   - Independent growth via memory.grow (CLJS) or file truncation (JVM)

   ADDRESSING:
   ═══════════════════════════════════════════════════════════════

   All node offsets are 'slab-qualified': a 32-bit value encoding both the
   slab class AND the block index within that slab.

   Format: [class_idx:3 bits | block_idx:29 bits]
   - class_idx 0-5: slab classes (32B..1024B)
   - class_idx 6: overflow (old-style allocator)
   - class_idx 7: reserved/sentinel
   - block_idx: up to 536M blocks per slab

   ISLABIO:
   ═══════════════════════════════════════════════════════════════

   ISlabIO is the new platform-neutral protocol for slab block I/O.
   - CLJS: CljsSlabIO delegates to DataView-based alloc fns (hot path)
   - JVM:  JvmSlabCtx holds one IMemRegion per slab file and accesses
           block data via direct byte reads"
  (:refer-clojure :exclude [aget aset alength byte-array short-array int-array float-array
                            double-array object-array into-array unchecked-byte
                            unchecked-int unsigned-bit-shift-right long double locking bytes
                            shorts ints floats doubles objects defdelay])
  (:require
   [eve.host :refer [aget aset alength byte-array short-array int-array float-array
                     double-array object-array into-array unchecked-byte unchecked-int
                     unsigned-bit-shift-right long double locking bytes shorts ints floats
                     doubles objects defdelay field]]
   [eve.slab-io :as slab]
   [eve.fsync :as fsync]
   [eve.deftype-proto.coalesc :as coalesc]
   [eve.deftype-proto.data :as d]
   [eve.deftype-proto.serialize :as ser]
   [eve.region :as region]
   [eve.mem :as mem]
   [eve.codec :as codec]
   [eve.encoding :as enc]
   #?(:jolt [jolt.scheme :as scheme])))

(defn- region-opts
  "The open-mmap-region opts that reopen a file the way r was opened — a
   slab class grown by another process is re-mapped with the same kind."
  [r]
  (if (region/lustre-region? r) {:lustre? true} nil))

;;=============================================================================
;; Slab-Qualified Offset Encoding  (shared)
;;=============================================================================

(defn- force-grown!
  "Force the sizes of slab files a class growth just extended (each file's first bytes: an msync of a file's range
   commits its size as fdatasync does). Growth is rare (a class doubles); a redo-log commit (eve.atom, jlog v2)
   forces no slab file, so every block its record names must lie in a file whose size a crash keeps."
  [& regions]
  (doseq [r regions]
    ;; The descriptor-count/flag files of a small class can be only
    ;; 32 bytes. mmap.flush correctly rejects a 64-byte range there;
    ;; force the existing prefix, never a range beyond the mapping.
    (when r (mem/sync-region! r 0 (min 64 (mem/-byte-length r))))))

(defn- fill-zero!
  "Write zeros over the first N bytes of a new file's region R, so the file has no hole: eve.fsync forces a set of
   files with one flush only when each is hole-free. Run by a domain's creator, before any other process can open the
   domain (a hole filled later could race another process allocating there)."
  [r n]
  (loop [off 0]
    (when (< off n)
      (let [k (min 65536 (- n off))]
        (mem/-write-bytes! r off (byte-array k))
        (recur (+ off k))))))

(def ^:const CLASS_BITS 3)
(def ^:const BLOCK_IDX_BITS 29)
(def ^:const BLOCK_IDX_MASK (dec (bit-shift-left 1 BLOCK_IDX_BITS)))
(def ^:const OVERFLOW_CLASS_IDX 6)
(def ^:const SENTINEL_CLASS_IDX 7)

;; NIL sentinel: all bits set = class 7, block 0x1FFFFFFF
(def ^:const NIL_OFFSET -1)

(defn encode-slab-offset
  "Encode a slab class index and block index into a slab-qualified offset."
  [class-idx block-idx]
  (bit-or (bit-shift-left class-idx BLOCK_IDX_BITS)
          (bit-and block-idx BLOCK_IDX_MASK)))

(defn decode-class-idx
  "Extract the slab class index from a slab-qualified offset.
   Treats the offset as an unsigned 32-bit integer (handles sign-extended i32 reads).
   A primitive long on the JVM: every slab address is computed from it (boxed, it was a Long per read)."
  ^long [slab-offset]
  (unsigned-bit-shift-right (bit-and (long slab-offset) 0xFFFFFFFF) BLOCK_IDX_BITS))

(defn decode-block-idx
  "Extract the block index from a slab-qualified offset.
   Treats the offset as an unsigned 32-bit integer (handles sign-extended i32 reads).
   A primitive long on the JVM, as decode-class-idx."
  ^long [slab-offset]
  (bit-and (bit-and (long slab-offset) 0xFFFFFFFF) BLOCK_IDX_MASK))

;;=============================================================================
;; ISlabIO Protocol  (shared)
;;=============================================================================
;; Platform-neutral interface for slab block I/O.
;; CLJS implementations use DataView; JVM uses IMemRegion byte reads.
;; HAMT algorithms (map.cljc, vec.cljc, etc.) receive an ISlabIO ctx
;; instead of reaching for module-level DataView state.

(defprotocol ISlabIO
  "Abstraction over slab block I/O.
   slab-offset is always a slab-qualified offset [class:3 | block:29].
   field-off   is a byte offset within the block (relative to block start)."

  (-sio-read-u8   [ctx slab-offset field-off]
    "Read one unsigned byte from slab-offset+field-off.")

  (-sio-write-u8!  [ctx slab-offset field-off val]
    "Write one byte to slab-offset+field-off.")

  (-sio-read-u16  [ctx slab-offset field-off]
    "Read a little-endian u16 from slab-offset+field-off.")

  (-sio-write-u16! [ctx slab-offset field-off val]
    "Write a little-endian u16 to slab-offset+field-off.")

  (-sio-read-i32  [ctx slab-offset field-off]
    "Read a little-endian i32 from slab-offset+field-off.")

  (-sio-write-i32! [ctx slab-offset field-off val]
    "Write a little-endian i32 to slab-offset+field-off.")

  (-sio-cas-i32! [ctx slab-offset field-off expected desired]
    "Atomic compare-and-exchange on the i32 at slab-offset+field-off.
     Returns the *old* value — success iff (= returned expected).
     Used by eve-deftype (cas! field expected new) on ^:volatile-mutable fields.")

  (-sio-read-bytes [ctx slab-offset field-off len]
    "Read len bytes starting at slab-offset+field-off.
     Returns a platform byte array (Uint8Array on CLJS, byte[] on JVM).")

  (-sio-write-bytes! [ctx slab-offset field-off src]
    "Write src bytes to slab-offset+field-off.")

  (-sio-alloc!    [ctx size-bytes]
    "Allocate a block of at least size-bytes. Returns slab-qualified offset.
     Throws on OOM.")

  (-sio-free!     [ctx slab-offset]
    "Free a block. Returns true if freed, false on double-free.")

  (-sio-copy-block! [ctx dst-slab-offset dst-field-off src-slab-offset src-field-off len]
    "Bulk copy len bytes from src to dst within slab memory.
     Both offsets are slab-qualified; field-offs are byte offsets within block."))

(defprotocol ISlabRunAlloc
  "A run claim (flat Eve, IMPL-PLAN lane Z2): n consecutive blocks of one
   class, claimed in one call where the room is known to be free. A slab I/O
   that can claim runs implements this; every other slab I/O is served by
   alloc-run!'s default, which loops -sio-alloc!."
  (-sio-alloc-run! [ctx class-idx n]
    "The slab offset of the first of n consecutive allocated blocks of
     class-idx, or nil when no free run of n exists (nothing claimed)."))

(defprotocol IFlatDoor
  "The flat door (the unified ladder's alloc_flat_block, plan §2.4):
   a slab I/O that can place flat blocks on ladder rungs implements
   this; every other slab I/O is served by alloc-flat-block!'s
   default, which degrades to -sio-alloc! (placement only — the
   block is an ordinary block there)."
  (-sio-alloc-flat-block! [ctx size-bytes]
    "A flat block of size-bytes: its slab-qualified offset. At most
     65536 and at least 1048576 take the ordinary path; a whole-chunk
     size (2..15 chunks of 65536) takes its rung; any other size
     above 65536 is a single non-decomposed flat block — refused."))

(defn alloc-flat-block!
  "A flat block of size-bytes through ctx's flat door: its
   slab-qualified offset. See IFlatDoor for the routing; on a ctx
   without the door this is -sio-alloc!."
  [ctx size-bytes]
  (if (satisfies? IFlatDoor ctx)
    (-sio-alloc-flat-block! ctx size-bytes)
    (-sio-alloc! ctx size-bytes)))

(def ^:const CLASS_BLOCK_SIZES [32 64 128 256 512 1024])

(defn alloc-run!
  "n blocks of class-idx (0-5) for sio: a vector of the blocks' slab-qualified
   offsets in ascending order, or nil when a run-claiming slab I/O has no
   free run of n. The default (W0.4) loops -sio-alloc! once per block, so
   every host is correct before any is fast; the offsets it answers are
   allocated but not consecutive. Throws for the overflow class, whose
   blocks have no fixed size."
  [sio class-idx n]
  (cond
    (zero? n) []
    (= class-idx OVERFLOW_CLASS_IDX)
    (throw (ex-info "alloc-run!: the overflow class has no fixed block size"
                    {:class-idx class-idx :n n}))
    (satisfies? ISlabRunAlloc sio)
    (when-let [first (-sio-alloc-run! sio class-idx n)]
      (let [base (decode-block-idx first)]
        (mapv (fn [i] (encode-slab-offset class-idx (+ base i))) (range n))))
    :else
    (mapv (fn [_] (-sio-alloc! sio (nth CLASS_BLOCK_SIZES class-idx))) (range n))))

(defprotocol ISlabRegion
  "Where a slab block's field lives, for the region's own operations that
   ISlabIO does not carry (wait/notify on an i32)."
  (-sio-mem-region [ctx slab-offset field-off]
    "[region byte-off]: the IMemRegion holding slab-offset+field-off and the
     field's byte offset within it."))

;; The header-tag reader for eve.mem (which cannot require alloc — a cycle):
;; byte 0 of a slab block is its type-id. Registered on every host, as a named
;; fn: a fn that a top-level form makes is interpreted on clojerl (its Core
;; Erlang evaluator), a defn's compiled — and every read of a value calls this.
;; jolt: eve.slab-io's macros expand to these (defined with LoggingSlabIO, below)
#?(:jolt (declare fast-read-u8 fast-read-u16 fast-read-i32 fast-read-bytes
                  fast-write-u8! fast-write-u16! fast-write-i32!))

(defn read-header-tag
  "The type-id byte at the start of the block at slab-off."
  [sio slab-off]
  (slab/read-u8 sio slab-off 0))
(ser/register-header-tag-reader! read-header-tag)

;;=============================================================================
;; JvmSlabCtx — a slab domain over IMemRegions (every host)
;;=============================================================================

     ;; The slab context over a set of IMemRegions — every host's (its regions
     ;; are each host's adapter's; this code is not). A domain is one of these.

     (declare ctx-alloc! ctx-free! ctx-alloc-run!)

     ;; Every ISlabIO operation takes an explicit sio (JvmSlabCtx). Constructors
     ;; called without one allocate in current-sio: the running swap!'s domain
     ;; (d/*domain-sio*). Outside a swap/domain context current-sio THROWS
     ;; (construction law, 2026-11-11) — the 2026-10-16 automatic process-heap
     ;; fallback is abolished; only Eve plumbing uses plumbing-sio.

     ;; There is no thread-local allocation log either: a swap's allocations
     ;; are recorded by the per-swap LoggingSlabIO wrapper (below), and the
     ;; nodes a path-copy replaces are found by the retire-time structural
     ;; diff (eve.atom), on every host alike.

     ;; jolt: one Chez procedure per slab access computes the block's region and address (the offset's class and
     ;; block, the class's data offset and block size: fixnum ops on the arrays' own vectors) and calls the region
     ;; op with them, where the shared body is two decodes, three host agets and the arithmetic, each a dispatched
     ;; call with a wrap64 on jolt. The same region ops, the same bytes; other hosts read the :default arms.
     #?(:jolt
        (do
          (scheme/eval-string
           "(begin
              (define-syntax eve-sio-ref
                (syntax-rules ()
                  ((_ a i) (let ((v (jolt-array-vec a))) (if (fxvector? v) (fxvector-ref v i) (vector-ref v i))))))
              (define-syntax eve-sio-at
                (syntax-rules ()
                  ((_ rs dos bss so fo r a body)
                   (let* ((u (logand so #xFFFFFFFF)) (ci (fxsrl u 29)) (bi (fxlogand u #x1FFFFFFF))
                          (r (eve-sio-ref rs ci)) (a (+ (eve-sio-ref dos ci) (* bi (eve-sio-ref bss ci)) fo)))
                     body))))
              (define (eve-sio-get rs dos bss so fo op) (eve-sio-at rs dos bss so fo r a (op r a)))
              (define (eve-sio-put rs dos bss so fo v op) (eve-sio-at rs dos bss so fo r a (op r a v)))
              (define (eve-sio-u16 rs dos bss so fo pl)
                (eve-sio-at rs dos bss so fo r a (logor (pl r a) (ash (pl r (+ a 1)) 8))))
              (define (eve-sio-put-u16 rs dos bss so fo v ps)
                (eve-sio-at rs dos bss so fo r a (begin (ps r a (logand v 255)) (ps r (+ a 1) (logand (ash v -8) 255))))))")
          (def ^:private sio-get* (scheme/proc "eve-sio-get"))
          (def ^:private sio-put* (scheme/proc "eve-sio-put"))
          (def ^:private sio-u16* (scheme/proc "eve-sio-u16"))
          (def ^:private sio-put-u16* (scheme/proc "eve-sio-put-u16"))))

     ;; ── A heap region grown in place ─────────────────────────────────────────
     ;; A heap class grows by extension, never by copy: the grown region's first bytes ARE the region it grew from (the
     ;; same memory), the rest is fresh heap memory. Another thread that read the class's region before the growth and
     ;; writes through it — a bitmap claim, a block's bytes, a count, an atom's root CAS — writes the memory every later
     ;; read finds. Before, a heap class grew by replacement (a new region, the old bytes copied in, the new one
     ;; published) and such a write, landing in the old region after the copy, was lost (eve.heap-growth-race-test). A
     ;; file-backed class already grew this way: its re-map reuses the old mapping's windows.

     (defn- part-at
       "The index of the part of a grown region (STARTS, each part's first byte) holding byte OFF."
       ^long [^ints starts ^long off]
       (loop [i (dec (alength starts))]
         (if (or (zero? i) (>= off (aget starts i))) i (recur (dec i)))))

     (defn- part-end
       "The byte after part I of a grown region of SIZE bytes (STARTS, each part's first byte)."
       ^long [^ints starts ^long size ^long i]
       (if (< (inc i) (alength starts)) (aget starts (int (inc i))) size))

     (deftype GrownRegion [^objects parts ^ints starts ^long size]
       ;; PARTS, in order: the region never grown, then each growth's fresh heap region; STARTS: each part's first byte
       ;; here. Every boundary is 4-aligned, so an aligned word lies in one part. A bitmap class's boundary is a block
       ;; boundary (each growth adds whole blocks), so its blocks lie in one part; the coalescing class's is not: its
       ;; growth merges the new space into the free block at the region's end (coalesc/grow-coalesc-region!), and a
       ;; block allocated there spans the boundary. Bulk ops and plain loads that span a boundary are split.
       mem/IMemRegion
       (-byte-length [_] size)
       (-load-i32 [_ off] (let [i (part-at starts off)] (mem/-load-i32 (aget parts i) (- (long off) (aget starts i)))))
       (-store-i32! [_ off v] (let [i (part-at starts off)] (mem/-store-i32! (aget parts i) (- (long off) (aget starts i)) v)))
       (-cas-i32! [_ off e d] (let [i (part-at starts off)] (mem/-cas-i32! (aget parts i) (- (long off) (aget starts i)) e d)))
       (-add-i32! [_ off d] (let [i (part-at starts off)] (mem/-add-i32! (aget parts i) (- (long off) (aget starts i)) d)))
       (-sub-i32! [_ off d] (let [i (part-at starts off)] (mem/-sub-i32! (aget parts i) (- (long off) (aget starts i)) d)))
       (-exchange-i32! [_ off v] (let [i (part-at starts off)] (mem/-exchange-i32! (aget parts i) (- (long off) (aget starts i)) v)))
       (-load-i64 [_ off] (let [i (part-at starts off)] (mem/-load-i64 (aget parts i) (- (long off) (aget starts i)))))
       (-store-i64! [_ off v] (let [i (part-at starts off)] (mem/-store-i64! (aget parts i) (- (long off) (aget starts i)) v)))
       (-cas-i64! [_ off e d] (let [i (part-at starts off)] (mem/-cas-i64! (aget parts i) (- (long off) (aget starts i)) e d)))
       (-add-i64! [_ off d] (let [i (part-at starts off)] (mem/-add-i64! (aget parts i) (- (long off) (aget starts i)) d)))
       (-sub-i64! [_ off d] (let [i (part-at starts off)] (mem/-sub-i64! (aget parts i) (- (long off) (aget starts i)) d)))
       (-wait-i32! [_ off e ms] (let [i (part-at starts off)] (mem/-wait-i32! (aget parts i) (- (long off) (aget starts i)) e ms)))
       (-notify-i32! [_ off n] (let [i (part-at starts off)] (mem/-notify-i32! (aget parts i) (- (long off) (aget starts i)) n)))
       (-supports-watch? [_] (mem/-supports-watch? (aget parts 0)))
       (-read-bytes [_ off len]
         (let [off (long off) len (long len)
               i (part-at starts off)
               local (- off (aget starts i))]
           (if (<= (+ off len) (part-end starts size i))
             (mem/-read-bytes (aget parts i) local len)
             (let [out (byte-array len)]
               (loop [o off done 0]
                 (when (< done len)
                   (let [j (part-at starts o)
                         lo (- o (aget starts j))
                         n (min (- len done) (- (part-end starts size j) o))]
                     (enc/arraycopy (mem/-read-bytes (aget parts j) lo n) 0 out done n)
                     (recur (+ o n) (+ done n)))))
               out))))
       (-write-bytes! [_ off src]
         (let [off (long off)
               len (long (alength ^bytes src))
               i (part-at starts off)]
           (if (<= (+ off len) (part-end starts size i))
             (mem/-write-bytes! (aget parts i) (- off (aget starts i)) src)
             (loop [o off done 0]
               (when (< done len)
                 (let [j (part-at starts o)
                       n (min (- len done) (- (part-end starts size j) o))
                       b (byte-array n)]
                   (enc/arraycopy src done b 0 n)
                   (mem/-write-bytes! (aget parts j) (- o (aget starts j)) b)
                   (recur (+ o n) (+ done n))))))))
       mem/IPlainLoad
       (-plain-load-i32 [this off]
         (let [off (long off)
               i (part-at starts off)]
           (if (<= (+ off 4) (part-end starts size i))
             (mem/-plain-load-i32 (aget parts i) (- off (aget starts i)))
             (let [b (mem/-read-bytes this off 4)
                   u (bit-or (bit-and (aget ^bytes b 0) 0xFF)
                             (bit-shift-left (bit-and (aget ^bytes b 1) 0xFF) 8)
                             (bit-shift-left (bit-and (aget ^bytes b 2) 0xFF) 16)
                             (bit-shift-left (bit-and (aget ^bytes b 3) 0xFF) 24))]
               (if (>= u 2147483648) (- u 4294967296) u)))))
       (-plain-load-u8 [_ off]
         (let [i (part-at starts off)] (mem/-plain-load-u8 (aget parts i) (- (long off) (aget starts i)))))
       mem/IPlainStore
       (-plain-store-i32! [this off v]
         (let [off (long off)
               i (part-at starts off)]
           (if (<= (+ off 4) (part-end starts size i))
             (mem/-plain-store-i32! (aget parts i) (- off (aget starts i)) v)
             (let [b (byte-array 4)]
               (aset b 0 (unchecked-byte (bit-and v 0xFF)))
               (aset b 1 (unchecked-byte (bit-and (bit-shift-right v 8) 0xFF)))
               (aset b 2 (unchecked-byte (bit-and (bit-shift-right v 16) 0xFF)))
               (aset b 3 (unchecked-byte (bit-and (bit-shift-right v 24) 0xFF)))
               (mem/-write-bytes! this off b)))))
       (-plain-store-u8! [_ off v]
         (let [i (part-at starts off)] (mem/-plain-store-u8! (aget parts i) (- (long off) (aget starts i)) v))))

     (defn contiguous-at
       "[region off]: a region whose own memory holds the LEN bytes at OFF of region R in one piece — R itself, or the
        part of a grown region (GrownRegion) holding them — or nil when they span two parts (a coalescing block across
        a growth boundary). For a caller that works on a region's mapping directly (jank's typed views)."
       [r off len]
       (if (instance? GrownRegion r)
         (let [off (long off)
               ^ints st (field ^GrownRegion r starts)
               i (part-at st off)]
           (when (<= (+ off (long len)) (part-end st (field ^GrownRegion r size) i))
             [(aget ^objects (field ^GrownRegion r parts) (int i)) (- off (aget st (int i)))]))
         [r off]))

     (deftype JvmSlabCtx
       [^objects regions         ;; IMemRegion[6+] — one per slab class (data files)
        ^objects bitmap-regions  ;; IMemRegion[6+] — one per slab class (bitmap files)
        ^ints    data-offsets    ;; byte offset of data region per class
        ^ints    bitmap-offsets  ;; byte offset of bitmap per class (0 for split files)
        ^ints    total-blocks    ;; total blocks per class
        ^ints    block-sizes     ;; block size per class [32 64 128 256 512 1024]
        ^objects file-paths      ;; String[6+] — data file paths for lazy growth
        ^objects bitmap-paths    ;; String[6+] — bitmap file paths for lazy growth
        ^ints    max-blocks      ;; max blocks per class (growth cap)
        ^objects desc-regions    ;; IMemRegion[6+] — each bitmap class's descriptor COUNT column (data.cljc: the slab's
                                 ;; own region for a heap / SAB slab, its .slabN.desc-count file for an mmap one; nil for class 6)
        ^objects desc-flags-regions ;; IMemRegion[6+] — each bitmap class's descriptor FLAGS column (the slab's own
                                 ;; region for a heap / SAB slab — the column sits right after the COUNT column —
                                 ;; its .slabN.desc-flags file for an mmap one; nil for class 6)
        ^objects desc-pointer-regions ;; IMemRegion[6+] — each bitmap class's descriptor POINTER column (the
                                 ;; digest-cache side-block pointer, coalesc/DESC_DIGEST_PTR; the slab's own
                                 ;; region for a heap / SAB slab — the column sits right after the FLAGS
                                 ;; column — its .slabN.desc-pointer file for an mmap one; nil for class 6)
        ^ints    desc-offsets    ;; byte offset of the COUNT column in desc-regions' region (block i's count entry
                                 ;; at + i * 4; its flags entry at the same offset in desc-flags-regions, + 4 * total
                                 ;; instead when the two regions are one — a heap / SAB slab; its pointer entry
                                 ;; likewise in desc-pointer-regions, + 8 * total when the regions are one)
        ^long    mem-budget      ;; the domain's byte budget (creation parameter :mem-budget); 0 = no budget.
                                 ;; Growth that would push the domain's total region bytes past it is
                                 ;; refused, and the allocation names the budget — never the JVM's OOM.
        ^long    segment-bytes]  ;; the domain's region mapping window (creation parameter
                                 ;; :segment-bytes); 0 = the region adapter's default.  Presentation,
                                 ;; not format: growth/refresh reopens carry it and reuse each
                                 ;; file's old region's unchanged windows (the delta maps).

       ISlabIO

       (-sio-read-u8 [_ slab-offset field-off]
         #?(:jolt (sio-get* regions data-offsets block-sizes slab-offset field-off region/plain-load-u8-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             ;; a plain load (eve.mem/IPlainLoad): no allocation where the region has a plain vehicle; a class grown
             ;; in place loads from the part holding the block
             (let [g (+ base (long field-off))]
               (if (instance? GrownRegion region)
                 (let [^ints st (field ^GrownRegion region starts)
                       i (part-at st g)]
                   (mem/-plain-load-u8 (aget ^objects (field ^GrownRegion region parts) (int i)) (- g (aget st (int i)))))
                 (mem/-plain-load-u8 region g))))))

       (-sio-write-u8! [_ slab-offset field-off val]
         #?(:jolt (sio-put* regions data-offsets block-sizes slab-offset field-off val region/plain-store-u8-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             (mem/-plain-store-u8! region (+ base (long field-off)) val))))

       (-sio-read-u16 [_ slab-offset field-off]
         #?(:jolt (sio-u16* regions data-offsets block-sizes slab-offset field-off region/plain-load-u8-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)
                 b         (mem/-read-bytes region (+ base field-off) 2)]
             ;; Little-endian u16
             (bit-or (bit-and (aget ^bytes b 0) 0xFF)
                     (bit-shift-left (bit-and (aget ^bytes b 1) 0xFF) 8)))))

       (-sio-write-u16! [_ slab-offset field-off val]
         #?(:jolt (sio-put-u16* regions data-offsets block-sizes slab-offset field-off val region/plain-store-u8-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             (mem/-write-bytes! region (+ base field-off)
                                (enc/bytes-of [(bit-and val 0xFF)
                                               (bit-and (unsigned-bit-shift-right val 8) 0xFF)])))))

       (-sio-read-i32 [_ slab-offset field-off]
         #?(:jolt (sio-get* regions data-offsets block-sizes slab-offset field-off region/plain-load-i32-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             ;; Little-endian i32 through the PLAIN byte path (the u16
             ;; pair's shape), never the region's atomic -load-i32: slab
             ;; payload words are packed at arbitrary offsets (HAMT node
             ;; write-kv! lays out [klen:i32][k][vlen:i32][v], so vlen
             ;; lands at 4+klen), and IMemRegion's contract requires
             ;; 4-byte alignment for its atomic ops -- arm64 faults on a
             ;; misaligned atomic (F-REGION-ATOMIC-ALIGN). Payload words
             ;; are not atomic fields: a node is immutable once published
             ;; and publication is ordered by the root CAS, so a plain
             ;; read is the correct semantics. Real atomic words (root
             ;; fields, doorbells, CAS) go through mem/ directly, aligned.
             ;; IPlainLoad's i32: plain, any alignment, little-endian -- the same bytes. A class grown in place loads
             ;; from the part holding the word; a word across a part boundary (a coalescing block spans one) through
             ;; the grown region's own load, which splits it
             (let [g (+ base (long field-off))]
               (if (instance? GrownRegion region)
                 (let [^ints st (field ^GrownRegion region starts)
                       i (part-at st g)]
                   (if (<= (+ g 4) (part-end st (field ^GrownRegion region size) i))
                     (mem/-plain-load-i32 (aget ^objects (field ^GrownRegion region parts) (int i)) (- g (aget st (int i))))
                     (mem/-plain-load-i32 region g)))
                 (mem/-plain-load-i32 region g))))))

       (-sio-write-i32! [_ slab-offset field-off val]
         #?(:jolt (sio-put* regions data-offsets block-sizes slab-offset field-off val region/plain-store-i32-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             ;; Plain bytes, as -sio-write-u16!: see -sio-read-i32 --
             ;; payload words are packed, never atomic fields. The byte
             ;; layout is unchanged, so seals stay byte-identical.
             (mem/-plain-store-i32! region (+ base (long field-off)) val))))

       (-sio-cas-i32! [_ slab-offset field-off expected desired]
         (let [class-idx (decode-class-idx slab-offset)
               block-idx (decode-block-idx slab-offset)
               base      (+ (aget data-offsets class-idx)
                            (* block-idx (aget block-sizes class-idx)))
               region    (aget regions class-idx)]
           (mem/-cas-i32! region (+ base field-off) expected desired)))

       (-sio-read-bytes [_ slab-offset field-off len]
         #?(:jolt (sio-put* regions data-offsets block-sizes slab-offset field-off len region/read-bytes-op)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             (mem/-read-bytes region (+ base field-off) len))))

       (-sio-write-bytes! [_ slab-offset field-off src]
         #?(:jolt (sio-put* regions data-offsets block-sizes slab-offset field-off src mem/-write-bytes!)
            :default
            (let [class-idx (decode-class-idx slab-offset)
                 block-idx (decode-block-idx slab-offset)
                 base      (+ (aget data-offsets class-idx)
                              (* block-idx (aget block-sizes class-idx)))
                 region    (aget regions class-idx)]
             (mem/-write-bytes! region (+ base field-off) src))))

       (-sio-alloc! [ctx size-bytes] (ctx-alloc! ctx size-bytes))

       (-sio-copy-block! [_ dst-slab-offset dst-field-off src-slab-offset src-field-off len]
         (let [src-ci  (decode-class-idx src-slab-offset)
               src-bi  (decode-block-idx src-slab-offset)
               src-base (+ (aget data-offsets src-ci) (* src-bi (aget block-sizes src-ci)))
               src-rgn  (aget regions src-ci)
               dst-ci  (decode-class-idx dst-slab-offset)
               dst-bi  (decode-block-idx dst-slab-offset)
               dst-base (+ (aget data-offsets dst-ci) (* dst-bi (aget block-sizes dst-ci)))
               dst-rgn  (aget regions dst-ci)]
           (mem/copy-region! src-rgn (+ src-base (long src-field-off))
                             dst-rgn (+ dst-base (long dst-field-off))
                             len)))

       (-sio-free! [ctx slab-offset] (ctx-free! ctx slab-offset))

       ISlabRunAlloc
       (-sio-alloc-run! [ctx class-idx n] (ctx-alloc-run! ctx class-idx n))

       ISlabRegion
       (-sio-mem-region [_ slab-offset field-off]
         (let [class-idx (decode-class-idx slab-offset)
               block-idx (decode-block-idx slab-offset)
               base      (+ (aget data-offsets class-idx)
                            (* block-idx (aget block-sizes class-idx)))
               g         (+ base field-off)
               region    (aget regions class-idx)]
           ;; a bitmap class grown in place: the part holding the block (its blocks lie in one part), so a caller that
           ;; works on a region's own mapping gets one that has it (jank's in-place compare and typed views take the
           ;; region's base address: a GrownRegion has none). A coalescing block may span two parts: the grown region,
           ;; whose word ops find the part (an aligned word lies in one).
           (if (and (instance? GrownRegion region) (not (== class-idx OVERFLOW_CLASS_IDX)))
             (let [^ints st (field ^GrownRegion region starts)
                   i (part-at st g)]
               [(aget ^objects (field ^GrownRegion region parts) (int i)) (- g (aget st (int i)))])
             [region g]))))

     ;; The allocator: JvmSlabCtx's -sio-alloc! / -sio-free!, and what a host's
     ;; slab-io calls for a domain directly (eve.slab-io alloc! / free!). Its
     ;; header words and bitmaps are read and written through eve.slab-io's
     ;; region names.

     (defn- ctx-domain-bytes
       "The domain's total region bytes: every distinct region the ctx holds,
        counted once (a class's data, bitmap and descriptor columns are each
        their own region, heap or mmap; a region shared twice counts once). Computed only at
        growth time, where doubling makes the walk's cost noise. The
        distinctness walk is by identity over a plain vector — this section
        is shared by every host, so no java.util identity set here (it broke
        the basilisp load of this file; the walk is over <=35 regions and
        runs only at growth time, where its cost is noise by the same
        argument as the walk itself)."
       [^JvmSlabCtx ctx]
       (let [count-region (fn [[seen total] r]
                            (if (some #(identical? % r) seen)
                              [seen total]
                              [(conj seen r)
                               (+ total (long (mem/-byte-length r)))]))
             count-array  (fn [acc ^objects rs]
                            (reduce (fn [acc i]
                                      (if-let [r (aget rs i)]
                                        (count-region acc r)
                                        acc))
                                    acc (range (alength rs))))]
         (second (reduce count-array [[] 0]
                         [(field ctx regions)
                          (field ctx bitmap-regions)
                          (field ctx desc-regions)
                          (field ctx desc-flags-regions)
                          (field ctx desc-pointer-regions)]))))

     (defn- budget-allows?
       "True when growing the domain by add-bytes stays within its :mem-budget
        (or it has none). The budget caps the domain's total region bytes:
        growth past it is refused at the growth points, so a budgeted domain
        spills to its caller's named error instead of growing into the host's
        hard limit (a JVM OOM, a workerd kill)."
       [^JvmSlabCtx ctx add-bytes]
       (let [budget (long (field ctx mem-budget))]
         (or (not (pos? budget))
             (<= (+ (ctx-domain-bytes ctx) (long add-bytes)) budget))))

     (defn- grow-region
       "A region of NEW-SIZE bytes whose first (byte-length R) bytes are R's own memory — writes through R and through
        the answer are one write — and the rest fresh heap memory (zero, as a new heap region is)."
       [r new-size]
       (let [old (long (mem/-byte-length r))]
         (if (<= (long new-size) old)
           r
           (let [fresh (region/make-heap-region (- (long new-size) old))
                 [ps ss] (if (instance? GrownRegion r)
                           [(vec (field ^GrownRegion r parts)) (vec (field ^GrownRegion r starts))]
                           [[r] [0]])
                 ps (conj ps fresh)
                 ss (conj ss old)
                 pa (object-array (count ps))
                 sa (int-array (count ss))]
             (dotimes [i (count ps)]
               (aset pa i (nth ps i))
               (aset sa i (int (nth ss i))))
             (GrownRegion. pa sa (long new-size))))))

     (defn- grow-coalesc-once!
       "One growth step of ctx's class-6 (coalescing) region: double its data
        size (coalesc/grow-coalesc-region!), then make the ctx's region
        physically that big — an mmap region re-opened at the new size, a heap
        region grown in place (grow-region: its bytes are not copied). Under
        the regions lock; true when the region grew, false when it is at its
        max or absent."
       [^JvmSlabCtx ctx]
       (locking (field ctx regions)
         (let [^objects regions (field ctx regions)
               region           (aget regions OVERFLOW_CLASS_IDX)]
           (when region
             (let [budget   (long (field ctx mem-budget))
                   ;; under a :mem-budget, class 6 may grow only into the
                   ;; budget the rest of the domain leaves it (the region's
                   ;; total bytes are data-off + data-size); grow-coalesc-
                   ;; region! returns nil at its max, so a capped max is a
                   ;; refused growth, never a partial one
                   max-data (if (pos? budget)
                              (let [data-off (long (aget ^ints (field ctx data-offsets) OVERFLOW_CLASS_IDX))
                                    others   (- (ctx-domain-bytes ctx) (long (mem/-byte-length region)))]
                                (min coalesc/DEFAULT_DATA_SIZE
                                     (max 0 (- budget others data-off))))
                              coalesc/DEFAULT_DATA_SIZE)
                   result (coalesc/grow-coalesc-region! region max-data)]
               (when result
                 (let [data-off (long (aget ^ints (field ctx data-offsets) OVERFLOW_CLASS_IDX))
                       fpath    (aget ^objects (field ctx file-paths) OVERFLOW_CLASS_IDX)
                       new-r    (if fpath
                                  (region/open-mmap-region fpath (+ data-off result)
                                                           (cond-> (region-opts region)
                                                             (pos? (long (field ctx segment-bytes)))
                                                             (assoc :segment-bytes (long (field ctx segment-bytes)))
                                                             region
                                                             (assoc :reuse-from region)))
                                  ;; Heap-backed: grown in place, never copied (grow-region)
                                  (grow-region (aget regions OVERFLOW_CLASS_IDX) (+ data-off result)))]
                   (aset regions OVERFLOW_CLASS_IDX new-r)
                   (slab/regions-changed! ctx)
                   true)))))))

     (defn- coalesc-alloc-growing!
       "A class-6 block of size-bytes in ctx, growing the region until the
        block fits (20 growth steps at most): its slab-qualified offset.
        The one class-6 allocation discipline: direct large blocks and
        bitmap-class spills alike come through here, so no path reaches
        class 6 without the growth the region supports."
       [^JvmSlabCtx ctx size-bytes]
       (let [^objects regions (field ctx regions)]
         (if (aget regions OVERFLOW_CLASS_IDX)
           (or (when-let [byte-off (coalesc/try-coalesc-alloc!
                                    (aget regions OVERFLOW_CLASS_IDX) size-bytes)]
                 (encode-slab-offset OVERFLOW_CLASS_IDX byte-off))
               (loop [attempts 0]
                 ;; descriptor exhaustion is not a space failure:
                 ;; growing the data region cannot mint descriptors
                 ;; (and itself consumes one) — stop and throw the
                 ;; named error instead of doubling toward it.
                 (if (coalesc/descriptors-exhausted? (aget regions OVERFLOW_CLASS_IDX))
                   (coalesc/coalesc-alloc! (aget regions OVERFLOW_CLASS_IDX) size-bytes)
                   (let [grew? (grow-coalesc-once! ctx)]
                     (if-let [byte-off (coalesc/try-coalesc-alloc!
                                        (aget regions OVERFLOW_CLASS_IDX) size-bytes)]
                       (encode-slab-offset OVERFLOW_CLASS_IDX byte-off)
                       (if (and grew? (< attempts 20))
                         (recur (inc attempts))
                         ;; when the domain's :mem-budget is what refused
                         ;; the growth, the error names it — a budgeted
                         ;; domain's ceiling is the caller's parameter,
                         ;; never the host's hard out-of-memory
                         (let [budget (long (field ctx mem-budget))]
                           (throw (if (and (pos? budget)
                                           (not (budget-allows? ctx size-bytes)))
                                    (ex-info (str "coalesc-alloc!: domain :mem-budget of " budget
                                                  " bytes reached (domain holds " (ctx-domain-bytes ctx) " bytes)")
                                             {:mem-budget budget :size size-bytes})
                                    (ex-info "coalesc-alloc!: out of memory after growth"
                                             {:size size-bytes}))))))))))
           (throw (ex-info "JvmSlabCtx: no .slab6 region for overflow alloc"
                           {:size-bytes size-bytes})))))

     (defn- coalesc-rung-alloc-growing!
       "A rung block of rung-idx in ctx, growing the region until the
        block fits (20 growth steps at most): its slab-qualified
        offset. Mirrors coalesc-alloc-growing!'s discipline."
       [^JvmSlabCtx ctx rung-idx]
       (let [^objects regions (field ctx regions)
             size-bytes       (coalesc/rung-size rung-idx)]
         (if (aget regions OVERFLOW_CLASS_IDX)
           (or (when-let [byte-off (coalesc/try-coalesc-alloc-rung!
                                    (aget regions OVERFLOW_CLASS_IDX) rung-idx)]
                 (encode-slab-offset OVERFLOW_CLASS_IDX byte-off))
               (loop [attempts 0]
                 (if (coalesc/descriptors-exhausted? (aget regions OVERFLOW_CLASS_IDX))
                   (encode-slab-offset OVERFLOW_CLASS_IDX
                                       (coalesc/coalesc-alloc-rung!
                                        (aget regions OVERFLOW_CLASS_IDX) rung-idx))
                   (let [grew? (grow-coalesc-once! ctx)]
                     (if-let [byte-off (coalesc/try-coalesc-alloc-rung!
                                        (aget regions OVERFLOW_CLASS_IDX) rung-idx)]
                       (encode-slab-offset OVERFLOW_CLASS_IDX byte-off)
                       (if (and grew? (< attempts 20))
                         (recur (inc attempts))
                         (throw (ex-info "alloc-flat-block!: out of memory after growth"
                                         {:size size-bytes}))))))))
           (throw (ex-info "JvmSlabCtx: no .slab6 region for overflow alloc"
                           {:size-bytes size-bytes})))))

     (defn ctx-alloc-flat-block!
       "A flat block of size-bytes in ctx's slabs through the flat
        door (IFlatDoor): its slab-qualified offset. At most 65536
        and at least 1048576 take the ordinary path (ctx-alloc!); a
        whole-chunk size (2..15 chunks) takes its rung; any other
        size above 65536 is a single non-decomposed flat block —
        refused (the kernel's -3): the caller decomposes (whole
        chunks on rungs, the tail in the variable class)."
       [^JvmSlabCtx ctx size-bytes]
       (cond
         (<= size-bytes 65536)   (ctx-alloc! ctx size-bytes)
         (>= size-bytes 1048576) (ctx-alloc! ctx size-bytes)
         :else
         (let [rung-idx (coalesc/rung-idx-for-size size-bytes)]
           (if (== rung-idx -1)
             (throw (ex-info (str "alloc-flat-block!: flat block of " size-bytes
                                  " bytes is not chunk-aligned — refused "
                                  "(decompose it: whole chunks on rungs, tail in the variable class)")
                             {:size size-bytes :refusal -3}))
             (coalesc-rung-alloc-growing! ctx rung-idx)))))

     (extend-type JvmSlabCtx
       IFlatDoor
       (-sio-alloc-flat-block! [ctx size-bytes]
         (ctx-alloc-flat-block! ctx size-bytes)))

     (defn- grow-heap-class!
       "Grow heap bitmap class ci of ctx to double the blocks (max-blocks caps it when positive) in place: its data,
        bitmap and descriptor-column regions each extended (grow-region) — their bytes are the same memory, not a
        copy, so a claim, a write, a count or a CAS another thread makes through a region it read before the growth
        is the class's — then the header's total and free count raised and the new total published after the regions
        (try-alloc's snapshot order). Block i stays block i. A doubling past d/MAX_HEAP_CLASS_BYTES is refused (false:
        the caller spills to the next class). Under the caller's regions lock; true when grown."
       [^JvmSlabCtx ctx ci]
       (let [^objects regions (field ctx regions)
             old-r              (aget regions ci)
             blk-size           (long (aget ^ints (field ctx block-sizes) ci))
             old-total          (long (aget ^ints (field ctx total-blocks) ci))
             max-blks           (long (aget ^ints (field ctx max-blocks) ci))
             new-total          (d/heap-class-growth-total blk-size old-total max-blks)
             layout             (when new-total (d/mmap-slab-layout blk-size (* (long new-total) blk-size)))
             old-layout         (d/mmap-slab-layout blk-size (* old-total blk-size))]
         (when (and old-r new-total
                    ;; a :mem-budget refuses the growth whose regions would push the domain past it
                    (budget-allows? ctx (+ (- (long (:data-bytes layout)) (long (:data-bytes old-layout)))
                                           (- (long (:bitmap-bytes layout)) (long (:bitmap-bytes old-layout)))
                                           (* 3 (- (long (:desc-column-bytes layout))
                                                   (long (:desc-column-bytes old-layout)))))))
           (let [^objects bms (field ctx bitmap-regions)
                 ^objects dcs (field ctx desc-regions)
                 ^objects dfs (field ctx desc-flags-regions)
                 ^objects dps (field ctx desc-pointer-regions)
                 data-r (grow-region old-r (:data-bytes layout))
                 bm-r   (grow-region (aget bms ci) (:bitmap-bytes layout))
                 dc-r   (grow-region (aget dcs ci) (:desc-column-bytes layout))
                 df-r   (grow-region (aget dfs ci) (:desc-column-bytes layout))
                 dp-r   (grow-region (aget dps ci) (:desc-column-bytes layout))]
             ;; the regions first, then the total (a reader pairs a total with regions at least that large)
             (aset regions ci data-r)
             (aset bms ci bm-r)
             (aset dcs ci dc-r)
             (aset dfs ci df-r)
             (aset dps ci dp-r)
             ;; the header is the same memory through either region: the new blocks are free
             (mem/-store-i32! data-r d/SLAB_HDR_TOTAL_BLOCKS (int new-total))
             (mem/-add-i32! data-r d/SLAB_HDR_FREE_COUNT (int (- (long new-total) old-total)))
             (aset ^ints (field ctx total-blocks) ci (int new-total))
             (slab/regions-changed! ctx)
             true))))

     ;; jolt: ctx-alloc!'s try-alloc of a bitmap class in one Chez call where the class's data and bitmap regions are
     ;; JoltRegions on Linux x86-64 (region/chez-atomics?): the same free-count skip, total snapshot, cursor, scan
     ;; (eve-bitmap-find-free), bit CAS (eve-bitmap-alloc-cas!), cursor store (__atomic_store_4, as -store-i32!) and
     ;; free-count decrement (__atomic_fetch_add_4, as -sub-i32!), in the same order. -2 is try-alloc's nil; -1 hands
     ;; the class to the portable body before any word is written (a changed total, another region kind). Its
     ;; dispatched region and slab calls were ~5% of atom-swap-counter on jolt (profile q3b, 2026-11-23 ET).
     #?(:jolt
   (do
     (scheme/eval-string
      "(begin
              (define eve-alloc-add4
                (and eve-region-libatomic (foreign-procedure \"__atomic_fetch_add_4\" (uptr integer-32 int) integer-32)))
              (define eve-alloc-store4
                (and eve-region-libatomic (foreign-procedure \"__atomic_store_4\" (uptr integer-32 int) void)))
              (define (eve-alloc-try ctx ci)
                (let* ((v (jrec*-vals ctx)) (rg (eve-sio-ref (vector-ref v 0) ci)) (rb (eve-region-base rg)))
                  (if (not (and rb eve-alloc-add4 eve-alloc-store4))
                      -1
                      (let ((fp (eve-sio-ref (vector-ref v 6) ci)))
                        (if (and (or (not fp) (eq? fp jolt-nil)) (fx<= (#3%foreign-ref 'integer-32 rb 12) 0))
                            -2
                            (let* ((tbs (vector-ref v 4)) (total (eve-sio-ref tbs ci))
                                   (br (eve-sio-ref (vector-ref v 1) ci)) (boff (eve-sio-ref (vector-ref v 3) ci))
                                   (bb (eve-region-base br)))
                              (if (not (and bb (fixnum? total) (fx> total 0) (eqv? total (eve-sio-ref tbs ci))
                                            (fixnum? boff) (fixnum? (jrec3-f1 br))))
                                  -1
                                  (let ((bsz (jrec3-f1 br)))
                                    (let loop ((sb (modulo (#3%foreign-ref 'integer-32 rb 16) total)) (wrapped? #f))
                                      (let ((cand (eve-bitmap-find-free br bb bsz boff total sb)))
                                        (cond ((not (fixnum? cand)) -1)
                                              ((not (fx= cand -1))
                                               (if (eve-bitmap-alloc-cas! br bb boff cand)
                                                   (begin
                                                     (eve-alloc-store4 (fx+ rb 16) (modulo (fx+ cand 1) total) 5)
                                                     (eve-alloc-add4 (fx+ rb 12) -1 5)
                                                     (keep-live rg)
                                                     (fxior (fxsll ci 29) (fxand cand #x1FFFFFFF)))
                                                   (loop (fx+ cand 1) wrapped?)))
                                              ((and (not wrapped?) (fx> sb 0)) (loop 0 #t))
                                              (else -2)))))))))))))")
     (def ^:private alloc-try* (when (region/chez-atomics?) (scheme/proc "eve-alloc-try")))))

     (defn ctx-alloc!
       "A block of at least size-bytes in ctx's slabs: its slab-qualified
        offset. Classes 0-5 are bitmap slabs that grow (a file-backed class
        by extension, a heap class by replacement), then spill to the next
        class; larger blocks, and a spill past class 5, go to the coalescing
        class 6, which grows the same way."
       [^JvmSlabCtx ctx size-bytes]
       (let [^objects regions        (field ctx regions)
             ^objects bitmap-regions (field ctx bitmap-regions)
             ^ints    data-offsets   (field ctx data-offsets)
             ^ints    bitmap-offsets (field ctx bitmap-offsets)
             ^ints    total-blocks   (field ctx total-blocks)
             ^ints    block-sizes    (field ctx block-sizes)
             ^objects file-paths     (field ctx file-paths)
             ^objects bitmap-paths   (field ctx bitmap-paths)
             ^objects desc-regions   (field ctx desc-regions)
             ^objects desc-flags-regions (field ctx desc-flags-regions)
             ^objects desc-pointer-regions (field ctx desc-pointer-regions)
             class-idx (d/size->class-idx size-bytes)]
         (if (== class-idx -1)
           ;; Coalescing allocator (class 6) with lazy growth
           (coalesc-alloc-growing! ctx size-bytes)
           ;; Bitmap slab allocator (class 0-5) with lazy growth
           (letfn [(try-alloc [ci]
                     ;; A heap class (no file) grows by replacement (grow!
                     ;; below), not by this scan: once its free count
                     ;; says it is full, every allocation that spills from it
                     ;; would first scan its whole bitmap twice — nanoseconds
                     ;; a word on the JVM, a foreign call a word on jolt and
                     ;; basilisp (minutes over a large build). Skip it. A
                     ;; file-backed class keeps the scan: another process may
                     ;; have freed into it, and growing follows.
                     (when-not (and (nil? (aget file-paths ci))
                                    (<= (slab/region-load-i32 (aget regions ci) d/SLAB_HDR_FREE_COUNT) 0))
                     (let [;; Snapshot order: a remap (grow!/refresh!) publishes the
                            ;; new region BEFORE the new total, and totals only grow —
                            ;; so read total first, then the region, then total again.
                            ;; Equal totals certify the pair; a changed total means a
                            ;; remap interleaved, and the triple is re-read under the
                            ;; monitor the publishers themselves hold. (The previous
                            ;; order — region first, total third, unchecked — could
                            ;; pair the OLD bitmap with the NEW total and scan past
                            ;; its buffer: IndexOutOfBounds in imr-bitmap-find-free.)
                       total0 (aget total-blocks ci)
                       bm-rgn0 (aget bitmap-regions ci)
                       bm-off0 (aget bitmap-offsets ci)
                       [bm-rgn bm-off total]
                       (if (= total0 (aget total-blocks ci))
                         [bm-rgn0 bm-off0 total0]
                         (locking regions
                           [(aget bitmap-regions ci)
                            (aget bitmap-offsets ci)
                            (aget total-blocks ci)]))
                       ;; Lustre bitmap regions: bulk-read to avoid per-word fcntl lock
                       lustre? (region/lustre-region? bm-rgn)
                       cursor (slab/region-load-i32 (aget regions ci) d/SLAB_HDR_ALLOC_CURSOR)]
                       (loop [start-bit (mod cursor total) wrapped? false]
                         (let [candidate (if lustre?
                                           (mem/imr-bitmap-find-free-bulk bm-rgn bm-off total start-bit)
                                           (slab/bitmap-find-free bm-rgn bm-off total start-bit))]
                           (cond
                             (not= candidate -1)
                             (if (slab/bitmap-alloc-cas! bm-rgn bm-off candidate)
                               (let [slab-off (encode-slab-offset ci candidate)]
                                 (slab/region-store-i32! (aget regions ci) d/SLAB_HDR_ALLOC_CURSOR
                                                         (mod (inc candidate) total))
                                 (slab/region-sub-i32! (aget regions ci) d/SLAB_HDR_FREE_COUNT 1)
                                 slab-off)
                               (recur (inc candidate) wrapped?))

                             (and (not wrapped?) (pos? start-bit))
                             (recur 0 true)

                             :else nil))))))
                   (remap-jvm! [ci n-blocks]
                     (let [blk-size   (long (aget block-sizes ci))
                           path       (aget file-paths ci)
                           bm-path    (aget bitmap-paths ci)
                           data-bytes (+ (long d/SLAB_HEADER_SIZE) (* n-blocks blk-size))
                           bm-bytes   (d/bitmap-byte-size n-blocks)
                           ;; re-map the way the class was opened (Lustre or
                           ;; not), at the domain's segment window, each
                           ;; file reusing its own old region's unchanged
                           ;; windows — a growth re-map maps only the delta
                           seg        (long (field ctx segment-bytes))
                           opts       (cond-> (region-opts (aget regions ci))
                                        (pos? seg) (assoc :segment-bytes seg))
                           new-region (region/open-mmap-region path data-bytes (assoc opts :reuse-from (aget regions ci)))
                           new-bm     (region/open-mmap-region bm-path bm-bytes (assoc opts :reuse-from (aget bitmap-regions ci)))
                           ;; the descriptor columns grow with their class: each column its own file,
                           ;; re-mapped bigger — an entry never moves, so no migration and no window
                           ;; where a reader sees a half-moved table
                           new-desc   (region/open-mmap-region (str path ".desc-count") (d/desc-column-byte-size n-blocks) (assoc opts :reuse-from (aget desc-regions ci)))
                           new-desc-f (region/open-mmap-region (str path ".desc-flags") (d/desc-column-byte-size n-blocks) (assoc opts :reuse-from (aget desc-flags-regions ci)))
                           new-desc-p (region/open-mmap-region (str path ".desc-pointer") (d/desc-column-byte-size n-blocks) (assoc opts :reuse-from (aget desc-pointer-regions ci)))]
                       ;; the grown files' sizes forced before any block past the old end is handed out: a redo-log
                       ;; commit (eve.atom, jlog v2) forces no slab file, so a block its record names must lie in a
                       ;; file whose size a crash keeps
                       (force-grown! new-region new-bm new-desc new-desc-f new-desc-p)
                       (aset regions ci new-region)
                       (aset bitmap-regions ci new-bm)
                       (aset desc-regions ci new-desc)
                       (aset desc-flags-regions ci new-desc-f)
                       (aset desc-pointer-regions ci new-desc-p)
                       (aset total-blocks ci (int n-blocks))
                       (slab/regions-changed! ctx)))
                   (grow! [ci]
                     (locking regions ;; serialize growth across JVM threads
                       (if (nil? (aget file-paths ci))
                         ;; Heap class (no file): grow by replacement
                         (grow-heap-class! ctx ci)
                         (when-let [path (aget file-paths ci)]
                         (let [cached    (long (aget total-blocks ci))
                               ;; Peek header to detect external growth
                               peek-r    (region/open-mmap-region path 64 (region-opts (aget regions ci)))
                               hdr-total (long (slab/region-load-i32 peek-r d/SLAB_HDR_TOTAL_BLOCKS))]
                           (cond
                             (> hdr-total cached)
                             ;; Another process/thread grew — re-map at header size
                             (do (remap-jvm! ci hdr-total) true)

                             ;; Revalidate before leading: a positive header
                             ;; free-count at CURRENT geometry means the nil
                             ;; that brought this thread here came from a stale
                             ;; snapshot (a peer grew, or frees landed) —
                             ;; doubling again would run the class away
                             ;; geometrically. Report growth; the retry scans
                             ;; the current regions and allocates.
                             (pos? (slab/region-load-i32 peek-r d/SLAB_HDR_FREE_COUNT))
                             true

                             :else
                             ;; Try to be growth leader via CAS on total_blocks
                             (let [new-total (* 2 hdr-total)
                                   added     (- new-total hdr-total)
                                   ;; a :mem-budget refuses BEFORE the CAS can
                                   ;; publish a doubled size it leaves no room
                                   ;; for (witness -2): data, bitmap and the
                                   ;; three descriptor files all grow by it
                                   delta     (+ (* added (long (aget block-sizes ci)))
                                                (- (d/bitmap-byte-size new-total) (d/bitmap-byte-size hdr-total))
                                                (* 3 (- (d/desc-column-byte-size new-total) (d/desc-column-byte-size hdr-total))))
                                   witness   (int (if (budget-allows? ctx delta)
                                                    (slab/region-cas-i32! peek-r d/SLAB_HDR_TOTAL_BLOCKS
                                                                          (int hdr-total) (int new-total))
                                                    -2))]
                               (cond
                                 (== witness -2) false
                                 (== witness (int hdr-total))
                                 ;; Won CAS — extend both files
                                 (do (remap-jvm! ci new-total)
                                     (slab/region-add-i32! (aget regions ci) d/SLAB_HDR_FREE_COUNT (int added))
                                     true)
                                 :else
                                 ;; Lost CAS — re-map at winner's size
                                 (do (remap-jvm! ci (long witness))
                                     true)))))))))]
             (loop [ci class-idx, attempts 0]
               (or #?(:jolt (let [r (if alloc-try* (alloc-try* ctx ci) -1)]
                              (cond (== r -1) (try-alloc ci) (== r -2) nil :else r))
                      :default (try-alloc ci))
                   (if (and (< attempts 20) (grow! ci))
                     (recur ci (inc attempts))
                     ;; Growth exhausted — spill to next larger class
                     (if (< ci 5)
                       (recur (inc ci) 0)
                       ;; All bitmap classes full — spill to coalesc, through
                       ;; the same growth discipline as a direct class-6 alloc
                       (let [region (aget regions OVERFLOW_CLASS_IDX)]
                         (if region
                           (coalesc-alloc-growing! ctx size-bytes)
                           (throw
                             (ex-info "JvmSlabCtx: all slab classes full"
                                      {:class-idx ci}))))))))))))

     ;; --------------------------------------------------------------------
     ;; The run claim (flat lane Z2): n consecutive blocks of one class
     ;; --------------------------------------------------------------------
     ;; ctx-alloc! hands out one block per call: a bitmap scan and a CAS per
     ;; block. Placing a pre-laid-out image (the flat zip, IMPL-PLAN §3.3)
     ;; wants the image's blocks of a class as ONE run: the relocation the
     ;; image carries is then one base per class, and claiming costs a CAS
     ;; per bitmap word, not a scan per block. A run is found from the
     ;; class's alloc cursor, wrapping once; it is claimed word by word —
     ;; whole interior words by one CAS of mask -1, the head and tail words
     ;; masked at both ends — so a run of any n at any start wastes no block
     ;; (the research probe's claim started at the cursor's next word and
     ;; threw when the run was not free: up to 31 blocks lost a claim).

     (defn- claim-mask!
       "CAS the bitmap word at byte offset woff of bm-rgn so every bit of
        mask is set, the word's other bits untouched: true when the mask's
        bits are ours. False when any of them was set already — the caller
        releases what it claimed and searches again."
       [bm-rgn woff mask]
       (loop []
         (let [cur (mem/-load-i32 bm-rgn woff)]
           (cond
             (not (zero? (bit-and cur mask))) false
             (== cur (mem/-cas-i32! bm-rgn woff cur (unchecked-int (bit-or cur mask)))) true
             :else (recur)))))

     (defn- release-mask!
       "Clear exactly mask's bits of the bitmap word at woff (the undo of a
        partial claim-mask!: the bits were set by this claim, and no other
        holder can have freed what was never handed out)."
       [bm-rgn woff mask]
       (loop []
         (let [cur (mem/-load-i32 bm-rgn woff)]
           (when-not (== cur (mem/-cas-i32! bm-rgn woff cur (unchecked-int (bit-and cur (bit-not mask)))))
             (recur)))))

     (defn- run-mask
       "The bits of the run [s, e) inside the bitmap word starting at wstart,
        as an int mask (0 when the word holds none of the run)."
       [^long s ^long e ^long wstart]
       (let [lo (max s wstart)
             hi (min e (+ wstart 32))]
         (if (>= lo hi)
           0
           (let [bits (- hi lo)
                 m    (if (== bits 32) -1 (dec (bit-shift-left 1 bits)))]
             (unchecked-int (bit-shift-left m (- lo wstart)))))))

     (defn- claim-run-at!
       "Claim the run [s, s+n) in the bitmap at bm-off of bm-rgn, one CAS per
        word. True when claimed; on a lost word, the words already claimed
        are released and false is answered — no partial claim survives."
       [bm-rgn ^long bm-off ^long s ^long n]
       (let [e  (+ s n)
             w0 (unsigned-bit-shift-right s 5)
             w1 (unsigned-bit-shift-right (dec e) 5)]
         (loop [wi w0 claimed []]
           (if (> wi w1)
             true
             (let [mask (run-mask s e (* wi 32))]
               (if (claim-mask! bm-rgn (+ bm-off (* 4 wi)) mask)
                 (recur (inc wi) (conj claimed wi))
                 (do (doseq [cw claimed]
                       (release-mask! bm-rgn (+ bm-off (* 4 cw)) (run-mask s e (* cw 32))))
                     false)))))))

     (defn- find-run
       "The start of the first run of n clear bits in the total-bit bitmap at
        bm-off of bm-rgn, searching from bit `from` and wrapping once; -1
        when there is none. Bits below the search's start in its first word
        and bits at or past total read as set, so a run never straddles the
        class's end and never starts before `from` in the first pass."
       [bm-rgn bm-off total n from]
       (let [bm-off     (long bm-off)
             total      (long total)
             n          (long n)
             from       (long from)
             nwords     (unsigned-bit-shift-right (+ total 31) 5)
             start-word (unsigned-bit-shift-right from 5)]
         (loop [k 0 run-start -1 run-len 0]
           (if (>= k nwords)
             -1
             (let [wi     (mod (+ start-word k) nwords)
                   wstart (* wi 32)
                   lo     (if (zero? k) from wstart)
                   hi     (min total (+ wstart 32))
                   ;; the wrapped segment starts at word 0: a run in progress
                   ;; at the class's last bit does not continue at bit 0 —
                   ;; a run is [s, s+n) inside the class, never around its end
                   run-start (if (and (pos? k) (zero? wi)) -1 run-start)
                   run-len   (if (and (pos? k) (zero? wi)) 0 run-len)
                   word   (bit-and (long (mem/-load-i32 bm-rgn (+ bm-off (* 4 wi)))) 0xFFFFFFFF)
                   eff    (long (bit-or word
                                        (if (> lo wstart) (dec (bit-shift-left 1 (- lo wstart))) 0)
                                        (if (< hi (+ wstart 32))
                                          (bit-and (bit-shift-left -1 (- hi wstart)) 0xFFFFFFFF)
                                          0)))]
               (cond
                 ;; the whole window clear: the run grows by it
                 (zero? eff)
                 (let [rs (if (neg? run-start) lo run-start)
                       rl (+ run-len (- hi lo))]
                   (if (>= rl n) rs (recur (inc k) rs rl)))

                 ;; the whole window set: any run is broken
                 (== eff 0xFFFFFFFF)
                 (recur (inc k) -1 0)

                 :else
                 ;; walk the window's bits
                 (let [[rs rl found]
                       (loop [b lo rs run-start rl run-len]
                         (cond
                           (>= rl n) [rs rl true]
                           (>= b hi) [rs rl false]
                           (zero? (bit-and eff (bit-shift-left 1 (- b wstart))))
                           (if (neg? rs)
                             (recur (inc b) b 1)
                             (recur (inc b) rs (inc rl)))
                           :else (recur (inc b) -1 0)))]
                   (if found rs (recur (inc k) rs rl)))))))))

     (defn ctx-alloc-run!
       "n consecutive blocks of bitmap class ci (0–5) of ctx, claimed as one
        run: the slab-qualified offset of the first block, or nil when the
        class holds no run of n and none can be grown — a fragmented class
        (free blocks, no run) answers nil and claims nothing, and no claim
        ever spills into a larger class (placement fallback is the zip's
        own, Z3.3). A heap class too small for the run grows by replacement
        (grow-heap-class!, under the regions lock, 20 steps as ctx-alloc!)
        and the search repeats; a file-backed class's growth belongs to
        its cross-process discipline and is not led from here.
        The (bitmap-region, total) snapshot is certified the way
        try-alloc certifies its own: total read on both sides of the
        region read, a torn pair re-read under the regions lock, so a
        concurrent remap can never pair an old bitmap with a new total."
       [^JvmSlabCtx ctx ci n]
       (when (or (< ci 0) (>= ci OVERFLOW_CLASS_IDX))
         (throw (ex-info "alloc-run!: a run is claimed in a bitmap class (0-5)"
                         {:class-idx ci :n n})))
       (when (< n 1)
         (throw (ex-info "alloc-run!: n must be positive" {:n n})))
       (let [^objects regions        (field ctx regions)
             ^objects bitmap-regions (field ctx bitmap-regions)
             ^ints    bitmap-offsets (field ctx bitmap-offsets)
             ^ints    total-blocks   (field ctx total-blocks)
             ^objects file-paths     (field ctx file-paths)]
         (loop [grow-attempts 0 claim-retries 0]
           (let [total0  (aget total-blocks ci)
                 bm-rgn0 (aget bitmap-regions ci)
                 bm-off0 (aget bitmap-offsets ci)
                 [bm-rgn bm-off total]
                 (if (= total0 (aget total-blocks ci))
                   [bm-rgn0 bm-off0 total0]
                   (locking regions
                     [(aget bitmap-regions ci)
                      (aget bitmap-offsets ci)
                      (aget total-blocks ci)]))
                 hdr-rgn (aget regions ci)
                 free    (slab/region-load-i32 hdr-rgn d/SLAB_HDR_FREE_COUNT)
                 cursor  (slab/region-load-i32 hdr-rgn d/SLAB_HDR_ALLOC_CURSOR)
                 start   (find-run bm-rgn bm-off total n (mod cursor total))]
             (cond
               (not (neg? start))
               (if (claim-run-at! bm-rgn bm-off start n)
                 (do (slab/region-sub-i32! hdr-rgn d/SLAB_HDR_FREE_COUNT (int n))
                     (slab/region-store-i32! hdr-rgn d/SLAB_HDR_ALLOC_CURSOR
                                             (int (mod (+ start n) total)))
                     (encode-slab-offset ci start))
                 ;; a word of the run was taken under us and the partial
                 ;; claim released: search again on a fresh snapshot
                 (if (< claim-retries 10000)
                   (recur grow-attempts (inc claim-retries))
                   nil))

               ;; no run in the class as it stands
               (>= free n)
               nil ;; fragmented: free blocks, no run — claims nothing

               (< grow-attempts 20)
               (if (and (nil? (aget file-paths ci))
                        (locking regions (grow-heap-class! ctx ci)))
                 (recur (inc grow-attempts) claim-retries)
                 nil)

               :else nil)))))

     ;; jolt: desc-handle's reads in one Chez procedure — the class's three column regions, its COUNT offset and
     ;; total blocks straight from the context's field vector (desc-regions 9, desc-flags-regions 10,
     ;; desc-pointer-regions 11, total-blocks 4, desc-offsets 12 of a spilled record's) and the arithmetic in
     ;; Chez, where the :default body is five field reads, five agets and the arithmetic, each a dispatched call
     ;; with a wrap64. The row itself is built by a fixed-arity fn's vector literal. The same row.
     #?(:jolt
        (do
          (scheme/eval-string
           "(define (eve-desc-handle mk)
              (define (ref a i) (let ((v (jolt-array-vec a))) (if (fxvector? v) (fxvector-ref v i) (vector-ref v i))))
              (lambda (ctx ci bi)
                (let* ((v (jrec*-vals ctx)) (dr (ref (vector-ref v 9) ci)))
                  (if (or (not dr) (eq? dr jolt-nil))
                      jolt-nil
                      (let* ((fr (ref (vector-ref v 10) ci)) (pr (ref (vector-ref v 11) ci))
                             (off (ref (vector-ref v 12) ci)) (b4 (* 4 bi))
                             (foff (if (eq? fr dr) (+ off (* 4 (ref (vector-ref v 4) ci))) off))
                             (poff (if (eq? pr dr) (+ off (* 8 (ref (vector-ref v 4) ci))) off)))
                        (mk dr (+ off b4) fr (+ foff b4) pr (+ poff b4)))))))")
          (def ^:private desc-handle*
            ((scheme/proc "eve-desc-handle") (fn [dr co fr fo pr po] [dr co fr fo pr po])))))

     (defn- desc-handle
       "The tally row of block block-idx of bitmap class ci in ctx, flat: [count-region count-off
        flags-region flags-off pointer-region pointer-off] — the addresses of the block's COUNT,
        FLAGS and POINTER column entries — or nil when the class carries no columns. One vector
        per call, no nested pairs: the tally asks on every hold, drop and free (jolt round 6, the
        nested pairs were 16% of reset-vec's self time); desc-of nests it for its callers."
       [^JvmSlabCtx ctx ^long ci ^long block-idx]
       #?(:jolt (desc-handle* ctx ci block-idx)
          :default
          (let [dr (aget ^objects (field ctx desc-regions) ci)]
            (when dr
              (let [fr   (aget ^objects (field ctx desc-flags-regions) ci)
                    pr   (aget ^objects (field ctx desc-pointer-regions) ci)
                    off  (aget ^ints (field ctx desc-offsets) ci)
                    ;; a heap / SAB slab carries all three columns in its own region (FLAGS right after
                    ;; COUNT, POINTER right after FLAGS); an mmap class's flags and pointer regions are
                    ;; their own files, their columns at offset 0 there
                    foff (if (identical? fr dr)
                           (+ off (* 4 (aget ^ints (field ctx total-blocks) ci)))
                           off)
                    poff (if (identical? pr dr)
                           (+ off (* 8 (aget ^ints (field ctx total-blocks) ci)))
                           off)]
                [dr (+ off (* 4 block-idx))
                 fr (+ foff (* 4 block-idx))
                 pr (+ poff (* 4 block-idx))])))))

     (defn ctx-free!
       "The block at slab-offset in ctx's slabs freed: true, or false when it
        was free already (a double free)."
       [^JvmSlabCtx ctx slab-offset]
       (let [^objects regions (field ctx regions)
             class-idx        (decode-class-idx slab-offset)]
         (if (== class-idx OVERFLOW_CLASS_IDX)
           ;; Coalescing free (class 6)
           (let [byte-off (decode-block-idx slab-offset)
                 region   (aget regions OVERFLOW_CLASS_IDX)]
             (if region
               (coalesc/coalesc-free! region byte-off)
               false))
           ;; Bitmap free (class 0-5)
           (let [block-idx (decode-block-idx slab-offset)
                 bm-rgn    (aget ^objects (field ctx bitmap-regions) class-idx)
                 bm-off    (aget ^ints (field ctx bitmap-offsets) class-idx)
                 ;; the block's descriptor is reset BEFORE its bit clears (after it another thread may claim the
                 ;; block): its count 0, its flags clear and its digest pointer 0 — the block's own
                 ;; columns, nothing else
                 _         (when-let [[cr co fr fo pr po] (desc-handle ctx class-idx block-idx)]
                             (slab/region-store-i32! cr co 0)
                             (slab/region-store-i32! fr fo 0)
                             (slab/region-store-i32! pr po 0))
                 freed?    (slab/bitmap-free! bm-rgn bm-off block-idx)]
             (when freed?
               (slab/region-add-i32! (aget regions class-idx) d/SLAB_HDR_FREE_COUNT 1))
             freed?))))

     (defn ctx-desc-row
       "The tally row of the block at slab-offset in ctx, flat: [count-region count-off flags-region
        flags-off pointer-region pointer-off] (ctx-desc-of's three pairs in one vector), or nil."
       [^JvmSlabCtx ctx slab-offset]
       (let [ci (decode-class-idx slab-offset)]
         (cond
           (< ci OVERFLOW_CLASS_IDX)
           (desc-handle ctx ci (decode-block-idx slab-offset))

           (== ci OVERFLOW_CLASS_IDX)
           (when-let [r (aget ^objects (field ctx regions) OVERFLOW_CLASS_IDX)]
             (when-let [[co fo po] (coalesc/row-of r (decode-block-idx slab-offset))]
               [r co r fo r po]))

           :else nil)))

     (defn ctx-desc-of
       "The tally handle of the block at slab-offset in ctx (data.cljc, Descriptor Column Layout):
        [[count-region count-off] [flags-region flags-off] [pointer-region pointer-off]], or nil
        (a class with no columns, or a class-6 offset no allocated block starts at). A bitmap
        class's descriptor i is block i's for the slab's life; a class-6 block's handle is its
        coalescing descriptor's."
       [^JvmSlabCtx ctx slab-offset]
       (when-let [[cr co fr fo pr po] (ctx-desc-row ctx slab-offset)]
         [[cr co] [fr fo] [pr po]]))

     (defn ctx-allocated?
       "True when the block at slab-offset in ctx is allocated: its bitmap bit set (classes 0-5), or an ALLOCATED
        coalescing descriptor starting there (class 6)."
       [^JvmSlabCtx ctx slab-offset]
       (let [ci (decode-class-idx slab-offset)]
         (cond
           (< ci OVERFLOW_CLASS_IDX)
           (let [bi (decode-block-idx slab-offset)]
             (and (< bi (aget ^ints (field ctx total-blocks) ci))
                  (let [w (slab/region-load-i32 (aget ^objects (field ctx bitmap-regions) ci)
                                                (+ (aget ^ints (field ctx bitmap-offsets) ci)
                                                   (* 4 (unsigned-bit-shift-right bi 5))))]
                    (not (zero? (bit-and w (bit-shift-left 1 (bit-and bi 31))))))))

           (== ci OVERFLOW_CLASS_IDX)
           (some? (ctx-desc-of ctx slab-offset))

           :else false)))


     (defn ctx-mark-allocated!
       "Recovery's replay of a redo record (eve.atom, jlog v2): set the bitmap bit of the block at slab-offset (classes
        0-5) when it is clear, taking one from its class's free count. true when it set it; throws for a block past
        the class's mapped end (a record names only blocks of files whose growth was forced, force-grown!)."
       [^JvmSlabCtx ctx slab-offset]
       (let [ci (decode-class-idx slab-offset)
             bi (decode-block-idx slab-offset)]
         (when (< ci OVERFLOW_CLASS_IDX)
           (when-not (< bi (aget ^ints (field ctx total-blocks) ci))
             (throw (ex-info "eve: a logged block past its slab class's end" {:class ci :block bi})))
           (when (slab/bitmap-alloc-cas! (aget ^objects (field ctx bitmap-regions) ci)
                                         (aget ^ints (field ctx bitmap-offsets) ci) bi)
             (slab/region-sub-i32! (aget ^objects (field ctx regions) ci) d/SLAB_HDR_FREE_COUNT 1)
             true))))

     (defn make-jvm-slab-ctx
       "Build a JvmSlabCtx from vectors of data regions and bitmap regions.
        Indices 0-5: bitmap slab classes. Index 6 (optional): coalescing overflow.
        Reads slab headers to populate data-offset, bitmap-offset, total-blocks caches.
        Optional paths-vec, bm-paths-vec, and max-caps-vec enable lazy slab growth."
       ([regions-vec bm-regions-vec]
        (make-jvm-slab-ctx regions-vec bm-regions-vec nil nil nil nil))
       ([regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec]
        (make-jvm-slab-ctx regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec nil))
       ([regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec desc-regions-vec]
        (make-jvm-slab-ctx regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec desc-regions-vec 0))
       ([regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec desc-regions-vec mem-budget]
        (make-jvm-slab-ctx regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec desc-regions-vec mem-budget 0))
       ([regions-vec bm-regions-vec paths-vec bm-paths-vec max-caps-vec desc-regions-vec mem-budget segment-bytes]
        (let [n           (count regions-vec)
              data-offs   (int-array n)
              bm-offs     (int-array n)
              tot-blocks  (int-array n)
              blk-sizes   (int-array n)
              fpaths      (object-array n)
              bm-fpaths   (object-array n)
              max-blks    (int-array n)
              desc-offs   (int-array n)
              desc-rgns   (object-array n)
              desc-flags-rgns (object-array n)
              desc-pointer-rgns (object-array n)]
          (dotimes [i n]
            (let [region (nth regions-vec i)]
              (when region
                (aset data-offs  i (int (mem/-load-i32 region d/SLAB_HDR_DATA_OFFSET)))
                (aset bm-offs    i (int (mem/-load-i32 region d/SLAB_HDR_BITMAP_OFFSET)))
                (aset tot-blocks i (int (mem/-load-i32 region d/SLAB_HDR_TOTAL_BLOCKS)))
                (aset blk-sizes  i (int (mem/-load-i32 region d/SLAB_HDR_BLOCK_SIZE)))))
            (when paths-vec
              (aset fpaths i (nth paths-vec i nil)))
            (when bm-paths-vec
              (aset bm-fpaths i (nth bm-paths-vec i nil)))
            (when max-caps-vec
              (aset max-blks i (int (nth max-caps-vec i 0))))
            ;; a bitmap class's descriptor columns: its .desc-count / .desc-flags / .desc-pointer
            ;; files' regions (mmap: desc-regions-vec, [count flags pointer] triples), else the ones
            ;; the slab's own region carries right after its bitmap (heap / SAB, data.cljc
            ;; slab-layout); class 6 has its own
            (when (< i OVERFLOW_CLASS_IDX)
              (if desc-regions-vec
                (when-let [[dr fr pr] (nth desc-regions-vec i nil)]
                  (aset desc-rgns i dr)
                  (aset desc-flags-rgns i fr)
                  (aset desc-pointer-rgns i pr)
                  (aset desc-offs i (int 0)))
                (when-let [region (nth regions-vec i)]
                  (aset desc-rgns i region)
                  (aset desc-flags-rgns i region)
                  (aset desc-pointer-rgns i region)
                  (aset desc-offs i (int (d/slab-desc-offset (aget bm-offs i) (aget tot-blocks i))))))))
          (slab/domain
            (JvmSlabCtx.
              ;; Object arrays, never an array typed by its first region: a class's region can be replaced by a
              ;; region of another type (grow-region's GrownRegion over a heap one)
              (let [a (object-array n)] (dotimes [i n] (aset a i (nth regions-vec i))) a)
              (let [a (object-array (count bm-regions-vec))]
                (dotimes [i (count bm-regions-vec)] (aset a i (nth bm-regions-vec i)))
                a)
              data-offs bm-offs tot-blocks blk-sizes fpaths bm-fpaths max-blks
              desc-rgns desc-flags-rgns desc-pointer-rgns desc-offs
              (long mem-budget) (long segment-bytes))))))

     (defn refresh-jvm-slab-regions!
       "Re-map any JVM slab regions whose header total_blocks exceeds the
        cached value (i.e. another process grew them). Thread-safe.
        Fast path: if no slab class grew, skip the lock entirely.
        Takes an explicit sio."
       ([sio]
       (let [^JvmSlabCtx ctx (slab/domain-ctx sio)
             ^objects regions      (field ctx regions)
             ^ints total-blocks    (field ctx total-blocks)
             ^objects file-paths   (field ctx file-paths)
             ^ints data-offsets    (field ctx data-offsets)
             ;; Fast path: lockless scan for growth in classes 0-5
             any-grew?
             (loop [ci 0]
               (cond
                 (>= ci (int d/NUM_SLAB_CLASSES)) false
                 (nil? (aget file-paths ci)) (recur (inc ci))
                 :else
                 (let [cached    (long (aget total-blocks ci))
                       cur-r     (aget regions ci)
                       hdr-total (long (slab/region-load-i32 cur-r d/SLAB_HDR_TOTAL_BLOCKS))]
                   (if (> hdr-total cached)
                     true
                     (recur (inc ci))))))
             ;; Check coalesc (class 6) growth without lock
             coalesc-grew?
             (when-let [path (aget file-paths OVERFLOW_CLASS_IDX)]
               (let [cur-region (aget regions OVERFLOW_CLASS_IDX)]
                 (if (nil? cur-region)
                   true ;; never opened — must check
                   (let [data-off    (long (aget data-offsets OVERFLOW_CLASS_IDX))
                         hdr-data-sz (long (slab/region-load-i64 cur-region coalesc/COALESC_HDR_DATA_SIZE))
                         cur-size    (- (long (mem/-byte-length cur-region)) data-off)]
                     (> hdr-data-sz cur-size)))))]
         (when (or any-grew? coalesc-grew?)
           ;; re-map every class the way it was opened (Lustre or not),
           ;; at the domain's segment window; each file's re-map reuses
           ;; its own old region's unchanged windows (only the delta maps)
           (let [seg  (long (field ctx segment-bytes))
                 opts (cond-> (region-opts (first (filter some? regions)))
                        (pos? seg) (assoc :segment-bytes seg))
                 ^objects bitmap-regions (field ctx bitmap-regions)
                 ^ints block-sizes       (field ctx block-sizes)
                 ^objects bitmap-paths   (field ctx bitmap-paths)
                 ^objects desc-regions   (field ctx desc-regions)
                 ^objects desc-flags-regions (field ctx desc-flags-regions)
                 ^objects desc-pointer-regions (field ctx desc-pointer-regions)]
             (do
               (locking regions
                 (when any-grew?
                   (dotimes [ci d/NUM_SLAB_CLASSES]
                     (when-let [path (aget file-paths ci)]
                       (let [cached    (long (aget total-blocks ci))
                             cur-r     (aget regions ci)
                             hdr-total (long (slab/region-load-i32 cur-r d/SLAB_HDR_TOTAL_BLOCKS))]
                         (when (> hdr-total cached)
                           (let [blk-size   (long (aget block-sizes ci))
                                 data-bytes (+ (long d/SLAB_HEADER_SIZE) (* hdr-total blk-size))
                                 bm-bytes   (d/bitmap-byte-size hdr-total)
                                 new-region (region/open-mmap-region path data-bytes (assoc opts :reuse-from cur-r))
                                 new-bm     (region/open-mmap-region (aget bitmap-paths ci) bm-bytes (assoc opts :reuse-from (aget bitmap-regions ci)))
                                 new-desc   (region/open-mmap-region (str path ".desc-count")
                                                                     (d/desc-column-byte-size hdr-total) (assoc opts :reuse-from (aget desc-regions ci)))
                                 new-desc-f (region/open-mmap-region (str path ".desc-flags")
                                                                     (d/desc-column-byte-size hdr-total) (assoc opts :reuse-from (aget desc-flags-regions ci)))
                                 new-desc-p (region/open-mmap-region (str path ".desc-pointer")
                                                                     (d/desc-column-byte-size hdr-total) (assoc opts :reuse-from (aget desc-pointer-regions ci)))]
                             (force-grown! new-region new-bm new-desc new-desc-f new-desc-p)
                             (aset regions ci new-region)
                             (aset bitmap-regions ci new-bm)
                             (aset desc-regions ci new-desc)
                             (aset desc-flags-regions ci new-desc-f)
                             (aset desc-pointer-regions ci new-desc-p)
                             (aset total-blocks ci (int hdr-total))
                             (slab/regions-changed! ctx)))))))
                 (when coalesc-grew?
                   (when-let [path (aget file-paths OVERFLOW_CLASS_IDX)]
                     (let [cur-region (aget regions OVERFLOW_CLASS_IDX)
                           data-off   (long (aget data-offsets OVERFLOW_CLASS_IDX))]
                       (if (nil? cur-region)
                         (let [peek-r      (region/open-mmap-region path 64 opts)
                               hdr-data-sz (long (slab/region-load-i64 peek-r coalesc/COALESC_HDR_DATA_SIZE))]
                           (when (pos? hdr-data-sz)
                             (let [new-r (region/open-mmap-region path (+ data-off hdr-data-sz) opts)]
                               (aset regions OVERFLOW_CLASS_IDX new-r)
                               (slab/regions-changed! ctx))))
                         (let [hdr-data-sz (long (slab/region-load-i64 cur-region coalesc/COALESC_HDR_DATA_SIZE))
                               cur-size    (- (long (mem/-byte-length cur-region)) data-off)]
                           (when (> hdr-data-sz cur-size)
                             (let [new-r (region/open-mmap-region path (+ data-off hdr-data-sz) (assoc opts :reuse-from cur-region))]
                               (aset regions OVERFLOW_CLASS_IDX new-r)
                               (slab/regions-changed! ctx)))))))))))))))

     (defn- ctx-file-paths
       "The files of ctx's slab classes CLASSES — each bitmap class's data, bitmap and three descriptor-column files,
        the coalesced class's one file — for eve.fsync; nil for a heap ctx or a Lustre domain (forced region by
        region: a Lustre mount is neither ext4 nor xfs)."
       [^JvmSlabCtx ctx classes]
       (let [^objects fps (field ctx file-paths)
             ^objects bps (field ctx bitmap-paths)]
         (when (and fps (some? (aget fps 0)) (not (region/lustre-region? (aget ^objects (field ctx regions) 0))))
           (into []
                 (mapcat (fn [ci]
                           (when-let [p (when (< ci (alength fps)) (aget fps ci))]
                             (if (< ci OVERFLOW_CLASS_IDX)
                               [p (aget bps ci) (str p ".desc-count") (str p ".desc-flags") (str p ".desc-pointer")]
                               [p]))))
                 classes))))

     (defn sync-jvm-slab-regions!
       "Force every region the JVM slab ctx holds — the slab data regions,
        the allocator bitmap regions and the three descriptor-column regions
        (the table, the flags and the pointer columns: on an mmap domain the
        last two are files of their own) — to durable storage
        (eve.mem/sync-region!: a region that cannot force, a heap region,
        answers nil). The whole-domain force: a batch journal flush,
        eve.atom/sync! and every checkpoint. (H3, eve-mmap-journal-plan
        §1.4: the flags and pointer columns were missing here, so a whole-
        domain force left them in the page cache while sync-jvm-touched-
        classes! forced them.)"
       [sio]
       (let [^JvmSlabCtx ctx (slab/domain-ctx sio)
             paths (ctx-file-paths ctx (range (alength ^objects (field ctx regions))))]
         ;; option 1 (eve.fsync): the files written back and made durable with one flush where that is safe
         (when-not (and (seq paths) (fsync/sync-files! paths))
           (doseq [^objects arr [(field ctx regions) (field ctx bitmap-regions) (field ctx desc-regions)
                                 (field ctx desc-flags-regions) (field ctx desc-pointer-regions)]
                   :when arr
                   r arr
                   :when r]
             (mem/sync-region! r)))))

     (defn sync-jvm-touched-classes!
       "Force, per slab class in classes, that class's data region, bitmap
        region and three descriptor-column regions — the regions a commit
        in those classes wrote — instead of every region the ctx holds.
        (Broader in one way than sync-jvm-slab-regions!: on an mmap domain
        the flags/pointer column regions are their own files and ARE
        forced here; the whole-slab form never forced them.)"
       [sio classes]
       (let [^JvmSlabCtx ctx (slab/domain-ctx sio)
             paths (ctx-file-paths ctx classes)]
         (when-not (and (seq paths) (fsync/sync-files! paths))
         (doseq [ci classes
                 ^objects arr [(field ctx regions) (field ctx bitmap-regions)
                               (field ctx desc-regions) (field ctx desc-flags-regions)
                               (field ctx desc-pointer-regions)]
                 :when (and arr (< ci (alength arr)))]
           (when-let [r (aget arr ci)]
             (mem/sync-region! r))))))

     ;; -----------------------------------------------------------------------
     ;; Heap-Backed Slab Lifecycle  (JVM only)
     ;; -----------------------------------------------------------------------
     ;; init-jvm-heap-slab! creates one in-memory (non-file) slab backed by a
     ;; heap JvmByteBufferRegion.  make-jvm-heap-slab-ctx wraps all 6 size classes into a
     ;; JvmSlabCtx, giving non-persistent JVM atom domains the same slab API as
     ;; the Node.js CLJS implementation.
     ;;
     ;; Default per-slab capacity is 1 MB (vs. 32–64 MB on Node.js) because JVM
     ;; heap memory is committed immediately, not lazily via virtual pages.  Pass
     ;; :capacities {class-idx capacity-bytes} to override.

     (defn init-jvm-heap-slab!
       "Create a single in-memory slab for class-idx in heap regions, as a file-backed class lays out its files
        (data.cljc mmap-slab-layout): the header and the blocks in one region, the bitmap and each descriptor column
        in its own — so the class grows by extending each region in place (grow-region), never by moving a byte.
        Writes the slab header; answers {:region :bm-region :desc-regions [count flags pointer]}."
       [class-idx & {:keys [capacity]}]
       (let [capacity   (long (or capacity (* 1 1024 1024)))   ; default 1 MB
             block-size (d/slab-size class-idx)
             {:keys [data-bytes bitmap-bytes desc-column-bytes total-blocks]} (d/mmap-slab-layout block-size capacity)
             region     (region/make-heap-region data-bytes)]
         (mem/-store-i32! region d/SLAB_HDR_MAGIC d/SLAB_MAGIC)
         (mem/-store-i32! region d/SLAB_HDR_BLOCK_SIZE block-size)
         (mem/-store-i32! region d/SLAB_HDR_TOTAL_BLOCKS total-blocks)
         (mem/-store-i32! region d/SLAB_HDR_FREE_COUNT total-blocks)
         (mem/-store-i32! region d/SLAB_HDR_ALLOC_CURSOR 0)
         (mem/-store-i32! region d/SLAB_HDR_CLASS_IDX class-idx)
         (mem/-store-i32! region d/SLAB_HDR_BITMAP_OFFSET 0)
         (mem/-store-i32! region d/SLAB_HDR_DATA_OFFSET d/SLAB_HEADER_SIZE)
         ;; a new heap region reads zero, so the bitmap (0 = free) and the columns are already correct
         {:region region
          :bm-region (region/make-heap-region bitmap-bytes)
          :desc-regions [(region/make-heap-region desc-column-bytes)
                         (region/make-heap-region desc-column-bytes)
                         (region/make-heap-region desc-column-bytes)]}))

     (defn make-jvm-heap-slab-ctx
       "Create a JvmSlabCtx from fresh in-memory heap slabs (no mmap files).
        Used for non-persistent JVM atom domains.

        Options map (optional):
          :capacities — {class-idx capacity-bytes}, defaults to 1 MB each"
       ([] (make-jvm-heap-slab-ctx {}))
       ([{:keys [capacities coalesc-descriptors mem-budget]
          :or {capacities {} coalesc-descriptors coalesc/MAX_DESCRIPTORS}}]
        (let [slabs (mapv (fn [i]
                            (let [cap (get capacities i (* 1 1024 1024))]
                              (init-jvm-heap-slab! i :capacity cap)))
                          (range d/NUM_SLAB_CLASSES))
              regions (mapv :region slabs)
              ;; class 6: the coalescing allocator for blocks over 1024 bytes;
              ;; its descriptor table is sized by the domain's
              ;; :coalesc-descriptors creation parameter
              coalesc-init (* 64 1024)
              layout       (coalesc/coalesc-layout coalesc-init coalesc-descriptors)
              coalesc-r    (region/make-heap-region (:total-bytes layout))]
          (coalesc/init-coalesc-region! coalesc-r coalesc-init coalesc-descriptors)
          ;; Heap slabs: the bitmap and the descriptor columns each their own region (as an mmap class's files);
          ;; class 6 has none
          (make-jvm-slab-ctx (conj regions coalesc-r) (conj (mapv :bm-region slabs) nil)
                             nil nil nil (mapv :desc-regions slabs) (long (or mem-budget 0))))))

     (defn jvm-read-header-type-byte
       "Read the type-id byte at offset 0 of the slab block at slab-qualified offset.
        Takes an explicit sio."
       ([sio slab-off]
        (slab/read-u8 sio slab-off 0)))

     (defn jvm-alloc-scalar-block!
       "Allocate a slab block for a primitive scalar atom root value (JVM).
        Returns slab-qualified offset. Takes an explicit sio."
       ([sio v]
        (let [ev-bytes (codec/encode-value sio v)
              n        (inc (alength ^bytes ev-bytes))
              blk-off  (slab/alloc! sio n)]
          (slab/write-u8! sio blk-off 0 ser/SCALAR_BLOCK_TYPE_ID)
          (slab/write-bytes! sio blk-off 1 ev-bytes)
          blk-off)))

     (defn jvm-read-scalar-block
       "Read the primitive value from a scalar value block (JVM).
        Takes an explicit sio."
       ([sio slab-off]
        (let [class-idx (decode-class-idx slab-off)
              blk-size  (d/slab-size class-idx)
              ev-bytes  (slab/read-bytes sio slab-off 1 (dec blk-size))]
          (codec/decode sio ev-bytes))))




;; ---------------------------------------------------------------------------
;; LoggingSlabIO — one swap attempt's allocation log (portable)
;; ---------------------------------------------------------------------------
;; eve.atom reads the old root through a LoggingSlabIO over the domain's sio;
;; every value derived from it (a path copy, a builder's result) allocates
;; through the same wrapper, so the attempt's allocations are known exactly:
;; freed when the CAS loses, forgotten when it wins. A block the attempt frees
;; itself (a writer's own superseded path copy) leaves the log, so a lost CAS
;; never frees it twice. No thread-local, no module hook, no dynamic var — the
;; handle is the value's own sio.

(deftype LoggingSlabIO [inner log keep]
  ISlabIO
  (-sio-read-u8    [_ o f]      (slab/read-u8 inner o f))
  (-sio-write-u8!  [_ o f v]    (slab/write-u8! inner o f v))
  (-sio-read-u16   [_ o f]      (slab/read-u16 inner o f))
  (-sio-write-u16! [_ o f v]    (slab/write-u16! inner o f v))
  (-sio-read-i32   [_ o f]      (slab/read-i32 inner o f))
  (-sio-write-i32! [_ o f v]    (slab/write-i32! inner o f v))
  (-sio-cas-i32!   [_ o f e d]  (slab/cas-i32! inner o f e d))
  (-sio-read-bytes [_ o f n]    (slab/read-bytes inner o f n))
  (-sio-write-bytes! [_ o f b]  (slab/write-bytes! inner o f b))
  (-sio-alloc!     [_ n]
    (let [off (slab/alloc! inner n)]
      (when @log (swap! log conj (bit-and (long off) 0xFFFFFFFF)))
      off))
  (-sio-free!      [_ o]
    ;; as its unsigned 32 bits: an offset read back from a block is sign-extended from class 4 up, and the allocator
    ;; answered it unsigned
    (when @log (swap! log disj (bit-and (long o) 0xFFFFFFFF)))
    (slab/free! inner o))
  (-sio-copy-block! [_ d df s sf n] (slab/copy-block! inner d df s sf n))
  ISlabRunAlloc
  (-sio-alloc-run! [this ci n]
    ;; the zip places inside a swap, through the attempt's log: the claim
    ;; is the inner sio's, and every block of the run joins the log, as
    ;; -sio-alloc! logs its one block (a lost swap frees the whole run)
    (if (satisfies? ISlabRunAlloc inner)
      (when-let [first (-sio-alloc-run! inner ci n)]
        (when @log
          (let [s (decode-block-idx first)]
            (dotimes [i n]
              (swap! log conj
                     (bit-and (long (encode-slab-offset ci (+ s i))) 0xFFFFFFFF)))))
        first)
      ;; no run claim inside: one by one through this sio's own logging
      ;; alloc, kept when they land consecutive — freed, and nil answered,
      ;; when they do not (a run claim answers a run or nothing)
      (loop [attempt 0]
        (let [offs (mapv (fn [_] (slab/alloc! this (d/slab-size ci))) (range n))
              s    (decode-block-idx (first offs))]
          (if (every? (fn [i]
                        (let [o (nth offs i)]
                          (and (= ci (decode-class-idx o))
                               (= (+ s i) (decode-block-idx o)))))
                      (range n))
            (first offs)
            (do (doseq [o offs] (slab/free! this o))
                (when (< attempt 10) (recur (inc attempt)))))))))
  ISlabRegion
  (-sio-mem-region [_ o f]      (slab/mem-region inner o f)))

;; jolt: an (instance? T x) site caches ONE receiver type, and these tests see a LoggingSlabIO and a JvmSlabCtx in
;; turn (every wrapper walk), so each one took jolt's miss path (~55 ns, against ~8 for the descriptor's tag compared
;; in Chez). Exact type, as instance? of a deftype is.
#?(:jolt
   (do
     (scheme/eval-string
      "(begin
         (define (eve-alloc-type-tag t) (deftype-ctor-tag t))
         (define (eve-alloc-tag? x tag)
           (and (jrec? x) (let ((t (jrdesc-tag (jrec-desc x)))) (or (eq? t tag) (string=? t tag))))))")
     (def ^:private tag?* (scheme/proc "eve-alloc-tag?"))
     (def ^:private logging-tag ((scheme/proc "eve-alloc-type-tag") LoggingSlabIO))
     (def ^:private slab-ctx-tag ((scheme/proc "eve-alloc-type-tag") JvmSlabCtx))
     (defn- slab-ctx? [x] (tag?* x slab-ctx-tag))
     (defn jolt-ctx-tags
       "The JvmSlabCtx and LoggingSlabIO Chez descriptor tags, for unwraps in other nses."
       []
       [slab-ctx-tag logging-tag])

     ;; eve.slab-io's read and write macros on jolt (each was an ISlabIO protocol call, the method's frame, then the
     ;; region's): through any LoggingSlabIO wrappers to the JvmSlabCtx by descriptor (each type's tag matched once,
     ;; its descriptor kept for an eq? test after: a type's tag is a string, not one object), then the access above on
     ;; its regions, data-offsets and block-sizes (fields 0, 2 and 5 of a spilled record's field vector) with the
     ;; region's own op; any other slab I/O takes the protocol fn. LoggingSlabIO's inner is its field 0 (a 3-field
     ;; record's). The same accesses, without the dispatch.
     (scheme/eval-string
      "(begin
         (define-syntax eve-alloc-unwrap
           (syntax-rules ()
             ((_ sio s ctag ltag cd ld fast slow)
              (let loop ((s sio))
                (if (jrec? s)
                    (let ((d (jrec-desc s)))
                      (cond ((eq? d cd) fast)
                            ((eq? d ld) (loop (jrec3-f0 s)))
                            (else (let ((t (jrdesc-tag d)))
                                    (cond ((and (string=? t ctag) (jrec*? s)) (set! cd d) fast)
                                          ((and (string=? t ltag) (jrec3? s)) (set! ld d) (loop (jrec3-f0 s)))
                                          (else slow))))))
                    slow)))))
         (define-syntax eve-alloc-ctx
           (syntax-rules ()
             ((_ s p arg ...)
              (let ((v (jrec*-vals s))) (p (vector-ref v 0) (vector-ref v 2) (vector-ref v 5) arg ...)))))
         (define (eve-alloc-fast-get ctag ltag get op f)
           (let ((cd #f) (ld #f))
             (lambda (sio so fo)
               (eve-alloc-unwrap sio s ctag ltag cd ld (eve-alloc-ctx s get so fo op) (f s so fo)))))
         (define (eve-alloc-fast-put ctag ltag put op f)
           (let ((cd #f) (ld #f))
             (lambda (sio so fo v)
               (eve-alloc-unwrap sio s ctag ltag cd ld (eve-alloc-ctx s put so fo v op) (f s so fo v)))))
         ;; a serialized field's bytes (eve.deftype.slab-runtime): the slot's i32, then the block's length i32 and
         ;; bytes, through one walk to the context; nil for the slot's -1
         (define (eve-alloc-fast-ser ctag ltag i32op rbop f)
           (let ((cd #f) (ld #f))
             (lambda (sio so fo)
               (eve-alloc-unwrap sio s ctag ltag cd ld
                 (let* ((v (jrec*-vals s)) (rs (vector-ref v 0)) (dos (vector-ref v 2)) (bss (vector-ref v 5))
                        (x (eve-sio-get rs dos bss so fo i32op)))
                   (if (eqv? x -1)
                       jolt-nil
                       (eve-sio-put rs dos bss x 4 (eve-sio-get rs dos bss x 0 i32op) rbop)))
                 (f s so fo))))))")
     (def ^:private fast-get (partial (scheme/proc "eve-alloc-fast-get") slab-ctx-tag logging-tag))
     (def ^:private fast-put (partial (scheme/proc "eve-alloc-fast-put") slab-ctx-tag logging-tag))
     (def fast-read-u8
       "eve.slab-io/read-u8 on jolt (above)."
       (fast-get sio-get* region/plain-load-u8-op -sio-read-u8))
     (def fast-read-u16
       "eve.slab-io/read-u16 on jolt (above)."
       (fast-get sio-u16* region/plain-load-u8-op -sio-read-u16))
     (def fast-read-i32
       "eve.slab-io/read-i32 on jolt (above)."
       (fast-get sio-get* region/plain-load-i32-op -sio-read-i32))
     (def fast-read-bytes
       "eve.slab-io/read-bytes on jolt (above)."
       (fast-put sio-put* region/read-bytes-op -sio-read-bytes))
     (def fast-write-u8!
       "eve.slab-io/write-u8! on jolt (above)."
       (fast-put sio-put* region/plain-store-u8-op -sio-write-u8!))
     (def fast-write-u16!
       "eve.slab-io/write-u16! on jolt (above)."
       (fast-put sio-put-u16* region/plain-store-u8-op -sio-write-u16!))
     (def fast-write-i32!
       "eve.slab-io/write-i32! on jolt (above)."
       (fast-put sio-put* region/plain-store-i32-op -sio-write-i32!))
     (def fast-read-serialized
       "A serialized field's bytes on jolt (above): nil where the slot holds -1."
       ((scheme/proc "eve-alloc-fast-ser") slab-ctx-tag logging-tag region/plain-load-i32-op region/read-bytes-op
        (fn [sio so fo]
          (let [x (-sio-read-i32 sio so fo)]
            (when (not= x -1) (-sio-read-bytes sio x 4 (-sio-read-i32 sio x 0)))))))))

(defn logging-sio?
  [sio]
  #?(:jolt (tag?* sio logging-tag) :default (instance? LoggingSlabIO sio)))

(defn sio-root
  "The domain's own slab I/O under any logging wrappers (a transient's log over a swap attempt's)."
  [sio]
  (if #?(:jolt (logging-sio? sio) :default (instance? LoggingSlabIO sio))
    (recur (field ^LoggingSlabIO sio inner))
    sio))

(ser/register-sio-root! sio-root)

;; ---------------------------------------------------------------------------
;; The hot read path: a published node's bytes (jvm-heap-grade step 3, 2026-11-05)
;; ---------------------------------------------------------------------------
;; A collection's lookup reads a node it reached through a pointer it acquired (the atom slot's atomic load, or
;; a parent node read the same way), and a published node is never written again (step 2: immutability of
;; published nodes), so these reads need no atomic op. Where the domain is a JvmSlabCtx — through any logging
;; wrappers — and the block's region is this process's heap bytes (eve.mem/IHeapBytes), each read is a plain
;; array load: one region call for the array, no ISlabIO dispatch, no allocation, no boxing. Anything else (a
;; mapped region, a wrapping sio that transforms bytes, another host's slab) keeps the ISlabIO op.
;;
;; Use these ONLY for bytes the reader cannot see change: nodes of a published (or this thread's own transient)
;; collection. A word other threads write (a tally, a descriptor, an atom slot) keeps slab/read-i32.

(defn- node-ctx*
  "sio's JvmSlabCtx under its logging wrappers, or nil."
  [sio]
  (loop [s sio]
    (cond #?(:jolt (slab-ctx? s) :default (instance? JvmSlabCtx s)) s
          #?(:jolt (logging-sio? s) :default (instance? LoggingSlabIO s)) (recur (field ^LoggingSlabIO s inner))
          :else nil)))

;; A node's region, offset and heap array name the same memory: the class's region — or, for a bitmap class grown in
;; place (GrownRegion), the part holding the block (its blocks lie in one part) — and the block's offset in it. A
;; coalescing (class 6) block is read through the grown region itself: a growth merges the new space into the free
;; block at the region's end, so a block allocated there spans two parts (MEASURED 2026-12-03 ET at e31789b: six
;; 12,000-character values in one map node read past the first part's end — the JVM's AIOOBE "Index 531018 out of bounds
;; for length 524352", clojerl's NIF slice :badarg; eve.big-value-test, eve.collection-hash-test).

(defn- node-block-off
  "The byte offset in its class's data region of the block at slab-off."
   ^long [^JvmSlabCtx ctx ^long slab-off]
  (let [u  (bit-and slab-off 0xFFFFFFFF)
        ci (int (unsigned-bit-shift-right u BLOCK_IDX_BITS))
        bi (bit-and u BLOCK_IDX_MASK)]
    (+ (aget ^ints (field ctx data-offsets) ci)
       (* bi (aget ^ints (field ctx block-sizes) ci)))))

(defn- part-resolved?
  "Is the block at slab-off read through the part of its class's grown region holding it: r (its class's region) grown
   in place and the class a bitmap class, whose blocks each lie in one part."
  [r ^long slab-off]
  (and (instance? GrownRegion r)
       (not (== (unsigned-bit-shift-right (bit-and slab-off 0xFFFFFFFF) BLOCK_IDX_BITS) OVERFLOW_CLASS_IDX))))

(defn- node-region
  "The IMemRegion holding the block at slab-off in ctx's domain (a grown class's part holding it)."
  [^JvmSlabCtx ctx ^long slab-off]
  (let [r (aget ^objects (field ctx regions)
                (int (unsigned-bit-shift-right (bit-and slab-off 0xFFFFFFFF) BLOCK_IDX_BITS)))]
    (if (part-resolved? r slab-off)
      (aget ^objects (field ^GrownRegion r parts) (int (part-at (field ^GrownRegion r starts) (node-block-off ctx slab-off))))
      r)))

(defn- node-heap-bytes
  "The heap byte array holding the block at slab-off in ctx's domain, or nil."
  [^JvmSlabCtx ctx ^long slab-off]
  (mem/-heap-bytes (node-region ctx slab-off)))

(defn- node-at
  "The byte offset of field-off in the block at slab-off, in node-region's region."
   ^long [^JvmSlabCtx ctx ^long slab-off ^long field-off]
  (let [b (node-block-off ctx slab-off)
        r (aget ^objects (field ctx regions)
                (int (unsigned-bit-shift-right (bit-and slab-off 0xFFFFFFFF) BLOCK_IDX_BITS)))]
    (+ field-off
       (if (part-resolved? r slab-off)
         (let [^ints starts (field ^GrownRegion r starts)] (- b (aget starts (int (part-at starts b)))))
         b))))

(defn bytes-i32
  "The little-endian i32 at byte i of byte array a (plain loads)."
   ^long [^bytes a ^long i]
  (let [a a
        i (int i)]
    (long (unchecked-int
           (bit-or (bit-and (long (aget a i)) 0xFF)
                   (bit-shift-left (bit-and (long (aget a (eve.host/unchecked-add-int i 1))) 0xFF) 8)
                   (bit-shift-left (bit-and (long (aget a (eve.host/unchecked-add-int i 2))) 0xFF) 16)
                   (bit-shift-left (bit-and (long (aget a (eve.host/unchecked-add-int i 3))) 0xFF) 24))))))

;; A node scanned in place (a map node's KV pairs): its heap array and the byte offset of its block in it, resolved
;; once per node; then bytes-i32 per word.
(defn node-heap-array
  "The heap byte array holding the published node at slab-off, or nil (read it with node-i32 then)."
  [sio ^long slab-off]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
    (when ctx (node-heap-bytes ctx slab-off))))

(defn node-base
  "The byte offset in node-heap-array's array of the block at slab-off (call only where node-heap-array answered one)."
   [sio ^long slab-off]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
    (node-at ctx slab-off 0)))

(defn node-bytes
  "The len bytes at slab-off + field-off of a published node, as a new byte array: the region's own bulk read,
   without the ISlabIO hop."
  [sio ^long slab-off ^long field-off ^long len]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
    (if (nil? ctx)
      (-sio-read-bytes sio slab-off field-off len)
      (mem/-read-bytes (node-region ctx slab-off) (node-at ctx slab-off field-off) len))))

(defn- class-region
  "The region of the class of the block at slab-off in ctx (a GrownRegion for a class grown in place)."
  [^JvmSlabCtx ctx ^long slab-off]
  (aget ^objects (field ctx regions) (int (unsigned-bit-shift-right (bit-and slab-off 0xFFFFFFFF) BLOCK_IDX_BITS))))

(defn node-u8
  "The unsigned byte at slab-off + field-off of a published node."
   ^long [sio ^long slab-off ^long field-off]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
    (if (nil? ctx)
      (long (-sio-read-u8 sio slab-off field-off))
      ;; a heap array: an aget; no heap array (a mapped region, another backing): a PLAIN load of the region
      ;; (eve.mem/IPlainLoad) — the node's bytes are published and never change; the atomic -sio-read-u8 path cost
      ;; ~100x per step on the JVM seat (cleanup-sweep item 9b). A class grown in place: the part holding the block.
      (let [r (class-region ctx slab-off)
            o (+ (node-block-off ctx slab-off) field-off)]
        (if (instance? GrownRegion r)
          (let [^ints st (field ^GrownRegion r starts)
                i (part-at st o)
                part (aget ^objects (field ^GrownRegion r parts) (int i))
                lo (- o (aget st (int i)))
                arr (mem/-heap-bytes part)]
            (if (nil? arr) (long (mem/-plain-load-u8 part lo)) (bit-and (long (aget ^bytes arr (int lo))) 0xFF)))
          (let [arr (mem/-heap-bytes r)]
            (if (nil? arr) (long (mem/-plain-load-u8 r o)) (bit-and (long (aget ^bytes arr (int o))) 0xFF))))))))

(defn node-i32
  "The little-endian i32 at slab-off + field-off (any alignment) of a published node."
   ^long [sio ^long slab-off ^long field-off]
  ;; jolt: JoltRegion has no IHeapBytes, so the portable body always took the
  ;; nil-arr plain-load path — after instance? JvmSlabCtx, node-ctx*, node-heap-bytes
  ;; and node-at, each a Clojure call (9.2% of swap-counter). fast-read-i32 is the
  ;; same unwrap + eve-sio-get + plain-load-i32-op already used by slab-io reads:
  ;; the same bytes, any alignment. Other hosts keep the heap-array path.
  #?(:jolt (long (fast-read-i32 sio slab-off field-off))
     :default
     (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
       (if (nil? ctx)
         (long (-sio-read-i32 sio slab-off field-off))
         (let [r (class-region ctx slab-off)
               o (+ (node-block-off ctx slab-off) field-off)]
           (if (part-resolved? r slab-off)
             (let [^ints st (field ^GrownRegion r starts)
                   i (part-at st o)
                   part (aget ^objects (field ^GrownRegion r parts) (int i))
                   lo (- o (aget st (int i)))
                   arr (mem/-heap-bytes part)]
               (if (nil? arr) (long (mem/-plain-load-i32 part lo)) (bytes-i32 arr lo)))
             (let [arr (mem/-heap-bytes r)]
               (if (nil? arr) (long (mem/-plain-load-i32 r o)) (bytes-i32 arr o)))))))))

;; IWrappedSio is defined before node-bytes-equal? (not after it, as the JVM's
;; load order allowed): the jank slab-io adapter's bytes-equal-at? is a macro
;; whose expansion names this protocol, and jank's analyzer resolves the name
;; at expansion time.
(defprotocol IWrappedSio
  "A slab I/O that transforms another's bytes (eve.keyring's encrypting one):
   the domain it writes is the wrapped one's."
  (-wrapped-sio [w]))

(defn node-bytes-equal?
  "Do the (alength b) bytes at slab-off + field-off of a published node equal byte array b."
  [sio ^long slab-off ^long field-off ^bytes b]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))
        arr (when ctx (node-heap-bytes ctx slab-off))]
    (if (nil? arr)
      (slab/bytes-equal-at? sio slab-off field-off b)
      (let [^bytes a arr
            b b
            n (alength b)
            i0 (node-at ctx slab-off field-off)]
        (loop [j 0]
          (cond (== j n) true
                (== (aget a (int (+ i0 j))) (aget b (int j))) (recur (inc j))
                :else false))))))

;; ---------------------------------------------------------------------------
;; A published node, resolved once: [arr region base] — arr the region's
;; heap byte array when the block's region is heap-backed (nil otherwise),
;; region the IMemRegion holding the block, base the byte offset of the
;; block in its backing. The per-word readers above re-walk the wrapper
;; chain (node-ctx*), the region lookup (node-heap-bytes / node-region),
;; and the offset arithmetic (node-at) on EVERY word; a descent reads
;; ~10 words over ~4 nodes, so the resolution, not the load, was the
;; per-word price (tier-repair round 2, adder A4). The view readers pay
;; the resolution once per node. Same contract as the node readers:
;; published (or this thread's own transient) nodes only.

(defn node-view
  "Resolve the published node at slab-off to its view, or nil when sio
   is not a JvmSlabCtx under its wrappers (a foreign sio: the caller
   keeps the per-word path). A class grown in place: the part holding the
   node, and the node's offset in it."
  [sio ^long slab-off]
  (let [ctx (if (instance? JvmSlabCtx sio) sio (node-ctx* sio))]
    (when ctx
      (let [r (class-region ctx slab-off)
            o (node-block-off ctx slab-off)]
        (if (part-resolved? r slab-off)
          (let [^ints st (field ^GrownRegion r starts)
                i (part-at st o)
                part (aget ^objects (field ^GrownRegion r parts) (int i))]
            [(mem/-heap-bytes part) part (- o (aget st (int i)))])
          [(mem/-heap-bytes r) r o])))))

(defn node-viewable?
  "Does node-view resolve nodes in sio (a JvmSlabCtx under its wrappers)? The
   same test node-view makes, without building a view."
  [sio]
  (or (instance? JvmSlabCtx sio) (some? (node-ctx* sio))))

(defn view-u8
  "The unsigned byte at field-off of a node view."
  [view ^long field-off]
  (let [arr (nth view 0)
        base (long (nth view 2))]
    (if (nil? arr)
      (long (mem/-plain-load-u8 (nth view 1) (+ base field-off)))
      (bit-and (long (aget ^bytes arr (int (+ base field-off)))) 0xFF))))

(defn view-i32
  "The little-endian i32 at field-off of a node view."
  [view ^long field-off]
  (let [arr (nth view 0)
        base (long (nth view 2))]
    (if (nil? arr)
      (long (mem/-plain-load-i32 (nth view 1) (+ base field-off)))
      (bytes-i32 arr (+ base field-off)))))

(defn view-bytes
  "The len bytes at field-off of a node view, as a new byte array."
  [view ^long field-off ^long len]
  (mem/-read-bytes (nth view 1) (+ (long (nth view 2)) field-off) len))

(defn view-bytes-equal?
  "Do the (alength b) bytes at field-off of a node view equal byte array b."
  [view ^long field-off ^bytes b]
  (let [arr (nth view 0)
        base (long (nth view 2))]
    (if (nil? arr)
      (enc/bytes= (mem/-read-bytes (nth view 1) (+ base field-off) (alength b)) b)
      (let [^bytes a arr
            n (alength b)
            i0 (+ base field-off)]
        (loop [j 0]
          (cond (== j n) true
                (== (aget a (int (+ i0 j))) (aget b (int j))) (recur (inc j))
                :else false))))))

;; ---------------------------------------------------------------------------
;; A node view's parts, read directly: hamt-get-view (eve.map) resolves
;; each node once into [arr region base] and then reads ~10 words in it.
;; The view readers above re-pay (nth view i) on EVERY word — two to
;; three vector dispatches per load. These take the parts as arguments:
;; the caller destructures once per node, the per-word price is the load
;; itself (tier-repair round 3). Same contract as the view readers.

(defn parts-u8
  "The unsigned byte at field-off of a node given as its view parts."
  ^long [arr region ^long base ^long field-off]
  (if (nil? arr)
    (long (mem/-plain-load-u8 region (+ base field-off)))
    (bit-and (long (aget ^bytes arr (int (+ base field-off)))) 0xFF)))

(defn parts-i32
  "The little-endian i32 at field-off of a node given as its view parts."
  ^long [arr region ^long base ^long field-off]
  (if (nil? arr)
    (long (mem/-plain-load-i32 region (+ base field-off)))
    (bytes-i32 arr (+ base field-off))))

(defn parts-bytes
  "The len bytes at the absolute offset abs-off (the node's base
   already added by the caller — a fn taking primitives supports at
   most 4 args) of a node given as its view parts, as a new byte
   array."
  [arr region ^long abs-off ^long len]
  (mem/-read-bytes region abs-off len))

(defn parts-bytes-equal?
  "Do the (alength b) bytes at the absolute offset abs-off (the
   node's base already added by the caller — a fn taking primitives
   supports at most 4 args) of a node given as its view parts equal
   byte array b."
  [arr region ^long abs-off ^bytes b]
  (if (nil? arr)
    ;; a region with no heap array (a mapped file): compared in place, a
    ;; word then the tail bytes through the region's plain loads — never a
    ;; copy of the stored key (fix-for-release-2 E3: the copy was ~45% of a
    ;; warm map get's allocation, a fresh array plus a boxed length)
    (let [n (alength b)
          n4 (- n 3)]
      (loop [j 0]
        (cond (< j n4)
              (if (== (long (mem/-plain-load-i32 region (+ abs-off j))) (bytes-i32 b j))
                (recur (+ j 4))
                false)
              (< j n)
              (if (== (long (mem/-plain-load-u8 region (+ abs-off j))) (bit-and (long (aget b (int j))) 0xFF))
                (recur (inc j))
                false)
              :else true)))
    (let [^bytes a arr
          n (alength b)
          i0 abs-off]
      (loop [j 0]
        (cond (== j n) true
              (== (aget a (int (+ i0 j))) (aget b (int j))) (recur (inc j))
              :else false)))))

(declare host-op)

(defn domain-root
  "The domain's own slab I/O (through logging and through a wrapper).
   A slab context is its own domain and wraps nothing: answered before the
   wrapper test, whose negative satisfies? walks the type's supers on every
   call — measured 20% of an add-5 commit's CPU (fix-for-release-2 E2: the
   tally's desc-of / allocated? / parker each ask, per visited block)."
  [sio]
  (loop [r (sio-root sio)]
    (cond (instance? JvmSlabCtx r) r
          (satisfies? IWrappedSio r) (recur (sio-root (-wrapped-sio r)))
          :else r)))

(defn desc-of
  "The tally handle of the block at slab-offset in sio's domain: [[count-region count-off]
   [flags-region flags-off] [pointer-region pointer-off]] (data.cljc, Descriptor Column
   Layout) — or nil where the block has none. The process slab answers where it is the
   domain (ClojureScript's module slabs)."
  [sio slab-offset]
  (let [ctx (slab/domain-ctx (domain-root sio))]
    (if (instance? JvmSlabCtx ctx)
      (ctx-desc-of ctx slab-offset)
      (when-let [f (host-op :desc-of)] (f ctx slab-offset)))))

(defn desc-row
  "desc-of flat, the tally's row: [count-region count-off flags-region flags-off pointer-region
   pointer-off], or nil — one vector per call, no nested pairs. A host slab's :desc-row answers
   where it registers one, else its :desc-of flattened."
  [sio slab-offset]
  (let [ctx (slab/domain-ctx (domain-root sio))]
    (if (instance? JvmSlabCtx ctx)
      (ctx-desc-row ctx slab-offset)
      (if-let [f (host-op :desc-row)]
        (f ctx slab-offset)
        (when-let [f (host-op :desc-of)]
          (when-let [[[cr co] [fr fo] [pr po]] (f ctx slab-offset)]
            [cr co fr fo pr po]))))))

(defn allocated?
  "True when the block at slab-offset in sio's domain is allocated (not free, never handed out)."
  [sio slab-offset]
  (let [ctx (slab/domain-ctx (domain-root sio))]
    (if (instance? JvmSlabCtx ctx)
      (ctx-allocated? ctx slab-offset)
      (if-let [f (host-op :allocated?)] (f ctx slab-offset) false))))

(defn mark-allocated!
  "Recovery's replay of a redo record (eve.atom, jlog v2): the block at slab-offset marked allocated in its class's
   bitmap when it is not (ctx-mark-allocated!; the process slab's :mark-allocated! where it is the domain). true when
   it set the bit."
  [sio slab-offset]
  (let [ctx (slab/domain-ctx (domain-root sio))]
    (if (instance? JvmSlabCtx ctx)
      (ctx-mark-allocated! ctx slab-offset)
      (if-let [f (host-op :mark-allocated!)] (f ctx slab-offset) false))))

(def ^:dynamic *inplace*
  "Bound by a redo-log commit attempt (eve.atom, jlog v2) to an atom of a set: each block an eve-deftype set! or cas!
   writes in place is noted in it (note-write!), so a commit that wrote into a block it did not allocate takes the
   forced fallback — a record carries the bytes of the commit's own new blocks, never of a block other values share."
  nil)

(defn note-write!
  "An eve-deftype field of the block at off is about to be written in place (the set!/cas! rewriters emit this)."
  [off]
  (when-let [w *inplace*]
    (swap! w conj (bit-and (long off) 0xFFFFFFFF)))
  nil)

(defn shared-domain?
  "True when sio's domain is files other processes map (an mmap domain): eve's
   codec never writes a reference there (FORMAT-DECISIONS.md §9). A heap
   domain is this process's alone."
  [sio]
  (let [r (sio-root sio)]
    (if (satisfies? IWrappedSio r)
      (shared-domain? (-wrapped-sio r))
      (if-let [f (host-op :shared-domain?)]
        (f r)
        (and (instance? JvmSlabCtx r)
             (some? (aget ^objects (field ^JvmSlabCtx r file-paths) 0)))))))

(ser/register-shared-domain-fn! shared-domain?)

(defn logging-sio
  "A fresh allocation log over sio's domain."
  [sio]
  (LoggingSlabIO. (sio-root sio) (clojure.core/atom #{}) (clojure.core/atom false)))

(defn scope-sio
  "A fresh allocation log over sio as it is — a transient's: what the transient allocates is logged here and, under a
   swap attempt's log, there too (a lost attempt still frees it); what it frees leaves both."
  [sio]
  (LoggingSlabIO. sio (clojure.core/atom #{}) (clojure.core/atom false)))

(defn owns?
  "True when a logging sio allocated the block at off and has not freed it — a transient's own block, which no
   other version holds."
  [sio off]
  (and (instance? LoggingSlabIO sio)
       (contains? @(field ^LoggingSlabIO sio log) (bit-and (long off) 0xFFFFFFFF))))

(defn keep-owned!
  "A write through a scope stored an existing eve value by pointer: the piece, or blocks a value derived from it
   shares, may now be held at two places in the scope's value, so the scope frees nothing more within itself — the
   commit's walk counts what is held where (eve.retire)."
  [sio]
  ;; every log in the chain: a transient's scope, the swap attempt's under it
  (loop [s sio]
    (when #?(:jolt (logging-sio? s) :default (instance? LoggingSlabIO s))
      (reset! (field ^LoggingSlabIO s keep) true)
      (recur (field ^LoggingSlabIO s inner))))
  nil)

(ser/register-stored-piece! keep-owned!)

(defn stored-pieces?
  "True when a write through the logging sio (or a scope under it) stored an existing eve value by pointer."
  [sio]
  (and (instance? LoggingSlabIO sio) (boolean @(field ^LoggingSlabIO sio keep))))

(defn free-owned!
  "Free each of offs a logging sio allocated and has not freed, through it: a block it did not allocate (one of the
   value the scope began from) is not its to free. Each checked as it goes, so an offset named twice is freed once.
   A scope that stored an existing eve value by pointer (keep-owned!) frees nothing."
  [sio offs]
  (when (and (instance? LoggingSlabIO sio) (not @(field ^LoggingSlabIO sio keep)))
    (let [log (field ^LoggingSlabIO sio log)]
      (doseq [off offs]
        (when (contains? @log (bit-and (long off) 0xFFFFFFFF))
          (slab/free! sio off))))))

(defn logged-allocs
  "The slab offsets allocated through a logging sio so far and not freed through it (a set, each offset's unsigned
   32 bits)."
  [sio]
  (if (instance? LoggingSlabIO sio)
    (or @(field ^LoggingSlabIO sio log) [])
    []))

(defn stop-logging!
  "Stop recording through a logging sio (the swap is over; values that still
   carry the wrapper keep working, their allocations no longer logged)."
  [sio]
  (when (instance? LoggingSlabIO sio)
    (reset! (field ^LoggingSlabIO sio log) nil))
  nil)

;; ---------------------------------------------------------------------------
;; Scalar root blocks — portable
;; ---------------------------------------------------------------------------
;; A primitive at the atom root lives in one block: [0x01][EVE bytes…], in the
;; host's codec (eve.codec — the one codec split that survives,
;; FORMAT-DECISIONS.md).

(defn value->scalar-block!
  "Allocate a scalar block for primitive v in sio. Returns its slab offset."
  [sio v]
  (let [ev  (codec/encode-value sio v)
        n   (inc (alength ^bytes ev))
        blk (slab/alloc! sio n)]
    (slab/write-u8! sio blk 0 ser/SCALAR_BLOCK_TYPE_ID)
    (slab/write-bytes! sio blk 1 ev)
    blk))

;; An out-of-line value (FORMAT-DECISIONS.md §10) is a scalar block too; its
;; pointer carries the length. Through eve.slab-io, as every slab access in the
;; shared code (on ValueScript a domain's slab I/O is no ISlabIO: the protocol
;; calls this block made refused it — EM4, eve.big-value-test on VS)
(ser/register-value-block-io!
 {:read (fn [sio blk len] (slab/read-bytes sio blk 1 len))
  :write (fn [sio bs]
           (let [blk (slab/alloc! sio (inc (alength ^bytes bs)))]
             (slab/write-u8! sio blk 0 ser/SCALAR_BLOCK_TYPE_ID)
             (slab/write-bytes! sio blk 1 bs)
             blk))})

(defn scalar-block->value
  "The primitive in the scalar block at slab-off."
  [sio slab-off]
  (let [ci       (decode-class-idx slab-off)
        blk-size (d/slab-size ci)
        ev       (slab/read-bytes sio slab-off 1 (dec blk-size))]
    (codec/decode sio ev)))

;; Bytes 1-3 of an eve-deftype block: its type's 24-bit name hash, which picks
;; the type among those sharing the type-id byte.
(defn- read-header-name-hash [sio slab-off]
  (let [b (fn [k] (slab/read-u8 sio slab-off k))]
    (bit-or (b 1) (bit-shift-left (b 2) 8) (bit-shift-left (b 3) 16))))
(ser/register-header-name-hash-reader! read-header-name-hash)

;; ---------------------------------------------------------------------------
;; Domain slab I/O — portable openers
;; ---------------------------------------------------------------------------
;; CLJS slabs are module state (one process, one set of slab files or SABs);
;; JVM/bb slabs are a JvmSlabCtx per domain. Both answer to the same two
;; constructors, so eve.atom opens a domain the same way on every host.

;; The process slab: ClojureScript's module slab registers its own
;; (adapters/slab/module, eve.process-slab); elsewhere a domain is a
;; JvmSlabCtx and this process's own is a heap one (below). Keys: :default-sio
;; :refresh! :mmap-domain-sio! :heap-domain-sio! :release-domain-sio!
;; :init-domain-views!, each a fn of the opener's args.
(defonce ^:private host-slab (clojure.core/atom nil))

(defn register-host-slab!
  "The host's process slab: a map of the openers it answers itself."
  [m]
  (reset! host-slab m))

(defn- host-op [k] (get @host-slab k))

(defn release-domain-sio!
  "A domain's slab I/O let go (nothing for a JvmSlabCtx: its regions close
   with it)."
  [sio mmap?]
  (when-let [f (host-op :release-domain-sio!)] (f sio mmap?)))

(defn sync-sio!
  "Force every file-backed region a domain's slab I/O holds to durable
   storage: the host slab's :sync-domain-sio! when it registers one (the
   Node module slabs), else the slab ctx's slab, bitmap and descriptor
   regions (sync-jvm-slab-regions!) — the same unconditional fallback
   refresh! takes: every non-CLJS host's ctx is that ctx, and a region
   that cannot force answers nil (eve.mem/sync-region!), so a heap
   domain is a no-op."
  [sio]
  (if-let [f (host-op :sync-domain-sio!)]
    (f sio)
    (sync-jvm-slab-regions! (sio-root sio))))

(defn sync-touched!
  "Force only the slab classes a commit touched — the classes of its
   logged allocations and of the descriptor rows its tally holds/drops
   mutated (eve.tally/*touches*) — instead of the whole slab: the
   commit path's durability force (eve.atom/swap-attempt!). The host
   slab's :sync-touched! when it registers one; a JvmSlabCtx answers
   class by class; any other seat falls back to sync-sio!, the
   whole-domain force — never to nothing."
  [sio offsets]
  (if-let [f (host-op :sync-touched!)]
    (f sio offsets)
    (let [ctx (slab/domain-ctx (domain-root sio))]
      (if (instance? JvmSlabCtx ctx)
        (sync-jvm-touched-classes! sio (into #{} (map decode-class-idx) offsets))
        (sync-sio! sio)))))

(defn init-domain-views!
  "Ready the process slab's own views of a heap domain (nothing for a
   JvmSlabCtx: values are read through it)."
  []
  (when-let [f (host-op :init-domain-views!)] (f)))

(defn refresh!
  "Re-map any slab class another process grew past this process's mapping."
  [sio]
  (if-let [f (host-op :refresh!)]
    (f sio)
    ;; through a wrapper (eve.keyring's) to the domain it writes
    (refresh-jvm-slab-regions! (domain-root sio))))

(defn- jvm-mmap-domain-sio! [base-path {:keys [create? capacities lustre? coalesc-descriptors mem-budget segment-bytes] :or {capacities {} coalesc-descriptors coalesc/DEFAULT_MMAP_DESCRIPTORS}}]
     (let [opts       (cond-> nil
                        lustre?       (assoc :lustre? true)
                        segment-bytes (assoc :segment-bytes (long segment-bytes)))
           slab-paths (mapv #(str base-path ".slab" %) (range d/NUM_SLAB_CLASSES))
           bm-paths   (mapv #(str base-path ".slab" % ".bm") (range d/NUM_SLAB_CLASSES))
           per-class
           (mapv (fn [i]
                   (if create?
                     (let [block-size  (d/slab-size i)
                           init-cap    (get capacities i (d/initial-capacity-for-class i))
                           layout      (d/mmap-slab-layout block-size init-cap)
                           init-blocks (:total-blocks layout)
                           region      (region/open-mmap-region (nth slab-paths i) (:data-bytes layout) opts)
                           bm-region   (region/open-mmap-region (nth bm-paths i) (:bitmap-bytes layout) opts)
                           desc-count-region (region/open-mmap-region (str (nth slab-paths i) ".desc-count") (:desc-column-bytes layout) opts)
                           desc-flags-region (region/open-mmap-region (str (nth slab-paths i) ".desc-flags") (:desc-column-bytes layout) opts)
                           desc-pointer-region (region/open-mmap-region (str (nth slab-paths i) ".desc-pointer") (:desc-column-bytes layout) opts)]
                       ;; every page written once, so the new files have no hole (eve.fsync: one flush for many files)
                       (when-not lustre?
                         (fill-zero! region (:data-bytes layout))
                         (fill-zero! bm-region (:bitmap-bytes layout))
                         (doseq [r [desc-count-region desc-flags-region desc-pointer-region]]
                           (fill-zero! r (:desc-column-bytes layout))))
                       (mem/-store-i32! region d/SLAB_HDR_MAGIC d/SLAB_MAGIC)
                       (mem/-store-i32! region d/SLAB_HDR_BLOCK_SIZE block-size)
                       (mem/-store-i32! region d/SLAB_HDR_TOTAL_BLOCKS init-blocks)
                       (mem/-store-i32! region d/SLAB_HDR_FREE_COUNT init-blocks)
                       (mem/-store-i32! region d/SLAB_HDR_ALLOC_CURSOR 0)
                       (mem/-store-i32! region d/SLAB_HDR_CLASS_IDX i)
                       (mem/-store-i32! region d/SLAB_HDR_BITMAP_OFFSET 0)
                       (mem/-store-i32! region d/SLAB_HDR_DATA_OFFSET d/SLAB_HEADER_SIZE)
                       {:region region :bm-region bm-region
                        :desc-regions [desc-count-region desc-flags-region desc-pointer-region]})
                     (let [peek-r     (region/open-mmap-region (nth slab-paths i) 64 opts)
                           total      (mem/-load-i32 peek-r d/SLAB_HDR_TOTAL_BLOCKS)
                           bs         (d/slab-size i)
                           data-bytes (+ d/SLAB_HEADER_SIZE (* total bs))
                           bm-bytes   (d/bitmap-byte-size total)]
                       {:region      (region/open-mmap-region (nth slab-paths i) data-bytes opts)
                        :bm-region   (region/open-mmap-region (nth bm-paths i) bm-bytes opts)
                        ;; a domain written before descriptor columns: open-mmap-region creates its files —
                        ;; virgin (all-zero) columns, every count 0, as a pre-descriptor block's count is
                        :desc-regions [(region/open-mmap-region (str (nth slab-paths i) ".desc-count")
                                                                (d/desc-column-byte-size total) opts)
                                       (region/open-mmap-region (str (nth slab-paths i) ".desc-flags")
                                                                (d/desc-column-byte-size total) opts)
                                       (region/open-mmap-region (str (nth slab-paths i) ".desc-pointer")
                                                                (d/desc-column-byte-size total) opts)]}) ))
                 (range d/NUM_SLAB_CLASSES))
           coalesc-path (str base-path ".slab6")
           coalesc-r
           (if create?
             (let [layout (coalesc/coalesc-layout coalesc/INITIAL_DATA_SIZE coalesc-descriptors)
                   r      (region/open-mmap-region coalesc-path (:total-bytes layout) opts)]
               (when-not lustre? (fill-zero! r (:total-bytes layout)))
               (coalesc/init-coalesc-region! r coalesc/INITIAL_DATA_SIZE coalesc-descriptors)
               r)
             (let [peek     (region/open-mmap-region coalesc-path 64 opts)
                   data-off (mem/-load-i32 peek d/SLAB_HDR_DATA_OFFSET)
                   cur-sz   (mem/-load-i64 peek coalesc/COALESC_HDR_DATA_SIZE)]
               (region/open-mmap-region coalesc-path (+ data-off cur-sz) opts)))]
       (make-jvm-slab-ctx (conj (mapv :region per-class) coalesc-r)
                          (conj (mapv :bm-region per-class) nil)
                          (conj slab-paths coalesc-path)
                          (conj bm-paths nil)
                          nil
                          (conj (mapv :desc-regions per-class) nil)
                          (long (or mem-budget 0))
                          (long (or segment-bytes 0)))))

(defn keystream-domain-sio
  "Domain sio's blocks under keystream ks ({:int (fn [o f w]) → the w keystream
   bytes at block o's field offset f as an unsigned little-endian integer,
   :bytes (fn [o f n]) → those n bytes}): where the host's process slab is the
   domain and reads its blocks itself (ClojureScript's module slabs, through
   DataViews), the slab takes the keystream and sio answers; else (wrap sio),
   a slab I/O that applies it (eve.keyring)."
  [sio ks wrap]
  (if-let [f (host-op :install-keystream!)]
    (f sio ks)
    (wrap sio)))

(defn keystream-domain?
  "True when sio's domain is under a keystream its process slab applies
   (keystream-domain-sio's first arm)."
  [sio]
  (boolean (when-let [f (host-op :keystream?)] (f sio))))

(defn mmap-domain-sio!
  "The slab I/O of the mmap domain at base-path: {base}.slab0–5 (+ .bm) and
   .slab6. opts: :create? (initialise fresh files; else open existing),
   :capacities {class-idx blocks}, :lustre? (fcntl-locked regions),
   :mem-budget (domain byte budget; growth past it is refused and named),
   :segment-bytes (region mapping window; absent = the adapter's default)."
  [base-path opts]
  (if-let [f (host-op :mmap-domain-sio!)]
    (f base-path opts)
    (jvm-mmap-domain-sio! base-path opts)))

(defn heap-domain-sio!
  "The slab I/O of an in-process domain: fresh heap slabs (1 MB per class by
   default), or the process slab's own where it answers (ClojureScript's
   module slabs, already initialised by the runtime).
   opts: :capacities {class-idx bytes}, :mem-budget (domain byte budget;
   growth past it is refused and named — see JvmSlabCtx's mem-budget field)."
  [{:keys [capacities coalesc-descriptors mem-budget] :or {capacities {}} :as opts}]
  (if-let [f (host-op :heap-domain-sio!)]
    (f opts)
    (make-jvm-heap-slab-ctx (cond-> {:capacities capacities}
                              coalesc-descriptors
                              (assoc :coalesc-descriptors coalesc-descriptors)
                              mem-budget
                              (assoc :mem-budget mem-budget)))))

;; ---------------------------------------------------------------------------
;; The default slab I/O of this process
;; ---------------------------------------------------------------------------

(defdelay ^:private process-heap-ctx
  ;; The in-process slab domain a value lands in when its constructor is
  ;; given no sio: one per process.
  (make-jvm-heap-slab-ctx))

(defn default-sio
  "This process's own slab I/O: the process slab's (ClojureScript's module
   slab), else this process's heap slab domain."
  []
  (if-let [f (host-op :default-sio)]
    (f)
    @process-heap-ctx))

(defn no-domain-context!
  "The construction law (John, 2026-11-11; relaxed 2026-11-14): Eve data is
   constructed in a swapping operation, in the atom domain — there is no
   silent process-heap fallback. Since Nov 14 2026, eve-deftype constructors
   (and the dataset / eve-array constructors) take the FLAT path when no
   domain is bound — instantiating an eve type outside a transaction
   produces its flat variant (eve.flat.sister/construct-flat). Since
   2026-12-01 a constructor outside a transaction answers the type's VIEW
   (John: between io and atoms the same check is made, and with no
   transaction the view type is always used): an eve-deftype's
   through eve.flat.sister/construct-view, the map, vector and set
   constructors' through eve.deftype-proto.data/values-view. This throw
   remains only for direct current-sio callers with neither (internal node
   builders, eve-array-uninit, eve.obj, tensors)."
  []
  (throw (ex-info "Eve data must be constructed inside a swap! (or an explicit Eve domain context)"
                  {:eve.alloc/error :no-domain-context})))

(defn current-sio
  "The slab I/O a constructor allocates in when given none: inside a swap!'s
   f (or another binding of d/*domain-sio* over a value's own domain), that
   sio. Outside any Eve domain context it throws (no-domain-context!) —
   constructors never fall back to this process's own domain."
  []
  (or d/*domain-sio* (no-domain-context!)))

(defn transient-scope
  "A transient's scope over a value's own sio: when the caller is in a log over the same domain (a swap attempt's,
   or any binding of d/*domain-sio* over that domain), the scope sits over that log, so what the transient allocates
   is logged there too. Else over the value's sio as it is."
  [own]
  (let [cur d/*domain-sio*]
    (scope-sio (if (and (some? cur) (instance? LoggingSlabIO cur) (identical? (sio-root cur) (sio-root own)))
                 cur
                 own))))

(defn plumbing-sio
  "Eve's OWN plumbing only: the sio a converter/materializer uses when its
   caller passes none — deref materialization, codec/read paths, serialize's
   builders. Inside a context, that context's sio; outside, this process's
   own (default-sio). User-level construction must NOT call this: it goes
   through current-sio and throws outside a context."
  []
  (or d/*domain-sio* (default-sio)))

(ser/register-default-sio! plumbing-sio)
