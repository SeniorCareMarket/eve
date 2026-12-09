(ns eve.crypto
  "eve's crypto feature (adapters/README.md) in a browser: the digests, ciphers and Ed25519's verification are
   eve.net.portable-crypto's (WebCrypto is promise-only, and eve's callers are synchronous), XXH3-128 too (over the bytes read
   once into a vector), the big-integer and edwards25519 rows and Ed25519's public key and
   signature JavaScript's BigInt (eve.crypto-bigint, shared with the Node adapter: under Scittle a signature took 252 ms
   portable, 7.8 ms over BigInt, the same 64 bytes); random bytes are getRandomValues.

   Bytes are eve.bin binaries in and out (eve.crypto-io); the portable and BigInt rows compute over vectors of 0..255,
   so their arguments are read into one and their answers copied once into a fresh binary. A vector handed in is
   refused ({:type :not-binary})."
  (:require [eve.crypto-bigint :as bi]
            [eve.crypto-io :as io]
            [eve.net.portable-crypto :as p]))

(defn- iv [x where] (io/ints x where))
(defn- aad* [x where] (if (nil? x) [] (io/ints x where)))

(defn sha256 "the 32-byte digest" [bs] (io/of-ints (p/sha256 (iv bs "sha256"))))
(defn hmac-sha256 "RFC 2104 over SHA-256" [key msg] (io/of-ints (p/hmac-sha256 (iv key "hmac-sha256") (iv msg "hmac-sha256"))))
(defn aes256-ctr "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key v data]
  (io/of-ints (p/aes256-ctr (iv key "aes256-ctr") (iv v "aes256-ctr") (iv data "aes256-ctr"))))
(defn xxh3-128
  "the 16-byte XXH3-128 digest, big-endian hi then lo: eve.net.portable-crypto's over the bytes read once into a vector
   — MEASURED 2026-12-09 (Node 22, 1,000 x 4 KB): this path 1,399.5 ms, eve.hamt-util's XXH3 over the Uint8Array in
   place 3,792.8 ms"
  [bs]
  (io/of-ints (p/xxh3-128 (io/ints bs "xxh3-128"))))
(defn random-bytes "n bytes of the browser's entropy (getRandomValues, at most 65,536 bytes a call)" [n]
  (let [a (js/Uint8Array. n)]
    (loop [off 0]
      (when (< off n)
        (.getRandomValues js/crypto (.subarray a off (min n (+ off 65536))))
        (recur (+ off 65536))))
    (io/view a)))
(def ^:private ED-ROWS (bi/ed25519-rows p/sha512))
(defn ed25519-public-key "the 32-byte public key of a 32-byte secret seed (BigInt)" [seed]
  (io/of-ints ((:public-key ED-ROWS) (iv seed "ed25519-public-key"))))
(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed (BigInt)" [seed msg]
  (io/of-ints ((:sign ED-ROWS) (iv seed "ed25519-sign") (iv msg "ed25519-sign"))))
(defn ed25519-verify "is sig a valid signature of the message under the 32-byte public key" [pub msg sig]
  (boolean (p/ed25519-verify (iv pub "ed25519-verify") (iv msg "ed25519-verify") (iv sig "ed25519-verify"))))
(defn sha384 "the 48-byte SHA-384 digest (portable)" [bs] (io/of-ints (p/sha384 (iv bs "sha384"))))
(defn modpow "base^exp mod n over big-endian bytes (BigInt)" [base exp n]
  (io/of-ints (bi/modpow (iv base "modpow") (iv exp "modpow") (iv n "modpow"))))
(defn modmul "a·b mod n over big-endian bytes (BigInt)" [a b n] (io/of-ints (bi/modmul (iv a "modmul") (iv b "modmul") (iv n "modmul"))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil (BigInt)" [a n] (io/out (bi/modinv (iv a "modinv") (iv n "modinv"))))
(defn ed25519-scalarmult "the encoding of [s]P, or nil when P is no point (BigInt)" [s pt]
  (io/out (bi/ed25519-scalarmult (iv s "ed25519-scalarmult") (iv pt "ed25519-scalarmult"))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q, or nil when either is no point (BigInt)" [a pt b q]
  (io/out (bi/ed25519-mul-add (iv a "ed25519-mul-add") (iv pt "ed25519-mul-add") (iv b "ed25519-mul-add") (iv q "ed25519-mul-add"))))
(defn x25519 "X25519 (RFC 7748, BigInt)" [k u] (io/out (bi/x25519 (iv k "x25519") (iv u "x25519"))))
(defn sha512 "the 64-byte SHA-512 digest (portable)" [bs] (io/of-ints (p/sha512 (iv bs "sha512"))))
(defn aes256-gcm-seal "AES-256-GCM (portable); aad nil is no aad" [key v aad pt]
  (io/of-ints (p/aes256-gcm-seal (iv key "aes256-gcm-seal") (iv v "aes256-gcm-seal") (aad* aad "aes256-gcm-seal") (iv pt "aes256-gcm-seal"))))
(defn aes256-gcm-open "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil (portable); aad nil is no aad" [key v aad sealed]
  (io/out (p/aes256-gcm-open (iv key "aes256-gcm-open") (iv v "aes256-gcm-open") (aad* aad "aes256-gcm-open") (iv sealed "aes256-gcm-open"))))

(defn ed25519-map-to-point
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — eve.net.portable-crypto's map over BigInt's modpow"
  [u0 u1]
  (io/of-ints (p/ed25519-map-to-point (iv u0 "ed25519-map-to-point") (iv u1 "ed25519-map-to-point") bi/modpow)))
