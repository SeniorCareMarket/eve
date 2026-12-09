(ns eve.net.wire
  "The broker's wire (eve/doc/network-atoms/WIRE.md; production's b80bb555f:old/src/eve/coordinator.cljs and
   worker.cljs, as vs.net.coordinator speaks it) as sans-IO STEPS (eve.net.run): each function answers a step whose
   value is the answer map; eve.net.run/run carries it over a host's platform. Small JSON in and out (eve.net.json),
   a blob inside it as base64 text, decoded once into an eve.bin binary (eve.net.bytes) and encoded from one. 409 is an answer ({:status \"conflict\" …}), 403 an answer ({:status \"denied\"
   …}); any other non-2xx where an answer is required throws — except create: session establishment retries a
   not-yet-up gateway a bounded number of times before its failure throws (see create). That exception is
   establishment only; it does not widen to the CAS path, whose no-retries stance is eve.net.atom's own.
   Config: {:endpoint :domain-id :atom-id :api-key}."
  (:require #?(:clje [eve.host :refer [long double bytes shorts ints longs floats doubles objects booleans]])
            [eve.net.run :as r]
            [eve.net.json :as json]
            [eve.net.bytes :as b]))

(defn- atom-url [cfg path] (str (:endpoint cfg) "/v1/domains/" (:domain-id cfg) "/atoms/" (:atom-id cfg) path))
(defn- domain-url [cfg path] (str (:endpoint cfg) "/v1/domains/" (:domain-id cfg) path))
(defn- headers [cfg] {"Authorization" (str "Bearer " (or (:api-key cfg) "")) "Content-Type" "application/json"})

(defn- post [cfg url body] {:method "POST" :url url :headers (headers cfg) :body (json/write-str body)})

(defn- body-of [resp]
  (let [t (:body resp)]
    (when (and (string? t) (pos? (count t))) (json/read-str-or-nil t))))

(defn- ok! [resp method url]
  (let [s (:status resp)]
    (when (contains? resp :error) (throw (ex-info (str "fetch " method " " url " failed: " (:error resp)) {:error (:error resp)})))
    (when (or (nil? s) (< s 200) (>= s 300))
      (throw (ex-info (str "HTTP " s " " method " " url) {:status s :body (:body resp)})))
    resp))

(defn- blob [x] (when (string? x) (b/from-b64 x)))

(def CREATE-MAX-ATTEMPTS
  "session establishment's bound: create is attempted at most this many times (see create)"
  12)
(def CREATE-BACKOFF-BASE-MS 250)
(def CREATE-BACKOFF-CAP-MS 5000)

