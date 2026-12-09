(ns eve.net.route-test
  "The v2 wire's keys (eve/doc/network-atoms/WIRE.md §5, §7, §9; operator decision 2026-12-07): a stored blob is
   ADDRESSED by XXH3-128 and SEALED by SHA-256. The trailer and the reference shapes; the golden addresses and seals of
   one fixed value (the same on every host this namespace runs on — babashka, the JVM and ValueScript, whose :net rung is
   this code: the cross-runtime check); and the forgery the seal exists for — two blobs a hand-built XXH3-128 collision
   gives ONE address, which a reader asked for the honest seal refuses when the store serves the other."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [eve.net.atom :as a]
            [eve.net.blobs :as blobs]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.route :as route]
            [eve.net.run :as r]
            [eve.net.snapshot :as snap]
            [eve.net.stand-in :refer [stand-in]]))

(defn- thrown [f] (try (f) nil (catch #?(:clj Exception :cljs :default) e e)))
(defn- type-of [f] (:type (ex-data (thrown f))))

(deftest the-trailer
  (let [body [1 2 3 4 5 6]
        a1 "000102030405060708090a0b0c0d0e0f"
        a2 "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        bl (route/blob body [a1 a2])]
    (testing "body ‖ routes ‖ count u32 LE ‖ version 2"
      (is (= (+ 6 32 4 1) (count bl)))
      (is (= [2 0 0 0 2] (subvec (vec bl) (- (count bl) 5))))
      (is (= [body [a1 a2]] (route/split bl)))
      (is (= body (route/body-of bl))))
    (testing "a blob with no routes is its body and five bytes"
      (is (= (into (vec body) [0 0 0 0 2]) (vec (route/blob body [])))))
    (testing "bytes with no v2 trailer (a v1 blob) are :old-format, never misread"
      (is (= :old-format (type-of (fn [] (route/split body)))))
      (is (= :old-format (type-of (fn [] (route/split [])))))
      (is (= :bad-trailer (type-of (fn [] (route/split [9 0 0 0 2]))))))))

(deftest a-stamped-root-carries-its-own-header-as-a-region
  (let [body [1 2 3 4 5 6]
        a1 "000102030405060708090a0b0c0d0e0f"
        hdr (vec (map (fn [i] (mod (* 7 i) 256)) (range route/HEADER)))
        bl (route/stamped-blob hdr body [a1])
        plain (route/blob body [a1])]
    (testing "header ‖ body ‖ routes ‖ count u32 LE ‖ kind 3"
      (is (= (+ 256 6 16 4 1) (count bl)))
      (is (= [1 0 0 0 3] (subvec (vec bl) (- (count bl) 5))))
      (is (= {:kind 3 :header hdr :body body :band nil :routes [a1]} (route/parts bl))))
    (testing "split, body-of and the seal read a stamped root as they read its plain blob: the header is outside the seal"
      (is (= (route/split plain) (route/split bl)))
      (is (= (route/seal-hex body) (route/seal-hex (route/body-of bl))))
      (is (route/ref-ok? (route/ref-of bl) bl)))
    (testing "the header is inside the address: another header is another object"
      (is (not= (route/address-hex plain) (route/address-hex bl)))
      (is (not= (route/address-hex bl)
                (route/address-hex (route/stamped-blob (assoc hdr 0 (mod (inc (nth hdr 0)) 256)) body [a1])))))
    (testing "header-of: the region of a stamped root, nil for a kind-2 blob"
      (is (= hdr (route/header-of bl)))
      (is (nil? (route/header-of plain))))
    (testing "a header that is not 256 bytes is refused, never padded"
      (is (= :bad-header (type-of (fn [] (route/stamped-blob [1 2 3] body []))))))
    (testing "a kind-3 blob too short for its header and trailer is :bad-trailer"
      (is (= :bad-trailer (type-of (fn [] (route/split [9 9 9 0 0 0 0 3]))))))))

(deftest a-record-carries-its-band-as-a-region
  (let [band (vec (map (fn [i] (mod (* 11 i) 256)) (range route/BAND)))
        rec (codec/attest {:id "m1" :author "alice"} {:epoch 3 :spec-id (vec (repeat 32 5)) :evaluator (vec (repeat 16 9))
                                                      :group-root (vec (repeat 32 7)) :principal-commit nil})
        enc (codec/encode {:r rec})
        k (some (fn [[k img]] (when (codec/attestation img) k)) (:blocks enc))
        img (get (:blocks enc) k)
        at-band (codec/attest-band (codec/attestation img))
        a1 "000102030405060708090a0b0c0d0e0f"
        bl (route/record-blob img at-band [a1])]
    (testing "image ‖ band ‖ routes ‖ count u32 LE ‖ kind 4, the band beside the image"
      (is (= (+ (count img) 128 16 4 1) (count bl)))
      (is (= [1 0 0 0 4] (subvec (vec bl) (- (count bl) 5))))
      (is (= {:kind 4 :header nil :body (vec img) :band at-band :routes [a1]} (route/parts bl))))
    (testing "the seal is the record's digest, SHA-256(image ‖ band): the key the encode gave it, never the image's SHA"
      (is (= k (route/seal-hex (route/sealed (route/parts bl)))))
      (is (not= k (route/seal-hex img)))
      (is (route/ref-ok? (route/ref (route/address-hex bl) k) bl)))
    (testing "a band edited is refused by its seal: the address routes the edited blob, the seal never believes it"
      (let [bad (route/record-blob img (update at-band 20 (fn [x] (bit-xor x 1))) [a1])]
        (is (not (route/ref-ok? (route/ref (route/address-hex bad) k) bad)))
        (is (not= k (route/seal-hex (route/sealed (route/parts bad)))))))
    (testing "the body handed on is the image alone: child-keys reads it by the kind, never the band as slots"
      (is (= (codec/child-keys img) (codec/child-keys (route/body-of bl))))
      (is (= at-band (route/band-of bl)))
      (is (nil? (route/band-of (route/blob img [])))))
    (testing "a VECTOR record — a T-VEC root image of 81 bytes whose band would read as a node's slots — splits by its kind"
      (let [vr (codec/attest [1 2 3] {:epoch 1 :spec-id (vec (repeat 32 1)) :evaluator (vec (repeat 16 2))})
            ve (codec/encode {:v vr})
            [vk vimg] (some (fn [[k img]] (when (codec/attestation img) [k img])) (:blocks ve))
            vb (route/record-blob vimg (codec/attest-band (codec/attestation vimg)) [])]
        (is (= 81 (count (route/body-of vb))))
        (is (= (codec/child-keys vimg) (codec/child-keys (route/body-of vb))))
        (is (route/ref-ok? (route/ref (route/address-hex vb) vk) vb))))
    (testing "the band names the attestation back (codec/band-attestation, attest-band's inverse)"
      (is (= (codec/attestation img) (codec/band-attestation at-band)))
      (is (= at-band (codec/attest-band (codec/band-attestation at-band)))))
    (testing "a band that is not 128 bytes is refused, never padded"
      (is (= :bad-band (type-of (fn [] (route/record-blob img [1 2 3] []))))))))

(deftest keys-and-references
  (let [bl (route/blob [7 7 7] [])
        r (route/ref-of bl)]
    (testing "an address is 32 hex, a seal 64, a reference 96 — the length is the discriminator from a v1 key"
      (is (route/address? (route/address-hex bl)))
      (is (route/seal? (route/seal-hex [7 7 7])))
      (is (route/ref? r))
      (is (not (route/address? (str/upper-case (route/address-hex bl)))) "lowercase only")
      (is (not (route/ref? (route/seal-hex [7 7 7])))))
    (testing "a reference is the blob's XXH3-128 then its body's SHA-256"
      (is (= (route/address-hex bl) (route/ref-address r)))
      (is (= (route/seal-hex [7 7 7]) (route/ref-seal r)))
      (is (route/ref-ok? r bl))
      (is (not (route/ref-ok? r (route/blob [7 7 8] []))))
      (is (not (route/ref-ok? r [7 7 7])) "a v1 blob answers to no reference"))))

(def ^:private G {:n 1 :t "text" :m {:a [1 2 3] :s #{"x" "y"}} :l '(4 5)})

(def ^:private G-KEY
  "the root reference of G's snapshot (computed on babashka 2026-12-08; every host must agree)"
  "4fa0730c0dc43cc90e4aae0117f50955d6852f1010604d3b73b56a477cbc1e88cdafde7437b615b6fcdf3281d0b030a1")

(def ^:private G-ROUTES
  "{seal address} of every block G's collection values reach"
  {"048a8ba0bec4b6f11ba71cbeaf1d4e9090cd2cb86fe973827ef40895a92736a6" "40d972359e10cdda9bfead391935536c"
   "079455a14b61b32551b4cce9d3fcea65843d3893dedf755bc54e13fd97402c29" "614f91b605b683bfdcc2f44001a72218"
   "57d164078e54450d8f9e2d28a8ff1da2510f3d2bb2d84b637f1c53223451132c" "403420b0f9b3eff484cf2dc9ef869d0f"
   "6e72acdfee4f737edc99a35c2577d02221c54e5455982f319e14e2e7e7069e63" "8a94cd201a548399db27816dd3a653a0"
   "7411a1e1029d45a13877a9b408066a6e80bbfbc39445a9504b649a6c247996b4" "1f2dcd0a0719c7a578c7ae5f33b07e84"
   "787e1ef65379a4e5fe1855ca530dc103922f9e0f7a1bb425d3c6e55275fb18eb" "fe4c0fdb34a08fd8fec9c5ad5546216c"
   "aeea763dc11ff33708e577c3bf5f4c527d5ec7cd3ea642bd0f9218000ce6f54f" "911ee7c58058387e8e59b8b2c0f6e04b"
   "b0f5893ee12beac4a014aca5ceca5466dfc049128bc828c48f6e7bb235dcd86a" "6e698b736c1460c5dc190a40534b04ec"
   "b894f1a5cb13c6728077ac1f8e4215cd00bc9bb65adc337c7e1c9f1c5f882f7f" "f74244af3cf652ba33a77a463d456603"
   "d5d800abf8841bc08123d9774a2f329f8ac411b69384f0094e52c21127bcfe81" "0ef60f331ea9f77ba706fef0e8cceaa5"
   "e09bd26a123c8b24046d5882cd3a333c85e82bca60a3ccd18ba2d694edd286e2" "203f2c5ae8b4c722e7c3017e784cea36"})

(deftest the-same-value-has-the-same-addresses-and-seals-everywhere
  (let [s (snap/snapshot G)]
    (testing "G's root reference and every block's seal → address are the golden ones"
      (is (= G-KEY (:key s)))
      (is (= G-ROUTES (into {} (:routes s)))))
    (testing "and each golden pair is the store's own check: the block's blob hashes to the address, its body to the seal"
      (doseq [[sl ad] G-ROUTES]
        (let [bl (get (:blobs s) ad)]
          (is (= ad (route/address-hex bl)) sl)
          (is (route/seal-ok? sl (route/body-of bl)) sl))))))

;; ── the forgery ──────────────────────────────────────────────────────────────────────────────────────────────────
;;
;; XXH3-128's long path (input > 240 bytes) accumulates 64-byte stripes into eight u64 lanes: for lane i of a stripe,
;; with k = the input word XOR the secret word, acc[i^1] += word and acc[i] += lo32(k) * hi32(k). A word whose low 32
;; bits equal the secret's makes that product 0 whatever its high 32 bits are, so its high half only ADDS into acc[i^1].
;; Two such words in lane 0 of two stripes of the same 1024-byte block (stripes 6 and 15: blob bytes 384..391, secret
;; offset 48, low half b8 08 46 74; and bytes 960..967, secret offset 120, low half c8 9f 7e c9) can trade +0x100 and
;; -0x100 in their high halves with acc[1] unchanged — and with it every later step, so the 128-bit hash. The blob must
;; be at least 1032 bytes so the final stripe (the last 64 bytes) does not reread them. Here the bytes sit in a string
;; value block (its 24-byte header puts blob byte n at content byte n - 24), each half kept valid UTF-8 (0xC2 before
;; 0xB8; 0x80 after 0xC9).

(defn- patch [v off xs] (reduce (fn [v [i x]] (assoc v (+ off i) x)) v (map-indexed vector xs)))

(defn- colliding-text [hi1 hi2]
  (b/utf8->str (-> (vec (repeat 1100 0x61))
                   (assoc 359 0xC2)
                   (patch 360 [0xb8 0x08 0x46 0x74]) (patch 364 hi1)
                   (patch 936 [0xc8 0x9f 0x7e 0xc9]) (patch 940 hi2))))

(def ^:private HONEST (colliding-text [0x41 0x41 0x41 0x41] [0x80 0x42 0x41 0x41]))
(def ^:private FORGED (colliding-text [0x41 0x42 0x41 0x41] [0x80 0x41 0x41 0x41]))

(defn- value-blob "[seal blob] of the string's value block (no routes)" [s]
  (some (fn [[sl body]] (when (= :value (codec/block-kind body)) [sl (route/blob body [])]))
        (:blocks (codec/encode {:s s}))))

(deftest an-xxh3-collision-is-refused-by-the-seal
  (let [[hs hb] (value-blob HONEST)
        [fs fb] (value-blob FORGED)
        addr (route/address-hex hb)]
    (testing "two different blobs, one XXH3-128 address, two SHA-256 seals"
      (is (= 1129 (count hb) (count fb)))
      (is (not= hb fb))
      (is (= addr (route/address-hex fb)))
      (is (not= hs fs)))
    (testing "the address alone accepts the forgery; the seal does not"
      (is (route/seal-ok? hs (route/body-of hb)))
      (is (not (route/seal-ok? hs (route/body-of fb))))
      (is (route/ref-ok? (route/ref addr hs) hb))
      (is (not (route/ref-ok? (route/ref addr hs) fb))))
    (testing "a block fetch by the honest seal, served the forged blob at its address, throws and returns nothing"
      (let [s (stand-in {:tamper {addr fb}})
            cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k" :routes (atom {hs addr})}
            p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 1700000000000) :seed 7}]
        (swap! (:store s) assoc addr hb)
        (is (= {hs (route/body-of hb)} (r/run (assoc p :request (:request (doto (stand-in {}) (-> :store (swap! assoc addr hb)))))
                                              (blobs/fetch-blocks cfg [hs])))
            "served honestly, the same fetch returns the honest body")
        (let [e (thrown (fn [] (r/run p (blobs/fetch-blocks cfg [hs]))))]
          (is (some? e))
          (is (= :seal-mismatch (:type (ex-data e))))
          (is (str/includes? (str (ex-message e)) "blob hash mismatch")))))
    (testing "a network atom's reader: the writer commits the honest string; a fresh handle, served the forged blob,
              refuses it (and reads the honest one when the store is honest)"
      (let [s (stand-in {:tamper {addr fb}})
            cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"}
            p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 1700000000000) :seed 7}
            _ ((:request s) {:method "POST" :url "https://broker.example/v1/domains/d1/atoms/a1/create"
                             :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
            w (a/remote-atom cfg p)]
        (a/reset! w {:m {:s HONEST}})
        (is (= hb (get @(:store s) addr)) "the store holds the honest blob at the address")
        (let [e (thrown (fn [] (a/deref (a/remote-atom cfg p))))]
          (is (some? e))
          (is (str/includes? (str (ex-message e)) "blob hash mismatch")))
        (let [s2 (stand-in {})
              p2 (assoc p :request (:request s2))]
          ((:request s2) {:method "POST" :url "https://broker.example/v1/domains/d1/atoms/a1/create"
                          :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
          (a/reset! (a/remote-atom cfg p2) {:m {:s HONEST}})
          (is (= {:m {:s HONEST}} (a/deref (a/remote-atom cfg p2)))))))))

;; ── the packed block (kind 5, WIRE.md §7) ─────────────────────────────────────────────────────────────────────────

(deftest a-packed-block-carries-its-small-values-inline
  (let [a1 "000102030405060708090a0b0c0d0e0f"
        a2 "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        ib [9 8 7]
        bl (route/packed-blob [1 2 3] [{:address a1} {:address a2 :inline ib}])
        p (route/parts bl)]
    (testing "body ‖ entries ‖ entries-len u32 ‖ count u32 ‖ 5"
      (is (= 5 (peek (vec bl))))
      (is (= [1 2 3] (:body p)))
      (is (= [a1 a2] (:routes p)))
      (is (= {1 ib} (:inline p))))
    (testing "with no inline entry it is the kind-2 blob"
      (is (= (route/blob [1 2 3] [a1]) (route/packed-blob [1 2 3] [{:address a1}]))))
    (testing "an inline entry keeps its route, and its bytes are believed only against the seal its parent names"
      (let [s0 "aa" s1 (b/hex (route/seal ib))]
        (is (= [[s0 a1] [s1 a2]] (route/learned [s0 s1] (:routes p))))
        (is (= {s1 ib} (route/learned-inline [s0 s1] (:inline p))))
        (is (= :seal-mismatch (type-of (fn [] (route/learned-inline [s0 (b/hex (route/seal [1]))] (:inline p))))))))))

(deftest a-network-atom-stores-small-strings-inside-their-parent
  (let [s (stand-in {})
        cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"}
        p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 1700000000000) :seed 7}
        v {:m {:author "alice" :text "hello" :long (apply str (repeat 300 "z"))}}
        _ ((:request s) {:method "POST" :url "https://broker.example/v1/domains/d1/atoms/a1/create"
                         :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
        w (a/remote-atom cfg p)]
    (a/reset! w v)
    (let [blobs (vals @(:store s))
          kinds (frequencies (map (fn [bl] (peek (vec bl))) blobs))
          values (filter (fn [bl] (= :value (codec/block-kind (route/body-of bl)))) blobs)]
      (testing "the short strings ride inline in a kind-5 parent, and every string keeps its own blob (its route)"
        (is (pos? (get kinds 5 0)))
        (is (= 3 (count values)))))
    (testing "a fresh reader gets the value back, the two short strings from their parent (its inline index), not a GET"
      (let [r (a/remote-atom cfg p)]
        (is (= v (a/deref r)))
        (is (= #{"alice" "hello"} (set (map (fn [[_ bs]] (b/utf8->str (subvec (vec bs) 24))) @(:inline (.-cfg r))))))))
    (testing "a swap that keeps the inline children (a sibling changes) carries them again, readable after"
      (a/swap! w assoc-in [:m :n] 1)
      (is (= (assoc-in v [:m :n] 1) (a/deref (a/remote-atom cfg p))))
      (a/swap! w assoc :top "t")
      (is (= (-> v (assoc-in [:m :n] 1) (assoc :top "t")) (a/deref (a/remote-atom cfg p)))))))
