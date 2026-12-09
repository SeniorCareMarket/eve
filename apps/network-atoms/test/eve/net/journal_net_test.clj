(ns eve.net.journal-net-test
  "doc/network-atoms/JOURNAL-AND-NTM.md §2, J1–J10, run on the network: a store, a broker and peers as separate OS
   processes over real HTTP (eve.net.journal-net's roles) — the broker eve.net.broker (passive; its rows in an eve disk
   atom), the store eve.net.store (its blobs one file per key: the disk stand-in for Tigris), the peers eve.net.atom on
   babashka and, when JN_JVM_CP names a JVM classpath, on the JVM. Nothing is simulated: every block a peer reads it
   GETs from the store by a presigned URL and checks against its key; every root it writes it CASes on the broker.

     bb -cp <bb roots>:test:apps/network-atoms/test -m eve.runner.bb-main test eve.net.journal-net-test

   Each row prints one line `JN <row> PASS|FAIL …` with its measurement. JN_TMP (default /tmp) holds the runs."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [eve.net.atom :as na]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.graft :as graft]
            [eve.net.json :as json]
            [eve.net.platform :as platform]
            [eve.net.route :as route]
            [eve.net.run :as r]
            [eve.net.snapshot :as snap]
            [eve.net.wire :as wire]
            [eve.http :as http]
            [eve.crypto :as prim]))

;; ── processes ───────────────────────────────────────────────────────────────────────────────────────────────────

(def here (.getCanonicalPath (io/file ".")))

(defn- bb-cp []
  (str/join ":" (map (fn [p] (.getCanonicalPath (io/file here p)))
                     (concat ["src"] (:bb (edn/read-string (slurp (io/file here "hosts.edn"))))
                             ["test" "apps/network-atoms/test"]))))

(defn- jvm-cp [] (some-> (System/getenv "JN_JVM_CP") str/trim not-empty))

(defn broker-host [] (if (jvm-cp) :jvm :bb))

(def ^:dynamic *main* "the namespace whose -main the spawned roles run" "eve.net.journal-net")

(defn- cmd [host role args]
  (case host
    :bb (concat ["bb" "-cp" (bb-cp) "-m" *main* role] args)
    :jvm (concat ["java" "--add-opens" "java.base/java.lang=ALL-UNNAMED" "--enable-native-access=ALL-UNNAMED"
                  "-cp" (jvm-cp) "clojure.main" "-m" *main* role] args)))

(def ^:private procs (atom []))

(def ^:dynamic *env* "extra environment for the processes spawned" {})

(defn spawn
  "a role started on host: {:proc :lines (an atom of its stdout's EDN lines) :err (its stderr file)}"
  [dir host role & args]
  (let [err (io/file dir (str role "-" (System/nanoTime) ".err"))
        pb (doto (ProcessBuilder. ^java.util.List (vec (map str (cmd host role args))))
             (.directory (io/file here))
             (.redirectError err))
        _ (doseq [[k v] *env*] (.put (.environment pb) k v))
        p (.start pb)
        lines (atom [])
        rd (io/reader (.getInputStream p))]
    (swap! procs conj p)
    (future (loop [] (when-let [l (.readLine ^java.io.BufferedReader rd)]
                       (swap! lines conj (let [x (try (edn/read-string l) (catch Exception _ nil))] (if (map? x) x {:raw l})))
                       (recur))))
    {:proc p :lines lines :err err :host host :role role}))

(defn wait-for
  "the first of p's lines matching pred, waiting up to ms; throws with p's stderr when it does not come"
  [p pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (first (filter pred @(:lines p)))
          (if (or (> (System/currentTimeMillis) deadline)
                  (and (not (.isAlive ^Process (:proc p))) (not (first (filter pred @(:lines p))))))
            (do (Thread/sleep 200)
                (or (first (filter pred @(:lines p)))
                    (throw (ex-info (str "no line from " (name (:host p)) " " (:role p) "; stderr: "
                                         (let [s (slurp (:err p))] (subs s (max 0 (- (count s) 2000)))))
                                    {:lines @(:lines p)}))))
            (do (Thread/sleep 50) (recur)))))))

