(ns eve.net.wire-test
  "Unit 4.3 (eve/doc/network-atoms/IMPL-PLAN.md §6.3): the broker's wire (eve.net.wire) and the store's blobs
   (eve.net.blobs) as sans-IO steps, run by eve.net.run over a synchronous platform whose :request is an in-process
   production broker — the shapes of VS's test/vs/net_wire_fixtures.vs `production-broker`, from production's
   coordinator.cljs / worker.cljs (WIRE.md §2) — and an object store behind its presigned URLs. Then G1 end to end: a
   value's trunk image (eve.net.snapshot/trunk-bytes), uploaded with the HEAD dedup, fetched by key with the
   address check, decoded equal."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.json :as json]
            [eve.crypto-io :as io]
            [eve.net.sha256 :as sha]
            [eve.net.snapshot :as snap]
            [eve.net.run :as r]
            [eve.net.wire :as wire]
            [eve.net.blobs :as blobs]
            [eve.net.route :as route]
            [eve.net.stand-in :refer [stand-in STORE]]))

(defn- sha-hex
  "the independent model's SHA-256 hex of binary x (eve.net.sha256 computes over a vector of 0..255)"
  [x]
  (sha/sha256-hex (io/ints x "sha-hex")))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"})

(defn- platform [s] {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 0) :seed 7})

(defn- run [s step] (r/run (platform s) step))

(deftest the-atom-routes
  (let [s (stand-in {})]
    (testing "create, then deref an empty atom: a lease, no root"
      (is (= {:status "ok" :epoch 0} (run s (wire/create cfg))))
      (let [d (run s (wire/deref-atom cfg))]
        (is (nil? (:root-key d)))
        (is (= "lease-1" (:lease-id d)))
        (is (= 60 (:lease-ttl d)))))
    (testing "a CAS from nil wins: epoch 1; the row holds the root blob, the count, the retired keys, the graft"
      (is (= {:status "ok" :epoch 1}
             (run s (wire/cas-root cfg {:old-key nil :new-key "aa" :root-blob (b/of-ints [1 2 3]) :root-count 1 :retired-keys ["r1"]
                                        :graft-sha "gg"}))))
      (let [row (get-in @(:state s) [:atoms "a1"])]
        (is (= ["aa" 1 "AQID" 1 ["r1"] "gg"] [(:root_key row) (:epoch row) (:root_blob row) (:root_count row) (:retired row) (:graft_sha row)]))))
    (testing "deref answers the root and its blob as bytes"
      (let [d (run s (wire/deref-atom cfg))]
        (is (= ["aa" (b/of-ints [1 2 3]) 1 1] [(:root-key d) (:root-blob d) (:epoch d) (:root-count d)]))
        (is (b/bin? (:root-blob d)) "a binary, decoded once from the JSON's base64")))
    (testing "a stale CAS is a 409 ANSWER (never a throw): the winner's key, epoch, blob and graft"
      (is (= {:status "conflict" :current-key "aa" :current-epoch 1 :root-blob (b/of-ints [1 2 3]) :skeleton-blob nil :graft-sha "gg"}
             (run s (wire/cas-root cfg {:old-key "stale" :new-key "bb" :root-blob (b/of-ints [9])}))))
      (is (= 1 (:conflicts @(:state s)))))
    (testing "release is best-effort and answers ok; renew on production's Worker is not-found"
      (is (= {:status "ok"} (run s (wire/release-reader cfg "lease-1"))))
      (is (= ["lease-1"] (:released @(:state s))))
      (is (= {:status "not-found"} (run s (wire/renew-lease cfg "lease-2")))))
    (testing "every request carried the bearer key and a JSON body naming the atom"
      (is (every? (fn [[m u req]] (or (not= "POST" m) (str/includes? u "/presign") (str/includes? u "-reader")
                                      (str/includes? u "renew") (= "a1" (get req "atom_id"))))
                  @(:log s))))))

(deftest denied-and-unauthorized
  (let [s (stand-in {:deny (fn [req] (= "secret" (get req "new_key")))})]
    (run s (wire/create cfg))
    (is (= {:status "denied" :reason "spec-write-denied" :detail "Write denied by domain spec" :by nil}
           (run s (wire/cas-root cfg {:old-key nil :new-key "secret"}))))
    (is (nil? (get-in @(:state s) [:atoms "a1" :root_key])) "nothing written")
    (let [e (try (run s (wire/deref-atom (assoc cfg :api-key "wrong"))) nil
                 (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e (ex-data e)))]
      (is (= 401 (:status e)) "a 401 where an answer is required throws, naming the status"))))

