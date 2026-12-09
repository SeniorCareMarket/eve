(ns eve.crypto
  "eve's crypto feature (adapters/README.md) over Node's node:crypto — ClojureScript on Node and nbb: SHA-256 / SHA-384 /
   SHA-512 (createHash), HMAC-SHA256 (createHmac), AES-256-CTR (createCipheriv \"aes-256-ctr\": OpenSSL's, the whole
   16-byte counter incremented big-endian, as SP 800-38A F.5.5 and eve.net.aes), AES-256-GCM (\"aes-256-gcm\"), Ed25519
   (sign / verify over KeyObjects made from the raw keys in their fixed DER prefixes; verify first refuses what
   eve.net.ed25519/well-formed? refuses), random bytes (randomFillSync), all synchronous. Node has no XXH3: that one is
   eve.net.portable-crypto's XXH3-128 over the bytes read once into a vector.

   Bytes are eve.bin binaries in and out (eve.crypto-io): an argument's run is handed to node:crypto IN PLACE, as a
   Uint8Array subarray of the bytes the binary views (no copy), and node:crypto's fresh Buffer becomes the binary (a
   plain Uint8Array over the same memory, no copy). A vector of 0..255 is refused ({:type :not-binary}). The
   big-integer and edwards25519 rows are eve.crypto-bigint's (adapters/crypto/js-bigint: BigInt over vectors, one copy
   in, one out). eve/apps/network-atoms/test/eve/net/crypto_test.cljc holds this adapter to the portable code."
  (:require ["crypto" :as nc]
            [eve.crypto-bigint :as bi]
            [eve.crypto-io :as io]
            [eve.net.portable-crypto :as p]
            [eve.net.ed25519 :as ed]))

(defn- u8
  "binary x's bytes as a Uint8Array where they lie (a subarray view, no copy)"
  [x where]
  (let [[hb off n] (io/run x where)]
    (if (and (zero? off) (== n (.-length hb))) hb (.subarray hb off (+ off n)))))

(defn- digest [alg x where] (io/view (.digest (.update (.createHash nc alg) (u8 x where)))))

(defn sha256 "the 32-byte digest" [bs] (digest "sha256" bs "sha256"))
(defn sha384 "the 48-byte SHA-384 digest" [bs] (digest "sha384" bs "sha384"))
(defn sha512 "the 64-byte SHA-512 digest" [bs] (digest "sha512" bs "sha512"))

(defn hmac-sha256 "RFC 2104 over SHA-256" [key msg]
  (io/view (.digest (.update (.createHmac nc "sha256" (u8 key "hmac-sha256")) (u8 msg "hmac-sha256")))))

