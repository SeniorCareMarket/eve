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
            [eve.bin :as bin]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.json :as json]
            [eve.net.route :as route]
            [eve.net.run :as r]
            [eve.net.snapshot :as snap]
            [eve.net.stand-in :refer [stand-in]]
            [eve.net.wire :as wire]
            [eve.process :as proc]))

(def ^:private B b/of-ints)
(defn- tail "the last n bytes of a blob, a view" [bl n] (b/slice bl (- (b/bcount bl) n) (b/bcount bl)))
(defn- kind-byte [bl] (b/ubyte bl (dec (b/bcount bl))))

(defn- thrown [f] (try (f) nil (catch #?(:clj Exception :cljs :default) e e)))
(defn- type-of [f] (:type (ex-data (thrown f))))

(deftest the-trailer
  (let [body (B [1 2 3 4 5 6])
        a1 "000102030405060708090a0b0c0d0e0f"
        a2 "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        bl (route/blob body [a1 a2])]
    (testing "body ‖ routes ‖ count u32 LE ‖ version 2"
      (is (b/bin? bl))
      (is (= (+ 6 32 4 1) (b/bcount bl)))
      (is (= (B [2 0 0 0 2]) (tail bl 5)))
      (is (= [body [a1 a2]] (route/split bl)))
      (is (= body (route/body-of bl))))
    (testing "a blob with no routes is its body and five bytes"
      (is (= (B [1 2 3 4 5 6 0 0 0 0 2]) (route/blob body []))))
    (testing "bytes with no v2 trailer (a v1 blob) are :old-format, never misread"
      (is (= :old-format (type-of (fn [] (route/split body)))))
      (is (= :old-format (type-of (fn [] (route/split (B []))))))
      (is (= :bad-trailer (type-of (fn [] (route/split (B [9 0 0 0 2])))))))))

(deftest a-blobs-parts-are-views-of-it
  (let [a1 "000102030405060708090a0b0c0d0e0f"
        hdr (B (map (fn [i] (mod (* 7 i) 256)) (range route/HEADER)))
        bl (route/stamped-blob hdr (B [1 2 3 4 5 6]) [a1])
        p (route/parts bl)
        chunk-of (fn [x] (first (bin/run x)))]
    (testing "header and body share the blob's own chunk: no copy"
      (is (identical? (chunk-of bl) (chunk-of (:header p))))
      (is (identical? (chunk-of bl) (chunk-of (:body p))))
      (is (= [0 256] [(second (bin/run (:header p))) (second (bin/run (:body p)))])))))

(deftest a-stamped-root-carries-its-own-header-as-a-region
  (let [body (B [1 2 3 4 5 6])
        a1 "000102030405060708090a0b0c0d0e0f"
        hdr (B (map (fn [i] (mod (* 7 i) 256)) (range route/HEADER)))
        bl (route/stamped-blob hdr body [a1])
        plain (route/blob body [a1])]
    (testing "header ‖ body ‖ routes ‖ count u32 LE ‖ kind 3"
      (is (= (+ 256 6 16 4 1) (b/bcount bl)))
      (is (= (B [1 0 0 0 3]) (tail bl 5)))
      (is (= {:kind 3 :header hdr :body body :band nil :routes [a1]} (route/parts bl))))
    (testing "split, body-of and the seal read a stamped root as they read its plain blob: the header is outside the seal"
      (is (= (route/split plain) (route/split bl)))
      (is (= (route/seal-hex body) (route/seal-hex (route/body-of bl))))
      (is (route/ref-ok? (route/ref-of bl) bl)))
    (testing "the header is inside the address: another header is another object"
      (is (not= (route/address-hex plain) (route/address-hex bl)))
      (is (not= (route/address-hex bl)
                (route/address-hex (route/stamped-blob (b/join [(B [(mod (inc (b/ubyte hdr 0)) 256)]) (b/slice hdr 1 route/HEADER)])
                                                       body [a1])))))
    (testing "header-of: the region of a stamped root, nil for a kind-2 blob"
      (is (= hdr (route/header-of bl)))
      (is (nil? (route/header-of plain))))
    (testing "a header that is not 256 bytes is refused, never padded"
      (is (= :bad-header (type-of (fn [] (route/stamped-blob (B [1 2 3]) body []))))))
    (testing "a kind-3 blob too short for its header and trailer is :bad-trailer"
      (is (= :bad-trailer (type-of (fn [] (route/split (B [9 9 9 0 0 0 0 3])))))))))

(deftest a-record-carries-its-band-as-a-region
  (let [rec (codec/attest {:id "m1" :author "alice"} {:epoch 3 :spec-id (B (repeat 32 5)) :evaluator (B (repeat 16 9))
                                                      :group-root (B (repeat 32 7)) :principal-commit nil})
        enc (codec/encode {:r rec})
        k (some (fn [[k img]] (when (codec/attestation img) k)) (:blocks enc))
        img (get (:blocks enc) k)
        at-band (codec/attest-band (codec/attestation img))
        a1 "000102030405060708090a0b0c0d0e0f"
        bl (route/record-blob img at-band [a1])]
    (testing "image ‖ band ‖ routes ‖ count u32 LE ‖ kind 4, the band beside the image"
      (is (= (+ (b/bcount img) 128 16 4 1) (b/bcount bl)))
      (is (= (B [1 0 0 0 4]) (tail bl 5)))
      (is (= {:kind 4 :header nil :body img :band at-band :routes [a1]} (route/parts bl))))
    (testing "the seal is the record's digest, SHA-256(image ‖ band): the key the encode gave it, never the image's SHA"
      (is (= k (route/seal-hex (route/sealed (route/parts bl)))))
      (is (not= k (route/seal-hex img)))
      (is (route/ref-ok? (route/ref (route/address-hex bl) k) bl)))
    (testing "a band edited is refused by its seal: the address routes the edited blob, the seal never believes it"
      (let [bad (route/record-blob img (b/join [(b/slice at-band 0 20) (b/xor-byte (b/slice at-band 20 21) 1)
                                                (b/slice at-band 21 route/BAND)])
                                   [a1])]
        (is (not (route/ref-ok? (route/ref (route/address-hex bad) k) bad)))
        (is (not= k (route/seal-hex (route/sealed (route/parts bad)))))))
    (testing "the body handed on is the image alone: child-keys reads it by the kind, never the band as slots"
      (is (= (codec/child-keys img) (codec/child-keys (route/body-of bl))))
      (is (= at-band (route/band-of bl)))
      (is (nil? (route/band-of (route/blob img [])))))
    (testing "a VECTOR record — a T-VEC root image of 81 bytes whose band would read as a node's slots — splits by its kind"
      (let [vr (codec/attest [1 2 3] {:epoch 1 :spec-id (B (repeat 32 1)) :evaluator (B (repeat 16 2))})
            ve (codec/encode {:v vr})
            [vk vimg] (some (fn [[k img]] (when (codec/attestation img) [k img])) (:blocks ve))
            vb (route/record-blob vimg (codec/attest-band (codec/attestation vimg)) [])]
        (is (= 81 (b/bcount (route/body-of vb))))
        (is (= (codec/child-keys vimg) (codec/child-keys (route/body-of vb))))
        (is (route/ref-ok? (route/ref (route/address-hex vb) vk) vb))))
    (testing "the band names the attestation back (codec/band-attestation, attest-band's inverse)"
      (is (= (codec/attestation img) (codec/band-attestation at-band)))
      (is (= at-band (codec/attest-band (codec/band-attestation at-band)))))
    (testing "a band that is not 128 bytes is refused, never padded"
      (is (= :bad-band (type-of (fn [] (route/record-blob img (B [1 2 3]) []))))))))

(deftest keys-and-references
  (let [bl (route/blob (B [7 7 7]) [])
        r (route/ref-of bl)]
    (testing "an address is 32 hex, a seal 64, a reference 96 — the length is the discriminator from a v1 key"
      (is (route/address? (route/address-hex bl)))
      (is (route/seal? (route/seal-hex (B [7 7 7]))))
      (is (route/ref? r))
      (is (not (route/address? (str/upper-case (route/address-hex bl)))) "lowercase only")
      (is (not (route/ref? (route/seal-hex (B [7 7 7]))))))
    (testing "a reference is the blob's XXH3-128 then its body's SHA-256"
      (is (= (route/address-hex bl) (route/ref-address r)))
      (is (= (route/seal-hex (B [7 7 7])) (route/ref-seal r)))
      (is (route/ref-ok? r bl))
      (is (not (route/ref-ok? r (route/blob (B [7 7 8]) []))))
      (is (not (route/ref-ok? r (B [7 7 7]))) "a v1 blob answers to no reference"))))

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
  ;; the text's bytes built as a literal (a test's constant), then one binary
  (b/utf8->str (B (-> (vec (repeat 1100 0x61))
                      (assoc 359 0xC2)
                      (patch 360 [0xb8 0x08 0x46 0x74]) (patch 364 hi1)
                      (patch 936 [0xc8 0x9f 0x7e 0xc9]) (patch 940 hi2)))))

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
      (is (= 1129 (b/bcount hb) (b/bcount fb)))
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
        ib (B [9 8 7])
        bl (route/packed-blob (B [1 2 3]) [{:address a1} {:address a2 :inline ib}])
        p (route/parts bl)]
    (testing "body ‖ entries ‖ entries-len u32 ‖ count u32 ‖ 5"
      (is (= 5 (kind-byte bl)))
      (is (= (B [1 2 3]) (:body p)))
      (is (= [a1 a2] (:routes p)))
      (is (= {1 ib} (:inline p))))
    (testing "with no inline entry it is the kind-2 blob"
      (is (= (route/blob (B [1 2 3]) [a1]) (route/packed-blob (B [1 2 3]) [{:address a1}]))))
    (testing "an inline entry keeps its route, and its bytes are believed only against the seal its parent names"
      (let [s0 "aa" s1 (b/hex (route/seal ib))]
        (is (= [[s0 a1] [s1 a2]] (route/learned [s0 s1] (:routes p))))
        (is (= {s1 ib} (route/learned-inline [s0 s1] (:inline p))))
        (is (= :seal-mismatch (type-of (fn [] (route/learned-inline [s0 (b/hex (route/seal (B [1])))] (:inline p))))))))))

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
          kinds (frequencies (map kind-byte blobs))
          values (filter (fn [bl] (= :value (codec/block-kind (route/body-of bl)))) blobs)]
      (testing "the short strings ride inline in a kind-5 parent, and every string keeps its own blob (its route)"
        (is (pos? (get kinds 5 0)))
        (is (= 3 (count values)))))
    (testing "a fresh reader gets the value back, the two short strings from their parent (its inline index), not a GET"
      (let [r (a/remote-atom cfg p)]
        (is (= v (a/deref r)))
        (is (= #{"alice" "hello"} (set (map (fn [[_ bs]] (b/utf8->str (b/slice bs 24 (b/bcount bs)))) @(:inline (.-cfg r))))))))
    (testing "a swap that keeps the inline children (a sibling changes) carries them again, readable after"
      (a/swap! w assoc-in [:m :n] 1)
      (is (= (assoc-in v [:m :n] 1) (a/deref (a/remote-atom cfg p))))
      (a/swap! w assoc :top "t")
      (is (= (-> v (assoc-in [:m :n] 1) (assoc :top "t")) (a/deref (a/remote-atom cfg p)))))))

;; ── binaries end to end (the U2 unit, 2026-12-09) ─────────────────────────────────────────────────────────────────

(deftest a-fetched-blob-is-viewed-where-the-host-put-it
  (testing "a GET answers the host's byte array (:as :bytes); the blob, its body and its trailer's parse are eve.bin
            views of THAT array — no base64, no byte vector, no copy between the store and the believed body"
    (let [body (b/join [(B (range 200)) (b/utf8 "a body, stored and fetched")])
          a1 "000102030405060708090a0b0c0d0e0f"
          bl (route/blob body [a1])
          addr (route/address-hex bl)
          wire (b/host-bytes bl)                       ;; the array the host's GET answers
          answered (atom [])
          p {:request (fn [req]
                        (swap! answered conj req)
                        (cond (str/includes? (:url req) "/presign")
                              {:status 200 :headers {} :body (str "{\"urls\":{\"" addr "\":\"https://store.example/" addr "\"}}")}
                              :else {:status 200 :headers {} :body wire}))
             :sleep (fn [_] nil) :now-ms (fn [] 0) :seed 1}
          cfg {:endpoint "https://broker.example" :domain-id "d1" :api-key "k" :routes (atom {})}
          child (apply str (repeat 64 "c"))             ;; the one seal the body names (its trailer routes it to a1)
          x (route/ref-of bl)
          got (get (r/run p (blobs/fetch-refs cfg [x] (fn [_] [child]))) x)
          run-of (fn [x] (bin/run x))]
      (is (= :bytes (:as (last @answered))) "the GET asks for bytes")
      (is (= body got))
      (is (b/bin? got))
      (is (identical? wire (first (run-of got))) "the believed body views the fetched array itself")
      (is (= 0 (second (run-of got))))
      (let [pp (route/parts (b/as-bin wire))]
        (is (identical? wire (first (run-of (:body pp)))) "a parse's body: a view")
        (is (= [a1] (:routes pp)) "the trailer read in place")
        (is (= a1 (get @(:routes cfg) child)) "its route learned from the trailer")))))

(deftest per-block-parse-address-and-seal
  (testing "1,000 blocks of 4 KB: each parsed (route/parts), addressed (XXH3-128 of the blob) and its seal checked
            (SHA-256 of the body) — the reader's per-block work; the number is printed, no bar yet"
    (let [n 1000
          base (B (map (fn [i] (mod (* i 31) 256)) (range 4096)))
          blobs (mapv (fn [i] (let [body (b/join [(b/u32le i) (b/slice base 4 4096)])]
                                [(route/seal-hex body) (route/blob body ["000102030405060708090a0b0c0d0e0f"])]))
                      (range n))
          t0 (proc/now-ms)
          ok (reduce (fn [acc [sl bl]]
                       (let [pp (route/parts bl)
                             a (route/address-hex bl)]
                         (if (and (= 32 (count a)) (route/seal-ok? sl (route/sealed pp))) (inc acc) acc)))
                     0 blobs)
          ms (- (proc/now-ms) t0)]
      (println (str "per-block-parse-address-and-seal: " n " blocks of 4096 B in " ms " ms ("
                    (/ (double ms) n) " ms a block)"))
      (is (= n ok)))))

;; ── the presign cost of a fetch (the U2 unit's scope addition, 2026-12-09) ─────────────────────────────────────────

(defn- presign-tree
  "{:root ref :kids {seal [child-seal …]} :store {address blob}} — a tree of `levels` levels, `width` children a node,
   each blob's trailer routing its children"
  [levels width]
  (letfn [(node [path depth]
            (let [body (b/utf8 (str "node " (pr-str path)))]
              (if (= depth (dec levels))
                (let [bl (route/blob body [])] {:seal (route/seal-hex body) :blob bl :kids {} :store {(route/address-hex bl) bl}})
                (let [cs (mapv (fn [i] (node (conj path i) (inc depth))) (range width))
                      bl (route/blob body (mapv (fn [c] (route/address-hex (:blob c))) cs))
                      sl (route/seal-hex body)]
                  {:seal sl :blob bl
                   :kids (apply merge {sl (mapv :seal cs)} (map :kids cs))
                   :store (apply merge {(route/address-hex bl) bl} (map :store cs))}))))]
    (let [t (node [] 0)] {:root (route/ref-of (:blob t)) :kids (:kids t) :store (:store t)})))

(defn- presign-broker
  "a fake broker and store over a tree's blobs and a clock (an atom, ms): /presign signs each key to expire ttl s after
   the clock; the store answers 403 \"Request has expired\" past it. Its log: [where what n] — where :critical (the
   platform's :request / :request-all: the caller waits on it) or :background (:request-start), what :presign (n keys)
   or :get; :expired counts a GET of an expired URL, :trips the round trips the caller waited on that carried a presign. With async? false the platform has no :request-start"
  [store clock async?]
  (let [log (atom [])
        trips (atom 0)
        expired (atom 0)
        one (fn [where req]
              (if (str/includes? (:url req) "/presign")
                (let [bd (json/read-str-or-nil (:body req))
                      ks (get bd "keys")
                      exp (+ @clock (* 1000 (get bd "ttl")))]
                  (swap! log conj [where :presign (count ks)])
                  {:status 200 :headers {}
                   :body (json/write-str {"urls" (into {} (map (fn [k] [k (str "https://store.example/" k "?exp=" exp)])) ks)})})
                (let [[_ a exp] (re-find #"/([0-9a-f]+)\?exp=(\d+)" (:url req))]
                  (swap! log conj [where :get 1])
                  (if (< (parse-long exp) @clock)
                    (do (swap! expired inc) {:status 403 :headers {} :body "Request has expired"})
                    {:status 200 :headers {} :body (b/host-bytes (get store a))}))))]
    {:log log :expired expired :trips trips
     :platform (cond-> {:request (fn [req] (when (str/includes? (:url req) "/presign") (swap! trips inc)) (one :critical req))
                        :request-all (fn [reqs]
                                       (when (some (fn [q] (str/includes? (:url q) "/presign")) reqs) (swap! trips inc))
                                       (mapv (fn [q] (one :critical q)) reqs))
                        :sleep (fn [_] nil) :now-ms (fn [] @clock) :seed 1}
                 async? (assoc :request-start (fn [reqs] (let [rs (mapv (fn [q] (one :background q)) reqs)] (fn [] rs)))))}))

(defn- fetch-levels
  "every level of the tree fetched by reference, one round a level (fetch-refs: the root, then each level's children by
   the routes their parents' trailers taught), (between level) run after each round — the caller's adopt; the number of
   levels read"
  [p cfg {:keys [root kids]} between]
  (let [kids-of (fn [body] (get kids (route/seal-hex body) []))]
    (loop [refs [root] n 0]
      (if (empty? refs)
        n
        (let [got (r/run p (blobs/fetch-refs cfg refs kids-of))
              next (vec (mapcat (fn [body] (map (fn [s] (route/ref (blobs/address-of cfg s) s)) (kids-of body))) (vals got)))]
          (between n)
          (recur next (inc n)))))))

(defn- presign-calls [log where] (count (filter (fn [[w what]] (and (= w where) (= what :presign))) log)))

(deftest the-next-rounds-urls-are-presigned-in-the-background
  (testing "a two-level fetch: the second level's URLs were presigned in the background while the first was adopted —
            its critical path sends GETs only"
    (let [clock (atom 1000000)
          t (presign-tree 2 8)
          {:keys [log platform]} (presign-broker (:store t) clock true)
          cfg (blobs/with-routes {:endpoint "https://broker.example" :domain-id "d1" :api-key "k"})
          marks (atom [])]
      (is (= 2 (fetch-levels platform cfg t (fn [_] (swap! marks conj (count @log)) (swap! clock + 50)))))
      (let [level-2 (subvec @log (first @marks))]
        (is (= 1 (presign-calls (subvec @log 0 (first @marks)) :critical)) "the root's URL: the one call in the critical path")
        (is (= 1 (presign-calls (subvec @log 0 (first @marks)) :background)) "the children's: started in the background")
        (is (zero? (presign-calls level-2 :critical)) "the second level presigns nothing while the caller waits")
        (is (= 8 (count (filter (fn [[w what]] (and (= w :critical) (= what :get))) level-2))))))))

(deftest a-url-past-its-expiry-is-never-sent
  (testing "URLs cached and fetched ahead are sent only with URL-MARGIN-MS or more of their life left: a round run after
            the prefetched URLs aged past the margin, or past expiry, signs again — the store never sees an expired URL"
    (doseq [age [(- (* 1000 wire/PRESIGN-TTL) blobs/URL-MARGIN-MS -1)    ;; just inside the margin: signed again
                 (* 2 1000 wire/PRESIGN-TTL)]]                              ;; long expired
      (let [clock (atom 5000000)
            t (presign-tree 2 4)
            {:keys [log expired platform]} (presign-broker (:store t) clock true)
            cfg (blobs/with-routes {:endpoint "https://broker.example" :domain-id "d1" :api-key "k"})
            marks (atom [])]
        (is (= 2 (fetch-levels platform cfg t (fn [_] (swap! marks conj (count @log)) (swap! clock + age)))))
        (is (zero? @expired) "no GET carried an expired URL")
        (is (= 1 (presign-calls (subvec @log (first @marks)) :critical)) "the aged URLs signed again, in one call")
        (is (= 4 (count (filter (fn [[_ what]] (= what :get)) (subvec @log (first @marks))))))))
    (testing "a URL used inside its life is reused: a second read of the same level presigns nothing"
      (let [clock (atom 0)
            t (presign-tree 1 1)
            {:keys [log platform]} (presign-broker (:store t) clock true)
            cfg (blobs/with-routes {:endpoint "https://broker.example" :domain-id "d1" :api-key "k"})]
        (fetch-levels platform cfg t (fn [_] nil))
        (swap! clock + (- (* 1000 wire/PRESIGN-TTL) blobs/URL-MARGIN-MS))
        (fetch-levels platform cfg t (fn [_] nil))
        (is (= 1 (presign-calls @log :critical)) "the second read reuses the first one's URL")
        (swap! clock + 1)
        (fetch-levels platform cfg t (fn [_] nil))
        (is (= 2 (presign-calls @log :critical)) "one ms past the margin: signed again")))))

(deftest presign-requests-of-a-3-level-32-wide-fetch
  (testing "the presign calls a 3-level, 32-wide fetch (1 + 32 + 1,024 blocks) makes, and how many the caller waits on —
            printed; no bar"
    (doseq [[label cache? async?] [["before (no URL cache: each 100 presigned just before its GETs)" false false]
                                   ["after, a platform with :request-start" true true]
                                   ["after, a platform without :request-start" true false]]]
      (let [clock (atom 0)
            t (presign-tree 3 32)
            {:keys [log expired trips platform]} (presign-broker (:store t) clock async?)
            cfg (cond-> (blobs/with-routes {:endpoint "https://broker.example" :domain-id "d1" :api-key "k"})
                  (not cache?) (dissoc :urls))]
        (is (= 3 (fetch-levels platform cfg t (fn [_] nil))))
        (is (zero? @expired))
        (is (= 1057 (count (filter (fn [[_ what]] (= what :get)) @log))))
        (println (str "presign-3x32 " label ": " @trips " round trips waited on, " (presign-calls @log :critical) " calls in them, "
                      (presign-calls @log :background) " in the background; "
                      (reduce + (map last (filter (fn [[_ what]] (= what :presign)) @log))) " keys signed"))))))
