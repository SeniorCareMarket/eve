(ns eve.crypto
  "eve's crypto feature (adapters/README.md) over the JVM's java.security and javax.crypto — the JVM and babashka:
   SHA-256 / SHA-384 / SHA-512 (MessageDigest), HMAC-SHA256 (Mac), AES-256-CTR (Cipher \"AES/CTR/NoPadding\": the whole
   16-byte counter incremented big-endian, as SP 800-38A F.5.5 and eve.net.aes), AES-256-GCM (Cipher
   \"AES/GCM/NoPadding\"), Ed25519 signing and verifying (Signature \"Ed25519\", JDK 15+, the raw keys wrapped in their
   fixed DER prefixes; verify first refuses what eve.net.ed25519/well-formed? refuses, so a non-canonical encoding the
   JDK accepts cannot change the answer), XXH3-128 over the host's longs (eve.hamt-util's registered eve.xxh3 root),
   random bytes from SecureRandom.

   Bytes are eve.bin binaries in and out (eve.crypto-io): an argument's run is read IN PLACE — its own byte[] with its
   offset and length handed to MessageDigest.update(b, off, len), Mac.update, Cipher.doFinal, Signature.update — and the
   platform's fresh answer array becomes the binary, no copy. A vector of 0..255 is refused ({:type :not-binary}).
   The JDK derives no public key from a raw seed: that one, the big-integer rows and the edwards25519 group rows run
   over java.math.BigInteger through eve.net.bigops / eve.net.edwards, which compute over vectors (one copy in, one
   out). apps/network-atoms/test/eve/net/crypto_test.cljc and test/eve/net/crypto_fast_path_test.cljc hold this
   adapter to the portable one on the standards' vectors."
  (:require [eve.crypto-io :as io]
            [eve.hamt-util :as hu]
            [eve.net.bigops :as bo]
            [eve.net.edwards :as edw]
            [eve.net.portable-crypto :as p]
            [eve.net.ed25519 :as ed])
  (:import [java.security MessageDigest KeyFactory Signature SecureRandom]
           [java.security.spec PKCS8EncodedKeySpec X509EncodedKeySpec]
           [javax.crypto Cipher Mac]
           [javax.crypto.spec GCMParameterSpec SecretKeySpec IvParameterSpec]))

(defn- digest "the alg digest of binary x, read in place" [alg x where]
  (let [[hb off n] (io/run x where)
        d (MessageDigest/getInstance alg)]
    (.update d ^bytes hb (int off) (int n))
    (io/view (.digest d))))

(defn sha256 "the 32-byte digest" [bs] (digest "SHA-256" bs "sha256"))
(defn sha384 "the 48-byte SHA-384 digest" [bs] (digest "SHA-384" bs "sha384"))
(defn sha512 "the 64-byte SHA-512 digest" [bs] (digest "SHA-512" bs "sha512"))

(defn- key-spec ^SecretKeySpec [x alg where]
  (let [[hb off n] (io/run x where)] (SecretKeySpec. ^bytes hb (int off) (int n) ^String alg)))

(defn hmac-sha256 "RFC 2104 over SHA-256" [key msg]
  (let [[kb koff kn] (io/run key "hmac-sha256")
        [mb moff mn] (io/run msg "hmac-sha256")
        m (Mac/getInstance "HmacSHA256")]
    ;; a zero-length key: the JCE refuses an empty SecretKeySpec, and HMAC pads it to 64 zero bytes anyway
    (.init m (if (zero? kn) (SecretKeySpec. (byte-array 64) "HmacSHA256") (SecretKeySpec. ^bytes kb (int koff) (int kn) "HmacSHA256")))
    (.update m ^bytes mb (int moff) (int mn))
    (io/view (.doFinal m))))

(defn aes256-ctr "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key iv data]
  (let [[vb voff vn] (io/run iv "aes256-ctr")
        [db doff dn] (io/run data "aes256-ctr")
        c (Cipher/getInstance "AES/CTR/NoPadding")]
    (.init c Cipher/ENCRYPT_MODE (key-spec key "AES" "aes256-ctr") (IvParameterSpec. ^bytes vb (int voff) (int vn)))
    (io/view (.doFinal c ^bytes db (int doff) (int dn)))))

(defn xxh3-128 "the 16-byte XXH3-128 digest, big-endian hi then lo (eve.hamt-util's, over the JVM's longs)" [bs]
  (io/view (hu/xxh3-128-bytes (io/whole bs "xxh3-128"))))