(defn- create-backoff-ms
  "the wait after failed attempt n (1-based), and the PRNG state advanced: base × 2^(n-1), capped,
   jittered × (0.5 + a draw from eve.net.run's seeded PRNG) — eve.net.atom's CAS backoff shape"
  [rng-state n]
  (let [nominal (min CREATE-BACKOFF-CAP-MS
                     (bit-shift-left CREATE-BACKOFF-BASE-MS (dec n)))
        [draw rng-state'] (r/next-double rng-state)]
    [(long (* nominal (+ 0.5 draw))) rng-state']))

(defn create
  "POST …/create → {:status \"ok\" :epoch n}

   Session establishment, and the one wire call that retries. A create that finds its gateway not
   yet up — the request fails (nothing is accepting yet) or the answer is 503 (a proxy's or a
   booting gateway's not-up answer) — is retried with backoff (CREATE-BACKOFF-BASE-MS × 2^attempt,
   capped at CREATE-BACKOFF-CAP-MS, jittered), at most CREATE-MAX-ATTEMPTS attempts: a worst case
   of ≈40 s of waits, a gateway boot's scale. The last failure then throws, naming the attempts —
   the failure surfaces, it is never a silent give-up inside the window. Create is idempotent
   (WIRE.md: an existing atom answers its epoch), so a retry of a create that landed server-side
   answers the same ok; there is no already-exists outcome to fear. Any other non-2xx throws at
   once, as before (ok!): a 401 is an answer about the request, not about readiness. The waits are
   eve.net.run sleep steps over the caller's platform, so every host waits by its own facility."
  [cfg]
  (let [url (atom-url cfg "/create")
        req (post cfg url {"atom_id" (:atom-id cfg)})]
    (letfn [(attempt [n rng-state]
              (r/request req
                         (fn [resp]
                           (let [not-up (or (contains? resp :error) (= 503 (:status resp)))]
                             (cond
                               (and not-up (< n CREATE-MAX-ATTEMPTS))
                               (let [[ms rng-state'] (create-backoff-ms rng-state n)]
                                 (r/sleep ms (fn [] (attempt (inc n) rng-state'))))

                               not-up
                               (throw (ex-info (str "create: the gateway did not come up after " n " attempts: "
                                                    (if (contains? resp :error)
                                                      (str "fetch failed: " (:error resp))
                                                      (str "HTTP " (:status resp) " POST " url)))
                                               (assoc (if (contains? resp :error)
                                                        {:error (:error resp)}
                                                        {:status (:status resp) :body (:body resp)})
                                                      :attempts n)))

                               :else
                               (do (ok! resp "POST" url)
                                   (r/done {:status (if (= 200 (:status resp)) "ok" "error")
                                            :epoch (or (get (body-of resp) "epoch") 0)})))))))]
      (attempt 1 (r/rng (hash [(:endpoint cfg) (:domain-id cfg) (:atom-id cfg)]))))))

(defn deref-atom
  "POST …/deref → {:root-key :root-blob (bytes) :skeleton-blob (bytes) :epoch :lease-id :lease-ttl :root-count :graft-sha
   :read-seq} (:read-seq the broker's read sequence number, when it collects: echoed on the CAS this read leads to)"
  [cfg]
  (let [url (atom-url cfg "/deref")]
    (r/request (post cfg url {"atom_id" (:atom-id cfg)})
               (fn [resp]
                 (ok! resp "POST" url)
                 (let [bd (body-of resp)]
                   (r/done {:root-key (get bd "root_key") :root-blob (blob (get bd "root_blob"))
                            :skeleton-blob (blob (get bd "skeleton_blob"))
                            :epoch (or (get bd "epoch") 0) :lease-id (get bd "lease_id") :lease-ttl (get bd "lease_ttl")
                            :root-count (or (get bd "root_count") 0) :graft-sha (get bd "graft_sha")
                            :read-seq (get bd "read_seq")}))))))

(defn cas-root
  "POST …/cas-root → {:status \"ok\" :epoch} · {:status \"conflict\" :current-key :current-epoch :root-blob :graft-sha} ·
   {:status \"denied\" :reason :detail :by}; req {:old-key :new-key :root-blob (bytes) :root-count :retired-keys
   :graft-sha :skeleton-blob (bytes) :skeleton-sha :blob-keys :read-seq :aegis (bytes)} — :blob-keys the blobs the
   new root reaches that the old did not (WIRE.md §2: a collecting broker refuses a CAS that names one it collected
   after :read-seq); :aegis the claim a claim-gated broker evaluates and its region opening (atom.broker's Coordinator
   on an aegis domain, broker.coordinator.aegis: the eve-wire bytes of the claim and the opening, base64 in the body)"
  [cfg req]
  (let [url (atom-url cfg "/cas-root")
        body (cond-> {"atom_id" (:atom-id cfg) "old_key" (:old-key req) "new_key" (:new-key req)
                      "root_blob" (some-> (:root-blob req) b/to-b64) "root_count" (or (:root-count req) 0)
                      "retired_keys" (vec (:retired-keys req))}
               (:aegis req) (assoc "aegis" (b/to-b64 (:aegis req)))
               (:graft-sha req) (assoc "graft_sha" (:graft-sha req))
               (:blob-keys req) (assoc "blob_keys" (vec (:blob-keys req)))
               (:read-seq req) (assoc "read_seq" (:read-seq req))
               (:skeleton-blob req) (assoc "skeleton_blob" (b/to-b64 (:skeleton-blob req))
                                           "skeleton_sha" (:skeleton-sha req)))]
    (r/request (post cfg url body)
               (fn [resp]
                 (when (contains? resp :error) (ok! resp "POST" url))
                 (let [s (:status resp) bd (body-of resp)]
                   (r/done
                    (case s
                      200 {:status "ok" :epoch (or (get bd "epoch") 0)}
                      409 {:status "conflict" :current-key (get bd "current_key") :current-epoch (get bd "current_epoch")
                           :root-blob (blob (get bd "root_blob")) :skeleton-blob (blob (get bd "skeleton_blob"))
                           :graft-sha (get bd "graft_sha")}
                      403 {:status "denied" :reason (or (get bd "reason") "denied") :detail (get bd "detail") :by (get bd "by")}
                      (throw (ex-info (str "CAS root failed: HTTP " s) {:status s :body bd})))))))))

(defn release-reader
  "POST …/release-reader (best-effort: any answer is {:status \"ok\"})"
  [cfg lease-id]
  (r/request (post cfg (domain-url cfg "/release-reader") {"lease_id" lease-id}) (fn [_] (r/done {:status "ok"}))))

(defn renew-lease
  "POST …/renew-lease → {:status \"ok\" :lease-ttl} or {:status \"not-found\"}"
  [cfg lease-id]
  (r/request (post cfg (domain-url cfg "/renew-lease") {"lease_id" lease-id})
             (fn [resp] (r/done (if (= 200 (:status resp))
                                  {:status "ok" :lease-ttl (get (body-of resp) "lease_ttl")}
                                  {:status "not-found"})))))

(def PRESIGN-BATCH 100)

(def PRESIGN-TTL "seconds a presigned URL lives (the broker signs it for ttl; the store refuses it after: 403 \"Request has
  expired\")" 300)

(defn presign-requests
  "the POST …/presign requests naming every key — PRESIGN-BATCH keys a request ({keys mode ttl}) — and the chunk each
   names: [[req keys] …]"
  ([cfg mode shas] (presign-requests cfg mode shas PRESIGN-TTL))
  ([cfg mode shas ttl]
   (let [url (domain-url cfg "/presign")]
     (mapv (fn [ks] [(post cfg url {"keys" (vec ks) "mode" (name mode) "ttl" ttl}) (vec ks)])
           (partition-all PRESIGN-BATCH (distinct shas))))))

(defn presign-urls
  "{sha url} from the answers of presign-requests' requests (in their order); throws on a failed call"
  [rks resps]
  (reduce (fn [acc [[req ks] resp]]
            (ok! resp "POST" (:url req))
            (merge acc (select-keys (get (body-of resp) "urls") ks)))
          {} (map vector rks resps)))

(defn presign
  "POST …/presign {keys mode ttl} → {sha url} (B-creds, WIRE.md §8): PRESIGN-BATCH keys a call, every call sent TOGETHER
   (one requests step: a round of 1,000 keys is one round trip, not ten in turn); mode read | write | head | delete"
  ([cfg mode shas] (presign cfg mode shas PRESIGN-TTL))
  ([cfg mode shas ttl]
   (let [rks (presign-requests cfg mode shas ttl)]
     (if (empty? rks)
       (r/done {})
       (r/requests (mapv first rks) (fn [resps] (r/done (presign-urls rks resps))))))))
