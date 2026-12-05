(ns eve.codec
  "eve's codec on every host that holds bytes in a byte array (eve.host's
   byte-array — the JVM, babashka, ClojureCLR, basilisp, jolt, clojerl):
   values to EVE bytes and back through eve.host and eve.encoding.
   The interface every eve.codec has is at the end (adapters/README.md);
   eve.deftype-proto.serialize is what the codecs share."
  (:refer-clojure :exclude [aget aset alength byte-array int-array long-array object-array
                            into-array unchecked-byte unchecked-int unchecked-long
                            unchecked-inc-int unsigned-bit-shift-right long double class
                            locking transient persistent! conj! assoc! bytes objects
                            const-bytes const-objects])
  (:require
   [eve.host :refer [aget aset alength byte-array int-array long-array object-array
                     into-array unchecked-byte unchecked-int unchecked-long
                     unchecked-inc-int unsigned-bit-shift-right long double class locking
                     transient persistent! conj! assoc! bytes objects const-bytes
                     const-objects]]
   [eve.deftype-proto.data :as d]
   [eve.deftype-proto.serialize :as ser]
   [eve.encoding :as enc]
   [eve.fast-proto :as fp]
   [eve.flat.source :as vsource]
   #?(:jolt [jolt.scheme :as scheme])))

(defn encode-sab-pointer
  "Encode a slab pointer: [0xEE 0xDB tag off0 off1 off2 off3], a fresh byte
   array."
   [tag offset]
  (let [^bytes b (byte-array 7)
        off (long offset)]
    (aset b 0 (unchecked-byte 0xEE))
    (aset b 1 (unchecked-byte 0xDB))
    (aset b 2 (unchecked-byte tag))
    (aset b 3 (unchecked-byte (bit-and off 0xFF)))
    (aset b 4 (unchecked-byte (bit-and (unsigned-bit-shift-right off 8) 0xFF)))
    (aset b 5 (unchecked-byte (bit-and (unsigned-bit-shift-right off 16) 0xFF)))
    (aset b 6 (unchecked-byte (bit-and (unsigned-bit-shift-right off 24) 0xFF)))
    b))

(defn encode-eve-pointer
  "Encode a slab-backed Eve instance as its 7-byte pointer: the tag from
   -sab-tag, the offset from -direct-serialize."
  [eve-inst]
  (let [offset (d/-direct-serialize eve-inst)
        tag-kw (d/-sab-tag eve-inst)
        fast-tag (get @ser/sab-tag->fast-tag* tag-kw)]
    (when-not fast-tag
      (throw (ex-info "encode-eve-pointer: no pointer tag registered for -sab-tag"
                      {:sab-tag tag-kw})))
    (encode-sab-pointer fast-tag offset)))


;; EVE binary format — magic prefix bytes written into serialized byte arrays.
(def ^:private ^:const MAGIC-0 (unchecked-byte 0xEE))
(def ^:private ^:const MAGIC-1 (unchecked-byte 0xDB))
;; Byte-typed write-side constants for value->eve-bytes
(def ^:private ^:const TAG-FALSE          (unchecked-byte 0x01))
(def ^:private ^:const TAG-TRUE           (unchecked-byte 0x02))
(def ^:private ^:const TAG-INT32          (unchecked-byte 0x03))
(def ^:private ^:const TAG-FLOAT64        (unchecked-byte 0x04))
(def ^:private ^:const TAG-STRING-SHORT   (unchecked-byte 0x05))
(def ^:private ^:const TAG-STRING-LONG    (unchecked-byte 0x06))
(def ^:private ^:const TAG-KEYWORD-SHORT  (unchecked-byte 0x07))
(def ^:private ^:const TAG-KEYWORD-LONG   (unchecked-byte 0x08))
(def ^:private ^:const TAG-KW-NS-SHORT    (unchecked-byte 0x09))
(def ^:private ^:const TAG-KW-NS-LONG     (unchecked-byte 0x0A))
(def ^:private ^:const TAG-UUID           (unchecked-byte 0x0B))
(def ^:private ^:const TAG-SYMBOL-SHORT   (unchecked-byte 0x0C))
(def ^:private ^:const TAG-SYM-NS-SHORT   (unchecked-byte 0x0D))
(def ^:private ^:const TAG-DATE           (unchecked-byte 0x0E))
(def ^:private ^:const TAG-INT64          (unchecked-byte 0x0F))
(def ^:private ^:const TAG-CHAR           (unchecked-byte 0x14))
(def ^:private ^:const TAG-REF            (unchecked-byte 0x15))
(def ^:private ^:const TAG-BIGINT         (unchecked-byte 0x16))
(def ^:private ^:const TAG-RATIO          (unchecked-byte 0x17))
(def ^:private ^:const TAG-BIGDEC         (unchecked-byte 0x18))
(def ^:private ^:const TAG-BYTES          (unchecked-byte 0x28))
;; Flat collection tags — cross-process binary encoding (no SAB pointers)
(def ^:private ^:const TAG-FLAT-MAP       (unchecked-byte 0xED))
(def ^:private ^:const TAG-FLAT-SET       (unchecked-byte 0xEE))
(def ^:private ^:const TAG-FLAT-VEC       (unchecked-byte 0xEF))


;; --- OBJ-7: Keyword serialization cache ---
;; keyword → bytes, mirroring CLJS kw-ser-cache (a thread-safe host map on
;; the JVM, enc/new-cache). Emptied when it passes KW_CACHE_MAX.

(def ^:private kw-encode-cache (enc/new-cache))

(def ^:private ^:const KW_CACHE_MAX 4096)

;; jolt: the little-endian words below as Chez's bytevector-u32-ref / -s32-ref / -s64-ref / -ieee-double-ref and their
;; setters, on the byte array's own bytevector (a jolt byte array is one). jolt's bit-shift-left never open-codes: each
;; shift masks with a 2^64 bignum and wraps to 64 bits (wrap64), so read-u32-le was three of those per word; the codec's
;; word reads were 13-19% of eve.db.ds's runtime and sorted-set-build-200 on jolt (jolt.profile, 2026-11-22 ET). The
;; same values and bytes as the :default arms; an index out of range throws, as aget does.
#?(:jolt
   (do
     (scheme/eval-string
      "(begin
         (define (eve-codec-u32 a i) (bytevector-u32-ref (jolt-array-vec a) i (endianness little)))
         (define (eve-codec-s32 a i) (bytevector-s32-ref (jolt-array-vec a) i (endianness little)))
         (define (eve-codec-s64 a i) (bytevector-s64-ref (jolt-array-vec a) i (endianness little)))
         (define (eve-codec-f64 a i) (bytevector-ieee-double-ref (jolt-array-vec a) i (endianness little)))
         (define (eve-codec-put-u32! a i v)
           (bytevector-u32-set! (jolt-array-vec a) i (if (fixnum? v) (fxand v #xFFFFFFFF) (bitwise-and v #xFFFFFFFF))
                                (endianness little)))
         (define (eve-codec-put-s64! a i v) (bytevector-s64-set! (jolt-array-vec a) i v (endianness little)))
         (define (eve-codec-i32-fix? v) (and (fixnum? v) (fx<= -2147483648 v 2147483647)))
         (define (eve-codec-i32-bytes n cache)
           (if (fx<= -128 n 127)
               (vector-ref (jolt-array-vec cache) (fx+ n 128))
               (let ((bv (make-bytevector 7)))
                 (bytevector-u8-set! bv 0 #xEE) (bytevector-u8-set! bv 1 #xDB) (bytevector-u8-set! bv 2 #x03)
                 (bytevector-s32-set! bv 3 n (endianness little))
                 (make-jolt-array bv 'byte))))
         #t)")
     (def ^:private u32-le* (scheme/proc "eve-codec-u32"))
     (def ^:private i32-le* (scheme/proc "eve-codec-s32"))
     (def ^:private i64-le* (scheme/proc "eve-codec-s64"))
     (def ^:private f64-le* (scheme/proc "eve-codec-f64"))
     (def ^:private put-u32-le* (scheme/proc "eve-codec-put-u32!"))
     (def ^:private put-i64-le* (scheme/proc "eve-codec-put-s64!"))
     ;; value->eve-bytes' INT32 arm for a fixnum in int32 range in one call: the fixed-integer?/big-integer?
     ;; protocol checks before it were 7% of atom-swap-counter on jolt (2026-11-23 ET). Same bytes, same cache.
     (def ^:private i32-fix?* (scheme/proc "eve-codec-i32-fix?"))
     (def ^:private i32-bytes* (scheme/proc "eve-codec-i32-bytes"))))

;; --- EVE binary format — manual LE byte helpers (no ByteBuffer alloc) ---

(defn- read-u8  [^bytes b ^long i]
  (bit-and (aget b i) 0xFF))

(defn- read-u32-le  [^bytes b ^long i]
  #?(:jolt (u32-le* b i)
     :default (bit-or (bit-and (long (aget b i)) 0xFF)
                      (bit-shift-left (bit-and (long (aget b (+ i 1))) 0xFF) 8)
                      (bit-shift-left (bit-and (long (aget b (+ i 2))) 0xFF) 16)
                      (bit-shift-left (bit-and (long (aget b (+ i 3))) 0xFF) 24))))

(defn- read-i32-le  [^bytes b ^long i]
  #?(:jolt (i32-le* b i)
     :default (let [u (read-u32-le b i)]
                (if (>= u 0x80000000)
                  (- u 0x100000000)
                  u))))

(defn- read-i64-le  [^bytes b ^long i]
  #?(:jolt (i64-le* b i)
     :default (bit-or (bit-and (long (aget b i)) 0xFF)
                      (bit-shift-left (bit-and (long (aget b (+ i 1))) 0xFF) 8)
                      (bit-shift-left (bit-and (long (aget b (+ i 2))) 0xFF) 16)
                      (bit-shift-left (bit-and (long (aget b (+ i 3))) 0xFF) 24)
                      (bit-shift-left (bit-and (long (aget b (+ i 4))) 0xFF) 32)
                      (bit-shift-left (bit-and (long (aget b (+ i 5))) 0xFF) 40)
                      (bit-shift-left (bit-and (long (aget b (+ i 6))) 0xFF) 48)
                      (bit-shift-left (long (aget b (+ i 7))) 56))))

(defn- read-f64-le  [^bytes b ^long i]
  #?(:jolt (f64-le* b i)
     :default (enc/long-bits->double (read-i64-le b i))))

;; --- LE write helpers (eliminates ByteBuffer alloc for fixed-size types) ---

(defn- put-i32-le! [^bytes b ^long off ^long v]
  #?@(:jolt [(put-u32-le* b off v)]
      :default [(aset b off       (unchecked-byte v))
                (aset b (+ off 1) (unchecked-byte (unsigned-bit-shift-right v 8)))
                (aset b (+ off 2) (unchecked-byte (unsigned-bit-shift-right v 16)))
                (aset b (+ off 3) (unchecked-byte (unsigned-bit-shift-right v 24)))]))

(defn- put-i64-le! [^bytes b ^long off ^long v]
  #?@(:jolt [(put-i64-le* b off v)]
      :default [(aset b off       (unchecked-byte v))
                (aset b (+ off 1) (unchecked-byte (unsigned-bit-shift-right v 8)))
                (aset b (+ off 2) (unchecked-byte (unsigned-bit-shift-right v 16)))
                (aset b (+ off 3) (unchecked-byte (unsigned-bit-shift-right v 24)))
                (aset b (+ off 4) (unchecked-byte (unsigned-bit-shift-right v 32)))
                (aset b (+ off 5) (unchecked-byte (unsigned-bit-shift-right v 40)))
                (aset b (+ off 6) (unchecked-byte (unsigned-bit-shift-right v 48)))
                (aset b (+ off 7) (unchecked-byte (unsigned-bit-shift-right v 56)))]))

(defn- put-f64-le! [^bytes b ^long off ^double v]
  (put-i64-le! b off (enc/double->long-bits v)))

;; --- Cached constant byte arrays for zero-alloc serialization (never
;; written: eve.host's const arrays, which a top-level def holds on every
;; host) ---

(def ^:private BYTES-NIL     (const-bytes []))
(def ^:private BYTES-FALSE   (const-bytes [MAGIC-0 MAGIC-1 TAG-FALSE]))
(def ^:private BYTES-TRUE    (const-bytes [MAGIC-0 MAGIC-1 TAG-TRUE]))

;; Small integer cache [-128, 127] — mirrors java.lang.Integer cache range.
;; Each entry is a pre-built 7-byte INT32 array.
(def ^:private small-int-cache
  (const-objects
   (map (fn [i]
          (let [b (byte-array 7)]
            (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-INT32)
            (put-i32-le! b 3 (- i 128))
            (const-bytes b)))
        (range 256))))

(defn- read-utf8 [^bytes b ^long off ^long len]
  (enc/utf8-string b off len))

(defn- read-twos
  "The integer at off — [len:u32LE][two's complement, big-endian] — and the
   position after it."
  [^bytes b off]
  (let [n (read-u32-le b off)]
    [(enc/twos->integer (mapv #(read-u8 b (+ off 4 %)) (range n))) (+ off 4 n)]))

(defonce ^:private frozen-ctor-hook (atom nil))

(defn- frozen-ctor
  "The constructor for a frozen flat subtree (tag 0x20), or nil when
   eve.flat.freeze is not on the classpath. freeze registers the
   constructor at load (ser/register-type-constructor!), but a process
   that has only ever decoded — the cohost-media demo's bb launcher
   is one — may never have loaded it, and the registry lookup alone
   then misses a constructor that exists. Reached the way eve.atom
   reaches eve.flat.freeze: requiring-resolve, never a static require."
  []
  (let [h @frozen-ctor-hook]
    (cond
      (fn? h) h
      (= ::none h) nil
      :else #?(:cljs nil
               :clje nil
               :default (let [v (try (requiring-resolve 'eve.flat.freeze/frozen-value)
                                      (catch #?(:cljs :default :cljd dynamic :cljr Exception :lpy python/BaseException :clje _ :glj go/any :jank jank.runtime.object_ref :default Throwable) _ nil))]
                          (if v
                            (do (reset! frozen-ctor-hook @v) @v)
                            (do (reset! frozen-ctor-hook ::none) nil)))))))

;; --- EVE binary format — deserializer ---

;; --- bytes: the one binary scalar, [0xEE][0xDB][0x28][len varint][raw] ---

(def ^:private bytes-type
  ;; the host's byte array type (the JVM's [B, babashka's, the CLR's byte[], ...),
  ;; taken from eve.encoding's own constructor so every byte-array host names its own
  (type (enc/make-bytes 0)))

(defn host-bytes?
  "v is a host byte array: written as the bytes scalar (tag 0x28), never as a
   reference or an eve array."
  [v]
  (and (some? v) (identical? bytes-type (type v))))

(defn- read-varint
  "[value next-offset] of the unsigned LEB128 varint at i."
  [^bytes b ^long i]
  (loop [i i v 0 sh 0]
    (let [x (read-u8 b i)
          v (bit-or v (bit-shift-left (bit-and x 0x7F) sh))]
      (if (< x 0x80) [v (inc i)] (recur (inc i) v (+ sh 7))))))

(defn- varint-len [^long n]
  (loop [n n k 1] (if (< n 0x80) k (recur (unsigned-bit-shift-right n 7) (inc k)))))

(defn- bytes->eve-bytes
  "BYTES: [0xEE][0xDB][0x28][len varint][raw] — the raw bytes copied once."
  [^bytes v]
  (let [n (alength v) k (varint-len n) b (byte-array (+ 3 k n))]
    (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-BYTES)
    (loop [n n i 3]
      (if (< n 0x80)
        (aset b i (unchecked-byte n))
        (do (aset b i (unchecked-byte (bit-or 0x80 (bit-and n 0x7F))))
            (recur (unsigned-bit-shift-right n 7) (inc i)))))
    (enc/arraycopy v 0 b (+ 3 k) n)
    b))

(defn eve-bytes->value
  "Decode an EVE-format byte array into a Clojure value.

   1-arity [b]: primitives only.
     Handles: nil (0-byte array), boolean, long (int32/int64), double (float64),
     String, Keyword, Symbol, java.util.Date, java.util.UUID.
     Throws UnsupportedOperationException for SAB pointer tags (0x10–0x13).

   3-arity [b sio coll-factory]: also handles collection types.
     sio          — ISlabIO context (e.g. JvmSlabCtx from alloc/make-jvm-slab-ctx)
     coll-factory — (fn [tag sio slab-offset] → collection)
                     tag 0x10 → EveHashMap, 0x11 → EveHashSet,
                     0x12 → SabVec,        0x13 → SabList"
  ([^bytes b] (eve-bytes->value b nil nil))
  ([^bytes b sio coll-factory]
   (let [len (alength b)]
     (cond
       (zero? len)
       nil

       (< len 3)
       (throw (ex-info "EVE bytes truncated" {:len len}))

       :else
       (let [tag (bit-and (aget b 2) 0xFF)]
         (condp = tag
          0x01 false   ; TAG-FALSE
          0x02 true    ; TAG-TRUE
          0x03 (read-i32-le b 3)   ; TAG-INT32
          0x0F (read-i64-le b 3)   ; TAG-INT64
          0x04 (read-f64-le b 3)   ; TAG-FLOAT64
          0x0E (enc/ms->date (long (read-f64-le b 3)))  ; TAG-DATE
          0x14 (char (bit-or (read-u8 b 3) (bit-shift-left (read-u8 b 4) 8)))  ; TAG-CHAR

          0x05  ; TAG-STRING-SHORT
          (read-utf8 b 4 (read-u8 b 3))

          0x06  ; TAG-STRING-LONG
          (read-utf8 b 7 (read-u32-le b 3))

          0x07  ; TAG-KEYWORD-SHORT
          (keyword (read-utf8 b 4 (read-u8 b 3)))

          0x08  ; TAG-KEYWORD-LONG
          (keyword (read-utf8 b 7 (read-u32-le b 3)))

          0x09  ; TAG-KW-NS-SHORT
          (let [ns-len  (read-u8 b 3)
                ns-str  (read-utf8 b 4 ns-len)
                name-off (+ 4 ns-len)
                name-len (read-u8 b name-off)
                name-str (read-utf8 b (+ name-off 1) name-len)]
            (keyword ns-str name-str))

          0x0A  ; TAG-KW-NS-LONG
          (let [ns-len  (read-u32-le b 3)
                ns-str  (read-utf8 b 7 ns-len)
                name-off (+ 7 ns-len)
                name-len (read-u32-le b name-off)
                name-str (read-utf8 b (+ name-off 4) name-len)]
            (keyword ns-str name-str))

          0x0C  ; TAG-SYMBOL-SHORT
          (symbol (read-utf8 b 4 (read-u8 b 3)))

          0x0D  ; TAG-SYM-NS-SHORT
          (let [ns-len  (read-u8 b 3)
                ns-str  (read-utf8 b 4 ns-len)
                name-off (+ 4 ns-len)
                name-len (read-u8 b name-off)
                name-str (read-utf8 b (+ name-off 1) name-len)]
            (symbol ns-str name-str))

          0x0B  ; TAG-UUID — 16 raw bytes in big-endian order
          (enc/bytes->uuid b 3)

          ;; the numbers past a fixed width (FORMAT-DECISIONS.md §8): the host's
          ;; own, or its refusal where it has none
          0x16 (first (read-twos b 3))   ; TAG-BIGINT
          0x17 (let [[n o] (read-twos b 3) [d _] (read-twos b o)] (enc/make-ratio n d))   ; TAG-RATIO
          0x18 (enc/make-bigdec (first (read-twos b 7)) (read-i32-le b 3))   ; TAG-BIGDEC

          ;; a run of bytes (ser/FAST_TAG_BYTES): an eve binary viewing it in b, the bytes this decode was handed —
          ;; no copy (eve.bin)
          0x28 (let [[n p] (read-varint b 3)] (ser/bin-view b p n))

          ;; a reference (§9): the value this process's table names, or a refusal
          0x15 (ser/handle->ref (read-u32-le b 3) (read-u32-le b 7))   ; TAG-REF

          ;; a value out of line (§10): its block's bytes
          0x19 (eve-bytes->value (ser/read-value-block sio (read-i32-le b 3) (read-u32-le b 7)) sio coll-factory)

          ;; SAB pointer types — collection values in slab memory.
          ;; Prefer registry lookup (mirrors CLJS pattern); fall back to
          ;; legacy coll-factory callback for backward compat.
          0x10 (let [ctor (or (ser/get-type-constructor 0x10)
                              (when coll-factory (fn [off] (coll-factory 0x10 sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE SAB_MAP: no constructor registered."))))
          0x11 (let [ctor (or (ser/get-type-constructor 0x11)
                              (when coll-factory (fn [off] (coll-factory 0x11 sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE SAB_SET: no constructor registered."))))
          0x12 (let [ctor (or (ser/get-type-constructor 0x12)
                              (when coll-factory (fn [off] (coll-factory 0x12 sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE SAB_VEC: no constructor registered."))))
          0x13 (let [ctor (or (ser/get-type-constructor 0x13)
                              (when coll-factory (fn [off] (coll-factory 0x13 sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE SAB_LIST: no constructor registered."))))
          0x1C (let [ctor (or (ser/get-type-constructor 0x1C)
                              (when coll-factory (fn [off] (coll-factory 0x1C sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE ARRAY (0x1C): no constructor registered."))))
          0x1D (let [ctor (or (ser/get-type-constructor 0x1D)
                              (when coll-factory (fn [off] (coll-factory 0x1D sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE ARRAY: no constructor registered."))))
          0x1E (let [ctor (or (ser/get-type-constructor 0x1E)
                              (when coll-factory (fn [off] (coll-factory 0x1E sio off))))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE OBJ: no constructor registered."))))
          0x20 (let [ctor (or (ser/get-type-constructor 0x20)
                              (frozen-ctor))]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE FROZEN (0x20): no constructor registered."))))
          ;; an atom (FORMAT-DECISIONS §13): its handle over the block, never its value (eve.atom registers it)
          0x21 (let [ctor (ser/get-type-constructor 0x21)]
                 (if ctor (ctor sio (read-i32-le b 3))
                   (throw (enc/unsupported "EVE ATOM (0x21): no constructor registered (eve.atom is not loaded)."))))

          ;; Flat map — cross-process binary map encoding
          0xED
          (let [cnt (read-i32-le b 3)]
            (loop [pos 7 i 0 m (transient {})]
              (if (>= i cnt)
                (persistent! m)
                (let [klen (read-i32-le b pos)
                      k    (eve-bytes->value (enc/copy-of-range b (+ pos 4) (+ pos 4 klen)))
                      voff (+ pos 4 klen)
                      vlen (read-i32-le b voff)
                      v    (eve-bytes->value (enc/copy-of-range b (+ voff 4) (+ voff 4 vlen)))]
                  (recur (+ voff 4 vlen) (inc i) (assoc! m k v))))))

          ;; Flat set — cross-process binary set encoding
          0xEE
          (let [cnt (read-i32-le b 3)]
            (loop [pos 7 i 0 s (transient #{})]
              (if (>= i cnt)
                (persistent! s)
                (let [elen (read-i32-le b pos)
                      elem (eve-bytes->value (enc/copy-of-range b (+ pos 4) (+ pos 4 elen)))]
                  (recur (+ pos 4 elen) (inc i) (conj! s elem))))))

          ;; Flat vec — cross-process binary vector encoding
          0xEF
          (let [cnt (read-i32-le b 3)]
            (loop [pos 7 i 0 v (transient [])]
              (if (>= i cnt)
                (persistent! v)
                (let [elen (read-i32-le b pos)
                      elem (eve-bytes->value (enc/copy-of-range b (+ pos 4) (+ pos 4 elen)))]
                  (recur (+ pos 4 elen) (inc i) (conj! v elem))))))

          ;; Any other tag — try the registered JVM type constructors
          ;; (deftype type-ids, e.g. Dataset, register here).
          (let [ctor (ser/get-type-constructor tag)]
            (if ctor
              (ctor sio (read-i32-le b 3))
              (throw (ex-info "Unknown EVE type tag" {:tag tag}))))))))))

;; --- EVE binary format — serializer (primitive types only) ---

(defn- bytes-header-tag
  "Create a 3-byte prefix [0xEE 0xDB tag]. Only used for variable-size types
   that need a fresh array. Fixed-size types use cached constants or put-* helpers."
   [tag]
  (doto (byte-array 3) (aset 0 MAGIC-0) (aset 1 MAGIC-1) (aset 2 (unchecked-byte tag))))

(declare value->eve-bytes)

;; --- The numbers past a fixed width (§8) and references (§9) ---

(defn- put-twos!
  "Write [len:u32LE][bs] (bs 0..255 each) into b at pos; the position after."
  [^bytes b pos bs]
  (put-i32-le! b pos (count bs))
  (reduce (fn [p x] (aset b p (unchecked-byte x)) (inc p)) (+ pos 4) bs))

(defn- tagged
  "A fresh byte array of n bytes led by [0xEE 0xDB tag]."
   [tag n]
  (doto (byte-array n) (aset 0 (unchecked-byte MAGIC-0)) (aset 1 (unchecked-byte MAGIC-1)) (aset 2 (unchecked-byte tag))))

(defn- bigint->eve-bytes
  "BIGINT: [0xEE][0xDB][0x16][len:u32LE][two's complement, big-endian, minimal]"
   [n]
  (let [bs (enc/integer->twos n)
        b (tagged TAG-BIGINT (+ 7 (count bs)))]
    (put-twos! b 3 bs)
    b))

(defn- ratio->eve-bytes
  "RATIO: [0xEE][0xDB][0x17][len:u32LE][numerator][len:u32LE][denominator]"
   [r]
  (let [[n d] (enc/ratio-parts r)
        nb (enc/integer->twos n)
        db (enc/integer->twos d)
        b (tagged TAG-RATIO (+ 11 (count nb) (count db)))]
    (put-twos! b (put-twos! b 3 nb) db)
    b))

(defn- bigdec->eve-bytes
  "BIGDEC: [0xEE][0xDB][0x18][scale:i32LE][len:u32LE][unscaled], canonical
   (enc/bigdec-parts: trailing zeros stripped down to scale 0)"
   [x]
  (let [[u sc] (enc/bigdec-parts x)
        ub (enc/integer->twos u)
        b (tagged TAG-BIGDEC (+ 11 (count ub)))]
    (put-i32-le! b 3 sc)
    (put-twos! b 7 ub)
    b))

(defn- ref->eve-bytes
  "REF: [0xEE][0xDB][0x15][realm:u32LE][handle:u32LE] — refused while the
   running swap!'s domain or the write in progress is a shared one"
   [v]
  (when (ser/shared-domain? d/*domain-sio*) (ser/refuse-reference! v))
  (let [h (ser/ref->handle! v)
        b (tagged TAG-REF 11)]
    (put-i32-le! b 3 (ser/ref-realm))
    (put-i32-le! b 7 h)
    b))

(defn- shared-guarded
  "(f), with ser/*shared-write* bound while sio's domain is a shared one: the
   key encoder, which takes no slab I/O, then refuses a reference at any depth"
  [sio f]
  (if (and (not ser/*shared-write*) (ser/shared-domain? sio))
    (binding [ser/*shared-write* true] (f))
    (f)))

(defn- check-symbol-len!
  "The symbol tags 0x0C/0x0D carry a one-byte length: a name or namespace
   past 255 UTF-8 bytes has no encoding (FORMAT-DECISIONS.md §4). Refuse it
   rather than write len mod 256 (seam map L-40)."
   [v n]
  (when (> (long n) 255)
    (throw (ex-info "eve: symbol segment longer than 255 bytes has no encoding"
                    {:symbol v :bytes n})))
  (long n))

(defn- put-flat-elements!
  "Write each encoded element of es into b from pos, led by its length
   ([len:i32LE][bytes]); the position after the last."
  [^bytes b pos es]
  (reduce (fn [pos eb]
            (let [n (alength ^bytes eb)]
              (put-i32-le! b pos n)
              (enc/arraycopy eb 0 b (+ pos 4) n)
              (+ pos 4 n)))
          pos es))

(defn- flat-set->eve-bytes
  "Encode a Clojure set as a FLAT_SET byte[].
   Format: [0xEE][0xDB][0xEE][count:i32LE]([e-len:i32LE][e-bytes])*
   Elements in ascending order of their bytes (d/compare-bytes) — the
   canonical order every host writes (FORMAT-DECISIONS.md §2)."
   [s]
  (let [items   (seq s)
        encoded (sort d/compare-bytes (mapv value->eve-bytes items))
        cnt     (count encoded)
        body    (reduce + (map (fn [^bytes eb] (+ 4 (alength eb))) encoded))
        b       (byte-array (+ 7 body))]
    (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-FLAT-SET)
    (put-i32-le! b 3 cnt)
    (put-flat-elements! b 7 encoded)
    b))

(defn- flat-vec->eve-bytes
  "Encode a Clojure sequential as a FLAT_VEC byte[].
   Format: [0xEE][0xDB][0xEF][count:i32LE]([e-len:i32LE][e-bytes])*"
   [coll]
  (let [items   (seq coll)
        encoded (mapv value->eve-bytes items)
        ;; counted from the encoded host vector, never the collection:
        ;; on bb an Eve vector is sequential? (presented) yet
        ;; clojure.core/count cannot see a SciType
        count   (clojure.core/count encoded)
        body    (reduce + (map (fn [^bytes eb] (+ 4 (alength eb))) encoded))
        b       (byte-array (+ 7 body))]
    (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-FLAT-VEC)
    (put-i32-le! b 3 count)
    (put-flat-elements! b 7 encoded)
    b))

(defn- flat-map->eve-bytes
  "Encode a Clojure map as a FLAT_MAP byte[].
   Format: [0xEE][0xDB][0xED][count:i32LE]([k-len:i32LE][k-bytes][v-len:i32LE][v-bytes])*
   Entries in ascending order of their key bytes (d/compare-bytes) — the
   canonical order every host writes (FORMAT-DECISIONS.md §2)."
   [m]
  (let [count   (count m)
        encoded (sort-by first d/compare-bytes
                         (mapv (fn [[k v]] [(value->eve-bytes k) (value->eve-bytes v)]) m))
        body    (reduce (fn [acc [^bytes kb ^bytes vb]] (+ acc 4 (alength kb) 4 (alength vb)))
                        0 encoded)
        b       (byte-array (+ 7 body))]
    (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-FLAT-MAP)
    (put-i32-le! b 3 count)
    (put-flat-elements! b 7 (mapcat identity encoded))
    b))

(defn value->eve-bytes
  "Encode a Clojure value to EVE binary format byte[].

   Supports: nil (→ 0 bytes), Boolean, Long/Integer/Short/Byte (→ INT32 or INT64),
   Double/Float (→ FLOAT64), Character, String, Keyword, Symbol, java.util.Date,
   java.util.UUID.

   Maps are flat-encoded as FLAT_MAP (tag 0xED), sets as FLAT_SET (tag 0xEE);
   sequential collections are flat-encoded as FLAT_VEC (tag 0xEF).  Use value+sio->eve-bytes when HAMT
   allocation in a slab context is required.

   Fixed-size types use manual LE byte writes (no ByteBuffer allocation).
   nil, booleans, and small integers [-128,127] return cached arrays (zero alloc)."
  [v]
  (cond
    #?@(:jolt [(i32-fix?* v) (i32-bytes* v small-int-cache)])

    (nil? v)
    BYTES-NIL

    (boolean? v)
    (if v BYTES-TRUE BYTES-FALSE)

    ;; an integer is written by its magnitude (§8): (= 5 5N) is one key
    (enc/big-integer? v)
    (if (<= -9223372036854775808 v 9223372036854775807)
      (value->eve-bytes (long v))
      (bigint->eve-bytes v))

    (enc/fixed-integer? v)
    (let [n (long v)]
      (if (and (>= n -2147483648) (<= n 2147483647))
        ;; INT32: check small-int cache first
        (if (and (>= n -128) (<= n 127))
          (aget ^objects small-int-cache (+ (int n) 128))
          (let [b (byte-array 7)]
            (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-INT32)
            (put-i32-le! b 3 n)
            b))
        ;; INT64: [0xEE][0xDB][0x0F][i64LE:8]
        (let [b (byte-array 11)]
          (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-INT64)
          (put-i64-le! b 3 n)
          b)))

    (enc/floating? v)
    ;; FLOAT64: [0xEE][0xDB][0x04][f64LE:8]
    (let [b (byte-array 11)]
      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-FLOAT64)
      (put-f64-le! b 3 (double v))
      b)

    (enc/host-char? v)
    ;; CHAR: [0xEE][0xDB][0x14][utf16:u16LE]
    (let [b (byte-array 5)
          c (long (int (char v)))]
      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-CHAR)
      (aset b 3 (unchecked-byte (bit-and c 0xFF)))
      (aset b 4 (unchecked-byte (bit-shift-right c 8)))
      b)

    (enc/date? v)
    ;; DATE: [0xEE][0xDB][0x0E][f64LE:8]  (milliseconds since epoch)
    (let [b (byte-array 11)]
      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-DATE)
      (put-f64-le! b 3 (double (enc/date-ms v)))
      b)

    (string? v)
    (let [utf8 (enc/utf8-bytes v)
          slen (alength utf8)]
      (if (<= slen 255)
        ;; STRING_SHORT: [0xEE][0xDB][0x05][len:u8][utf8]
        (let [b (byte-array (+ 4 slen))]
          (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-STRING-SHORT)
          (aset b 3 (unchecked-byte slen))
          (enc/arraycopy utf8 0 b 4 slen) b)
        ;; STRING_LONG: [0xEE][0xDB][0x06][len:u32LE][utf8]
        (let [b (byte-array (+ 7 slen))]
          (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-STRING-LONG)
          (put-i32-le! b 3 (long slen))
          (enc/arraycopy utf8 0 b 7 slen) b)))

    (keyword? v)
    (or (enc/cache-get kw-encode-cache v)
        (let [ns-str  (namespace v)
              nm-str  (name v)
              result
              (if (nil? ns-str)
                (let [utf8 (enc/utf8-bytes nm-str)
                      slen (alength utf8)]
                  (if (<= slen 255)
                    (let [b (byte-array (+ 4 slen))]
                      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-KEYWORD-SHORT)
                      (aset b 3 (unchecked-byte slen))
                      (enc/arraycopy utf8 0 b 4 slen) b)
                    (let [b (byte-array (+ 7 slen))]
                      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-KEYWORD-LONG)
                      (put-i32-le! b 3 (long slen))
                      (enc/arraycopy utf8 0 b 7 slen) b)))
                (let [ns-utf8 (enc/utf8-bytes ns-str)
                      nm-utf8 (enc/utf8-bytes nm-str)
                      ns-len (alength ns-utf8)
                      nm-len (alength nm-utf8)]
                  (if (and (<= ns-len 255) (<= nm-len 255))
                    (let [b (byte-array (+ 5 ns-len nm-len))]
                      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-KW-NS-SHORT)
                      (aset b 3 (unchecked-byte ns-len))
                      (enc/arraycopy ns-utf8 0 b 4 ns-len)
                      (aset b (+ 4 ns-len) (unchecked-byte nm-len))
                      (enc/arraycopy nm-utf8 0 b (+ 5 ns-len) nm-len) b)
                    (let [b (byte-array (+ 11 ns-len nm-len))]
                      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-KW-NS-LONG)
                      (put-i32-le! b 3 (long ns-len))
                      (enc/arraycopy ns-utf8 0 b 7 ns-len)
                      (put-i32-le! b (+ 7 ns-len) (long nm-len))
                      (enc/arraycopy nm-utf8 0 b (+ 11 ns-len) nm-len) b))))]
          (enc/cache-put! kw-encode-cache v result KW_CACHE_MAX)))

    (symbol? v)
    (let [ns-str (namespace v)
          nm-str (name v)]
      (if (nil? ns-str)
        ;; Simple symbol
        (let [utf8 (enc/utf8-bytes nm-str)
              slen (check-symbol-len! v (alength utf8))
              b    (byte-array (+ 4 slen))]
          (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-SYMBOL-SHORT)
          (aset b 3 (unchecked-byte slen))
          (enc/arraycopy utf8 0 b 4 slen) b)
        ;; Namespaced symbol
        (let [ns-utf8 (enc/utf8-bytes ns-str)
              nm-utf8 (enc/utf8-bytes nm-str)
              ns-len (check-symbol-len! v (alength ns-utf8))
              nm-len (check-symbol-len! v (alength nm-utf8))
              b (byte-array (+ 5 ns-len nm-len))]
          (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-SYM-NS-SHORT)
          (aset b 3 (unchecked-byte ns-len))
          (enc/arraycopy ns-utf8 0 b 4 ns-len)
          (aset b (+ 4 ns-len) (unchecked-byte nm-len))
          (enc/arraycopy nm-utf8 0 b (+ 5 ns-len) nm-len) b)))

    (uuid? v)
    ;; UUID: [0xEE][0xDB][0x0B][16 bytes, big-endian (network order)]
    (let [b (byte-array 19)]
      (aset b 0 MAGIC-0) (aset b 1 MAGIC-1) (aset b 2 TAG-UUID)
      (enc/uuid->bytes! v b 3)
      b)

    (enc/ratio? v)
    (ratio->eve-bytes v)

    (enc/bigdec? v)
    (bigdec->eve-bytes v)

    (host-bytes? v)
    (bytes->eve-bytes v)

    ;; an eve binary (eve.bin): its scalar bytes, the run copied once
    (ser/bin? v)
    (ser/bin-scalar-bytes v)

    (map? v)
    (flat-map->eve-bytes v)

    (set? v)
    (flat-set->eve-bytes v)

    (or (vector? v) (sequential? v) (seq? v))
    (flat-vec->eve-bytes v)

    ;; no eve bytes: by reference, in this process only (§9)
    :else
    (ref->eve-bytes v)))

;; --- Collections into the slab ---

;; Collection writers live in eve.deftype-proto.serialize's one registry
;; (register-coll-writer!).
(declare value+sio->eve-bytes)

(defn register-collection-writer!
  "Register a direct slab writer for a collection kind.
   tag    — one of :map, :set, :vec, :list, :array
   writer — (fn [sio serialize-elem coll] → slab-off)"
  [tag writer]
  (ser/register-coll-writer! tag writer))

(defn write-collection!
  "Serialize a Clojure collection to slab via the registered writer.
   Returns the slab-qualified header offset.
   tag — :map, :set, :vec, or :list."
  [tag sio coll]
  (let [writer (ser/get-coll-writer tag)]
    (if writer
      (writer sio (fn [x] (value+sio->eve-bytes sio x)) coll)
      (throw (ex-info (str "write-collection!: no writer for " tag) {:tag tag})))))

(defn value+sio->eve-bytes
  "Serialize v to EVE bytes, allocating collection structures into sio.
   Maps → SAB_MAP pointer (0x10), sets → SAB_SET (0x11),
   vectors → SAB_VEC (0x12), lists → SAB_LIST (0x13).
   Primitives are encoded inline via value->eve-bytes.
   Collection writers must be registered via register-collection-writer!
   before calling this function with collection values.
   Takes an explicit sio — no ambient context."
  ([sio v]
  (let [writers @ser/coll-writers
        flat-bs (when-let [embed @ser/flat-embed-fn] (embed sio v))]
    (cond
      ;; A value carrying its own slab form (a flat heap
      ;; handle, eve.flat): embedded as that form, never
      ;; walked into plain blocks.
      (some? flat-bs) flat-bs

      (or (nil? v) (boolean? v) (integer? v) (float? v) (string? v)
          (keyword? v) (symbol? v) (enc/host-char? v)
          (uuid? v) (enc/date? v) (enc/ratio? v) (enc/bigdec? v) (host-bytes? v) (ser/bin? v))
      (value->eve-bytes v)

      ;; A view (eve.flat.source/IView; John, 2026-12-01): the in-flight
      ;; kind is never stored. Storing one builds the type's persistent
      ;; kind from its fields in this domain, and that is what is written.
      (fp/fast-satisfies? vsource/IView v)
      (value+sio->eve-bytes sio (binding [d/*domain-sio* sio] (vsource/-own v)))

      ;; A host value presenting an Eve value (babashka's map entry, a
      ;; clojure.lang.MapEntry there: eve.types/present-map-entry) is
      ;; written as the Eve value it presents. nil on a host presenting none.
      (some? (ser/presented-backing v))
      (value+sio->eve-bytes sio (ser/presented-backing v))

      ;; Already slab-backed Eve type — return pointer to existing header.
      ;; The tag is the header's own type-id byte, so nested eve-deftype
      ;; values (Dataset, NDBuffer, …) round-trip through the registry.
      ;; The pointer tag comes from the block's own header type-id, never
      ;; from map?/set?: an eve-deftype that implements IPersistentSet
      ;; (the RB tree's SortedSet) is not an EveHashSet. The HAMT map and
      ;; set headers (0xED, 0xEE) take their pointer tags (0x10, 0x11);
      ;; every other type-id (vector 0x12, list 0x13, user types) is its own.
      (fp/fast-satisfies? d/IEveRoot v)
      (let [vs  (d/-eve-sio v)
            _   (when (and vs (not (ser/same-domain? vs sio)))
                  ;; its offset means nothing in sio's domain: written,
                  ;; it would read back as whatever sits there
                  (throw (ex-info (str "An Eve value allocated in a different slab domain cannot be "
                                       "put in this one; build it inside swap! (or with the atom's "
                                       "domain sio, eve.atom/atom-sio)")
                                  {:value-type (str (type v))})))
            off (d/-root-header-off v)
            h   (ser/read-header-tag sio off)
            tag (case (int h) 0xED 0x10 0xEE 0x11 h)]
        ;; an existing piece stored again: a transient's scope stops freeing within itself (9.31)
        (ser/stored-piece! sio)
        (encode-sab-pointer tag off))

      ;; the element writer is a fn, not (partial value+sio->eve-bytes sio): jank 0.1 cannot compile a declared var
      ;; taken as a value inside a closure of its own defn ("unordered_map::at", measured 2026-11-05 ET; the same
      ;; form outside a closure, or an undeclared var, compiles) — the fn is the same on every host
      (map? v)
      (if-let [write-map! (get writers :map)]
        (encode-sab-pointer 0x10 (shared-guarded sio #(write-map! sio (fn [x] (value+sio->eve-bytes sio x)) v)))
        (throw (ex-info "value+sio->eve-bytes: :map writer not registered" {:value v})))

      (set? v)
      (if-let [write-set! (get writers :set)]
        (encode-sab-pointer 0x11 (shared-guarded sio #(write-set! sio (fn [x] (value+sio->eve-bytes sio x)) v)))
        (throw (ex-info "value+sio->eve-bytes: :set writer not registered" {:value v})))

      (list? v)
      (if-let [write-list! (get writers :list)]
        (encode-sab-pointer 0x13 (shared-guarded sio #(write-list! sio (fn [x] (value+sio->eve-bytes sio x)) v)))
        (throw (ex-info "value+sio->eve-bytes: :list writer not registered" {:value v})))

      (or (vector? v) (sequential? v))
      (if-let [write-vec! (get writers :vec)]
        (encode-sab-pointer 0x12 (shared-guarded sio #(write-vec! sio (fn [x] (value+sio->eve-bytes sio x)) v)))
        (throw (ex-info "value+sio->eve-bytes: :vec writer not registered" {:value v})))

      (satisfies? d/IBackingArray v)
      (if-let [write-arr! (get writers :array)]
        (encode-sab-pointer 0x1D (write-arr! sio (d/-backing-subtype v) (d/-backing-array v)))
        (throw (ex-info "value+sio->eve-bytes: :array writer not registered" {:value v})))

      (enc/host-array? v)
      (if-let [write-arr! (get writers :array)]
        (encode-sab-pointer 0x1D (write-arr! sio nil v))
        (throw (ex-info "value+sio->eve-bytes: :array writer not registered" {:value v})))

      ;; no eve bytes: by reference (§9), never into a shared domain
      :else
      (if (ser/shared-domain? sio)
        (ser/refuse-reference! v)
        (ref->eve-bytes v))))))

;; ---------------------------------------------------------------------------
;; eve.codec's interface — every eve.codec has these (adapters/README.md)
;; ---------------------------------------------------------------------------

(defn encode-value
  "v's EVE bytes as a value: a scalar inline, a collection a slab pointer (a
   host collection written into sio)."
   [sio v]
  (value+sio->eve-bytes sio v))

(defn encode-val
  "encode-value, for the value of a key/value pair (each call's bytes are its
   own here)."
   [sio v]
  (value+sio->eve-bytes sio v))

(defn encode-val-out-of-line
  "encode-val, a value whose bytes pass VALUE_INLINE_MAX written to a block of
   its own: [0xEE 0xDB 0x19][block:i32LE][len:u32LE] (FORMAT-DECISIONS.md §10).
   Not yet what encode-val writes: that switch lands with the retire walk's
   data-value arm, which frees a superseded block (EM2)."
   [sio v]
  (let [bs (value+sio->eve-bytes sio v)
        n (alength ^bytes bs)]
    (if (<= n ser/VALUE_INLINE_MAX)
      bs
      (let [b (tagged (unchecked-byte ser/FAST_TAG_VALUE_BLOCK) 11)]
        (put-i32-le! b 3 (ser/write-value-block! sio bs))
        (put-i32-le! b 7 n)
        b))))

(defn encode-key
  "k's EVE bytes as a key: a pure function of k's value (a collection flat, in
   canonical order — what the HAMT hashes and compares)."
   [k]
  (value->eve-bytes k))

(defn decode
  "The value EVE bytes bs hold (a slab pointer read in sio's domain)."
  [sio bs]
  (eve-bytes->value bs sio nil))

(defn encode-fresh-pointer
  "encode-eve-pointer, for an eve value just built from host data (this codec
   reports a stored piece where it writes an existing eve value's pointer,
   value+sio->eve-bytes, so the two are one)."
  [eve-inst]
  (encode-eve-pointer eve-inst))

(defn set-direct-map-encoder!
  "Nothing: this codec writes a plain map nested in a value through its
   collection writer (register-collection-writer!), not a direct encoder."
  [_encoder]
  nil)