(def ^:private rng (delay (SecureRandom.)))
(defn random-bytes "n bytes of the operating system's entropy (SecureRandom)" [n]
  (let [a (byte-array n)] (.nextBytes ^SecureRandom @rng a) (io/view a)))

;; RFC 8410's DER for a raw Ed25519 key: PrivateKeyInfo and SubjectPublicKeyInfo, the 32 bytes appended
(def ^:private PKCS8-PREFIX [0x30 0x2e 0x02 0x01 0x00 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x04 0x22 0x04 0x20])
(def ^:private SPKI-PREFIX [0x30 0x2a 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x03 0x21 0x00])

(defn- der "a fresh byte[] of the DER prefix then the n bytes of hb at off" ^bytes [prefix hb off n]
  (let [k (count prefix) out (byte-array (+ k n))]
    (dotimes [i k] (aset out i (unchecked-byte (nth prefix i))))
    (System/arraycopy hb (int off) out k (int n))
    out))

;; ── the big-integer and edwards25519 rows over java.math.BigInteger through eve.net.bigops / eve.net.edwards (one OPS
;; map, over vectors of 0..255), held to eve.net.portable-crypto's rows by test/eve/net/crypto_fast_path_test.cljc
(defn- big ^java.math.BigInteger [bs] (java.math.BigInteger. 1 (byte-array (map unchecked-byte bs))))
(defn- unbig "the big-endian len bytes of a non-negative BigInteger" [^java.math.BigInteger x len]
  (let [v (mapv (fn [b] (bit-and b 255)) (.toByteArray x))
        v (if (> (count v) len) (subvec v (- (count v) len)) v)]
    (into (vec (repeat (- len (count v)) 0)) v)))
(def ^:private OPS
  (bo/complete
   {:int (fn [n] (java.math.BigInteger/valueOf (long n)))
    :from-be big :to-be unbig
    :add (fn [^java.math.BigInteger a ^java.math.BigInteger b] (.add a b))
    :sub (fn [^java.math.BigInteger a ^java.math.BigInteger b] (.subtract a b))
    :mul (fn [^java.math.BigInteger a ^java.math.BigInteger b] (.multiply a b))
    :quot (fn [^java.math.BigInteger a ^java.math.BigInteger b] (.divide a b))
    :mod (fn [^java.math.BigInteger a ^java.math.BigInteger m] (.mod a m))
    :modpow (fn [^java.math.BigInteger b ^java.math.BigInteger e ^java.math.BigInteger m] (.modPow b e m))
    :modinv (fn [^java.math.BigInteger a ^java.math.BigInteger m] (try (.modInverse a m) (catch ArithmeticException _ nil)))
    :even? (fn [^java.math.BigInteger a] (not (.testBit a 0)))
    :zero? (fn [^java.math.BigInteger a] (zero? (.signum a)))
    :eq (fn [^java.math.BigInteger a ^java.math.BigInteger b] (= 0 (.compareTo a b)))}))
(def ^:private ED (edw/make OPS))
(defn- modpow* "modpow over vectors (the map-to-point's powers)" [base exp n] (bo/modpow-bytes OPS base exp n))

(defn ed25519-public-key
  "the 32-byte public key of a 32-byte secret seed (RFC 8032 §5.1.5): the JCA derives none from a seed, so the clamped
   SHA-512 half (MessageDigest, over the seed in place) times the base point over BigInteger (eve.net.edwards)"
  [seed]
  (let [[hb off n] (io/run seed "ed25519-public-key")]
    (when-not (= 32 n) (throw (ex-info "eve.crypto/ed25519-public-key: the seed is 32 bytes" {:count n})))
    (let [d (MessageDigest/getInstance "SHA-512")
          _ (.update d ^bytes hb (int off) 32)
          h (.digest d)
          s (mapv (fn [i] (bit-and (aget h i) 255)) (range 32))
          s (-> s (update 0 (fn [b] (- b (mod b 8)))) (update 31 (fn [b] (+ 64 (mod b 64)))))]
      (io/of-ints ((:scalarmult ED) s (:base ED))))))

(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed" [seed msg]
  (let [[sb soff sn] (io/run seed "ed25519-sign")
        [mb moff mn] (io/run msg "ed25519-sign")]
    (when-not (= 32 sn) (throw (ex-info (str "ed25519: a seed is 32 bytes, not " sn) {:count sn})))
    (let [k (.generatePrivate (KeyFactory/getInstance "Ed25519") (PKCS8EncodedKeySpec. (der PKCS8-PREFIX sb soff 32)))
          s (Signature/getInstance "Ed25519")]
      (.initSign s k)
      (.update s ^bytes mb (int moff) (int mn))
      (io/view (.sign s)))))