(deftest presign-batches
  (let [s (stand-in {})
        ks (mapv (fn [i] (b/hex (b/u32le i))) (range 250))
        urls (run s (wire/presign cfg :read ks))]
    (is (= (set ks) (set (keys urls))))
    (is (every? (fn [[k u]] (str/starts-with? u (str STORE k "?"))) urls))
    (is (= 3 (count (filter (fn [[m u]] (and (= "POST" m) (str/ends-with? u "/presign"))) @(:log s)))) "100 keys a call")))

(deftest a-large-upload-presigns-each-chunk-just-before-it-is-sent
  ;; MEASURED 2026-12-09: the m9k import presigned a channel's thousands of PUTs in one call, and the PUTs sent after
  ;; the 300 s URLs expired answered 403 — each 100 is presigned just before its own requests now
  (let [s (stand-in {})
        bls (into {} (map (fn [i] (let [bl (route/blob (b/u32le i) [])] [(route/address-hex bl) bl]))) (range 250))
        put (run s (blobs/upload-blobs cfg bls))
        runs (reduce (fn [acc [m u]]
                       (cond (and (= "POST" m) (str/ends-with? u "/presign")) (conj acc 0)
                             (#{"PUT" "HEAD" "GET"} m) (conj (pop acc) (inc (peek acc)))
                             :else acc))
                     [0] @(:log s))]
    (is (= (set (keys bls)) (set put)) "every blob PUT")
    (is (= 0 (first runs)) "nothing sent before the first presign")
    (is (= 11 (dec (count runs))) "three presign calls for the HEADs (100 keys a call), eight for the PUTs (one a batch)")
    (is (every? (fn [n] (<= n 100)) runs) "no store request is sent more than one chunk after its URL was signed")
    (is (every? (fn [n] (<= n blobs/PARALLEL)) (drop 4 runs)) "each PUT batch signed just before it is sent")))

(deftest a-value-through-the-store
  (let [s (stand-in {})
        cfg (blobs/with-routes cfg)
        v {:user "ada" :scores [1 2 3 4294967296] :tags #{"x" :y} :nested {:deep [2.5 nil true]} :log '(1 2)}
        img (snap/trunk-bytes v)
        root (sha-hex img)
        blocks {root img}
        stored (route/blob img [])
        addr (route/address-hex stored)]
    (testing "upload: a presigned HEAD each, then a presigned PUT of each missing block — direct to the store, under its
              blob's XXH3-128 address (WIRE.md §5: the body ‖ its route trailer)"
      (is (= [addr] (run s (blobs/upload-blocks cfg blocks))))
      (is (= {addr stored} @(:store s)))
      (is (= addr (blobs/address-of cfg root)) "the route index learned the seal's address")
      (is (every? (fn [e] (or (not (#{"PUT" "HEAD" "GET"} (first e))) (= 32 (count (second e))))) @(:log s))
          "every store request is keyed by a bare 32-hex address (never /blob/<sha>)"))
    (testing "a second upload of the same value PUTs nothing (the HEAD dedup)"
      (is (= [] (run s (blobs/upload-blocks cfg blocks)))))
    (testing "fetch by seal, routed to its address, each checked against its seal, decodes equal"
      (let [got (run s (blobs/fetch-blocks cfg (keys blocks)))]
        (is (= blocks got))
        (is (= v (snap/trunk-value (get got root))))))
    (testing "a blob served with one byte flipped throws naming its address"
      (let [bad (b/join [(b/xor-byte (b/slice stored 0 1) 1) (b/slice stored 1 (b/bcount stored))])
            t (stand-in {:tamper {addr bad}})]
        (reset! (:store t) {addr stored})
        (is (str/includes? (try (run t (blobs/fetch-blocks cfg [root])) "no throw"
                                (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e (ex-message e)))
                           (str "asked for " addr)))))))

(defn- flapping
  "a platform over stand-in s whose /create is intercepted: fail-resp answers the first n create
   calls, the real broker the rest; sleeps are recorded in :sleeps, never taken"
  [s fail-resp n]
  (let [real (:request s)
        attempts (atom 0)
        sleeps (atom [])]
    {:platform {:request (fn [req]
                           (if (and (= "POST" (:method req)) (str/ends-with? (:url req) "/create"))
                             (let [a (swap! attempts inc)]
                               (if (<= a n) fail-resp (real req)))
                             (real req)))
                :sleep (fn [ms] (swap! sleeps conj ms)) :now-ms (fn [] 0) :seed 7}
     :attempts attempts :sleeps sleeps}))

(deftest create-retries-a-booting-gateway
  (testing "503s, then up: create joins inside the window, backing off between attempts"
    (let [s (stand-in {})
          {:keys [platform attempts sleeps]} (flapping s {:status 503 :body "the gateway is not up yet"} 3)]
      (is (= {:status "ok" :epoch 0} (r/run platform (wire/create cfg))))
      (is (= 4 @attempts))
      (is (= 3 (count @sleeps)))
      (is (every? (fn [ms] (<= 0 ms (* 1.5 wire/CREATE-BACKOFF-CAP-MS))) @sleeps))))
  (testing "connection failures, then up: the same"
    (let [s (stand-in {})
          {:keys [platform attempts]} (flapping s {:error "connection refused"} 2)]
      (is (= {:status "ok" :epoch 0} (r/run platform (wire/create cfg))))
      (is (= 3 @attempts))))
  (testing "a gateway that never comes up: bounded — CREATE-MAX-ATTEMPTS attempts, then a throw naming them"
    (let [s (stand-in {})
          {:keys [platform attempts sleeps]} (flapping s {:status 503 :body "the gateway is not up yet"} 1000)
          e (try (r/run platform (wire/create cfg)) nil
                 (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e e))]
      (is (= wire/CREATE-MAX-ATTEMPTS @attempts))
      (is (= (dec wire/CREATE-MAX-ATTEMPTS) (count @sleeps)))
      (is (= wire/CREATE-MAX-ATTEMPTS (:attempts (ex-data e))))))
  (testing "a 401 is not retried: an answer about the request throws on the first attempt, as before"
    (let [s (stand-in {})
          {:keys [platform attempts]} (flapping s {:status 401 :body "unauthorized"} 1000)
          e (try (r/run platform (wire/create cfg)) nil
                 (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e e))]
      (is (= 1 @attempts))
      (is (= 401 (:status (ex-data e)))))))

(deftest requests-go-out-together
  (testing "with :request-all, the presigned HEADs, PUTs and GETs go out PARALLEL at a time (ADAPTERS.md §4.2): every
            block uploaded, every block fetched back, the value equal"
    (let [s (stand-in {})
          batches (atom [])
          p {:request (:request s)
             :request-all (fn [reqs] (swap! batches conj (mapv :method reqs)) (mapv (:request s) reqs))
             :sleep (fn [_] nil) :now-ms (fn [] 0) :seed 7}
          v (vec (for [i (range 70)] {:i i :s (str "v" i)}))
          cfg (blobs/with-routes cfg)
          {:keys [root set-root? blocks]} (codec/encode v)]
      (is (< 64 (count blocks)) "enough blocks for three batches")
      (let [put (r/run p (blobs/upload-blocks cfg blocks))]
        (is (= (set (map (fn [k] (blobs/address-of cfg k)) (keys blocks))) (set put)))
        (is (= (count blocks) (count put)) "one stored blob for each block"))
      (let [heads (filter (fn [b] (= "HEAD" (first b))) @batches)
            puts (filter (fn [b] (= "PUT" (first b))) @batches)]
        (is (= (count blocks) (reduce + (map count heads))) "a HEAD for every block")
        (is (= (count blocks) (reduce + (map count puts))) "a PUT for every block")
        (is (= blobs/PARALLEL (count (first heads))) "a full batch")
        (is (every? (fn [b] (<= (count b) blobs/PARALLEL)) @batches) "never wider than PARALLEL"))
      (reset! batches [])
      (let [got (r/run p (blobs/fetch-blocks cfg (keys blocks)))
            ;; a round's read URLs are presigned in one requests step too (blobs' get-round, the read-URL cache): its
            ;; batch is the presign calls (POST), apart from the GETs
            gets (filter (fn [b] (= "GET" (first b))) @batches)]
        (is (= v (codec/decode root set-root? got)))
        (is (= (count (remove (fn [k] (blobs/inline-of cfg k)) (keys blocks))) (reduce + (map count gets)))
            "a GET for every block its parent does not carry inline (WIRE.md §7 kind 5)")
        (is (< (reduce + (map count gets)) (count blocks)) "the small strings came inside their parent")
        (is (every? (fn [b] (or (every? #{"GET"} b) (every? #{"POST"} b))) @batches)
            "a batch is GETs only, or the round's presign calls only")
        (is (every? (fn [b] (<= (count b) blobs/PARALLEL)) gets) "never wider than PARALLEL")))))