(defn kill-9! [p] (.destroyForcibly ^Process (:proc p)) (.waitFor ^Process (:proc p)))

(defn exit-of [p ms]
  (when (.waitFor ^Process (:proc p) ms java.util.concurrent.TimeUnit/MILLISECONDS) (.exitValue ^Process (:proc p))))

(defn kill-all! [] (doseq [p @procs] (.destroyForcibly ^Process p)) (reset! procs []))

(defn fresh-dir [nm]
  (let [d (io/file (or (System/getenv "JN_TMP") "/tmp") (str "jn-" nm "-" (System/currentTimeMillis)))]
    (.mkdirs d) (.getCanonicalPath d)))

(defn report [row pass? & kvs] (println (str "JN " row " " (if pass? "PASS" "FAIL") " " (pr-str (apply array-map kvs)))) (flush))

;; ── a network: store + broker ───────────────────────────────────────────────────────────────────────────────────

(defn net!
  "a store and a broker (bb processes) over dir: {:dir :store :broker :endpoint :store-url :key :secret}"
  ([dir] (net! dir {}))
  ([dir {:keys [ttl] :or {ttl 60}}]
   (let [secret (str (random-uuid)) k (str "k-" (random-uuid))
         s (spawn dir :bb "store" (str dir "/store") secret)
         sp (:port (wait-for s :ready 30000))
         store-url (str "http://127.0.0.1:" sp "/blobs/")
         ;; the broker on the JVM when there is one: eve's disk atom on babashka spends seconds per swap on a row whose
         ;; skeleton blob is a few KB (a long string inside a nested map — measured, JOURNAL-AND-NTM.md §5)
         bk (spawn dir (broker-host) "broker" dir store-url secret k (str ttl) "0")
         bp (:port (wait-for bk :ready 120000))]
     {:dir dir :store s :broker bk :endpoint (str "http://127.0.0.1:" bp) :store-url store-url :key k :secret secret
      :ttl ttl})))

(defn cfg-of [net aid] {:endpoint (:endpoint net) :domain-id "jn" :atom-id aid :api-key (:key net)})

(defn plat [] (platform/platform))

(defn create! [net aid] (r/run (plat) (wire/create (cfg-of net aid))))

(defn broker-state [net]
  (json/read-str-or-nil (:body (http/request {:method "GET" :url (str (:endpoint net) "/debug/state") :headers {}}))))

(defn store-keys [net] (set (remove (fn [n] (str/ends-with? n ".tmp")) (map (fn [^java.io.File f] (.getName f)) (.listFiles (io/file (:dir net) "store"))))))

(defn store-seals
  "{seal address} of the blobs the store holds. THE V2 WIRE (WIRE.md §7, 2026-12-07): a blob is stored under its
   ADDRESS (XXH3-128 of the whole blob, the store's file name) and names a block by its SEAL (SHA-256 of its body) —
   the key a fetched tree's blocks are cached under, and a root's or graft's reference's second half"
  [net]
  (into {} (map (fn [a] [(route/seal-hex (route/sealed (route/parts (b/from-b64 (slurp (io/file (:dir net) "store" a)))))) a]))
        (store-keys net)))

(defn row [net aid]
  (let [dr (r/run (plat) (wire/deref-atom (cfg-of net aid)))]
    (r/run (plat) (wire/release-reader (cfg-of net aid) (:lease-id dr)))
    dr))

(defn fetch-tree
  "{:value :blocks (key → image)} of a root blob: every block its collections reach GOT from the store (presigned; each
   checked against its key), with an empty cache"
  [net aid blob]
  (let [{:keys [value cache]} (r/run (plat) (na/value-step (cfg-of net aid) blob {}))]
    {:value value :blocks cache}))

