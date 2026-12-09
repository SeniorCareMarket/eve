(ns eve.crypto
  "eve's crypto feature (adapters/README.md) on ValueScript: every primitive the kernel has a row for runs on that row,
   over the bytes in place — SHA-256, SHA-512, XXH3-128, AES-256-CTR, AES-256-GCM seal / open, Ed25519 public key /
   sign / verify and the edwards25519 group rows (scalarmult, mul-add, RFC 9380 map-to-point): vs.core/rt-crypto-*
   (VS's src/vs/kernel/wasm/program_runtime.vs, CRYPTO boundary rows; #21 of 2026-12-08 made SHA-512 and Ed25519 rows,
   so no :require-wasm module). HMAC-SHA256 is RFC 2104 over the SHA-256 row. SHA-384, X25519 and the big-integer trio
   have no row: SHA-384 is eve's portable code, X25519 and modpow / modmul / modinv VS's BigInt tower through
   eve.net.bigops / eve.net.edwards. A compiled VS program has no entropy source (VS's docs/abi.md), so random-bytes
   refuses.

   Bytes are eve.bin binaries in and out (eve.crypto-io's contract). A binary's run lies in a VS binary (B1: eve's
   flat-io chunk on VS is one), so a row is handed that B1 itself when the eve binary views all of it (no copy), else
   the kernel's cut of the viewed bytes (rt-bin-sub, one copy of those bytes only); the row's B1 answer becomes the eve
   binary's chunk (eve.bin's view, no copy). A B1 binary handed in directly is taken as it is (VS's host bytes). A
   vector of 0..255 is refused ({:type :not-binary}). The rows trap (unreachable) on a wrong-sized key, iv or seed, so
   this adapter checks the shapes first and refuses them by name, as the JVM's and Node's platforms do; the group rows
   answer nil for an encoding that is not 32 bytes, as eve.net.edwards does; verify first refuses what
   eve.net.ed25519/well-formed? refuses (eve refuses the small-order keys on every host)."
  (:require [eve.crypto-io :as io]
            [eve.deftype-proto.serialize :as ser]
            [eve.net.bigops :as bo]
            [eve.net.ed25519 :as ed]
            [eve.net.edwards :as edw]
            [eve.net.portable-crypto :as p]
            [vs.base.bin :as vb]))

(defn- b1
  "argument x as the VS binary the kernel's rows read: a B1 binary as itself; an eve binary's chunk when it views all
   of it, else the kernel's cut of the viewed bytes; a domain block's view or an eve.encoding byte-array copied once;
   anything else the :not-binary refusal"
  [x where]
  (cond (binary? x) x
        (ser/bin? x) (let [c (.-c x) off (.-off x) n (.-n x)]
                       (if (binary? c)
                         (if (and (zero? off) (= n (count c))) c (vs.core/rt-bin-sub c off (+ off n)))
                         ;; a domain block's view: eve.bin's run copies it once; its length from the field (`count`
                         ;; is not supported on eve.bin's Bin on VS, MEASURED 2026-12-09)
                         (let [r (ser/bin-run x)] (vb/of-ints (io/run-ints (nth r 0) (nth r 1) n)))))
        (io/host-bytes? x) (vb/of-ints (io/ints x where))
        :else (io/refuse x where)))

(defn- out "a row's B1 answer as an eve binary over it (no copy); nil as nil" [b]
  (when (some? b) (ser/bin-view b 0 (count b))))

(defn- sized! "b, when it is n bytes; else a thrown ex-info naming the argument" [b n what]
  (when-not (= n (count b))
    (throw (ex-info (str "eve.crypto: " what " is " n " bytes, not " (count b)) {:what what :count (count b)})))
  b)

(defn- vints "x's bytes as a vector of 0..255 (the portable and BigInt code's input)" [x where] (vb/ints (b1 x where)))

(defn sha256 "the 32-byte digest (the kernel's row)" [bs] (out (vs.core/rt-crypto-sha256 (b1 bs "sha256"))))
(defn sha512 "the 64-byte SHA-512 digest (the kernel's row)" [bs] (out (vs.core/rt-crypto-sha512 (b1 bs "sha512"))))
(defn xxh3-128
  "the 16-byte XXH3-128 digest, big-endian hi then lo: the kernel's row (vs.core/rt-crypto-xxh3-128) — the network atom's
   block address (doc/network-atoms/WIRE.md §5). MEASURED before (2026-12-08, the wasmtime leg): the portable
   eve.net.xxh3 6.4-7.0 ms a call on 300 bytes"
  [bs]
  (out (vs.core/rt-crypto-xxh3-128 (b1 bs "xxh3-128"))))

(defn hmac-sha256
  "RFC 2104 over the kernel's SHA-256 row: a key past the 64-byte block hashed first, then
   H((K ⊕ opad) ‖ H((K ⊕ ipad) ‖ msg)) — the pads are 64-byte binaries, each join one kernel copy"
  [key msg]
  (let [k (b1 key "hmac-sha256")
        m (b1 msg "hmac-sha256")
        k (vb/ints (if (> (count k) 64) (vs.core/rt-crypto-sha256 k) k))
        k (into k (repeat (- 64 (count k)) 0))
        ipad (vb/of-ints (mapv (fn [b] (bit-xor b 0x36)) k))
        opad (vb/of-ints (mapv (fn [b] (bit-xor b 0x5c)) k))]
    (out (vs.core/rt-crypto-sha256 (vb/join [opad (vs.core/rt-crypto-sha256 (vb/join [ipad m]))])))))

(defn aes256-ctr
  "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key: the kernel's row (VS's layering U1b,
   2026-11-26 — the portable cipher ran a block at a time over persistent vectors)"
  [key iv data]
  (out (vs.core/rt-crypto-aes-ctr (sized! (b1 key "aes256-ctr") 32 "an AES-256 key") (sized! (b1 iv "aes256-ctr") 16 "a CTR iv")
                                  (b1 data "aes256-ctr"))))

(defn aes256-gcm-seal "AES-256-GCM (SP 800-38D, 96-bit iv): ciphertext ‖ 16-byte tag — the kernel's row; aad nil is no aad"
  [key iv aad pt]
  (out (vs.core/rt-crypto-aead-seal (sized! (b1 key "aes256-gcm-seal") 32 "an AES-256 key") (sized! (b1 iv "aes256-gcm-seal") 12 "a GCM iv")
                                    (if (nil? aad) (binary) (b1 aad "aes256-gcm-seal")) (b1 pt "aes256-gcm-seal"))))
(defn aes256-gcm-open
  "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil when the tag does not verify — the kernel's row; aad nil is no aad"
  [key iv aad sealed]
  (out (vs.core/rt-crypto-aead-open (sized! (b1 key "aes256-gcm-open") 32 "an AES-256 key") (sized! (b1 iv "aes256-gcm-open") 12 "a GCM iv")
                                    (if (nil? aad) (binary) (b1 aad "aes256-gcm-open")) (b1 sealed "aes256-gcm-open"))))

(defn random-bytes "refused: a compiled ValueScript program has no entropy source" [n]
  (throw (ex-info "eve.crypto/random-bytes: a compiled ValueScript program has no entropy source (VS's docs/abi.md)"
                  {:n n})))

(defn ed25519-public-key "the 32-byte public key of a 32-byte secret seed (RFC 8032 §5.1.5, the kernel's row)" [seed]
  (out (vs.core/rt-crypto-ed25519-public-key (sized! (b1 seed "ed25519-public-key") 32 "an Ed25519 seed"))))
(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed (RFC 8032 §5.1.6, the kernel's row)"
  [seed msg]
  (out (vs.core/rt-crypto-ed25519-sign (sized! (b1 seed "ed25519-sign") 32 "an Ed25519 seed") (b1 msg "ed25519-sign"))))
(defn ed25519-verify
  "is sig a valid signature of the message under the 32-byte public key (RFC 8032 §5.1.7, cofactorless — the kernel's
   row, after eve.net.ed25519/well-formed?'s refusals on the bytes)"
  [pub msg sig]
  (let [k (b1 pub "ed25519-verify") m (b1 msg "ed25519-verify") g (b1 sig "ed25519-verify")]
    (boolean (and (ed/well-formed? (vb/ints k) (vb/ints g))
                  (vs.core/rt-crypto-ed25519-verify k m g)))))
(defn ed25519-scalarmult "the encoding of [s]P: s 32 little-endian bytes, P a 32-byte encoding; nil when P is no point (the kernel's row)"
  [s p]
  (let [s (b1 s "ed25519-scalarmult") p (b1 p "ed25519-scalarmult")]
    (when (and (= 32 (count s)) (= 32 (count p)))
      (out (vs.core/rt-crypto-ed25519-scalarmult s p)))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q; nil when either is no point (the kernel's row)" [a p b q]
  (let [a (b1 a "ed25519-mul-add") p (b1 p "ed25519-mul-add") b (b1 b "ed25519-mul-add") q (b1 q "ed25519-mul-add")]
    (when (every? (fn [x] (= 32 (count x))) [a p b q])
      (out (vs.core/rt-crypto-ed25519-mul-add a p b q)))))
(defn ed25519-map-to-point
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — the kernel's row"
  [u0 u1]
  (out (vs.core/rt-crypto-ed25519-map-to-point (sized! (b1 u0 "ed25519-map-to-point") 32 "u0")
                                               (sized! (b1 u1 "ed25519-map-to-point") 32 "u1"))))

;; ── no row: SHA-384 portable; the big-integer rows and X25519 over VS's own BigInt tower (+' -' *' quot mod, as
;; adapters/encoding/vs does) through eve.net.bigops / eve.net.edwards, over vectors (one copy in, one out)
(def ^:private OPS
  (bo/complete
   {:int (fn [n] (bigint n))
    :from-be (fn [bs] (reduce (fn [acc b] (+' (*' acc 256) b)) (bigint 0) bs))
    :to-be (fn [x len] (bo/to-be-by {:int (fn [n] (bigint n)) :mod mod :quot quot} (fn [d] (long d)) x len))
    :add (fn [a b] (+' a b)) :sub (fn [a b] (-' a b)) :mul (fn [a b] (*' a b)) :quot quot :mod mod
    :even? (fn [a] (zero? (mod a 2))) :zero? zero? :eq =}))
(def ^:private ED (edw/make OPS))
(defn sha384 "the 48-byte SHA-384 digest (portable: the kernel has no SHA-384 row)" [bs] (out (vb/of-ints (p/sha384 (vints bs "sha384")))))
(defn modpow "base^exp mod n over big-endian bytes; the result is as long as n" [base exp n]
  (out (vb/of-ints (bo/modpow-bytes OPS (vints base "modpow") (vints exp "modpow") (vints n "modpow")))))
(defn modmul "a·b mod n over big-endian bytes; the result is as long as n" [a b n]
  (out (vb/of-ints (bo/modmul-bytes OPS (vints a "modmul") (vints b "modmul") (vints n "modmul")))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil when gcd(a, n) ≠ 1" [a n]
  (let [r (bo/modinv-bytes OPS (vints a "modinv") (vints n "modinv"))] (when (some? r) (out (vb/of-ints r)))))
(defn x25519 "X25519 (RFC 7748): the 32-byte u-coordinate of [k]u, k and u 32 little-endian bytes" [k u]
  (let [r ((:x25519 ED) (vints k "x25519") (vints u "x25519"))] (when (some? r) (out (vb/of-ints r)))))
