(ns eve.crypto
  "eve's crypto feature (adapters/README.md), portable: every primitive from eve.net.portable-crypto (SHA-256,
   HMAC-SHA256, AES-256-CTR, XXH3-128, Ed25519, …), and random bytes from the host's process feature — the adapter of
   a host with no native digest or cipher, and THE REFERENCE every native adapter is held to byte for byte
   (apps/network-atoms/test/eve/net/crypto_test.cljc, test/eve/net/crypto_fast_path_test.cljc).

   Bytes are eve.bin binaries in and out (eve.crypto-io): an argument's bytes are read once into the vector the
   portable code computes over, the answer copied once into a fresh binary. A vector of 0..255 handed in is refused
   ({:type :not-binary}). nil answers stay nil (a GCM tag that does not verify, an encoding that is no point, no
   inverse); ed25519-verify answers a boolean."
  (:require [eve.crypto-io :as io]
            [eve.net.portable-crypto :as p]
            [eve.process :as process]))

(defn sha256 "the 32-byte digest" [bs] (io/of-ints (p/sha256 (io/ints bs "sha256"))))
(defn hmac-sha256 "RFC 2104 over SHA-256" [key msg]
  (io/of-ints (p/hmac-sha256 (io/ints key "hmac-sha256") (io/ints msg "hmac-sha256"))))
(defn aes256-ctr "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key iv data]
  (io/of-ints (p/aes256-ctr (io/ints key "aes256-ctr") (io/ints iv "aes256-ctr") (io/ints data "aes256-ctr"))))
(defn xxh3-128 "the 16-byte XXH3-128 digest, big-endian hi then lo" [bs] (io/of-ints (p/xxh3-128 (io/ints bs "xxh3-128"))))
(defn random-bytes "n bytes of the operating system's entropy" [n] (io/out (process/random-bytes n)))
(defn ed25519-public-key "the 32-byte public key of a 32-byte secret seed" [seed]
  (io/of-ints (p/ed25519-public-key (io/ints seed "ed25519-public-key"))))
(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed" [seed msg]
  (io/of-ints (p/ed25519-sign (io/ints seed "ed25519-sign") (io/ints msg "ed25519-sign"))))
(defn ed25519-verify "is sig a valid signature of the message under the 32-byte public key" [pub msg sig]
  (boolean (p/ed25519-verify (io/ints pub "ed25519-verify") (io/ints msg "ed25519-verify") (io/ints sig "ed25519-verify"))))

;; ── the aegis clear-evaluation rows: SHA-384 and the big-integer trio, portable here
;; (this adapter is the portable reference; a host with native integers takes its own row: REPORT.md §8)
(defn sha384 "the 48-byte SHA-384 digest" [bs] (io/of-ints (p/sha384 (io/ints bs "sha384"))))
(defn modpow "base^exp mod n over big-endian bytes" [base exp n]
  (io/of-ints (p/modpow (io/ints base "modpow") (io/ints exp "modpow") (io/ints n "modpow"))))
(defn modmul "a·b mod n over big-endian bytes" [a b n]
  (io/of-ints (p/modmul (io/ints a "modmul") (io/ints b "modmul") (io/ints n "modmul"))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil" [a n]
  (io/out (p/modinv (io/ints a "modinv") (io/ints n "modinv"))))
(defn ed25519-scalarmult "the encoding of [s]P, or nil when P is no point (portable)" [s p]
  (io/out (p/ed25519-scalarmult (io/ints s "ed25519-scalarmult") (io/ints p "ed25519-scalarmult"))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q, or nil when either is no point (portable)" [a p b q]
  (io/out (p/ed25519-mul-add (io/ints a "ed25519-mul-add") (io/ints p "ed25519-mul-add")
                             (io/ints b "ed25519-mul-add") (io/ints q "ed25519-mul-add"))))
(defn x25519 "X25519 (RFC 7748, portable)" [k u] (io/out (p/x25519 (io/ints k "x25519") (io/ints u "x25519"))))
(defn sha512 "the 64-byte SHA-512 digest (portable)" [bs] (io/of-ints (p/sha512 (io/ints bs "sha512"))))
(defn aes256-gcm-seal "AES-256-GCM (portable): ciphertext ‖ tag; aad nil is no aad" [key iv aad pt]
  (io/of-ints (p/aes256-gcm-seal (io/ints key "aes256-gcm-seal") (io/ints iv "aes256-gcm-seal")
                                 (if (nil? aad) [] (io/ints aad "aes256-gcm-seal")) (io/ints pt "aes256-gcm-seal"))))
(defn aes256-gcm-open "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil (portable); aad nil is no aad" [key iv aad sealed]
  (io/out (p/aes256-gcm-open (io/ints key "aes256-gcm-open") (io/ints iv "aes256-gcm-open")
                             (if (nil? aad) [] (io/ints aad "aes256-gcm-open")) (io/ints sealed "aes256-gcm-open"))))

(defn ed25519-map-to-point
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — eve.net.portable-crypto's map"
  [u0 u1]
  (io/of-ints (p/ed25519-map-to-point (io/ints u0 "ed25519-map-to-point") (io/ints u1 "ed25519-map-to-point"))))