(defn peers!
  "n peers, M commits each, hosts cycled; {:procs :logs}"
  [net aid hosts n m & [stops]]
  (let [ps (mapv (fn [i]
                   (let [host (nth hosts (mod i (count hosts)))
                         log (str (:dir net) "/peer-" i ".log")]
                     (apply spawn (:dir net) host "peer" (:endpoint net) (:key net) aid (str "p" i) (str m) log
                            (when-let [s (get stops i)] [s]))))
                 (range n))]
    {:procs ps :logs (mapv (fn [i] (str (:dir net) "/peer-" i ".log")) (range n))}))

(defn acked [logs]
  (vec (mapcat (fn [f] (if (.exists (io/file f)) (map edn/read-string (str/split-lines (slurp f))) [])) logs)))

(defn hosts [] (if (jvm-cp) [:bb :jvm] [:bb]))

(defn consistent?
  "the value's own invariants: every commit added one to :n, one [peer seq] to :hist and set its peer's :per to seq"
  [v]
  (let [h (:hist v)]
    (and (= (:n v) (count h))
         (= (:n v) (reduce + 0 (vals (:per v))))
         (every? (fn [[p s]] (<= s (get (:per v) p 0))) h)
         (= (count h) (count (distinct h))))))

;; ── J1 · J2 · J3 · J9: N peers × M increments, a reader racing them ─────────────────────────────────────────────

