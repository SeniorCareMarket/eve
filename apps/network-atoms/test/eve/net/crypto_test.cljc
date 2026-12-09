(ns eve.net.crypto-test
  "G4 (eve/doc/network-atoms/IMPL-PLAN.md §6.4, T-4.9): eve.net.crypto held to the standards VS's test/vs/blob_enc_test.vs
   holds vs.net.blob-crypto to (FIPS-197 C.3, SP 800-38A F.5.5, RFC 4231 TC1, RFC 5869 A.1), and to one per-block
   key, IV and ciphertext computed by an independent implementation (Python's cryptography: HKDF and AES-CTR) for
   blob_enc_test's own ctx — so a blob either implementation encrypts, the other decrypts."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.bin :as bin]
            [eve.net.bytes :as b]
            [eve.crypto :as prim]
            [eve.crypto-io :as io]
            [eve.codec :as codec]
            [eve.hamt-util :as hu]
            [eve.net.aes :as aes]
            [eve.net.crypto :as c]
            [eve.net.portable-crypto :as pc]
            [eve.net.sha256 :as sha]))

;; eve.crypto takes and answers eve.bin binaries (eve.crypto-io); these helpers are this test's own, so the adapter rows
;; read the same whatever eve.net.bytes answers (vectors before the U2 unit, binaries after)
(defn- B "the binary of a vector of 0..255" [v] (io/of-ints v))
(defn- V "binary x's bytes as a vector of 0..255 (nil as nil)" [x] (when (some? x) (io/ints x "test")))
(def ^:private HEX2 (let [h "0123456789abcdef"] (mapv (fn [x] (str (nth h (quot x 16)) (nth h (mod x 16)))) (range 256))))
(def ^:private HEXV (zipmap (map str "0123456789abcdef") (range 16)))
(defn- hexv [v] (apply str (map (fn [x] (nth HEX2 x)) v)))
(defn- unhexv [h]
  (mapv (fn [i] (+ (* 16 (get HEXV (str (nth h (* 2 i))))) (get HEXV (str (nth h (inc (* 2 i))))))) (range (quot (count h) 2))))
(defn- H "lower-case hex of binary x" [x] (hexv (V x)))
(defn- U "the binary of hex text" [h] (B (unhexv h)))

