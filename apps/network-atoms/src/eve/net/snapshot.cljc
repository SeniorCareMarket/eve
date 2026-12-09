(ns eve.net.snapshot
  "The atom's root blob (P5, eve/doc/network-atoms/WIRE.md §7) — `VSNP`: magic u32 LE 0x56534E50, entry count u32 LE,
   then per top-level entry [klen u32 LE][key][vlen u32 LE][value] — in portable cljc.

   A scalar entry (and every key) is its canonical trunk bytes inline (eve.codec/value->eve-bytes). A COLLECTION entry
   is the kernel's own 64-byte slot naming the collection's root block by content (FORMAT.md §2.1, the ExtCID v3 core):
   page-CID 0 (bytes 0..15), inner offset 0 (16..21), VERSION 3 @22, 0 @23, FLAGS ACTIVE (u32 LE 1) @24, 0 @28..31,
   and the root block's key @32..63 — its SHA-256 (§2.6), a set root's XOR 0xEE…. It is the slot eve.vs
   serialize_value writes for a collection, and the one a VS reader resolves through the kernel (eve_slot_resolve: the
   SHA table, else the by-content fault). Every block of the collection is its own blob under its key (eve.net.codec,
   WIRE.md §7): the tree structure is the chunking, as VSv1's per-node layout had it. There is no other collection
   reference: a 256-byte one (the whole-image reference of the Nov 14 fold, or the band root before it) is refused, its
   atom restarted at genesis. Entries are ordered by their key's XXH3-128, so every host writes the same blob for a
   value. The snapshot is a BODY (WIRE.md §7, §9 — v2): its stored blob is the body ‖ the route trailer naming the
   address of each distinct root seal in entry order (`kids`, eve.net.route), and the atom's root key is that blob's
   reference (its XXH3-128 address ‖ the SHA-256 of the body). `entries`, `root-keys`, `value-of`, `kids` and
   `old-references?` read a BODY; `snapshot` writes one whole (every collection encoded whole, for a writer with no
   record: eve.net.gateway) and answers its stored blob and reference. Bytes are eve.bin binaries (eve.net.bytes): an
   unframed entry's key and value bytes are views of the body, never copies."
  (:require [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.codec :as ec]
            [eve.net.route :as route]
            [eve.crypto :as prim]))

(def MAGIC 0x56534E50)
(def SLOT-SIZE "a collection entry: the kernel's 64-byte slot" 64)
(def VERSION "the kernel slot's VERSION byte @22" 3)

;; ── the edge: eve.codec speaks the host's byte arrays; eve.net speaks eve.bin binaries over them ──

(defn trunk-bytes "the canonical trunk bytes of a value, a binary viewing the codec's own fresh array (no copy)" [v]
  (b/of-host (ec/value->eve-bytes v)))

(defn trunk-value "the value of canonical trunk bytes (a binary: the array it views when it views a whole one)" [bs]
  (ec/eve-bytes->value (b/host-bytes bs)))

;; ── references by content: the kernel's slot ──

(def ^:private SLOT-HEAD
  ;; bytes 0..31 of every slot: page-CID 0, inner offset 0, VERSION 3, 0, FLAGS ACTIVE (u32 LE 1), 0
  (b/join [(b/zeros 22) (b/of-ints [VERSION 0]) (b/u32le 1) (b/zeros 4)]))

(defn slot
  "the 64-byte slot naming the root block under key (64 hex: its SHA-256, a set root's XOR 0xEE…) by content"
  [key-hex]
  (b/join [SLOT-HEAD (b/unhex key-hex)]))

(defn slot-key "the key a slot carries @32" [slot] (b/hex (b/slice slot 32 64)))

(defn slot?
  "is bs a reference by content: 64 bytes, page-CID and inner offset zero, VERSION 3, FLAGS ACTIVE alone, a key @32"
  [v]
  (and (= SLOT-SIZE (b/bcount v))
       (b/all-zero? (b/slice v 0 22))
       (= VERSION (b/ubyte v 22)) (zero? (b/ubyte v 23))
       (= 1 (b/read-u32le v 24)) (zero? (b/read-u32le v 28))
       (not (b/all-zero? (b/slice v 32 64)))))

