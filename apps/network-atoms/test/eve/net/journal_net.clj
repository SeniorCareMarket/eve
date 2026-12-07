(ns eve.net.journal-net
  "The roles of doc/network-atoms/JOURNAL-AND-NTM.md's network runs, each its own OS process over real HTTP: a STORE
   (eve.net.store, its blobs one file per key under a directory — the disk stand-in for Tigris, used as eve uses its
   disk), a BROKER (eve.net.broker, the passive broker: its rows in an eve disk atom, so a kill -9 and a restart keep
   every acknowledged root; its retired keys collected by presigned DELETEs once no lease needs them) and PEERS
   (eve.net.atom over the host's http adapter: they fetch and put blocks in the store themselves and CAS the root on
   the broker). eve.net.journal-net-test spawns them and checks the rows.

     bb -cp <bb roots + tests> -m eve.net.journal-net store  DIR SECRET
     bb ... broker DIR STORE-URL SECRET API-KEY LEASE-TTL-S PORT
     bb ... peer   ENDPOINT API-KEY ATOM-ID PEER-ID M LOG [STOP-AT]

   Every role prints one EDN line {:ready role :port p :pid n} when it is serving (or, a peer, starting), then runs.
   A peer's commit is ACKNOWLEDGED when its line is in LOG: {:p id :seq s :read r :n n :epoch e} — written and
   flushed only after swap! answered. STOP-AT (J5) is \"put:K\" (stop in the middle of commit K's PUT batch, after
   its first PUT), \"cas:K\" (stop before commit K's cas-root is sent) or \"ack:K\" (stop after commit K's cas-root
   answered, before the peer reads the answer): the peer prints {:stopped step} and blocks until it is killed."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [eve.atom :as ea]
            [eve.deftype-proto.data :as ed]
            [eve.host]
            [eve.http :as http]
            [eve.http-server :as hs]
            [eve.net.atom :as na]
            [eve.net.broker :as broker]
            [eve.net.broker-disk :as broker-disk]
            [eve.net.gateway :as gw]
            [eve.net.json :as json]
            [eve.net.platform :as platform]
            [eve.net.presign :as presign]
            [eve.net.store :as es]
            [eve.process :as proc]))

(defn say [m] (println (pr-str m)) (flush))

(defn pid [] (.pid (java.lang.ProcessHandle/current)))

;; ── the store: one file per key under dir (the base64 text as it arrived), written before the PUT answers ─────────

