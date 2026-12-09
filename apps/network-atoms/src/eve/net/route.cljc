(ns eve.net.route
    "A stored blob ADDRESSED by XXH3-128 and SEALED by SHA-256 (eve/doc/network-atoms/WIRE.md §5, §7, §9 — the v2 wire,
   operator decision 2026-12-07) in portable cljc. Every object in the store is

     blob = body ‖ routes ‖ count ‖ version

   — BODY the bytes v1 stored (a block's seal image, a value's canonical bytes, a VSNP snapshot, a GRFT graft:
   unchanged, so every seal is v1's key bytes); ROUTES one 16-byte address per DISTINCT seal the body names, in
   first-appearance order (a block: eve.net.codec/child-keys' order; a snapshot: its entries' root seals; a value or a
   graft: none); COUNT the routes, u32 LE; VERSION one byte, 2.

     seal    = SHA-256(body)                (a set root's XOR 0xEE…: the 32 bytes its parent's slot carries)
     address = XXH3-128(blob)               (eve.crypto/xxh3-128: 16 bytes, big-endian hi then lo — the store key)
     reference = address-hex ‖ seal-hex     (96 hex: a root key, the graft key)

   A STAMPED ROOT (kind byte 3) is a root block with its ExtCID v3 own header as a defined region of the blob:

     blob = header ‖ body ‖ routes ‖ count ‖ 3          (header: HEADER = 256 bytes, the root's own header)

   — the header outside the seal (seal = SHA-256(body), as at kind 2: a root is stamped after it is sealed), inside the
   address (XXH3-128 of the whole blob). split answers the body and routes of either kind; header-of the header of a
   stamped root (nil at kind 2). The header carries no trust of its own: a reader that relies on a field re-checks it
   (an aegis gate checks every field against the claim and its row).

   A RECORD (kind byte 4) is an attested record block (aegis FORMAT.md §2.6: a map or vector root whose digest is
   SHA-256(image ‖ band), the band its own header's bytes 64..191) with that band as a defined region of the blob:

     blob = image ‖ band ‖ routes ‖ count ‖ 4            (band: BAND = 128 bytes)

   — the band INSIDE the seal (seal = SHA-256(image ‖ band), the record's digest, the 32 bytes its parent's slot carries)
   and inside the address. parts answers {:body image :band band :routes} by the kind byte: the body handed on (to
   eve.net.codec/child-keys, to an adopt) is the image alone, never image ‖ band, so nothing reads a band as slots. sealed
   is the bytes a blob's seal covers (the body, ‖ the band of a record); every seal check reads it.

   The address only routes: XXH3 has no adversarial collision resistance, so a body is believed only when its SHA-256 is
   the seal that named it (seal-ok?). Bytes are vectors of 0..255 (eve.net.bytes); hex is lowercase."
    (:require [clojure.string :as str]
              [eve.net.bytes :as b]
              [eve.crypto :as prim]))

(def VERSION "the blob format's version byte (v1 blobs had no trailer)" 2)
(def STAMPED "the kind byte of a stamped root: its own header leads the blob" 3)
(def HEADER "a stamped root's own header, in bytes (ExtCID v3 EXTCID_OWN)" 256)
(def RECORD "the kind byte of a record: its attested band follows its image" 4)
(def BAND "a record's attested band, in bytes (ExtCID v3 EXTCID_ATTEST_SIZE: own header bytes 64..191)" 128)
(def PACKED "the kind byte of a packed block: its small value children inline in its trailer (WIRE.md §7)" 5)
(def INLINE-MAX "a value child of at most this many canonical bytes rides inline in a packed block, always" 256)
(def ADDR "an address's bytes" 16)
(def SEAL "a seal's bytes" 32)

(def ^:private EE (vec (repeat SEAL 0xEE)))
(def ^:private T-MAP 0xED)

(defn- xor-ee [bs] (mapv (fn [x y] (bit-xor x y)) bs EE))

;; ── the two hashes ───────────────────────────────────────────────────────────────────────────────────────────────

(defn seal "the 32-byte SHA-256 of a body" [body] (vec (prim/sha256 (vec body))))
(defn seal-hex "the seal of a body as 64 hex" [body] (b/hex (seal body)))
(defn address "the 16-byte XXH3-128 of a whole blob" [blob] (vec (prim/xxh3-128 (vec blob))))
(defn address-hex "the address of a blob as 32 hex" [blob] (b/hex (address blob)))

(defn seal-ok?
      "does body answer to seal-hex: its SHA-256, or — a map-root image (tag 0xED), a SET root — its SHA-256 XOR 0xEE…"
      [seal-hex body]
      (let [d (seal body)]
           (or (= seal-hex (b/hex d))
               (and (pos? (count body)) (= T-MAP (nth body 0)) (= seal-hex (b/hex (xor-ee d)))))))

;; ── key shapes ───────────────────────────────────────────────────────────────────────────────────────────────────

(defn- hex-of-len? [s n]
       (and (string? s) (= n (count s)) (every? (fn [c] (some? (b/hex-value c))) s) (= s (str/lower-case s))))

(defn address? "is s an address: 32 lowercase hex (a v2 store key)" [s] (hex-of-len? s 32))
(defn seal? "is s a seal: 64 lowercase hex" [s] (hex-of-len? s 64))
(defn ref? "is s a reference: 96 lowercase hex — an address then a seal" [s] (hex-of-len? s 96))

(defn ref "the reference of an address and a seal (hex each)" [addr-hex seal-hex]
      (when-not (address? addr-hex) (throw (ex-info (str "route: not an address: " (pr-str addr-hex)) {:type :bad-key :key addr-hex})))
      (when-not (seal? seal-hex) (throw (ex-info (str "route: not a seal: " (pr-str seal-hex)) {:type :bad-key :key seal-hex})))
      (str addr-hex seal-hex))

(defn ref-address "a reference's address (32 hex)" [r] (subs r 0 32))
(defn ref-seal "a reference's seal (64 hex)" [r] (subs r 32 96))

;; ── the trailer ──────────────────────────────────────────────────────────────────────────────────────────────────

(defn blob
      "the stored blob of a body whose distinct seals (first-appearance order) route to addrs (hex each)"
      [body addrs]
      (b/join (concat [(vec body)] (map b/unhex addrs) [(b/u32le (count addrs)) [VERSION]])))

(defn stamped-blob
      "the stored blob of a stamped root: its own header (HEADER bytes) ‖ body ‖ routes (addrs, hex each) ‖ count ‖ 3"
      [header body addrs]
      (when-not (= HEADER (count header))
                (throw (ex-info (str "route: a stamped root's header is " HEADER " bytes, not " (count header)) {:type :bad-header :len (count header)})))
      (b/join (concat [(vec header) (vec body)] (map b/unhex addrs) [(b/u32le (count addrs)) [STAMPED]])))

(defn record-blob
      "the stored blob of a record: its image ‖ its attested band (BAND bytes) ‖ routes (addrs, hex each) ‖ count ‖ 4"
      [image band addrs]
      (when-not (= BAND (count band))
                (throw (ex-info (str "route: a record's band is " BAND " bytes, not " (count band)) {:type :bad-band :len (count band)})))
      (b/join (concat [(vec image) (vec band)] (map b/unhex addrs) [(b/u32le (count addrs)) [RECORD]])))

(defn packed-blob
      "the stored blob of a block body whose distinct seals (first-appearance order) are entries, each {:address hex} (a
   route) or {:address hex :inline bytes} (a value child's route and its canonical bytes): body ‖ entries ‖ entries-len
   u32 ‖ count u32 ‖ 5, an entry `00 ‖ address` or `01 ‖ address ‖ len u32 ‖ bytes`. With no inline entry it is the
   kind-2 blob (blob)"
      [body entries]
      (if (not-any? :inline entries)
          (blob body (mapv :address entries))
          (let [es (b/join (map (fn [e] (if-let [bs (:inline e)]
                                                (b/join [[1] (b/unhex (:address e)) (b/u32le (count bs)) (vec bs)])
                                                (b/join [[0] (b/unhex (:address e))])))
                                entries))]
               (b/join [(vec body) es (b/u32le (count es)) (b/u32le (count entries)) [PACKED]]))))

(defn- packed-parts
       "{:kind 5 :body :routes :inline} of a packed blob: :routes one address hex per entry, :inline {entry-index bytes}"
       [v n]
       (when (< n 9) (throw (ex-info "route: a packed trailer in a short blob" {:type :bad-trailer :len n})))
       (let [k (b/read-u32le v (- n 5))
             elen (b/read-u32le v (- n 9))
             es (- n 9 elen)
             bad (fn [] (throw (ex-info (str "route: a packed trailer of " k " entries in " elen " bytes") {:type :bad-trailer :len n :count k})))]
            (when (neg? es) (bad))
            (loop [i 0 p es routes [] inline {}]
                  (if (= i k)
                      (do (when-not (= p (- n 9)) (bad))
                          {:kind PACKED :header nil :band nil :body (subvec v 0 es) :routes routes :inline inline})
                      (let [tag (if (< p (- n 9)) (nth v p) (bad))]
                           (cond
                            (= tag 0) (let [e (+ p 1 ADDR)]
                                           (when (> e (- n 9)) (bad))
                                           (recur (inc i) e (conj routes (b/hex (subvec v (inc p) e))) inline))
                            (= tag 1) (let [a (+ p 1 ADDR)
                                            len (if (<= (+ a 4) (- n 9)) (b/read-u32le v a) (bad))
                                            e (+ a 4 len)]
                                           (when (or (> e (- n 9)) (> len INLINE-MAX)) (bad))
                                           (recur (inc i) e (conj routes (b/hex (subvec v (inc p) a))) (assoc inline i (subvec v (+ a 4) e))))
                            :else (bad)))))))

(defn parts
      "{:kind :header :body :band :routes :inline} of a stored blob, by its kind byte — :header a stamped root's (kind 3),
   :band a record's (kind 4), each nil at the other kinds; :body the image alone at kind 4; at kind 5 (a packed block)
   :inline {entry-index bytes} beside the routes. Throws ex-info {:type :old-format} for
   bytes that do not end in a v2 trailer (a v1 blob, or none)"
      [bs]
      (let [v (vec bs) n (count v) kind (when (pos? n) (nth v (dec n)))]
           (when (or (< n 5) (not (contains? #{VERSION STAMPED RECORD PACKED} kind)))
                 (throw (ex-info "route: not a v2 blob (no route trailer): written before the 2026-12-07 break — restart this atom at genesis"
                                 {:type :old-format :len n})))
           (if (= kind PACKED)
               (packed-parts v n)
               (let [k (b/read-u32le v (- n 5))
                     start (if (= kind STAMPED) HEADER 0)
                     routes-at (- n 5 (* ADDR k))
                     body-end (if (= kind RECORD) (- routes-at BAND) routes-at)]
                    (when (< body-end start)
                          (throw (ex-info (str "route: a trailer of " k " routes in a " n "-byte blob") {:type :bad-trailer :len n :count k})))
                    {:kind kind
                     :header (when (= kind STAMPED) (subvec v 0 HEADER))
                     :body (subvec v start body-end)
                     :band (when (= kind RECORD) (subvec v body-end routes-at))
                     :routes (mapv (fn [i] (b/hex (subvec v (+ routes-at (* ADDR i)) (+ routes-at (* ADDR (inc i)))))) (range k))}))))

(defn sealed
      "the bytes a blob's seal is the SHA-256 of, from its parts: the body, ‖ the band at kind 4 (a record's digest)"
      [p]
      (if-let [band (:band p)] (b/join [(:body p) band]) (:body p)))

(defn split
      "[body [address-hex …]] of a stored blob of any kind (a record's body its image); throws ex-info {:type :old-format} for bytes that do not end
   in a v2 trailer (a v1 blob, or none)"
      [bs]
      (let [p (parts bs)] [(:body p) (:routes p)]))

(defn header-of "the own header of a stamped root's blob (HEADER bytes), nil for a kind-2 blob" [bs] (:header (parts bs)))

(defn body-of "the body of a stored blob" [bs] (first (split bs)))

(defn band-of "the attested band of a record's blob (BAND bytes), nil at every other kind" [bs] (:band (parts bs)))

(defn ref-ok?
      "does the stored blob answer to the reference r: its XXH3-128 is r's address AND the SHA-256 of what its seal covers
   (sealed: a record's image ‖ band) is r's seal"
      [r bs]
      (and (ref? r)
           (= (ref-address r) (address-hex bs))
           (let [p (try (parts bs) (catch #?(:clj Exception :cljs :default) _ nil))]
                (and (some? p) (seal-ok? (ref-seal r) (sealed p))))))

(defn ref-of "the reference of a stored blob" [bs] (ref (address-hex bs) (seal-hex (sealed (parts bs)))))

;; ── routing a set of bodies ──────────────────────────────────────────────────────────────────────────────────────

(defn route-all
      "{seal-hex {:address hex :blob bytes}} of every body in bodies ({seal-hex body}), routed bottom-up: (kids body) the
   distinct seals a body names, in first-appearance order; (known seal) the address of a seal outside bodies (a block
   the writer kept from the value it replaces), nil when it has none — a thrown ex-info {:type :no-route}, never a
   guess; bands ({seal-hex band}) the records among them, each stored as a RECORD blob (its body the image). A seal the
   walk meets twice is routed once.
   opts {:inline? (fn [seal body]) :inline-of (fn [seal])}: a plain block's child for which inline? holds (a value
   child of at most INLINE-MAX bytes) rides INLINE in its parent's packed blob (packed-blob, kind 5) beside its route —
   it is still stored on its own, so every seal keeps a route; the inline copy saves the reader its GET. A kept child
   (not in bodies) rides inline when inline-of answers its bytes. A record names only tree nodes, never a value child,
   so it is never packed."
      ([bodies kids known] (route-all bodies kids known {} {}))
      ([bodies kids known bands] (route-all bodies kids known bands {}))
      ([bodies kids known bands opts]
       (let [out (atom {})
             inline? (or (:inline? opts) (constantly false))
             inline-of (or (:inline-of opts) (constantly nil))
             small (fn [s] (if-let [body (get bodies s)] (when (inline? s body) body) (inline-of s)))]
            (letfn [(addr! [s stack]
                           (or (:address (get @out s))
                               (if-let [body (get bodies s)]
                                       (do (when (contains? stack s)
                                                 (throw (ex-info "route: a body names itself (a cycle)" {:type :cycle :seal s})))
                                           (let [st (conj stack s)
                                                 band (get bands s)
                                                 es (mapv (fn [c] (let [a (addr! c st)]
                                                                       (if-let [ib (when-not band (small c))] {:address a :inline ib} {:address a})))
                                                          (kids body))
                                                 bl (if band (record-blob body band (mapv :address es)) (packed-blob body es))
                                                 a (address-hex bl)]
                                                (swap! out assoc s {:address a :blob bl})
                                                a))
                                       (or (known s)
                                           (throw (ex-info (str "route: no route for seal " s) {:type :no-route :seal s}))))))]
                   (doseq [s (keys bodies)] (addr! s #{}))
                   @out))))

(defn learned
      "the [seal address] pairs a believed body teaches: its distinct seals (kids) zipped with its trailer's addresses;
   throws ex-info {:type :bad-trailer} when they do not pair up"
      [kids addrs]
      (when-not (= (count kids) (count addrs))
                (throw (ex-info (str "route: the body names " (count kids) " seals and its trailer " (count addrs) " routes")
                                {:type :bad-trailer :seals (count kids) :routes (count addrs)})))
      (map vector kids addrs))

(defn learned-inline
      "{seal bytes} of a believed packed body's inline entries (inline: {entry-index bytes}), each checked against the
   seal its body names at that index (SHA-256 of its bytes: THE CHECK, as a fetched child's); throws ex-info
   {:type :seal-mismatch} for an inline child that is not the one its parent names"
      [kids inline]
      (let [kids (vec kids)]
           (into {} (map (fn [[i bs]]
                             (let [s (nth kids i nil)]
                                  (when-not (and s (seal-ok? s bs))
                                            (throw (ex-info (str "route: inline child " i " is not the seal its parent names") {:type :seal-mismatch :seal s})))
                                  [s bs])))
                 inline)))