;; ── serial forms ──

(defn serialize-scalar
  "the serial form of a key or a scalar value: its canonical trunk bytes (eve.codec/value->eve-bytes)"
  [v]
  (trunk-bytes v))

(defn frame
  "the VSNP blob of entries [[key-bytes value-bytes] …]"
  [entries]
  (b/join (concat [(b/u32le MAGIC) (b/u32le (count entries))]
                  (mapcat (fn [[k v]] [(b/u32le (count k)) k (b/u32le (count v)) v]) entries))))

(defn unframe
  "the [[key-bytes value-bytes] …] of a VSNP blob, each a view of the blob; throws on a bad magic or a short blob"
  [blob]
  (let [v blob n (b/bcount v)]
    (when (or (< n 8) (not= MAGIC (b/read-u32le v 0)))
      (throw (ex-info "snapshot: not a VSNP blob" {:len n})))
    (loop [i 8 k (b/read-u32le v 4) out []]
      (if (zero? k)
        out
        (let [kl (b/read-u32le v i) ke (+ i 4 kl) vl (b/read-u32le v ke) ve (+ ke 4 vl)]
          (when (> ve n) (throw (ex-info "snapshot: short blob" {:len n :need ve})))
          (recur ve (dec k) (conj out [(b/slice v (+ i 4) ke) (b/slice v (+ ke 4) ve)])))))))

(defn unserialize
  "the value a serial form names, or [::block key] for a collection (the kernel's slot naming its root block). A 256-byte
   reference — the whole-image reference of the Nov 14 fold, or the band root before it — is refused: that atom restarts
   at genesis"
  [v]
  (let [n (b/bcount v)]
    (cond
      (slot? v) [::block (slot-key v)]
      (= 256 n) (throw (ex-info "snapshot: a 256-byte collection reference, written before the per-block layout; restart this atom at genesis"
                                {:type :old-reference}))
      :else (trunk-value v))))

(defn old-references?
  "does a VSNP blob hold a 256-byte collection reference (written before the per-block layout: unreadable here)"
  [blob]
  (boolean (and (some? blob) (<= 8 (b/bcount blob)) (some (fn [[_ vb]] (= 256 (b/bcount vb))) (unframe blob)))))

(defn by-content? "is x a reference by content (unserialize's [::block key])" [x] (and (vector? x) (= ::block (first x))))

(defn- collection? [v] (or (map? v) (vector? v) (set? v) (seq? v)))

(defn- serialize
  "[the serial form of v, the blocks a collection value needs ({key image}), the attestations of the records among them
   ({key attestation})]: a collection encoded whole (eve.net.codec)"
  [v]
  (if (collection? v)
    (let [{:keys [root blocks attested]} (codec/encode v)] [(slot root) blocks attested])
    [(serialize-scalar v) {} {}]))

(declare root-keys)

(defn kids
  "the seals a VSNP body names — its collection entries' root seals, distinct, in entry order: the order of its blob's
   routes"
  [body]
  (vec (distinct (root-keys body))))