(defn file-blobs
  "an atom of key -> base64 text holding what dir holds, its every change written back before the swap returns"
  [dir]
  (let [root (io/file dir)
        _ (.mkdirs root)
        blobs (atom (into {} (for [^java.io.File f (.listFiles root) :when (and (.isFile f) (not (str/ends-with? (.getName f) ".tmp")))]
                               [(.getName f) (slurp f)])))]
    (add-watch blobs ::files
               (fn [_ _ old new]
                 (doseq [[k v] new :when (not (identical? v (get old k)))]
                   (let [f (io/file root k) tmp (io/file root (str k "." (random-uuid) ".tmp"))]
                     (spit tmp v)
                     (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                               (into-array java.nio.file.CopyOption
                                                           [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                                            java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))
                 (doseq [k (keys old) :when (not (contains? new k))]
                   (.delete (io/file root k)))))
    blobs))

(defn store-role [dir secret]
  (let [blobs (file-blobs dir)
        port-box (promise)
        st (delay (es/store {:url (str "http://127.0.0.1:" @port-box "/blobs/") :secret secret :now-ms proc/now-ms
                             :blobs blobs}))
        srv (hs/serve! {:port 0 :threads 16} (fn [req] ((:handle @st) req)))]
    (deliver port-box (:port srv))
    @st
    (say {:ready :store :port (:port srv) :pid (pid)})
    @(promise)))

;; ── the broker: rows in an eve disk atom; a retired batch no lease needs is DELETEd from the store ────────────────

(defn broker-role [dir store-url secret api-key lease-ttl port]
  (let [domain (ea/persistent-atom-domain (str dir "/broker"))
        ;; JN_KEY_PREFIX: this broker's own key space in a store other brokers use too (eve.net.broker's ns doc: a
        ;; store two collecting brokers share must not be shared by bare key) — the presign adds it, clients never see it
        base (presign/hmac-presigner {:url store-url :secret secret :now-ms proc/now-ms})
        prefix (or (System/getenv "JN_KEY_PREFIX") "")
        presign (fn [k mode ttl] (base (str prefix k) mode ttl))
        collected (io/file dir "collected.log")
        commits (io/file dir "commits.log")
        b (broker/broker {:api-key api-key :domain-id "jn" :presign presign :lease-ttl lease-ttl
                          :rows (broker-disk/disk-rows domain)
                          :on-commit (fn [{:keys [atom-id epoch row]}]
                                       (locking commits
                                         (spit commits (str (pr-str {:atom atom-id :epoch epoch :root (:root_key row)}) "\n") :append true)))
                          :on-retire (fn [{:keys [atom-id epoch keys]}]
                                       (doseq [k keys]
                                         (let [r (http/request {:method "DELETE" :url (presign k "delete" 60) :headers {}})]
                                           (locking collected
                                             (spit collected (str (pr-str {:atom atom-id :epoch epoch :key k :status (:status r)}) "\n")
                                                   :append true)))))})
        handle (fn [req]
                 (if (str/starts-with? (:url req) "/debug/state")
                   {:status 200 :headers {"content-type" "application/json"}
                    :body (json/write-str (let [s @(:state b)]
                                            {"conflicts" (:conflicts s) "requests" (:requests s)
                                             "retiring" (vec (mapcat :keys (:retiring s)))
                                             "leases" (count (:leases s))}))}
                   ((:handle b) req)))
        srv (hs/serve! {:port port :threads 16} handle)]
    (say {:ready :broker :port (:port srv) :pid (pid)})
    @(promise)))

;; ── a peer: M acknowledged increments; each commit's value carries the peer's own seq (its in-doubt check) ───────

(defn- stopping-platform
  "the host platform, stopping (printing {:stopped step}, then blocking until killed) at stop [step k] once the peer
   is on commit k (the volatile on)"
  [stop on]
  (let [base (platform/platform)
        [step k] stop
        here? (fn [] (and stop (= k @on)))
        halt! (fn [s] (say {:stopped s :commit @on}) @(promise))
        put? (fn [r] (and (= "PUT" (:method r)) (str/includes? (:url r) "/blobs/")))
        cas? (fn [r] (str/ends-with? (:url r) "/cas-root"))
        req (fn [r]
              (cond (and (here?) (= step "cas") (cas? r)) (halt! "cas")
                    (and (here?) (= step "ack") (cas? r)) (do ((:request base) r) (halt! "ack"))
                    (and (here?) (= step "put") (put? r)) (do ((:request base) r) (halt! "put"))
                    :else ((:request base) r)))
        req-all (fn [rs]
                  (if (and (here?) (= step "put") (some put? rs))
                    (do ((:request base) (first (filter put? rs))) (halt! "put"))
                    (if (and (here?) (some cas? rs)) (mapv req rs) ((:request-all base) rs))))]
    (assoc base :request req :request-all req-all)))

(declare step)

(defn peer-role [endpoint api-key atom-id peer-id m log stop-at]
  (let [stop (when stop-at (let [[s k] (str/split stop-at #":")] [s (parse-long k)]))
        on (volatile! 0)
        cfg {:endpoint endpoint :domain-id "jn" :atom-id atom-id :api-key api-key}
        ra (na/remote-atom cfg (stopping-platform stop on))
        logf (io/file log)]
    (say {:ready :peer :id peer-id :pid (pid)})
    (loop [s 1]
      (when (<= s m)
        (vreset! on s)
        (let [read (volatile! nil)
              landed? (fn [v] (>= (get-in v [:per peer-id] 0) s))
              commit (fn []
                       (na/swap! ra (fn [v] (vreset! read (:n v 0)) (step v peer-id s))))
              ;; a transport failure leaves the commit in doubt: the value says whether it landed (its seq), else retry
              v (loop [tries 0]
                  (let [r (try {:v (commit)} (catch Exception e {:e e}))]
                    (cond (:v r) (:v r)
                          (> tries 600) (throw (:e r))
                          :else (do (proc/sleep-ms! 100)
                                    (let [now (try (na/deref ra) (catch Exception _ nil))]
                                      (if (and now (landed? now))
                                        (do (vreset! read :in-doubt) now)
                                        (recur (inc tries))))))))
              e (:epoch @(.-state ra))]
          (spit logf (str (pr-str {:p peer-id :seq s :read @read :n (:n v) :epoch e}) "\n") :append true)
          (recur (inc s)))))
    (na/release! ra)
    (say {:done :peer :id peer-id})
    (shutdown-agents)
    (System/exit 0)))

(def toggle?
  "JN_TOGGLE=1: every commit also sets :s to one of two fixed vectors by the parity of its :n, so a block a commit
   retires the next commit brings back (a store keyed by content revives it)"
  (= "1" (System/getenv "JN_TOGGLE")))

(def ^:private TOGGLE [(vec (range 0 40)) (vec (range 0 41))])

(defn- step
  "a commit's value: :n one more, the peer's :per its seq, [peer seq] on :hist (and :s toggled, under JN_TOGGLE)"
  [v peer-id s]
  (let [v (-> v (update :n (fnil inc 0)) (assoc-in [:per peer-id] s) (update :hist (fnil conj []) [peer-id s]))]
    (if toggle? (assoc v :s (nth TOGGLE (mod (:n v) 2))) v)))

;; ── a reader: one fresh handle's deref, every block fetched from the store and checked ──────────────────────────

(defn read-role [endpoint api-key atom-id]
  (let [ra (na/remote-atom {:endpoint endpoint :domain-id "jn" :atom-id atom-id :api-key api-key} (platform/platform))
        out (try (let [v (na/deref ra)] {:read :ok :n (:n v) :hist (count (:hist v))})
                 (catch Exception e {:read :error :msg (ex-message e)}))]
    (try (na/release! ra) (catch Exception _ nil))
    (say out)
    (shutdown-agents)
    (System/exit 0)))

;; ── J8: a gateway over a disk domain, and disk writers on the same atom ─────────────────────────────────────────

(defn gateway-role [dir store-url secret api-key]
  (let [domain (ea/persistent-atom-domain (str dir "/disk"))
        presign (presign/hmac-presigner {:url store-url :secret secret :now-ms proc/now-ms})
        g (promise)
        srv (hs/serve! {:port 0 :threads 16} (fn [req] ((:handle @g) req)))]
    (deliver g (gw/gateway domain {:endpoint (str "http://127.0.0.1:" (:port srv)) :domain-id "jn" :api-key api-key
                                   :presign presign :platform (platform/platform)}))
    (say {:ready :gateway :port (:port srv) :pid (pid)})
    @(promise)))

(defn disk-writer-role [dir atom-name peer-id m log]
  (let [domain (ea/persistent-atom-domain (str dir "/disk"))
        a (ea/lookup-or-create-mmap-atom! domain atom-name {})
        logf (io/file log)]
    (say {:ready :disk-writer :id peer-id :pid (pid)})
    (doseq [s (range 1 (inc m))]
      (let [read (volatile! nil)
            v (eve.host/swap! a (fn [cur] (let [v (or (ed/eve->clj cur) {})] (vreset! read (:n v 0)) (step v peer-id s))))]
        (spit logf (str (pr-str {:p peer-id :seq s :read @read :n (:n (ed/eve->clj v))}) "\n") :append true)))
    (say {:done :disk-writer :id peer-id})
    (shutdown-agents)
    (System/exit 0)))

(defn -main [role & args]
  (case role
    "store" (let [[dir secret] args] (store-role dir secret))
    "read" (let [[endpoint api-key atom-id] args] (read-role endpoint api-key atom-id))
    "gateway" (let [[dir store-url secret api-key] args] (gateway-role dir store-url secret api-key))
    "disk-writer" (let [[dir nm peer-id m log] args] (disk-writer-role dir nm peer-id (parse-long m) log))
    "broker" (let [[dir store-url secret api-key ttl port] args]
               (broker-role dir store-url secret api-key (parse-long ttl) (parse-long (or port "0"))))
    "peer" (let [[endpoint api-key atom-id peer-id m log stop-at] args]
             (peer-role endpoint api-key atom-id peer-id (parse-long m) log stop-at))))
