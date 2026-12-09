(ns eve.crypto
  "eve's crypto feature (adapters/README.md) on jolt (Clojure on Chez Scheme): the digests, cipher and Ed25519 are
   eve.net.portable-crypto's (Chez ships none), the big-integer and edwards25519 rows Chez's own bignums through the
   promoting operators (+' -' *' quot mod) and eve.net.bigops / eve.net.edwards (the exponentiation and the inverse
   are bigops' own); random bytes are the process feature's. Bytes are eve.bin binaries in and out (THE BINARY FACE at the end, over eve.crypto-io); the rows compute over vectors of 0..255. Proven on jolt
   v0.8.23. Held to the portable rows by eve/test/eve/net/crypto_fast_path_test.cljc."
  (:require [eve.crypto-io :as io]
            [eve.net.bigops :as bo]
            [eve.net.edwards :as edw]
            [eve.net.portable-crypto :as p]
            [eve.process :as process]
            [jolt.scheme :as scheme]))

;; SHA-256 through the system's libcrypto when it loads (OpenSSL's one-shot SHA256(d, n, md), a Chez foreign
;; procedure over the byte array's own bytevector), else eve.net.portable-crypto's — the same 32 bytes either way
;; (crypto_fast_path_test holds the rows). eve.flat.chunk digests every chunk that leaves an atom (sha-vec, handle-digest):
;; on jolt the portable SHA-256 was 37% of eve.db.ds's runtime (people-1k, jolt.profile, 2026-11-22 ET).
(def ^:private native-sha256
  (scheme/eval-string
   "(let ((ok (or (guard (c (#t #f)) (load-shared-object \"libcrypto.so.3\") #t)
                  (guard (c (#t #f)) (load-shared-object \"libcrypto.so\") #t)
                  (guard (c (#t #f)) (load-shared-object \"libcrypto.dylib\") #t))))
      (and ok
           (guard (c (#t #f))
             (let ((raw (foreign-procedure \"SHA256\" (u8* size_t u8*) uptr)))
               (lambda (a)
                 (let ((bv (jolt-array-vec a)))
                   (and (bytevector? bv)
                        (let ((out (make-bytevector 32)))
                          (raw bv (bytevector-length bv) out)
                          (make-jolt-array out 'byte)))))))))"))

(defn- sha256-native
  "bs's digest as a vector of 0..255 through libcrypto, or nil (no libcrypto, or bytes this path does not take)."
  [bs]
  (when native-sha256
    (let [arr (cond (bytes? bs) bs
                    (or (vector? bs) (seq? bs) (nil? bs)) (byte-array (map unchecked-byte bs))
                    :else nil)]
      (when arr
        (when-let [ds (native-sha256 arr)]
          (let [^bytes ds ds]
            (loop [i 0 v (transient [])]
              (if (< i 32) (recur (inc i) (conj! v (bit-and (aget ds i) 0xFF))) (persistent! v)))))))))

(defn- sha256*
  "the 32-byte digest. A byte array is taken as its bytes (eve.flat.chunk/sha-vec hands jolt one, reading the :clj
   arm): the portable rows take 0..255, so its signed bytes are masked first — before, a byte >= 0x80 reached the
   portable SHA-256 negative and the digest was not SHA-256's (nor the JVM's MessageDigest's) for that input."
  [bs]
  (or (sha256-native bs)
      (p/sha256 (if (bytes? bs) (mapv (fn [b] (bit-and b 0xFF)) bs) bs))))
(defn- hmac-sha256* "RFC 2104 over SHA-256" [key msg] (p/hmac-sha256 key msg))
(defn- aes256-ctr* "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key iv data] (p/aes256-ctr key iv data))
(defn- xxh3-128* "the 16-byte XXH3-128 digest, big-endian hi then lo" [bs] (p/xxh3-128 bs))
(defn- random-bytes* "n bytes of the operating system's entropy" [n] (process/random-bytes n))
(defn- ed25519-public-key* "the 32-byte public key of a 32-byte secret seed" [seed] (p/ed25519-public-key seed))
(defn- ed25519-sign* "the 64-byte signature of the message under a 32-byte secret seed" [seed msg] (p/ed25519-sign seed msg))
(defn- ed25519-verify* "is sig a valid signature of the message under the 32-byte public key" [pub msg sig] (p/ed25519-verify pub msg sig))
(defn- sha384* "the 48-byte SHA-384 digest (portable)" [bs] (p/sha384 bs))

(def ^:private OPS
  (bo/complete
   {:int (fn [n] n)
    :from-be (fn [bs] (reduce (fn [acc b] (+' (*' acc 256) b)) 0 bs))
    :to-be (fn [x len] (bo/to-be-by {:int identity :mod mod :quot quot} long x len))
    :add (fn [a b] (+' a b)) :sub (fn [a b] (-' a b)) :mul (fn [a b] (*' a b)) :quot quot :mod mod
    :even? even? :zero? zero? :eq =}))
(def ^:private ED (edw/make OPS))
(defn- modpow* "base^exp mod n over big-endian bytes; the result is as long as n" [base exp n] (bo/modpow-bytes OPS base exp n))
(defn- modmul* "a·b mod n over big-endian bytes; the result is as long as n" [a b n] (bo/modmul-bytes OPS a b n))
(defn- modinv* "a^-1 mod n over big-endian bytes, or nil when gcd(a, n) ≠ 1" [a n] (bo/modinv-bytes OPS a n))
(defn- ed25519-scalarmult* "the encoding of [s]P: s 32 little-endian bytes, P a 32-byte encoding" [s p] ((:scalarmult ED) s p))
(defn- ed25519-mul-add* "the encoding of [a]P + [b]Q" [a p b q] ((:mul-add ED) a p b q))
(defn- x25519* "X25519 (RFC 7748): the 32-byte u-coordinate of [k]u, k and u 32 little-endian bytes" [k u] ((:x25519 ED) k u))
(defn- sha512* "the 64-byte SHA-512 digest (portable)" [bs] (p/sha512 bs))
(defn- aes256-gcm-seal* "AES-256-GCM (portable)" [key iv aad pt] (p/aes256-gcm-seal key iv aad pt))
(defn- aes256-gcm-open* "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil (portable)" [key iv aad sealed] (p/aes256-gcm-open key iv aad sealed))

(defn- ed25519-map-to-point*
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — eve.net.portable-crypto's map over this adapter's modpow"
  [u0 u1]
  (p/ed25519-map-to-point u0 u1 modpow*))

;; ── THE BINARY FACE (the U2 unit, 2026-12-09): eve.crypto takes and answers eve.bin binaries on every host
;; (eve.crypto-io, doc/flat/BIN.md). The rows above compute over vectors of 0..255, as this host's platform calls take
;; them; each primitive here reads its arguments' bytes once into one (io/ints — a vector of 0..255 handed in is
;; refused, {:type :not-binary}) and copies the row's answer once into a fresh binary (io/out — nil stays nil).
(defn sha256 "the 32-byte digest" [bs] (io/out (sha256* (io/ints bs "sha256"))))
(defn sha384 "the 48-byte SHA-384 digest" [bs] (io/out (sha384* (io/ints bs "sha384"))))
(defn sha512 "the 64-byte SHA-512 digest" [bs] (io/out (sha512* (io/ints bs "sha512"))))
(defn hmac-sha256 "RFC 2104 over SHA-256" [key msg]
  (io/out (hmac-sha256* (io/ints key "hmac-sha256") (io/ints msg "hmac-sha256"))))
(defn aes256-ctr "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key iv data]
  (io/out (aes256-ctr* (io/ints key "aes256-ctr") (io/ints iv "aes256-ctr") (io/ints data "aes256-ctr"))))
(defn xxh3-128 "the 16-byte XXH3-128 digest, big-endian hi then lo" [bs] (io/out (xxh3-128* (io/ints bs "xxh3-128"))))
(defn random-bytes "n bytes of the operating system's entropy" [n] (io/out (random-bytes* n)))
(defn ed25519-public-key "the 32-byte public key of a 32-byte secret seed" [seed]
  (io/out (ed25519-public-key* (io/ints seed "ed25519-public-key"))))
(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed" [seed msg]
  (io/out (ed25519-sign* (io/ints seed "ed25519-sign") (io/ints msg "ed25519-sign"))))
(defn ed25519-verify "is sig a valid signature of the message under the 32-byte public key" [pub msg sig]
  (boolean (ed25519-verify* (io/ints pub "ed25519-verify") (io/ints msg "ed25519-verify") (io/ints sig "ed25519-verify"))))
(defn aes256-gcm-seal "AES-256-GCM: ciphertext ‖ 16-byte tag; aad nil is no aad" [key iv aad pt]
  (io/out (aes256-gcm-seal* (io/ints key "aes256-gcm-seal") (io/ints iv "aes256-gcm-seal")
                            (if (nil? aad) [] (io/ints aad "aes256-gcm-seal")) (io/ints pt "aes256-gcm-seal"))))
(defn aes256-gcm-open "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil; aad nil is no aad" [key iv aad sealed]
  (io/out (aes256-gcm-open* (io/ints key "aes256-gcm-open") (io/ints iv "aes256-gcm-open")
                            (if (nil? aad) [] (io/ints aad "aes256-gcm-open")) (io/ints sealed "aes256-gcm-open"))))
(defn modpow "base^exp mod n over big-endian bytes; the result is as long as n" [base exp n]
  (io/out (modpow* (io/ints base "modpow") (io/ints exp "modpow") (io/ints n "modpow"))))
(defn modmul "a·b mod n over big-endian bytes; the result is as long as n" [a b n]
  (io/out (modmul* (io/ints a "modmul") (io/ints b "modmul") (io/ints n "modmul"))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil when gcd(a, n) ≠ 1" [a n]
  (io/out (modinv* (io/ints a "modinv") (io/ints n "modinv"))))
(defn ed25519-scalarmult "the encoding of [s]P, or nil when P is no point" [s pt]
  (io/out (ed25519-scalarmult* (io/ints s "ed25519-scalarmult") (io/ints pt "ed25519-scalarmult"))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q, or nil when either is no point" [a pt b q]
  (io/out (ed25519-mul-add* (io/ints a "ed25519-mul-add") (io/ints pt "ed25519-mul-add")
                            (io/ints b "ed25519-mul-add") (io/ints q "ed25519-mul-add"))))
(defn x25519 "X25519 (RFC 7748): the 32-byte u-coordinate of [k]u" [k u] (io/out (x25519* (io/ints k "x25519") (io/ints u "x25519"))))
(defn ed25519-map-to-point "RFC 9380 G.2's clear_cofactor(map_to_curve(u0) + map_to_curve(u1)), 32 bytes" [u0 u1]
  (io/out (ed25519-map-to-point* (io/ints u0 "ed25519-map-to-point") (io/ints u1 "ed25519-map-to-point"))))