(defn ed25519-verify "is sig a valid signature of the message under the 32-byte public key" [pub msg sig]
  (let [[pb poff pn] (io/run pub "ed25519-verify")
        [mb moff mn] (io/run msg "ed25519-verify")
        [gb goff gn] (io/run sig "ed25519-verify")]
    (boolean
     (and (ed/well-formed? (io/ints pub "ed25519-verify") (io/ints sig "ed25519-verify"))
          (try
            (let [k (.generatePublic (KeyFactory/getInstance "Ed25519") (X509EncodedKeySpec. (der SPKI-PREFIX pb poff pn)))
                  s (Signature/getInstance "Ed25519")]
              (.initVerify s k)
              (.update s ^bytes mb (int moff) (int mn))
              (.verify s ^bytes gb (int goff) (int gn)))
            ;; a key that decodes to no point
            (catch Exception _ false))))))

(defn aes256-gcm-seal "AES-256-GCM (javax.crypto, a 96-bit iv, a 128-bit tag): ciphertext ‖ tag; aad nil is no aad" [key iv aad pt]
  (let [[vb voff vn] (io/run iv "aes256-gcm-seal")
        [db doff dn] (io/run pt "aes256-gcm-seal")
        c (Cipher/getInstance "AES/GCM/NoPadding")]
    (.init c Cipher/ENCRYPT_MODE (key-spec key "AES" "aes256-gcm-seal") (GCMParameterSpec. 128 ^bytes vb (int voff) (int vn)))
    (when (some? aad) (let [[ab aoff an] (io/run aad "aes256-gcm-seal")] (.updateAAD c ^bytes ab (int aoff) (int an))))
    (io/view (.doFinal c ^bytes db (int doff) (int dn)))))

(defn aes256-gcm-open "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil when the tag does not verify; aad nil is no aad"
  [key iv aad sealed]
  (let [[vb voff vn] (io/run iv "aes256-gcm-open")
        [db doff dn] (io/run sealed "aes256-gcm-open")
        ks (key-spec key "AES" "aes256-gcm-open")
        a (when (some? aad) (io/run aad "aes256-gcm-open"))]
    (when (>= dn 16)
      (try (let [c (Cipher/getInstance "AES/GCM/NoPadding")]
             (.init c Cipher/DECRYPT_MODE ks (GCMParameterSpec. 128 ^bytes vb (int voff) (int vn)))
             (when a (let [[ab aoff an] a] (.updateAAD c ^bytes ab (int aoff) (int an))))
             (io/view (.doFinal c ^bytes db (int doff) (int dn))))
           ;; AEADBadTagException (babashka exposes GCM but not that class): a tag that does not verify
           (catch Exception _ nil)))))

(defn modpow "base^exp mod n over big-endian bytes; the result is as long as n" [base exp n]
  (io/of-ints (modpow* (io/ints base "modpow") (io/ints exp "modpow") (io/ints n "modpow"))))
(defn modmul "a·b mod n over big-endian bytes; the result is as long as n" [a b n]
  (io/of-ints (bo/modmul-bytes OPS (io/ints a "modmul") (io/ints b "modmul") (io/ints n "modmul"))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil when gcd(a, n) ≠ 1" [a n]
  (io/out (bo/modinv-bytes OPS (io/ints a "modinv") (io/ints n "modinv"))))
(defn ed25519-scalarmult "the encoding of [s]P: s 32 little-endian bytes, P a 32-byte encoding; nil when P is no point" [s p]
  (io/out ((:scalarmult ED) (io/ints s "ed25519-scalarmult") (io/ints p "ed25519-scalarmult"))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q; nil when either is no point" [a p b q]
  (io/out ((:mul-add ED) (io/ints a "ed25519-mul-add") (io/ints p "ed25519-mul-add")
                         (io/ints b "ed25519-mul-add") (io/ints q "ed25519-mul-add"))))
(defn x25519 "X25519 (RFC 7748): the 32-byte u-coordinate of [k]u, k and u 32 little-endian bytes" [k u]
  (io/out ((:x25519 ED) (io/ints k "x25519") (io/ints u "x25519"))))

(defn ed25519-map-to-point
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — eve.net.portable-crypto's map over this adapter's modpow"
  [u0 u1]
  (io/of-ints (p/ed25519-map-to-point (io/ints u0 "ed25519-map-to-point") (io/ints u1 "ed25519-map-to-point") modpow*)))