(defn aes256-ctr "data XOR the AES-256-CTR keystream from the 16-byte iv under a 32-byte key" [key iv data]
  (let [c (.createCipheriv nc "aes-256-ctr" (u8 key "aes256-ctr") (u8 iv "aes256-ctr"))]
    (io/view (js/Buffer.concat #js [(.update c (u8 data "aes256-ctr")) (.final c)]))))

(defn xxh3-128
  "the 16-byte XXH3-128 digest, big-endian hi then lo: eve.net.portable-crypto's over the bytes read once into a vector
   — MEASURED 2026-12-09 (Node 22, 1,000 x 4 KB): this path 1,399.5 ms, eve.hamt-util's XXH3 over the Uint8Array in
   place 3,792.8 ms"
  [bs]
  (io/of-ints (p/xxh3-128 (io/ints bs "xxh3-128"))))

(defn random-bytes "n bytes of the operating system's entropy (randomFillSync)" [n]
  (let [a (js/Uint8Array. n)] (.randomFillSync nc a) (io/view a)))

;; RFC 8410's DER for a raw Ed25519 key: PrivateKeyInfo and SubjectPublicKeyInfo, the 32 bytes appended
(def ^:private PKCS8-PREFIX [0x30 0x2e 0x02 0x01 0x00 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x04 0x22 0x04 0x20])
(def ^:private SPKI-PREFIX [0x30 0x2a 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x03 0x21 0x00])

(defn- der "a fresh Buffer of the DER prefix then the bytes of Uint8Array k" [prefix k]
  (js/Buffer.concat #js [(js/Buffer.from (into-array prefix)) k]))

(defn- private-key [seed where]
  (let [s (u8 seed where)]
    (when-not (= 32 (.-length s))
      (throw (ex-info (str "ed25519: a seed is 32 bytes, not " (.-length s)) {:count (.-length s)})))
    (.createPrivateKey nc #js {:key (der PKCS8-PREFIX s) :format "der" :type "pkcs8"})))

(defn ed25519-public-key "the 32-byte public key of a 32-byte secret seed" [seed]
  (io/view (.subarray (.export (.createPublicKey nc (private-key seed "ed25519-public-key")) #js {:format "der" :type "spki"}) 12)))

(defn ed25519-sign "the 64-byte signature of the message under a 32-byte secret seed" [seed msg]
  (let [m (u8 msg "ed25519-sign")]
    (io/view (.sign nc nil m (private-key seed "ed25519-sign")))))

(defn ed25519-verify "is sig a valid signature of the message under the 32-byte public key" [pub msg sig]
  (let [k (u8 pub "ed25519-verify") m (u8 msg "ed25519-verify") g (u8 sig "ed25519-verify")]
    (boolean
     (and (ed/well-formed? (io/ints pub "ed25519-verify") (io/ints sig "ed25519-verify"))
          (try
            (.verify nc nil m (.createPublicKey nc #js {:key (der SPKI-PREFIX k) :format "der" :type "spki"}) g)
            ;; a key that decodes to no point
            (catch :default _ false))))))

(defn aes256-gcm-seal "AES-256-GCM (createCipheriv \"aes-256-gcm\", a 96-bit iv, a 128-bit tag): ciphertext ‖ tag; aad nil is no aad"
  [key iv aad pt]
  (let [c (.createCipheriv nc "aes-256-gcm" (u8 key "aes256-gcm-seal") (u8 iv "aes256-gcm-seal"))
        d (u8 pt "aes256-gcm-seal")]
    (when (some? aad) (.setAAD c (u8 aad "aes256-gcm-seal")))
    (io/view (js/Buffer.concat #js [(.update c d) (.final c) (.getAuthTag c)]))))

(defn aes256-gcm-open "the plaintext of AES-256-GCM ciphertext ‖ tag, or nil when the tag does not verify; aad nil is no aad"
  [key iv aad sealed]
  (let [k (u8 key "aes256-gcm-open") v (u8 iv "aes256-gcm-open") s (u8 sealed "aes256-gcm-open")
        a (when (some? aad) (u8 aad "aes256-gcm-open"))
        n (.-length s)]
    (when (>= n 16)
      (try (let [d (.createDecipheriv nc "aes-256-gcm" k v)]
             (when a (.setAAD d a))
             (.setAuthTag d (.subarray s (- n 16)))
             (io/view (js/Buffer.concat #js [(.update d (.subarray s 0 (- n 16))) (.final d)])))
           (catch :default _ nil)))))

;; ── the big-integer and edwards25519 rows: eve.crypto-bigint's (adapters/crypto/js-bigint: BigInt, shared with the
;; browser adapter), over vectors of 0..255
(defn modpow "base^exp mod n over big-endian bytes (BigInt)" [base exp n]
  (io/of-ints (bi/modpow (io/ints base "modpow") (io/ints exp "modpow") (io/ints n "modpow"))))
(defn modmul "a·b mod n over big-endian bytes (BigInt)" [a b n]
  (io/of-ints (bi/modmul (io/ints a "modmul") (io/ints b "modmul") (io/ints n "modmul"))))
(defn modinv "a^-1 mod n over big-endian bytes, or nil (BigInt)" [a n]
  (io/out (bi/modinv (io/ints a "modinv") (io/ints n "modinv"))))
(defn ed25519-scalarmult "the encoding of [s]P, or nil when P is no point (BigInt)" [s p]
  (io/out (bi/ed25519-scalarmult (io/ints s "ed25519-scalarmult") (io/ints p "ed25519-scalarmult"))))
(defn ed25519-mul-add "the encoding of [a]P + [b]Q, or nil when either is no point (BigInt)" [a p b q]
  (io/out (bi/ed25519-mul-add (io/ints a "ed25519-mul-add") (io/ints p "ed25519-mul-add")
                              (io/ints b "ed25519-mul-add") (io/ints q "ed25519-mul-add"))))
(defn x25519 "X25519 (RFC 7748, BigInt)" [k u] (io/out (bi/x25519 (io/ints k "x25519") (io/ints u "x25519"))))

(defn ed25519-map-to-point
  "the 32-byte encoding of clear_cofactor(map_to_curve(u0) + map_to_curve(u1)) on edwards25519 (RFC 9380 G.2.1–G.2.2),
   u0 and u1 32 little-endian bytes (bit 255 dropped) — eve.net.portable-crypto's map over BigInt's modpow"
  [u0 u1]
  (io/of-ints (p/ed25519-map-to-point (io/ints u0 "ed25519-map-to-point") (io/ints u1 "ed25519-map-to-point") bi/modpow)))