(deftest j1-j2-j3-j9-contention
  (let [dir (fresh-dir "j1")
        net (net! dir)
        aid "counter"
        _ (create! net aid)
        hs (hosts) n 4 m 25
        reads (atom []) stop (atom false)
        reader (future (let [ra (na/remote-atom (cfg-of net aid) (plat))]
                         (loop [] (when-not @stop
                                    (let [v (try (na/deref ra) (catch Exception e {:error (ex-message e)}))
                                          e (:epoch @(.-state ra))]
                                      (swap! reads conj [e v]))
                                    (recur)))
                         (na/release! ra)))
        {:keys [procs logs]} (peers! net aid hs n m)
        exits (mapv (fn [p] (exit-of p 600000)) procs)
        _ (reset! stop true)
        _ @reader
        st (broker-state net)
        dr (row net aid)
        {:keys [value blocks]} (fetch-tree net aid (:root-blob dr))
        lines (acked logs)]
    (try
      (testing "J1: N peers × M (swap! a update :n inc) across hosts → final :n = N·M; every 409 retried"
        (let [ok (and (every? #{0} exits) (= (* n m) (:n value)) (= (* n m) (count lines)) (pos? (get st "conflicts")))]
          (report "J1" ok :peers n :m m :hosts hs :final-n (:n value) :acked (count lines) :conflicts (get st "conflicts") :exits exits)
          (is (every? #{0} exits))
          (is (= (* n m) (:n value)))
          (is (= (* n m) (count lines)))
          (is (pos? (get st "conflicts")) "the run contended")))
      (testing "J2: happens-before — a commit that read epoch r's root lands at r + 1; the epochs are 1..N·M, each once"
        (let [bad (remove (fn [{:keys [read n epoch]}] (and (= n (inc read)) (= epoch n))) lines)
              es (sort (map :epoch lines))
              ok (and (empty? bad) (= es (range 1 (inc (* n m)))) (= (* n m) (:epoch dr)))]
          (report "J2" ok :commits (count lines) :violations (count bad) :epochs-1..N·M (= es (range 1 (inc (* n m)))) :row-epoch (:epoch dr))
          (is (empty? bad) (pr-str (take 3 bad)))
          (is (= es (range 1 (inc (* n m)))))))
      (testing "J9: a reader racing the writers sees exactly one epoch's value: its invariants hold, and its :n is its epoch"
        (let [rs @reads
              errs (filter (fn [[_ v]] (:error v)) rs)
              torn (remove (fn [[e v]] (or (:error v) (and (consistent? (if (empty? v) {:n 0 :hist [] :per {}} v))
                                                             (= e (or (:n v) 0)))))
                           rs)
              ok (and (seq rs) (empty? torn) (empty? errs))]
          (report "J9" ok :reads (count rs) :distinct-epochs (count (distinct (map first rs))) :torn (count torn) :errors (count errs)
                  :first-error (some-> (first errs) second :error))
          (is (seq rs))
          (is (empty? torn) (pr-str (take 2 torn)))
          (is (empty? errs) (pr-str (take 2 errs)))))
      (testing "J3: after J1 the store holds exactly the blocks the root reaches, its root and graft blobs, and the retired
                keys not yet collected"
        (let [reach (set (keys blocks))
              ;; by seal: the blocks' cache keys, the root's and the graft's references' seals; the queue's addresses
              live (conj reach (route/ref-seal (:root-key dr)) (route/ref-seal (:graft-sha dr)))
              by-seal (store-seals net)
              queued-addrs (set (get (broker-state net) "retiring"))
              queued (set (keep (fn [[sl a]] (when (contains? queued-addrs a) sl)) by-seal))
              held (set (keys by-seal))
              leaked (set/difference held live queued)
              missing (set/difference live held)
              ok (and (empty? leaked) (empty? missing))]
          (report "J3" ok :store (count held) :reachable (count reach) :queued (count queued) :leaked (count leaked) :missing (count missing))
          (is (zero? (count missing)) "every block the root reaches is held")
          (is (zero? (count leaked)) "nothing unreachable is kept")))
      (finally (kill-all!)))))

;; ── J4: a reader leasing an old epoch walks its whole value while writers churn ─────────────────────────────────

(deftest j4-leased-epoch-survives-churn
  (let [dir (fresh-dir "j4")
        net (net! dir)
        aid "churn"
        cfg (cfg-of net aid)
        _ (create! net aid)
        seed (na/remote-atom cfg (plat))
        _ (na/swap! seed (fn [_] {:n 0 :per (into {} (map (fn [i] [(str "s" i) i])) (range 40)) :hist (vec (map (fn [i] ["seed" i]) (range 100))) :pad (vec (range 300)) :m (into {} (map (fn [i] [i (str "v" i)])) (range 100))}))
        _ (na/release! seed)
        held (r/run (plat) (wire/deref-atom cfg))
        old-blob (:root-blob held)
        old-reach (set (keys (:blocks (fetch-tree net aid old-blob))))
        hs (hosts)
        {:keys [procs]} (peers! net aid hs 3 10)
        exits (mapv (fn [p] (exit-of p 600000)) procs)
        now (row net aid)
        now-tree (fetch-tree net aid (:root-blob now))
        new-reach (set (keys (:blocks now-tree)))
        only-old (set/difference old-reach new-reach)
        walk (try {:value (:value (fetch-tree net aid old-blob))} (catch Exception e {:error (ex-message e)}))
        held-store (set (keys (store-seals net)))
        kept-under-lease (set/subset? only-old held-store)
        _ (r/run (plat) (wire/release-reader cfg (:lease-id held)))
        _ (row net aid)                                       ;; a request: the broker's tick collects what is now free
        after (set (keys (store-seals net)))
        collected (set/difference only-old after)]
    (try
      (let [ok (and (every? #{0} exits) (nil? (:error walk)) (= 30 (:n (:value now-tree))) (= 0 (:n (:value walk)))
                    (seq only-old) kept-under-lease (= only-old collected))]
        (report "J4" ok :leased-epoch (:epoch held) :epoch-after-churn (:epoch now) :old-blocks (count old-reach)
                :old-only-blocks (count only-old) :walk (if (:error walk) (:error walk) :every-GET-answered)
                :kept-while-leased kept-under-lease :collected-after-release (count collected) :exits exits)
        (is (every? #{0} exits))
        (is (= 30 (:n (:value now-tree))) "every churn commit landed")
        (is (nil? (:error walk)) (:error walk))
        (is (seq only-old) "the churn retired blocks of the leased root")
        (is kept-under-lease "nothing the leased root reaches was collected while the lease held")
        (is (= only-old collected) "released, the old-only blocks are collected"))
      (finally (kill-all!)))))

;; ── J10: the graft is the region ────────────────────────────────────────────────────────────────────────────────

(defn- pruned-diff
  "FORMAT.md §2.9's walk, over blocks fetched from the store: both trees level by level from their roots, a block both
   name at a level entered by neither; [branch retired]"
  [kids old-roots new-roots]
  (loop [nl (set new-roots) ol (set old-roots) bs #{} rs #{}]
    (let [same (set/intersection nl ol) nl (set/difference nl same) ol (set/difference ol same)]
      (if (and (empty? nl) (empty? ol))
        [(set/difference bs rs) (set/difference rs bs)]
        (recur (set (mapcat kids nl)) (set (mapcat kids ol)) (into bs nl) (into rs ol))))))

(deftest j10-graft-is-the-region
  (let [dir (fresh-dir "j10")
        net (net! dir)
        aid "region"
        cfg (cfg-of net aid)
        _ (create! net aid)
        ra (na/remote-atom cfg (plat))
        script [[:seed (fn [_] {:m (into {} (map (fn [i] [(keyword (str "k" i)) i])) (range 40)) :v (vec (range 40)) :s #{"a" "b" "c"} :x 1})]
                [:assoc-in (fn [v] (assoc-in v [:m :k3] {:deep [1 2 3]}))]
                [:grow-vec-past-32 (fn [v] (update v :v into (range 40 100)))]
                [:grow-vec-past-1024 (fn [v] (update v :v into (range 100 1100)))]
                [:set-entry (fn [v] (update v :v assoc 5 :five))]
                [:dissoc (fn [v] (dissoc v :s))]
                [:nested-map (fn [v] (assoc v :n2 {:a {:b {:c (vec (range 50))}}}))]
                [:pop (fn [v] (update v :v pop))]
                [:scalar-for-coll (fn [v] (assoc v :v 7))]
                [:replace-all (fn [_] {:fresh (into #{} (range 200))})]]
        results
        (vec
         (for [[nm f] script]
           (let [before (row net aid)
                 ;; (the old tree read before the swap: once it lands, the blocks it retires are collected)
                 oldt (fetch-tree net aid (:root-blob before))
                 _ (na/swap! ra f)
                 after (row net aid)
                 ls (na/last-swap ra)
                 newt (fetch-tree net aid (:root-blob after))
                 imgs (merge (:blocks oldt) (:blocks newt))
                 kids (fn [k] (if-let [i (get imgs k)] (codec/child-keys i) []))
                 [b r] (pruned-diff kids (snap/root-keys (:root-blob before)) (snap/root-keys (:root-blob after)))
                 ;; the graft is fetched by its reference (address ‖ seal): its body is the GRFT record
                 gbody (get (r/run (plat) (eve.net.blobs/fetch-refs cfg [(:graft-sha after)] (fn [_] []))) (:graft-sha after))
                 g (graft/decode gbody)
                 ro (set (keys (:blocks oldt))) rn (set (keys (:blocks newt)))]
             {:swap nm
              :branch= (= b (set (:branch ls)) (set (:branch g)))
              :retired= (= r (set (:retired ls)) (set (:retired g)))
              ;; a graft names its roots by seal; the row names them by reference
              :roots= (and (= (:new-root g) (route/ref-seal (:root-key after)))
                           (= (:old-root g) (if (:root-key before) (route/ref-seal (:root-key before)) (apply str (repeat 64 "0")))))
              :reclaimed=tally (= (set (:reclaimed ls)) (set/difference ro rn))
              :new-in-branch (set/subset? (set/difference rn ro) b)
              :gone-in-retired (set/subset? (set/difference ro rn) r)
              :branch (count b) :retired (count r)})))
        bad (remove (fn [x] (every? true? (vals (select-keys x [:branch= :retired= :roots= :reclaimed=tally :new-in-branch :gone-in-retired])))) results)]
    (try
      (report "J10" (empty? bad) :swaps (count results) :mismatched (mapv :swap bad)
              :branch-retired-sizes (mapv (juxt :swap :branch :retired) results))
      (is (empty? bad) (pr-str bad))
      (finally (na/release! ra) (kill-all!)))))

;; ── J4 (revival): a block a commit retires and the next brings back is never freed under the root that names it ─

(deftest j4-revived-block-is-not-freed
  (let [dir (fresh-dir "j4r")
        net (net! dir)
        aid "toggle"
        _ (create! net aid)
        stop (atom false) checks (atom 0) holes (atom [])
        reader (future (loop []
                         (when-not @stop
                           (let [dr (try (row net aid) (catch Exception _ nil))]
                             (when (and dr (:root-blob dr))
                               (try (fetch-tree net aid (:root-blob dr)) (swap! checks inc)
                                    (catch Exception e
                                      ;; a block missing under the CURRENT root: re-read the row, so a root that moved on
                                      ;; between the deref and the GETs is not counted
                                      (when (= (:root-key dr) (:root-key (row net aid)))
                                        (swap! holes conj [(:epoch dr) (ex-message e)]))))))
                           (recur))))
        {:keys [procs]} (binding [*env* {"JN_TOGGLE" "1"}] (peers! net aid (hosts) 4 25))
        exits (mapv (fn [p] (exit-of p 600000)) procs)
        _ (reset! stop true) _ @reader
        dr (row net aid)
        final (try {:value (:value (fetch-tree net aid (:root-blob dr)))} (catch Exception e {:error (ex-message e)}))
        collected (count (str/split-lines (slurp (io/file dir "collected.log"))))]
    (try
      (let [ok (and (every? #{0} exits) (empty? @holes) (nil? (:error final)) (= 100 (:n (:value final))))]
        (report "J4-revival" ok :commits (:epoch dr) :root-walks @checks :holes (count @holes) :first-hole (first @holes)
                :final (or (:error final) :every-GET-answered) :collected collected :exits exits)
        (is (every? #{0} exits))
        (is (empty? @holes) (pr-str (first @holes)))
        (is (nil? (:error final)) (:error final)))
      (finally (kill-all!)))))

;; ── J5: kill -9 of a writer at each step ────────────────────────────────────────────────────────────────────────

(defn- j5-case [step]
  (let [dir (fresh-dir (str "j5-" step))
        net (net! dir)
        aid "crash"
        _ (create! net aid)
        k 5
        {:keys [procs logs]} (peers! net aid (hosts) 3 12 {0 (str step ":" k)})
        victim (first procs)
        stopped (wait-for victim :stopped 300000)
        _ (kill-9! victim)
        exits (mapv (fn [p] (exit-of p 600000)) (rest procs))
        dr (row net aid)
        tree (try (fetch-tree net aid (:root-blob dr)) (catch Exception e {:error (ex-message e)}))
        v (:value tree)
        lines (acked logs)
        lost (remove (fn [{:keys [p seq]}] (and (<= seq (get-in v [:per p] 0)) (some #{[p seq]} (:hist v)))) lines)
        in-flight (boolean (some #{["p0" k]} (:hist v)))
        ok (and (every? #{0} exits) (nil? (:error tree)) (empty? lost) (consistent? v)
                (= (count (:hist v)) (+ (count lines) (if in-flight 1 0))))]
    (report (str "J5-" step) ok :stopped-at stopped :acked (count lines) :final-n (:n v) :lost-acked (count lost)
            :in-flight-landed in-flight :root-walk (or (:error tree) :every-GET-answered) :exits exits)
    (is (every? #{0} exits))
    (is (nil? (:error tree)) (:error tree))
    (is (empty? lost) (pr-str (take 3 lost)))
    (is (consistent? v))
    (kill-all!)))

(deftest j5-kill-9-at-each-step
  (try (doseq [s ["put" "cas" "ack"]] (testing s (j5-case s)))
       (finally (kill-all!))))

;; ── J6: a broker restart (kill -9) mid-run loses no acknowledged commit ─────────────────────────────────────────

(deftest j6-broker-restart
  (let [dir (fresh-dir "j6")
        net (net! dir)
        aid "restart"
        _ (create! net aid)
        port (last (str/split (:endpoint net) #":"))
        {:keys [procs logs]} (peers! net aid (hosts) 3 30)
        commits (io/file dir "commits.log")
        _ (loop [] (when (< (if (.exists commits) (count (str/split-lines (slurp commits))) 0) 25) (Thread/sleep 50) (recur)))
        at (count (str/split-lines (slurp commits)))
        _ (kill-9! (:broker net))
        b2 (spawn dir (broker-host) "broker" dir (:store-url net) (:secret net) (:key net) "60" port)
        _ (wait-for b2 :ready 120000)
        exits (mapv (fn [p] (exit-of p 600000)) procs)
        dr (row net aid)
        tree (try (fetch-tree net aid (:root-blob dr)) (catch Exception e {:error (ex-message e)}))
        v (:value tree)
        lines (acked logs)
        lost (remove (fn [{:keys [p seq]}] (and (<= seq (get-in v [:per p] 0)) (some #{[p seq]} (:hist v)))) lines)
        ok (and (every? #{0} exits) (nil? (:error tree)) (empty? lost) (consistent? v) (= 90 (:n v) (count lines))
                (= 90 (:epoch dr)))]
    (try
      (report "J6" ok :killed-after-commits at :final-n (:n v) :acked (count lines) :row-epoch (:epoch dr)
              :lost-acked (count lost) :root-walk (or (:error tree) :every-GET-answered) :exits exits)
      (is (every? #{0} exits))
      (is (= 90 (:n v)))
      (is (= 90 (:epoch dr)) "the epoch continues across the restart: one commit, one epoch")
      (is (empty? lost))
      (is (consistent? v))
      (finally (kill-all!)))))

;; ── J7: torn or hostile writes are refused ──────────────────────────────────────────────────────────────────────

(defn- readers-of
  "what a fresh reader answers on each host — the driver itself and a spawned process per host"
  [net aid]
  (into [[:driver (try (let [ra (na/remote-atom (cfg-of net aid) (plat)) v (na/deref ra)] (na/release! ra) {:read :ok :value v})
                       (catch Exception e {:read :error :msg (ex-message e)}))]]
        (map (fn [h] (let [p (spawn (:dir net) h "read" (:endpoint net) (:key net) aid)] [h (wait-for p :read 120000)])))
        (hosts)))

(deftest j7-torn-or-hostile
  (let [dir (fresh-dir "j7")
        net (net! dir)
        cfg-a (cfg-of net "j7a")]
    (try
      (testing "a block whose bytes do not hash to its key is refused by every reader"
        (create! net "j7a")
        (let [ra (na/remote-atom cfg-a (plat))
              _ (na/swap! ra (fn [_] {:n 1 :hist (vec (range 100))}))
              _ (na/release! ra)
              dr (row net "j7a")
              blk (first (sort (keys (:blocks (fetch-tree net "j7a" (:root-blob dr))))))
              ;; the block's blob is stored under its address (the v2 wire): the store file a hostile writer overwrites
              addr (get (store-seals net) blk)
              ;; a hostile writer PUTs other bytes under the block's address (the store, like S3, stores what it is sent)
              put! (fn [bs] (let [u (get (r/run (plat) (wire/presign cfg-a :write [addr])) addr)]
                              (:status (http/request {:method "PUT" :url u :headers {} :body (b/to-b64 bs) :body-as :b64}))))
              good (b/from-b64 (slurp (io/file dir "store" addr)))
              last-i (dec (b/bcount good))
              torn (b/generate (b/bcount good) (fn [i] (if (= i last-i) (bit-xor 1 (b/ubyte good i)) (b/ubyte good i))))
              put-status (put! torn)
              rs (readers-of net "j7a")
              ok (and (= 200 put-status)
                      (every? (fn [[_ r]] (and (= :error (:read r)) (str/includes? (str (:msg r)) "mismatch"))) rs))]
          (put! good)
          (report "J7-tampered-block" ok :hostile-put put-status :readers (mapv (fn [[h r]] [h (:read r) (some-> (:msg r) (subs 0 (min 60 (count (:msg r)))))]) rs))
          (is ok)))
      (testing "a cas-root whose root blob does not hash to new_key is refused by every reader"
        (create! net "j7b")
        (let [cfg (cfg-of net "j7b")
              real (snap/snapshot {:n 1000})
              other (snap/snapshot {:n 999})
              res (r/run (plat) (wire/cas-root cfg {:old-key nil :new-key (:key other) :root-blob (:blob real)}))
              rs (readers-of net "j7b")
              ok (every? (fn [[_ r]] (= :error (:read r))) rs)]
          (report "J7-root-blob-not-its-key" ok :cas (:status res) :readers (mapv (fn [[h r]] [h (:read r) (or (some-> (:msg r) (subs 0 (min 60 (count (:msg r))))) (:value r))]) rs))
          (is ok)))
      (testing "a cas-root whose root names a block absent from the store is caught by the first reader"
        (create! net "j7c")
        (let [cfg (cfg-of net "j7c")
              {:keys [blob key]} (snap/snapshot {:x (vec (map (fn [i] (str "absent-" (random-uuid) "-" i)) (range 100)))})
              res (r/run (plat) (wire/cas-root cfg {:old-key nil :new-key key :root-blob blob}))
              rs (readers-of net "j7c")
              ok (every? (fn [[_ r]] (= :error (:read r))) rs)]
          (report "J7-absent-block" ok :cas (:status res) :readers (mapv (fn [[h r]] [h (:read r) (or (some-> (:msg r) (subs 0 (min 60 (count (:msg r))))) (:value r))]) rs))
          (is ok)))
      (testing "a cas-root whose new_key names a blob absent from the store (no root blob carried) is caught by the first reader"
        (create! net "j7d")
        (let [cfg (cfg-of net "j7d")
              k (b/hex (prim/sha256 (b/utf8 "absent")))
              res (r/run (plat) (wire/cas-root cfg {:old-key nil :new-key k}))
              rs (readers-of net "j7d")
              ok (every? (fn [[_ r]] (= :error (:read r))) rs)]
          (report "J7-absent-root" ok :cas (:status res) :readers (mapv (fn [[h r]] [h (:read r) (or (some-> (:msg r) (subs 0 (min 60 (count (:msg r))))) (:value r))]) rs))
          (is ok)))
      (finally (kill-all!)))))

;; ── J8: disk writers and network writers on one atom (eve.net.gateway) ──────────────────────────────────────────

(deftest j8-disk-and-network-writers
  (let [dir (fresh-dir "j8")
        secret (str (random-uuid)) k (str "k-" (random-uuid))
        s (spawn dir :bb "store" (str dir "/store") secret)
        store-url (str "http://127.0.0.1:" (:port (wait-for s :ready 30000)) "/blobs/")
        g (spawn dir :bb "gateway" dir store-url secret k)
        net {:dir dir :endpoint (str "http://127.0.0.1:" (:port (wait-for g :ready 30000))) :key k}
        aid "counter"
        _ (create! net aid)
        hs (hosts) m 15
        disk (mapv (fn [i] (spawn dir (nth hs (mod i (count hs))) "disk-writer" dir aid (str "d" i) (str m) (str dir "/disk-" i ".log")))
                   (range 2))
        {:keys [procs logs]} (peers! net aid hs 2 m)
        exits (mapv (fn [p] (exit-of p 600000)) (concat disk procs))
        lines (acked (concat logs (map (fn [i] (str dir "/disk-" i ".log")) (range 2))))
        ra (na/remote-atom (cfg-of net aid) (plat))
        v (na/deref ra)
        _ (na/release! ra)
        lost (remove (fn [{:keys [p seq]}] (and (<= seq (get-in v [:per p] 0)) (some #{[p seq]} (:hist v)))) lines)
        bad-read (remove (fn [{:keys [read n]}] (or (= read :in-doubt) (= n (inc read)))) lines)
        ok (and (every? #{0} exits) (= 60 (:n v) (count lines)) (empty? lost) (empty? bad-read) (consistent? v))]
    (try
      (report "J8" ok :disk-writers 2 :network-writers 2 :hosts hs :m m :final-n (:n v) :acked (count lines) :lost (count lost)
              :not-read+1 (count bad-read) :exits exits)
      (is (every? #{0} exits))
      (is (= 60 (:n v)))
      (is (empty? lost))
      (is (consistent? v))
      (finally (kill-all!)))))
