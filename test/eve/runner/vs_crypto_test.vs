(ns eve.runner.vs-crypto-test
  "A compiled VS program: the crypto feature on ValueScript (adapters/crypto/vs) over eve.bin binaries, each primitive
   against the portable reference (eve.net.portable-crypto) byte for byte. Where the portable code computes in the
   program (the digests, HMAC, the ciphers, the big-integer trio) the reference runs here over the same bytes; the
   Ed25519, edwards25519 and X25519 references are the portable code's answers computed on the JVM (RFC 8032 §7.1
   test 2 for the key, signature and verification; the rest eve.net.portable-crypto's, 2026-12-09), the portable
   curve being too slow for a compiled program. Each digest also reads a slice of a larger binary (the kernel's cut of
   the viewed bytes), and a byte vector is refused. Ends with the 1,000 x 4 KB timing lines of SHA-256 and XXH3-128.

     VS_CLJ_ROOTS=<eve>/src:<hosts.edn :vs roots>:<eve>/test vs compile test/eve/runner/vs_crypto_test.vs -o <out>.wasm
     wasmtime run -W exceptions=y -W max-wasm-stack=67108864 <out>.wasm"
  (:require [clojure.test :refer [deftest is testing]]
            [eve.bin :as bin]
            [eve.crypto :as c]
            [eve.net.portable-crypto :as p]
            [eve.process :as process]
            [vs.base.bin :as vb]))