(deftest the-standards
  (is (= "8ea2b7ca516745bfeafc49904b496089" (hexv (aes/aes256-encrypt-block (vec (range 32)) (unhexv "00112233445566778899aabbccddeeff")))))
  (let [key (b/unhex "603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4")
        iv (b/unhex "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        pt (b/unhex "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51")]
    (is (= "601ec313775789a5b7a7f504bbf3d228f443e3ca4d62b59aca84e990cacaf5c5" (b/hex (prim/aes256-ctr key iv pt))))
    (is (= pt (prim/aes256-ctr key iv (prim/aes256-ctr key iv pt))))
    (is (= 5 (b/bcount (prim/aes256-ctr key iv (b/of-ints [1 2 3 4 5]))))))
  (is (= "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7" (b/hex (c/hmac-sha256 (b/of-ints (repeat 20 11)) (b/utf8 "Hi There")))))
  (is (= "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
         (b/hex (c/hkdf-sha256 (b/of-ints (repeat 22 11)) (b/unhex "000102030405060708090a0b0c") (b/unhex "f0f1f2f3f4f5f6f7f8f9") 42))))
  (testing "an empty salt is 32 zero bytes, and a key longer than one HMAC block is two blocks sliced"
    (is (= (c/hkdf-sha256 (b/of-ints (repeat 22 11)) (b/zeros 0) (b/zeros 0) 40)
           (c/hkdf-sha256 (b/of-ints (repeat 22 11)) (b/zeros 32) (b/zeros 0) 40)))
    (is (= 40 (b/bcount (c/hkdf-sha256 (b/of-ints (repeat 22 11)) (b/zeros 0) (b/zeros 0) 40))))))

(def ^:private gak (b/of-ints (range 100 132)))
(def ^:private nonce-a (b/of-ints (range 1 17)))
(def ^:private nonce-b (b/of-ints (range 17 33)))
(def ^:private plain (b/of-ints (map (fn [i] (mod (* i 7) 256)) (range 200))))

(deftest interop-with-an-independent-implementation
  (let [k (c/derive-block-key gak nonce-a 5 9)]
    (is (= "1330b2af6de01500412d17c2ac8b15471b4a0cb585056666c992123a28364fc8" (b/hex k)))
    (is (= "44b6072006411d06ee123e98a8921e45" (b/hex (c/blob-iv k))))
    (is (= (str "9c648f3f6e369418acf5304fa409569038735ce27be59aa4fb1add434af00bc2c0fee638bd9d90ec60a64a05f95493e74a07894c844c9dd832e99d74d266f4a12a64fc18ef7dc62fcd944e6b48e95829472a5887f0cfaf1bb2f2a669009b5ed98d7ffbf87d78c1ccf747c279c17ad8aab6c1c0877980429a6e2bd9f4d6061ee7ac44863355fa4842a425892490fd317d7db5a997f800a23fa93314b27acc52b52e8bdbdc1ad5c6a570a9466b8d0ee2bae18e9f77739c3f2a82df33719317fcc9968487ddba5dee19")
           (b/hex (c/encrypt-blob {:gak gak :nonce nonce-a :page-id 5 :slot-idx 9} plain))))))

(deftest per-block-and-authenticated
  (let [k1 (c/derive-block-key gak nonce-a 5 9)]
    (is (= 4 (count (distinct [k1 (c/derive-block-key gak nonce-b 5 9) (c/derive-block-key gak nonce-a 6 9) (c/derive-block-key gak nonce-a 5 10)]))))
    (is (nil? (c/derive-block-key gak (b/zeros 16) 5 9)) "an all-zero nonce: shredded, no key"))
  (let [ctx {:gak gak :nonce nonce-a :page-id 3 :slot-idx 1}
        ca (c/encrypt-blob ctx plain)
        addr (b/hex (prim/sha256 plain))]
    (is (not= ca plain))
    (is (not= ca (c/encrypt-blob {:gak gak :nonce nonce-b :page-id 3 :slot-idx 2} plain)) "the same plaintext, another block")
    (is (= plain (c/decrypt-blob ctx ca addr)))
    (is (= :authentication (try (c/decrypt-blob ctx (b/join [(b/slice ca 0 7) (b/xor-byte (b/slice ca 7 8) 1) (b/slice ca 8 (b/bcount ca))]) addr) nil
                                (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e (:type (ex-data e))))))))

(defn- portable-hmac [key msg]
  (let [k (vec key) k (if (> (count k) 64) (vec (sha/sha256 k)) k) k (into k (repeat (- 64 (count k)) 0))]
    (vec (sha/sha256 (into (mapv (fn [x] (bit-xor x 0x5c)) k) (sha/sha256 (into (mapv (fn [x] (bit-xor x 0x36)) k) msg)))))))

(deftest the-host-adapter-against-the-portable-code
  (testing "eve.crypto (this host's crypto adapter) answers what eve.net.sha256 / eve.net.aes answer (§6.0: an override
            cannot change a byte)"
    (doseq [n [0 1 55 56 63 64 65 200 1000]]
      (let [data (mapv (fn [i] (mod (+ (* i 31) n) 256)) (range n))
            key (mapv (fn [i] (mod (+ (* i 7) n) 256)) (range 32))
            iv (mapv (fn [i] (mod (* i 13) 256)) (range 16))]
        (is (= (vec (sha/sha256 data)) (V (prim/sha256 (B data)))) (str "sha256, " n " bytes"))
        (is (= (portable-hmac key data) (V (prim/hmac-sha256 (B key) (B data)))) (str "hmac, " n " bytes"))
        (is (= (portable-hmac data key) (V (prim/hmac-sha256 (B data) (B key)))) (str "hmac with a " n "-byte key"))
        (is (= (aes/aes256-ctr key iv data) (V (prim/aes256-ctr (B key) (B iv) (B data)))) (str "aes-ctr, " n " bytes"))
        (is (= (pc/xxh3-128 data) (V (prim/xxh3-128 (B data)))) (str "xxh3-128, " n " bytes"))))))

(defn- byte-vec "a host byte array as a vector of 0..255" [bs]
  (mapv (fn [i] (bit-and (aget bs i) 0xFF)) (range (alength bs))))

(defn- fold-int32
  "the int32 fold of a 16-byte digest (0..255 vector): the XOR of its four big-endian u32 words, signed — written
   here from the definition, not through eve.hamt-util"
  [d]
  (let [u (reduce (fn [acc w] (bit-xor acc (+ (* (nth d (* 4 w)) 16777216) (* (nth d (+ 1 (* 4 w))) 65536)
                                              (* (nth d (+ 2 (* 4 w))) 256) (nth d (+ 3 (* 4 w))))))
                  0 (range 4))
        u (bit-and u 0xFFFFFFFF)]
    (if (> u 2147483647) (- u 4294967296) u)))

(deftest the-trie-hash-is-this-adapters-xxh3-128
  (testing "the HAMT's navigation hash (eve.hamt-util/key-hash, 2026-12-08: XXH3-128 everywhere, Murmur3 only for
            Clojure's hash) is the int32 fold of the XXH3-128 eve.crypto answers on this host over the key's EVE bytes"
    (doseq [k [:a :b :user/name "hello" "" 0 1 -1 42 371 53312 3870166 8239693 4140288 1.5 :eve.map/absent
               "a-longer-string-key-of-some-length-past-sixteen-bytes"]]
      (let [kb (codec/encode-key k)
            d (V (prim/xxh3-128 (bin/view-bytes kb 0 (alength kb))))]
        (is (= d (byte-vec (hu/key-hash-bytes kb))) (str "the digest of " (pr-str k)))
        (is (= (fold-int32 d) (hu/key-hash kb)) (str "the trie hash of " (pr-str k)))))))

(deftest random-bytes-are-the-operating-systems
  (let [a (prim/random-bytes 64)
        b (prim/random-bytes 64)
        big (prim/random-bytes 70000)]
    (is (= 64 (count a)))
    (is (bin/bin? a) "an eve.bin binary")
    (is (every? (fn [x] (and (integer? x) (<= 0 x 255))) (V a)) "of bytes 0..255")
    (is (not= a b) "two draws differ")
    (is (= 70000 (count big)) "past one getRandomValues call's 65,536-byte limit")
    (is (< 250 (count (distinct (V big)))) "spread over the byte values")))

;; RFC 8032 §7.1 TEST 2 and 3 [seed public-key message signature], and the refusals, from test/aegis/ed25519_test.vs
;; (eve/test/eve/net/ed25519_test.cljc holds the portable code to all five vectors)
(def ^:private ED-VECTORS
  [["4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"
    "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
    "72"
    "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"]
   ["c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7"
    "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"
    "af82"
    "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"]])
(def ^:private ED-PUB-1 "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
(def ^:private ED-SIG-S-PLUS-L "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901554c8c7872aa064e049dbb3013fbf29380d25bf5f0595bbe24655141438e7a101b")
(def ^:private ED-SIG-IDENTITY "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660cc799d106d5927970e5989f5671131fa27e6c6b3b7f821c5e259a24b02e502e01")

(deftest ed25519-through-the-adapter
  (let [verify? (fn [pub msg sig] (prim/ed25519-verify (U pub) (U msg) (U sig)))]
    (testing "eve.crypto (this host's crypto adapter) answers RFC 8032's keys and signatures"
      (doseq [[seed pub msg sig] ED-VECTORS]
        (is (= pub (H (prim/ed25519-public-key (U seed)))))
        (is (= sig (H (prim/ed25519-sign (U seed) (U msg)))))
        (is (true? (verify? pub msg sig)))))
    (testing "and refuses what eve.net.ed25519 refuses"
      (let [[_ pub msg sig] (second ED-VECTORS)]
        (is (false? (verify? pub "af83" sig)) "another message")
        (is (false? (verify? pub msg (str "7" (subs sig 1)))) "another R")
        (is (false? (verify? (subs pub 0 62) msg sig)) "a 31-byte key")
        (is (false? (verify? pub msg (subs sig 0 126))) "a 63-byte signature"))
      (is (false? (verify? ED-PUB-1 "" ED-SIG-S-PLUS-L)) "S >= L")
      (is (false? (verify? "0100000000000000000000000000000000000000000000000000000000000000" "" ED-SIG-IDENTITY))
          "the identity key: small order")
      (is (false? (verify? "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05" "6d35" "ef4f62f8479733ad879cfaced3c89a9c39dd4fc795ef2efa1c3eafe4d729a0813930000000000000000000000000000000000000000000000000000000000000"))
          "a small-order key of order 8, with a signature the cofactorless equation accepts")
      (is (true? (verify? "8ea6b58beb2ecc0801fbd6c82c6dafee292cd29e8b6698bbb94c566b594d8ba9" "7833" "ef4f62f8479733ad879cfaced3c89a9c39dd4fc795ef2efa1c3eafe4d729a0812abda3de3c7ead8eb9c1cee8664befe56bcc7dd06761a1e39c274f1320f93b04"))
          "a mixed-order key, with a signature the cofactorless equation accepts")
      (is (false? (verify? "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f" "" ED-SIG-IDENTITY)) "y >= p")
      (is (false? (verify? "0100000000000000000000000000000000000000000000000000000000000080" "" ED-SIG-IDENTITY))
          "x = 0 with the sign bit set")
      (is (false? (verify? "0200000000000000000000000000000000000000000000000000000000000000" "" ED-SIG-IDENTITY))
          "a key off the curve"))
    ;; the adapter alone, no portable call: on basilisp one portable scalar multiplication takes minutes (§3)
    (testing "a random seed: what the adapter signs, it verifies, and only for that message"
      (let [seed (prim/random-bytes 32)
            msg (prim/random-bytes 100)
            pub (prim/ed25519-public-key seed)
            sig (prim/ed25519-sign seed msg)]
        (is (= 64 (count sig)))
        (is (true? (prim/ed25519-verify pub msg sig)))
        (is (false? (prim/ed25519-verify pub (B (update (V msg) 0 bit-xor 1)) sig)))))))

;; ── THE BINARY CONTRACT (the U2 unit, 2026-12-09): every eve.crypto primitive takes eve.bin binaries and answers one;
;; an argument is read where its bytes lie, so a slice (a view at an offset of a larger run) answers what its bytes
;; copied out answer; a vector of 0..255 is refused, never converted

(def ^:private ABC [97 98 99])
(def ^:private HI-THERE [72 105 32 84 104 101 114 101])

(deftest known-answers-through-the-adapter
  (is (= "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" (H (prim/sha256 (B ABC)))) "SHA-256, FIPS 180-2 \"abc\"")
  (is (= "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" (H (prim/sha256 (B [])))) "SHA-256 of nothing")
  (is (= "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7" (H (prim/sha384 (B ABC)))) "SHA-384 \"abc\"")
  (is (= "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"
         (H (prim/sha512 (B ABC)))) "SHA-512 \"abc\"")
  (is (= "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7" (H (prim/hmac-sha256 (B (vec (repeat 20 11))) (B HI-THERE))))
      "HMAC-SHA256, RFC 4231 TC1")
  (is (= "06b05ab6733a618578af5f94892f3950" (H (prim/xxh3-128 (B ABC)))) "XXH3-128 \"abc\" (xxhash's)")
  (is (= "530f8afbc74536b9a963b4f1c4cb738b" (H (prim/aes256-gcm-seal (B (vec (repeat 32 0))) (B (vec (repeat 12 0))) nil (B []))))
      "AES-256-GCM, SP 800-38D TC13 (no aad given as nil)"))

(deftest every-primitive-reads-a-slice-in-place
  (let [run (B (mapv (fn [i] (mod (+ 5 (* i 37)) 256)) (range 400)))
        at (fn [off n] (bin/slice run off (+ off n)))      ; a view at an offset of a larger run, no copy
        vat (fn [off n] (subvec (V run) off (+ off n)))
        key (at 3 32) iv16 (at 40 16) iv12 (at 60 12) seed (at 101 32) aad (at 150 9)]
    (doseq [n [0 1 63 64 65 200]]
      (let [data (at 171 n) dv (vat 171 n)]
        (is (= (pc/sha256 dv) (V (prim/sha256 data))) (str "sha256 of a slice, " n " bytes"))
        (is (= (pc/sha384 dv) (V (prim/sha384 data))) (str "sha384 of a slice, " n " bytes"))
        (is (= (pc/sha512 dv) (V (prim/sha512 data))) (str "sha512 of a slice, " n " bytes"))
        (is (= (pc/xxh3-128 dv) (V (prim/xxh3-128 data))) (str "xxh3-128 of a slice, " n " bytes"))
        (is (= (pc/hmac-sha256 (V key) dv) (V (prim/hmac-sha256 key data))) (str "hmac of a slice, " n " bytes"))
        (is (= (pc/aes256-ctr (V key) (V iv16) dv) (V (prim/aes256-ctr key iv16 data))) (str "aes-ctr of a slice, " n " bytes"))
        (let [sealed (prim/aes256-gcm-seal key iv12 aad data)]
          (is (= (pc/aes256-gcm-seal (V key) (V iv12) (V aad) dv) (V sealed)) (str "gcm seal of a slice, " n " bytes"))
          (is (= dv (V (prim/aes256-gcm-open key iv12 aad sealed))) (str "gcm open, " n " bytes")))))
    (let [msg (at 171 200) pub (prim/ed25519-public-key seed) sig (prim/ed25519-sign seed msg)]
      (is (= (pc/ed25519-public-key (V seed)) (V pub)) "ed25519 public key of a sliced seed")
      (is (= (pc/ed25519-sign (V seed) (V msg)) (V sig)) "ed25519 signature of a sliced message")
      (is (true? (prim/ed25519-verify pub msg sig)) "verify over slices")
      (is (true? (prim/ed25519-verify (bin/slice (B (into [0 0 0] (V pub))) 3 35) msg sig)) "verify over a key sliced at 3"))
    (testing "answers are eve.bin binaries"
      (doseq [x [(prim/sha256 key) (prim/sha384 key) (prim/sha512 key) (prim/xxh3-128 key) (prim/hmac-sha256 key key)
                 (prim/aes256-ctr key iv16 key) (prim/aes256-gcm-seal key iv12 aad key) (prim/ed25519-public-key seed)
                 (prim/ed25519-sign seed key) (prim/random-bytes 8)]]
        (is (bin/bin? x))))))

(defn- refused? [f]
  (try (f) false
       (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e
         (= :not-binary (:type (ex-data e))))))

(deftest a-byte-vector-is-refused
  (let [v32 (vec (range 32)) b32 (B v32) v16 (vec (range 16)) b16 (B v16) b12 (B (vec (range 12)))]
    (is (refused? #(prim/sha256 [1 2 3])) "sha256")
    (is (refused? #(prim/sha384 [1 2 3])) "sha384")
    (is (refused? #(prim/sha512 [1 2 3])) "sha512")
    (is (refused? #(prim/xxh3-128 [1 2 3])) "xxh3-128")
    (is (refused? #(prim/hmac-sha256 v32 b32)) "hmac key")
    (is (refused? #(prim/hmac-sha256 b32 [1 2 3])) "hmac message")
    (is (refused? #(prim/aes256-ctr v32 b16 b16)) "aes-ctr key")
    (is (refused? #(prim/aes256-ctr b32 v16 b16)) "aes-ctr iv")
    (is (refused? #(prim/aes256-ctr b32 b16 [1 2 3])) "aes-ctr data")
    (is (refused? #(prim/aes256-gcm-seal b32 b12 [1] b16)) "gcm aad")
    (is (refused? #(prim/aes256-gcm-open b32 b12 nil v32)) "gcm sealed")
    (is (refused? #(prim/ed25519-public-key v32)) "ed25519 public key")
    (is (refused? #(prim/ed25519-sign b32 [1 2 3])) "ed25519 sign message")
    (is (refused? #(prim/ed25519-verify v32 b16 (B (vec (range 64))))) "ed25519 verify key")
    (is (refused? #(prim/ed25519-scalarmult v32 b32)) "scalarmult")
    (is (refused? #(prim/modpow [2] [3] [5])) "modpow")))
