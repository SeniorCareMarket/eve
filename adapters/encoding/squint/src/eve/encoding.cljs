(ns eve.encoding
  "eve's encoding primitives (HOST-CONTRACT §3-4): what eve's codec and types
   take from the host where hosts' APIs differ — UTF-8, IEEE-754 bits, the
   host's numbers, instants, uuids, exceptions, map entries, small caches —
   over JavaScript's (ClojureScript, nbb; their codec, adapters/codec/js,
   needs only these).

   Squint's copy of adapters/encoding/js, one delta: map-entry. Squint
   has no MapEntry type (measured on 0.16.213, Bucket F): the bare
   (MapEntry. k v nil) resolves nowhere in squint's SCI load of this
   namespace (47 of the gate compile's 48 round-2 errors, all at that
   one form) and compiles to a call of an undefined constructor. A
   squint entry is a plain 2-element array tagged with the core's
   marker symbol; map-entry below builds exactly that."
  (:refer-clojure :exclude [aget aset byte-array unchecked-byte unsigned-bit-shift-right
                            long class double bytes])
  (:require [eve.host :refer [aget aset byte-array unchecked-byte unsigned-bit-shift-right
                              long class double bytes]]))

(defn throw-index-out-of-bounds
  "Throw an index-out-of-bounds error."
  [msg]
  (throw (js/Error. msg)))

(defn throw-unsupported
  "Throw an unsupported-operation error."
  []
  (throw (js/Error. "Unsupported operation")))

(def ^:private map-entry-tag
  "Squint core's entry marker: Symbol.for(\"squint.core/map-entry\"), the
   tag its find/seq stamp on entries (core.js: MAP_ENTRY; symbol-keyed
   props are invisible to =, into, iteration and JSON)."
  (js/Symbol.for "squint.core/map-entry"))

(defn map-entry
  "A map entry [k v] (what seq on a map answers), on every host. On
   squint: the 2-element array, tagged as squint's own entries are, so
   key/val read [0]/[1] and map-entry? answers true — a nil v included,
   where find on a host map would answer nil instead."
  [k v]
  (let [e (array k v)]
    (aset e map-entry-tag true)
    e))

(defn arraycopy
  "Copy len elements of array src from soff to dst at doff."
  [src soff dst doff len]
  (.set dst (.subarray src soff (+ soff len)) doff))

(def ^:private utf8-encoder (js/TextEncoder.))
(def ^:private utf8-decoder (js/TextDecoder.))

(defn utf8-bytes
  "The UTF-8 bytes of string s."
  [s]
  (.encode utf8-encoder s))

(defn utf8-string
  "The string len UTF-8 bytes of b encode, from off."
  [b off len]
  (.decode utf8-decoder (.subarray b off (+ off len))))

(defn bytes=
  "Two byte arrays (Uint8Arrays) equal, byte for byte."
  [a b]
  (and (== (.-length a) (.-length b))
       (loop [i 0]
         (if (>= i (.-length a))
           true
           (if (not= (aget a i) (aget b i)) false (recur (inc i)))))))

(defn illegal-state
  "The host's illegal-state exception (an operation the value's state refuses: pop on an empty vector), with
   message msg."
  [msg]
  (js/Error. msg))

(defn illegal-argument
  "The host's illegal-argument exception, with message msg."
  [msg]
  (js/Error. msg))

(defn index-out-of-bounds
  "The host's index-out-of-bounds exception, with message msg."
  [msg]
  (js/Error. msg))

(defn- data-view [b] (js/DataView. (.-buffer b) (.-byteOffset b) (.-byteLength b)))

(defn read-f32-le
  "The float32 at byte off of b (little-endian), as a double."
  [b off]
  (.getFloat32 (data-view b) off true))

(defn read-f64-le
  "The float64 at byte off of b (little-endian)."
  [b off]
  (.getFloat64 (data-view b) off true))

(defn f32-le-bytes
  "The 4 little-endian bytes of v as a float32."
  [v]
  (let [b (js/Uint8Array. 4)] (.setFloat32 (data-view b) 0 v true) b))

(defn f64-le-bytes
  "The 8 little-endian bytes of v as a float64."
  [v]
  (let [b (js/Uint8Array. 8)] (.setFloat64 (data-view b) 0 v true) b))

(defn utf16-units
  "The UTF-16 code units of string s, as integers (what a JVM or
   JavaScript string holds)."
  [s]
  (let [n (.-length s)]
    (loop [i 0 out (transient [])]
      (if (< i n)
        (recur (inc i) (conj! out (.charCodeAt s i)))
        (persistent! out)))))