(defn- B "the eve binary of a vector of 0..255 (a view of one B1 binary)" [v] (let [b (vb/of-ints v)] (bin/view-bytes b 0 (count b))))
(defn- V
  "binary x's bytes as a vector of 0..255 — its length read from the field: `count` is not supported on eve.bin's Bin
   on VS (MEASURED 2026-12-09, this program's first run: every comparison threw \"count not supported on this type:
   Bin\")"
  [x]
  (mapv (fn [i] (bin/ubyte x i)) (range (.-n x))))
(def ^:private HEXV (zipmap (map str "0123456789abcdef") (range 16)))
(defn- U "the bytes of a hex string, a vector" [s] (mapv (fn [[a b]] (+ (* 16 (HEXV (str a))) (HEXV (str b)))) (partition 2 s)))
(defn- H "the bytes of a hex string, a binary" [s] (B (U s)))
(defn- inside "the binary of v, viewed at offset 3 of a larger binary (so the adapter reads a cut, not a whole B1)" [v]
  (bin/slice (B (into [9 9 9] (conj v 7 7))) 3 (+ 3 (count v))))
(defn- refused? [f] (try (f) false (catch :default e (= :not-binary (:type (ex-data e))))))

(def ^:private data (mapv (fn [i] (mod (+ (* 131 i) 7) 256)) (range 1000)))

(deftest digests-are-the-portable-reference
  (doseq [[nm f r] [["sha256" c/sha256 p/sha256] ["sha384" c/sha384 p/sha384] ["sha512" c/sha512 p/sha512]
                    ["xxh3-128" c/xxh3-128 p/xxh3-128]]]
    (testing nm
      (let [want (r data)]
        (is (= want (V (f (B data)))) "a whole binary")
        (is (= want (V (f (inside data)))) "a slice of a larger binary")
        (is (bin/bin? (f (B data))) "the answer is an eve binary")
        (is (= (r []) (V (f (B [])))) "no bytes"))))
  (is (= (U "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad") (V (c/sha256 (B [97 98 99])))) "SHA-256 abc")
  (is (= (U "06b05ab6733a618578af5f94892f3950") (V (c/xxh3-128 (B [97 98 99])))) "XXH3-128 abc"))

(deftest hmac-and-ciphers-are-the-portable-reference
  (let [k20 (vec (repeat 20 11)) k100 (mapv (fn [i] (mod (* 7 i) 256)) (range 100))
        k32 (mapv (fn [i] (mod (+ 200 i) 256)) (range 32)) iv16 (mapv (fn [i] (mod (* 17 i) 256)) (range 16))
        iv12 (vec (take 12 iv16)) aad [1 2 3 254 255] pt (vec (take 100 data))]
    (is (= (U "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7") (V (c/hmac-sha256 (B k20) (B [72 105 32 84 104 101 114 101]))))
        "RFC 4231 test case 1")
    (is (= (p/hmac-sha256 k20 data) (V (c/hmac-sha256 (B k20) (inside data)))) "a short key, a sliced message")
    (is (= (p/hmac-sha256 k100 data) (V (c/hmac-sha256 (inside k100) (B data)))) "a key past the block, hashed first")
    (is (= (p/aes256-ctr k32 iv16 pt) (V (c/aes256-ctr (B k32) (inside iv16) (inside pt)))) "AES-256-CTR")
    (let [sealed (p/aes256-gcm-seal k32 iv12 aad pt)]
      (is (= sealed (V (c/aes256-gcm-seal (B k32) (B iv12) (inside aad) (inside pt)))) "GCM seal")
      (is (= pt (V (c/aes256-gcm-open (B k32) (B iv12) (B aad) (inside sealed)))) "GCM open")
      (is (nil? (c/aes256-gcm-open (B k32) (B iv12) (B [1 2 3]) (B sealed))) "the wrong aad does not verify"))
    (is (= (p/aes256-gcm-seal k32 iv12 [] pt) (V (c/aes256-gcm-seal (B k32) (B iv12) nil (B pt)))) "GCM, aad nil is no aad")))

(deftest ed25519-and-the-group-rows-are-the-portable-reference
  (let [seed (H "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
        pk "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        sig "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        s "14415fedcc7fb216986cd96b4c8ef43ae69530fd505518d4b2ee0810dac8a706"
        p1 "eb7c5202a88723d0fcb08fdc7af56c754f435f0888ee0cffc88b3d52e6f3e0b9"
        p2 "aecfc4d5f45f4762fe07e031d8c8ba885828e2f24114e0feca6fd2df48b32a83"
        e "87c568e037a5fa50b1bc911e8ee19a77c4dd3c22bce9932f86fdd8a216afe168"]
    (is (= (U pk) (V (c/ed25519-public-key seed))) "public key")
    (is (= (U sig) (V (c/ed25519-sign seed (B [0x72])))) "signature")
    (is (true? (c/ed25519-verify (H pk) (inside [0x72]) (inside (U sig)))) "verifies")
    (is (false? (c/ed25519-verify (H pk) (B [0x73]) (H sig))) "another message does not")
    (is (= (U "15958b2ca36b7003aeb8657061cbc5d8419394f169af2ca9034a43926c2b22e9") (V (c/ed25519-scalarmult (H s) (inside (U p1)))))
        "scalarmult")
    (is (= (U "561fb0b9cf627d44ab55ddf84e6aa1809ee1a2acf95e39df99690cfbcce3393a") (V (c/ed25519-mul-add (H s) (H p1) (H e) (H p2))))
        "mul-add")
    (is (nil? (c/ed25519-scalarmult (H s) (B [1 2 3]))) "no point, nil")
    (is (= (U "64f5a226c0f6e8007bcff1be7c76b02d4c7ba6d65ea1f70e5ed0881835169fb7")
           (V (c/ed25519-map-to-point (H "254a6f94b9de03284d7297bce1062b50759abfe4092e53789dc2e70c31567ba0")
                                      (H "65727f8c99a6b3c0cddae7f4010e1b2835424f5c697683909daab7c4d1deebf8"))))
        "map-to-point")
    (is (= (U "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552")
           (V (c/x25519 (H "a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
                        (H "e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"))))
        "X25519, RFC 7748 §5.2")))

(deftest the-big-integer-rows-are-the-portable-reference
  (let [a [1 2 3 4 5 6 7 8 9] e [3 1 4 1 5] n [255 251 241 239 233 229 227 223 211]]
    (is (= (p/modpow a e n) (V (c/modpow (B a) (B e) (inside n)))) "modpow")
    (is (= (p/modmul a e n) (V (c/modmul (B a) (inside e) (B n)))) "modmul")
    (is (= (p/modinv a n) (V (c/modinv (inside a) (B n)))) "modinv")))

(deftest a-byte-vector-is-refused
  (is (refused? (fn [] (c/sha256 [1 2 3]))))
  (is (refused? (fn [] (c/xxh3-128 [1 2 3]))))
  (is (refused? (fn [] (c/sha384 [1 2 3]))))
  (is (refused? (fn [] (c/hmac-sha256 [1] (B [2])))))
  (is (refused? (fn [] (c/aes256-ctr (B (vec (repeat 32 0))) (B (vec (repeat 16 0))) [1]))))
  (is (refused? (fn [] (c/ed25519-sign (vec (repeat 32 0)) (B [1]))))))

(let [x (B (mapv (fn [i] (mod (* 37 i) 256)) (range 4096)))
      t0 (process/now-ms) _ (dotimes [_ 1000] (c/sha256 x)) t1 (process/now-ms)
      _ (dotimes [_ 1000] (c/xxh3-128 x)) t2 (process/now-ms)]
  (println "vs after sha256: 1000 x 4 KB" (- t1 t0) "ms")
  (println "vs after xxh3-128: 1000 x 4 KB" (- t2 t1) "ms"))