(defn snapshot
  "{:body :blob :key :blobs :blocks :routes} of a map: its VSNP body, the body's stored blob (its routes), the root key
   (the blob's reference: address ‖ seal), {address blob} of every block its collection values reach, routed, the
   same blocks as {seal body}, and their [seal address] pairs — a record among them (eve.net.codec/attest) stored as a
   RECORD blob, its band beside its image (:attested {seal attestation})"
  [m]
  (when-not (map? m)
    (throw (ex-info (str "snapshot: the atom's value must be a map, not " (pr-str m)) {:type :not-a-map :value m})))
  (let [parts (map (fn [[k v]] (let [[kb _] (serialize k) [vb blocks att] (serialize v)] {:kb kb :vb vb :blocks blocks :att att})) m)
        entries (map (fn [p] [(:kb p) (:vb p)]) (sort-by (fn [p] (b/hex (prim/xxh3-128 (:kb p)))) parts))
        body (frame entries)
        attested (apply merge {} (map :att parts))
        rs (route/route-all (apply merge {} (map :blocks parts)) codec/child-keys (fn [_] nil)
                            (into {} (map (fn [[k at]] [k (codec/attest-band at)])) attested))
        blob (route/blob body (mapv (fn [s] (:address (get rs s))) (kids body)))]
    {:body body :blob blob :key (route/ref-of blob)
     :blobs (into {} (map (fn [[_ {:keys [address blob]}]] [address blob])) rs)
     :blocks (apply merge {} (map :blocks parts))
     :attested attested
     :routes (mapv (fn [[sl {:keys [address]}]] [sl address]) rs)}))

(defn entries
  "the [key value] pairs of a VSNP blob, each scalar read and each collection [::block key]; none for an empty or short
   blob"
  [blob]
  (if (and (some? blob) (<= 8 (b/bcount blob)))
    (map (fn [[kb vb]] [(unserialize kb) (unserialize vb)]) (unframe blob))
    []))

(defn root-keys "the keys of the collections a VSNP blob's entries name: the roots a reader fetches" [blob]
  (keep (fn [[_ v]] (when (by-content? v) (second v))) (entries blob)))

(defn value-of
  "the map a VSNP blob names, each collection decoded from its blocks through get-block, a function of a key hex → its
   image (bytes the store addressed by that key: their SHA-256 is the key, checked by the fetch); attest-of (or nil) a
   function of a key hex → the attestation of the record under it (eve.net.codec/decode's)"
  ([blob get-block] (value-of blob get-block nil))
  ([blob get-block attest-of]
   (into {} (map (fn [[k v]] [k (if (by-content? v) (codec/value-of-band (b/unhex (second v)) get-block attest-of) v)]) (entries blob)))))

;; ── the skeleton (WIRE.md §4) ──

(def SKEL-MAGIC "\"SKEL\" as bytes" (b/of-ints [0x53 0x4B 0x45 0x4C]))
(def SKEL-VERSION "2: references (address ‖ seal, 48 bytes) since the 2026-12-07 break; 1 listed 32-byte SHAs" 2)
(def ^:private SKEL-REF 48)

(defn skeleton-blob
  "the SKEL blob naming the branch blocks by reference ([address-hex seal-hex] pairs): \"SKEL\" · version u32 LE (2) ·
   prior-count u32 LE (0) · branch-count u32 LE · each block's 16-byte address then its 32-byte seal"
  [refs]
  (b/join (concat [SKEL-MAGIC (b/u32le SKEL-VERSION) (b/u32le 0) (b/u32le (count refs))]
                  (mapcat (fn [[a s]] [(b/unhex a) (b/unhex s)]) refs))))

(defn skeleton-refs
  "the branch references ([address-hex seal-hex] pairs) of a SKEL blob; none for nil, an empty blob, one that is not a
   SKEL blob, or a version-1 one (32-byte SHAs, written before the break: it routes nothing)"
  [v]
  (if (and (some? v) (<= 16 (b/bcount v)) (= SKEL-MAGIC (b/slice v 0 4)) (= SKEL-VERSION (b/read-u32le v 4)))
    (let [np (b/read-u32le v 8) nb (b/read-u32le v 12) at (+ 16 (* SKEL-REF np))]
      (when (< (b/bcount v) (+ at (* SKEL-REF nb)))
        (throw (ex-info "snapshot: a short skeleton" {:len (b/bcount v) :need (+ at (* SKEL-REF nb))})))
      (mapv (fn [i] (let [o (+ at (* SKEL-REF i))]
                      [(b/hex (b/slice v o (+ o 16))) (b/hex (b/slice v (+ o 16) (+ o SKEL-REF)))]))
            (range nb)))
    []))

(defn skeleton-keys "the branch seals (64 hex each) of a SKEL blob (skeleton-refs')" [blob]
  (mapv second (skeleton-refs blob)))
