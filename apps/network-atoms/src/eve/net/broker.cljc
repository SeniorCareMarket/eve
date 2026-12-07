(ns eve.net.broker
  "A PASSIVE broker: WIRE.md §2–§3's routes, served the way production's broker serves them. It compares root keys,
   stores root blobs and leases, and never reads a value — it holds no block, decodes nothing, and every blob goes
   DIRECT to an object store it presigns for (never a blob route here). eve.net.gateway is the other kind: a member
   serving its own domain's atoms.

     (def b (broker {:api-key k :domain-id \"d1\"
                     :presign (eve.net.gateway/hmac-presigner {:url \"http://store/blobs/\" :secret s :now-ms f})}))
     ((:handle b) {:method \"POST\" :url \"…/v1/domains/d1/atoms/app%2Fstate/deref\" :headers … :body \"…\"})

   Routes (POST, the bearer :api-key; every answer carries CORS, and OPTIONS is a 204 preflight):
     …/atoms/<id>/create      the row made at initial_root_key (epoch 0) when absent; answers its epoch
     …/atoms/<id>/deref       the row and a reader lease {lease_id lease_ttl} (404 when absent)
     …/atoms/<id>/cas-root    old_key compared with the row's root_key, atomically (a row store's -cas!); an unknown
                              atom is created at old_key first. 200 the new epoch · 409 the winner's root, skeleton,
                              freelist and graft · 403 when :validate refuses
     …/release-reader         the lease dropped
     …/renew-lease            a live lease's expiry moved to now + lease_ttl; 404 when it is unknown or expired
     …/presign                URLs into the store by :presign (fn [key mode ttl] url); 503 without one

   Leases expire lease_ttl seconds (:lease-ttl, 60) after they were taken or renewed (:now-ms is the clock). The
   retired_keys of a CAS are queued at its new epoch and handed to :on-retire (fn [{:atom-id :epoch :keys}]) once no
   live lease on that atom is below that epoch — the backend's collector attaches there; without one the broker
   deletes nothing. (:validate req row) answers nil or {:reason :detail}, a 403 (a claim gate attaches there).

   A collected block can come back: a store keyed by content holds a block once, so a later value that holds the same
   bytes names the same key, and its writer's HEAD may find the block present just before the collector deletes it.
   With :on-retire the broker keeps that race closed (THE REVIVAL GUARD, WIRE.md §2): each deref answers a read_seq
   from the broker's sequence; a CAS names the blobs its new root reaches that its old did not (blob_keys) and the
   read_seq of the read it was cut from. The broker refuses it (409, reason \"collected …\") when one of those blobs is
   being collected, or was collected at or after that read (the writer's HEAD may predate the delete; the retry re-reads,
   HEADs the absence and puts the block again); while the CAS runs its blob_keys are pinned — never handed to the
   collector — and when it lands they leave every retired batch still queued (the block is held again). A CAS
   without blob_keys is not guarded (a client that predates the guard).

   The same keys make collection DOMAIN-wide: two atoms whose values hold the same bytes name one blob, and one atom
   letting it go must not delete it under the other (measured: JOURNAL-AND-NTM.md N2/N6, identical ref cells). The
   rows keep, in the -cas! that lands (row-step; the HOLDERS entry of a map row store), which atoms' roots reach each
   blob a guarded CAS named, and a retired key some other atom still holds is not handed to the collector. A store
   two brokers collect from must not be shared by bare key: each broker's blobs need their own key space (its own
   bucket, or a prefix its :presign adds).

   The rows sit behind IAtomRows: in memory (mem-rows, the default, in the broker's :state under :atoms) or in one eve
   disk atom (eve.net.broker-disk/disk-rows), so a local broker survives a restart. This namespace needs no eve.atom,
   so it runs wherever eve's portable core does (ValueScript among them).

   Threat model. Writer: whoever holds :api-key, refused further only by :validate. What it sees: root keys, root and
   skeleton blobs (ciphertext when clients encrypt), timing; never a block. What it refuses: a stale old_key (409),
   what :validate names (403). It deletes nothing itself."
  (:require [clojure.string :as str]
            [eve.net.json :as json]
            [eve.process :as process]))

;; ---------------------------------------------------------------------------
;; The row store
;; ---------------------------------------------------------------------------

(defprotocol IAtomRows
  "The broker's rows and reader leases. Each operation is one statement of a SQL store: -row a SELECT, -create! an INSERT, -cas! one UPDATE … WHERE root_key IS
   old-key (and the retired keys' INSERTs in its transaction), the lease operations one statement each. Times are the
   broker's clock (ms); a store converts to its own units."
  (-row [rs aid] "the row of atom id aid, or nil")
  (-create! [rs aid initial-key] "the row of aid, made {:root_key initial-key :epoch 0} when absent")
  (-cas! [rs aid old-key fields]
    "atomically: when the row's root_key equals old-key (an absent row is one at old-key, epoch 0), the row becomes
     fields (:root_key the new key, the root fields, :retired the retired keys) at epoch + 1 → [true new-row]; else
     [false row]. fields' :born (a guarded CAS's blob_keys), when given, is not part of the row: aid is recorded as a
     holder of each, and dropped as one of each :retired key, in the same statement (the domain's holders)")
  (-holders [rs ks] "{key [atom-id …]} for those of the blob keys ks some atom's root holds")
  (-lease! [rs aid epoch expires-at] "a reader lease on aid at epoch until expires-at; answers its id (unique across restarts)")
  (-release! [rs lid] "the lease dropped, whether or not it existed")
  (-renew! [rs lid now expires-at] "a live lease (expires-at >= now) moved to expires-at → true; else false")
  (-lease-floor [rs now] "{aid lowest-epoch} over the live leases; expired leases dropped"))

(defn- swap-out!
  "f: state → [state' out], applied by compare-and-set! (f may run more than once); answers the committed out"
  [a f]
  (loop []
    (let [old @a
          [new out] (f old)]
      (if (compare-and-set! a old new) out (recur)))))

(def HOLDERS
  "the rows map's entry (never an atom id: ids are strings) for the domain's holders: {blob-key [atom-id …]}, the atoms
   whose roots reach each blob a guarded CAS named (WIRE.md §2: its blob_keys, born; its retired_keys, let go)"
  ::holders)

(defn holders-step
  "holders after atom aid's landed CAS let go of retired and took born"
  [h aid retired born]
  (let [h (reduce (fn [h k] (if-let [as (get h k)]
                              (let [as (filterv (fn [a] (not= a aid)) as)] (if (seq as) (assoc h k as) (dissoc h k)))
                              h))
                  (or h {}) retired)]
    (reduce (fn [h k] (let [as (or (get h k) [])] (if (some (fn [a] (= a aid)) as) h (assoc h k (conj as aid)))))
            h born)))

(defn row-step
  "[rows' out] of -cas! over the map rows (fields' :born, when given, kept in HOLDERS with :retired, in the same step)"
  [rows aid old-key fields]
  (let [row (or (get rows aid) {:root_key old-key :epoch 0})]
    (if (= old-key (:root_key row))
      (let [n (-> fields (dissoc :born) (assoc :epoch (inc (:epoch row))))
            rows (if (or (contains? fields :born) (contains? rows HOLDERS))
                   (update rows HOLDERS holders-step aid (:retired fields) (:born fields))
                   rows)]
        [(assoc rows aid n) [true n]])
      [rows [false row]])))

(defn lease-ops
  "the lease half of IAtomRows over the map at key k of the atom st: {lid {:atom :epoch :expires-at}}, ids
   \"lease-<n>\" from st's :seq (in memory, the leases die with the counter; a durable store mints ids unique across
   restarts)"
  [st k]
  {:lease! (fn [aid epoch expires-at]
             (swap-out! st (fn [s] (let [n (inc (or (:seq s) 0))
                                         lid (str "lease-" n)]
                                     [(-> s (assoc :seq n) (assoc-in [k lid] {:atom aid :epoch epoch :expires-at expires-at}))
                                      lid]))))
   :release! (fn [lid] (swap! st update k dissoc lid) nil)
   :renew! (fn [lid now expires-at]
             (swap-out! st (fn [s] (let [s (update s k (fn [m] (into {} (filter (fn [[_ l]] (>= (:expires-at l) now))) m)))]
                                     (if (get-in s [k lid])
                                       [(assoc-in s [k lid :expires-at] expires-at) true]
                                       [s false])))))
   :floor (fn [now]
            (swap-out! st (fn [s] (let [live (into {} (filter (fn [[_ l]] (>= (:expires-at l) now))) (get s k))]
                                    [(assoc s k live)
                                     (reduce (fn [m l] (update m (:atom l) (fn [e] (if e (min e (:epoch l)) (:epoch l)))))
                                             {} (vals live))]))))})

(defn mem-rows
  "rows in memory: the map at key k (default :atoms) of the atom st, the leases under :leases"
  ([st] (mem-rows st :atoms))
  ([st k]
   (let [ls (lease-ops st :leases)]
    (reify IAtomRows
     (-row [_ aid] (get-in @st [k aid]))
     (-create! [_ aid initial-key]
       (swap-out! st (fn [s] (if-let [row (get-in s [k aid])]
                               [s row]
                               (let [row {:root_key initial-key :epoch 0}] [(assoc-in s [k aid] row) row])))))
     (-cas! [_ aid old-key fields]
       (swap-out! st (fn [s] (let [[rows out] (row-step (get s k) aid old-key fields)] [(assoc s k rows) out]))))
     (-holders [_ ks] (select-keys (get-in @st [k HOLDERS]) ks))
     (-lease! [_ aid epoch expires-at] ((:lease! ls) aid epoch expires-at))
     (-release! [_ lid] ((:release! ls) lid))
     (-renew! [_ lid now expires-at] ((:renew! ls) lid now expires-at))
     (-lease-floor [_ now] ((:floor ls) now))))))

;; ---------------------------------------------------------------------------
;; Leases and retired keys
;; ---------------------------------------------------------------------------

(def ^:private RELEASED-MAX "released lease ids kept (a log for tests and stats)" 1000)

(defn- next-seq!
  "the broker's next sequence number (reads and collections share it)"
  [b]
  (swap-out! (:state b) (fn [s] (let [n (inc (:gseq s))] [(assoc s :gseq n) n]))))

(def ^:private COLLECTED-KEEP-MS
  "how long a collected key's record is kept: a read older than the oldest record dropped is refused outright"
  600000)

(defn- prune-collected
  "s without the collected records older than COLLECTED-KEEP-MS; :collected-floor raised past each one dropped"
  [s now]
  (let [old (filter (fn [[_ c]] (and (:done c) (< (+ (:at c) COLLECTED-KEEP-MS) now))) (:collected s))]
    (if (empty? old)
      s
      (-> s
          (update :collected (fn [m] (apply dissoc m (map first old))))
          (update :collected-floor (fn [f] (reduce max f (map (comp :done second) old))))))))

(defn- tick!
  "with :on-retire: expired leases dropped, and each retired batch no live lease needs any more handed to it. Without
   one the broker queues nothing and sweeps nothing (a SQL store's retired keys and leases are the backend's alarm's)"
  [b]
  (when-let [h (:on-retire b)]
    (let [low (-lease-floor (:rows b) ((:now-ms b)))
          ready? (fn [{:keys [atom-id epoch]}] (let [e (get low atom-id)] (or (nil? e) (>= e epoch))))
          ;; a ready batch's pinned keys (a CAS in flight names them) stay queued; the rest are handed over, each
          ;; recorded as being collected until the hook returns
          ;; a key another atom of the domain still holds is not collected (the store holds a block once, for every
          ;; atom whose root reaches it): dropped from its batch — whichever atom lets go of it last retires it again
          holders (let [s @(:state b)]
                    (-holders (:rows b) (vec (distinct (for [r (:retiring s) :when (ready? r) k (:keys r)] k)))))
          held? (fn [k] (seq (get holders k)))
          ready (swap-out! (:state b)
                           (fn [s] (let [q (:retiring s)
                                         pinned? (fn [k] (pos? (get (:pins s) k 0)))
                                         go (keep (fn [r] (when (ready? r) (let [ks (vec (remove (fn [k] (or (pinned? k) (held? k))) (:keys r)))]
                                                                               (when (seq ks) (assoc r :keys ks)))))
                                                  q)
                                         stay (keep (fn [r] (if (ready? r)
                                                              (let [ks (filterv (fn [k] (and (pinned? k) (not (held? k)))) (:keys r))]
                                                                (when (seq ks) (assoc r :keys ks)))
                                                              r))
                                                    q)]
                                     [(-> s
                                          (assoc :retiring (vec stay))
                                          (update :collected into (for [r go k (:keys r)] [k {:pending true}])))
                                      (vec go)])))]
      (doseq [r ready]
        (try (h r)
             (finally
               (let [n (next-seq! b) now ((:now-ms b))]
                 (swap! (:state b) (fn [s] (-> s
                                               (update :collected into (map (fn [k] [k {:done n :at now}])) (:keys r))
                                               (prune-collected now)))))))))))

(defn- pin!
  "nil, the blob keys pinned against collection, when none of them is being collected or was collected at or after
   the read read-seq; else the reason the CAS is refused (THE REVIVAL GUARD)"
  [b read-seq bks]
  (swap-out! (:state b)
             (fn [s]
               (let [stale? (or (not (number? read-seq)) (<= read-seq (:collected-floor s)))
                     hit (some (fn [k] (when-let [c (get (:collected s) k)]
                                         (when (or (:pending c) (>= (:done c) read-seq)) k)))
                               (when-not stale? bks))]
                 (cond stale? [s "read-too-old"]
                       hit [s (str "collected " hit)]
                       :else [(update s :pins (fn [p] (reduce (fn [p k] (update p k (fnil inc 0))) p bks))) nil])))))

(defn- unpin!
  "the blob keys unpinned; when the CAS landed, removed from every batch still queued (the new root holds them)"
  [b bks won?]
  (let [ks (set bks)]
    (swap! (:state b)
           (fn [s]
             (cond-> (update s :pins (fn [p] (reduce (fn [p k] (let [n (dec (get p k 0))] (if (pos? n) (assoc p k n) (dissoc p k))))
                                                     p bks)))
               won? (update :retiring (fn [q] (into [] (keep (fn [r] (let [kept (filterv (complement ks) (:keys r))]
                                                                       (when (seq kept) (assoc r :keys kept)))))
                                                    q))))))))

;; ---------------------------------------------------------------------------
;; The handler
;; ---------------------------------------------------------------------------

(def CORS
  "the headers every answer carries, so a page on any origin reaches the broker"
  {"access-control-allow-origin" "*"
   "access-control-allow-methods" "POST, OPTIONS"
   "access-control-allow-headers" "authorization, content-type"
   "access-control-max-age" "600"})

(defn- reply [status m] {:status status :headers (assoc CORS "content-type" "application/json") :body (json/write-str m)})

(defn- answer [status m] {:status status :body m})

(defn- put-some [m k v] (if (nil? v) m (assoc m k v)))

(defn- put-row
  "m with the row's root blob, skeleton, freelist, count and graft (those it has)"
  [m row ks]
  (reduce (fn [m k] (put-some m (name k) (get row k))) m ks))

(def ^:private ROOT-FIELDS [:root_blob :skeleton_blob :skeleton_sha :freelist_sha :freelist_blob :root_count :graft_sha])

(defn- split-on
  "the pieces of s between occurrences of the one-character string c"
  [s c]
  (loop [s s out []]
    (if-let [i (str/index-of s c)]
      (recur (subs s (inc i)) (conj out (subs s 0 i)))
      (conj out s))))

(defn route
  "[domain-id atom-id-or-nil op] of a URL (full or a path), or nil when it is not a broker route"
  [url]
  (when-let [i (str/index-of url "/v1/domains/")]
    (let [parts (split-on (first (split-on (subs url (+ i 12)) "?")) "/")]
      (cond (and (= 4 (count parts)) (= "atoms" (nth parts 1))) [(nth parts 0) (nth parts 2) (nth parts 3)]
            (= 2 (count parts)) [(nth parts 0) nil (nth parts 1)]
            :else nil))))

(defn- deref-route [b aid]
  (if-let [row (-row (:rows b) aid)]
    (let [ttl (:lease-ttl b)
          lid (-lease! (:rows b) aid (:epoch row) (+ ((:now-ms b)) (* 1000 ttl)))]
      (answer 200 (cond-> (put-row {"root_key" (:root_key row) "epoch" (:epoch row) "lease_id" lid "lease_ttl" ttl} row ROOT-FIELDS)
                    (:on-retire b) (assoc "read_seq" (next-seq! b)))))
    (answer 404 {"status" "not-found"})))

(defn- conflict
  ([b row] (conflict b row nil))
  ([b row reason]
   (swap! (:state b) (fn [s] (cond-> (update s :conflicts inc) reason (update :revivals-refused inc))))
   (answer 409 (cond-> (put-row {"status" "conflict" "current_key" (:root_key row) "current_epoch" (:epoch row)}
                                row (remove #{:root_count} ROOT-FIELDS))
                 reason (assoc "reason" reason)))))

(defn- cas-route
  "production's order: an unknown atom made at old_key, the compare (409), :validate (403), then the atomic -cas!"
  [b aid req http-req]
  (let [old-key (get req "old_key")
        row (or (-row (:rows b) aid) (-create! (:rows b) aid old-key))]
    (if (not= old-key (:root_key row))
      (conflict b row)
      (if-let [why (when-let [v (:validate b)] (v (assoc req :http http-req) row))]
        (answer 403 {"status" "denied" "reason" (:reason why) "detail" (:detail why)})
        (let [retired (vec (get req "retired_keys"))
              bks (when (:on-retire b) (get req "blob_keys"))
              refused (when bks (pin! b (get req "read_seq") bks))
              landed (atom false)
              [won? row] (if refused
                           [false row]
                           (try (let [r (-cas! (:rows b) aid old-key
                                               (cond-> (merge {:root_key (get req "new_key") :retired retired}
                                                              (into {} (map (fn [k] [k (get req (name k))])) ROOT-FIELDS))
                                                 bks (assoc :born (vec bks))))]
                                  (reset! landed (first r))
                                  r)
                                ;; unpinned however the CAS ends (a throwing row store included)
                                (finally (when bks (unpin! b bks @landed)))))]
          (if refused
            (conflict b row refused)
          (if won?
            (do (when-let [c (:on-commit b)] (c {:atom-id aid :epoch (:epoch row) :row row}))
                (when (and (seq retired) (:on-retire b))
                  (swap! (:state b) update :retiring conj {:atom-id aid :epoch (:epoch row) :keys retired})
                  (tick! b))
                (answer 200 {"status" "ok" "epoch" (:epoch row)}))
            (conflict b row))))))))

(defn- presign-route [b req]
  (if-let [p (:presign b)]
    (let [ks (take 100 (get req "keys"))
          mode (get req "mode")
          ttl (or (get req "ttl") 300)]
      (answer 200 {"urls" (into {} (map (fn [k] [k (p k mode ttl)])) ks) "ttl" ttl}))
    (answer 503 {"error" "Domain bucket not provisioned"})))

(defn- bearer?
  "the default :authorize: the request's bearer is :api-key"
  [b {:keys [headers]}]
  (= (str "Bearer " (:api-key b)) (or (get headers "Authorization") (get headers "authorization"))))

(defn dispatch
  "{:status :body m} of op on atom aid (nil for release-reader, renew-lease, presign) with the JSON body req — the
   broker's routes after routing and :authorize, for a host that routes its own paths (a store
   behind its own front end). http-req reaches :validate under :http. nil when op is not a route"
  [b op aid req http-req]
  (swap! (:state b) update :requests inc)
  (tick! b)
  (cond
    (and aid (= op "create")) (answer 200 {"status" "ok" "epoch" (:epoch (-create! (:rows b) aid (get req "initial_root_key")))})
    (and aid (= op "deref")) (deref-route b aid)
    (and aid (= op "cas-root")) (cas-route b aid req http-req)
    (= op "presign") (presign-route b req)
    (= op "release-reader")
    (let [lid (get req "lease_id")]
      (-release! (:rows b) lid)
      (swap! (:state b) (fn [s] (let [r (conj (:released s) lid)]
                                  (assoc s :released (if (> (count r) RELEASED-MAX) (subvec r (quot RELEASED-MAX 2)) r)))))
      (tick! b)
      (answer 200 {"status" "ok"}))
    (= op "renew-lease")
    (let [lid (get req "lease_id")
          ttl (:lease-ttl b)
          now ((:now-ms b))
          ok? (-renew! (:rows b) lid now (+ now (* 1000 ttl)))]
      (if ok? (answer 200 {"status" "ok" "lease_ttl" ttl}) (answer 404 {"status" "not-found"})))
    :else nil))

(defn- handle [b {:keys [method url body] :as http-req}]
  (let [[did aid op] (route url)
        req (or (json/read-str-or-nil (or body "")) {})]
    (cond
      (= "OPTIONS" method) {:status 204 :headers CORS :body ""}
      (nil? op) (reply 404 {"error" "Not found"})
      (not (if-let [a (:authorize b)] (a http-req) (bearer? b http-req))) (reply 401 {"error" "Unauthorized"})
      (and (:domain-id b) (not= did (:domain-id b))) (reply 404 {"error" "no such domain"})
      :else (if-let [r (dispatch b op aid req http-req)]
              (reply (:status r) (:body r))
              (reply 404 {"error" "Not found"})))))

(defn broker
  "A passive broker: {:handle (fn [req] resp) :state :rows} (dispatch for a host that routes its own paths). opts: :api-key, :domain-id (when given, the only one it
   answers), :presign (fn [key mode ttl] url), :rows (an IAtomRows; default mem-rows over :state), :lease-ttl (s, 60),
   :now-ms (the clock), :validate (fn [req row] nil-or-{:reason :detail}; req the JSON body, the HTTP request under
   :http), :on-retire (fn [{:atom-id :epoch :keys}]), :on-commit (fn [{:atom-id :epoch :row}]), :authorize (fn
   [http-req] bool; default the bearer :api-key). :state holds {:atoms (the in-memory rows) :leases {id {:atom :epoch
   :expires-at}} (mem-rows') :released :retiring :seq :conflicts :requests}, and the revival guard's :gseq :pins
   :collected {key {:pending true} | {:done seq :at ms}} :collected-floor :revivals-refused."
  [opts]
  (let [;; the sequence starts past every read an earlier run of this broker answered (its clock, in µs): a CAS cut
        ;; from a read before a restart is refused once, since the collections that run made are not remembered
        start (* 1000 ((or (:now-ms opts) process/now-ms)))
        st (atom {:atoms {} :leases {} :released [] :retiring [] :seq 0 :conflicts 0 :requests 0
                  :gseq start :pins {} :collected {} :collected-floor start :revivals-refused 0})
        b (merge {:lease-ttl 60 :now-ms process/now-ms} opts {:state st})
        b (assoc b :rows (or (:rows opts) (mem-rows st)))]
    (assoc b :handle (fn [req] (handle b req)))))
