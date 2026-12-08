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

   The address only routes: XXH3 has no adversarial collision resistance, so a body is believed only when its SHA-256 is
   the seal that named it (seal-ok?). Bytes are vectors of 0..255 (eve.net.bytes); hex is lowercase."
  (:require [clojure.string :as str]
            [eve.net.bytes :as b]
            [eve.crypto :as prim]))

(def VERSION "the blob format's version byte (v1 blobs had no trailer)" 2)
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

(defn split
  "[body [address-hex …]] of a stored blob; throws ex-info {:type :old-format} for bytes that do not end in a v2
   trailer (a v1 blob, or none)"
  [bs]
  (let [v (vec bs) n (count v)]
    (when (or (< n 5) (not= VERSION (nth v (dec n))))
      (throw (ex-info "route: not a v2 blob (no route trailer): written before the 2026-12-07 break — restart this atom at genesis"
                      {:type :old-format :len n})))
    (let [k (b/read-u32le v (- n 5))
          body-end (- n 5 (* ADDR k))]
      (when (neg? body-end)
        (throw (ex-info (str "route: a trailer of " k " routes in a " n "-byte blob") {:type :bad-trailer :len n :count k})))
      [(subvec v 0 body-end)
       (mapv (fn [i] (b/hex (subvec v (+ body-end (* ADDR i)) (+ body-end (* ADDR (inc i)))))) (range k))])))

(defn body-of "the body of a stored blob" [bs] (first (split bs)))

(defn ref-ok?
  "does the stored blob answer to the reference r: its XXH3-128 is r's address AND its body's SHA-256 is r's seal"
  [r bs]
  (and (ref? r)
       (= (ref-address r) (address-hex bs))
       (let [body (try (body-of bs) (catch #?(:clj Exception :cljs :default) _ nil))]
         (and (some? body) (seal-ok? (ref-seal r) body)))))

(defn ref-of "the reference of a stored blob" [bs] (ref (address-hex bs) (seal-hex (body-of bs))))

;; ── routing a set of bodies ──────────────────────────────────────────────────────────────────────────────────────

(defn route-all
  "{seal-hex {:address hex :blob bytes}} of every body in bodies ({seal-hex body}), routed bottom-up: (kids body) the
   distinct seals a body names, in first-appearance order; (known seal) the address of a seal outside bodies (a block
   the writer kept from the value it replaces), nil when it has none — a thrown ex-info {:type :no-route}, never a
   guess. A seal the walk meets twice is routed once."
  [bodies kids known]
  (let [out (atom {})]
    (letfn [(addr! [s stack]
              (or (:address (get @out s))
                  (if-let [body (get bodies s)]
                    (do (when (contains? stack s)
                          (throw (ex-info "route: a body names itself (a cycle)" {:type :cycle :seal s})))
                        (let [st (conj stack s)
                              bl (blob body (mapv (fn [c] (addr! c st)) (kids body)))
                              a (address-hex bl)]
                          (swap! out assoc s {:address a :blob bl})
                          a))
                    (or (known s)
                        (throw (ex-info (str "route: no route for seal " s) {:type :no-route :seal s}))))))]
      (doseq [s (keys bodies)] (addr! s #{}))
      @out)))

(defn learned
  "the [seal address] pairs a believed body teaches: its distinct seals (kids) zipped with its trailer's addresses;
   throws ex-info {:type :bad-trailer} when they do not pair up"
  [kids addrs]
  (when-not (= (count kids) (count addrs))
    (throw (ex-info (str "route: the body names " (count kids) " seals and its trailer " (count addrs) " routes")
                    {:type :bad-trailer :seals (count kids) :routes (count addrs)})))
  (map vector kids addrs))