;; THE TEXT BY INDEX (eve.net.json, U2 2026-12-09): the host's own string indexing, one indexing the three agree on —
;; the count, the unit at i as an integer, the string of [from, to) — so a reader walks a text without a vector of its
;; units. Here a UTF-16 unit, the string's own. A host whose strings have no constant-time index sets the three nil.
(defn unit-count "the count of string s's units" [s] (.-length s))
(defn unit-at "the unit at i of string s, as an integer" [s i] (.charCodeAt s i))
(defn unit-slice "the string of units [from, to) of s" [s from to] (.substring s from to))

(defn make-bytes
  "n zeroed bytes (the host's byte array, as eve's codec holds bytes)."
  [n]
  (js/Uint8Array. n))

(defn bytes-of
  "The bytes xs (each 0..255, or its signed byte), as a byte array."
  [xs]
  (js/Uint8Array. (into-array (map #(bit-and % 0xFF) xs))))

(defn bytes-copy
  "A copy of byte array b, in b's own representation (what the host's region
   and codec read: a read's bytes, changed, handed on as read)."
  [b]
  ;; a typed array's own slice (cljs.core/aclone answers a plain Array)
  (.slice b))

(defn map-hash-code
  "The host's object hash of a map m (its hash of an unordered collection)."
  [m]
  (hash-unordered-coll m))

(defn write!
  "Write s (str of it) to the host's writer w (IWriter): what a printer writes to."
  [w s]
  (cljs.core/-write w (str s)))

(defn f64s-le
  "The n float64s little-endian in b from byte off, as the host's double array. (A Float64Array over a copy: the slab's bytes may be shared or
   unaligned.)"
  [b off n]
  (js/Float64Array. (.-buffer (.slice b off (+ off (* 8 n)))) 0 n))

(defn i32s-le
  "The n int32s little-endian in b from byte off, as the host's int array. (An Int32Array over a copy.)"
  [b off n]
  (js/Int32Array. (.-buffer (.slice b off (+ off (* 4 n)))) 0 n))

(defn f64s->bytes-le
  "The little-endian bytes of the doubles in da (the host's double array), 8 each."
  [da]
  (js/Uint8Array. (.-buffer (js/Float64Array.from da))))

(defn i32s->bytes-le
  "The little-endian bytes of the ints in ia (the host's int array), 4 each."
  [ia]
  (js/Uint8Array. (.-buffer (js/Int32Array.from ia))))

(defn byte-array?
  "x is a host byte array: what the flat writer and reader take as chunk bytes wherever a value itself might be
   them."
  [x]
  (instance? js/Uint8Array x))

(defn host-array?
  "A host array the codec writes as an eve array: none here (a JS typed array
   travels as itself, eve.codec's typed-array encoding)."
  [_v]
  false)

(defn unsupported
  "The host's unsupported-operation exception, with message msg."
  [msg]
  (js/Error. msg))

(defn date-ms
  "Milliseconds since the Unix epoch of a host instant."
  [d]
  (.getTime d))

(defn new-cache
  "A map for small caches (cache-get / cache-put!): one JS context,
   one thread — the dart adapter's volatile! form. This adapter was
   missing the cache family entirely; eve.map's key-memo calls
   enc/new-cache at load, so every graph reaching eve.map died at
   analysis on this seat — the js seat's identical gap and fix
   (shootout F3b, bank 27) ported here."
  []
  (volatile! {}))

(defn cache-get [c k] (get @c k))

(defn cache-put!
  "Put k → v in cache c, emptying it first when it holds more than max."
  [c k v max]
  (vreset! c (assoc (if (> (count @c) max) {} @c) k v))
  v)

(defn array-subtype+bytes
  "[subtype little-endian-bytes] of a host array: none here (host-array?)."
  [_a]
  nil)

(defn typed-array
  "n elements of eve.array subtype code as the host's typed array: none here
   (a fresh eve array is slab-backed; typed-aget and typed-aset! are never
   reached)."
  [_subtype _n]
  nil)

(defn typed-aget "Never reached here (typed-array)." [_a _subtype _i] nil)

(defn typed-aset! "Never reached here (typed-array)." [_a _subtype _i v] v)

(defn code-points->string
  "The string of a sequence of Unicode code points (one past U+FFFF as its UTF-16 surrogate pair, as a JavaScript
   string holds it) — the inverse of utf16-units."
  [cps]
  (apply str (map (fn [cp] (.fromCodePoint js/String cp)) cps)))

;; ── the byte codec slot (eve.net.bytes, defect register #50) ──────────────────────────────────────────────
;; nil on this host: JavaScript has no native byte-array base64 or hex (btoa speaks a Latin-1 string, which is
;; built a unit at a time — the portable implementations' own cost), so eve.net.bytes' portable code answers.
(def bytes->b64 nil)
(def b64->bytes nil)
(def bytes->hex nil)
(def hex->bytes nil)
