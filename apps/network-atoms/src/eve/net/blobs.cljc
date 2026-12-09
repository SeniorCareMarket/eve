(ns eve.net.blobs
  "Blobs to and from the object store as sans-IO steps (eve.net.run), the protocol of vs.net.blob-io in portable cljc:
   every URL comes from the broker's /presign (B-creds, WIRE.md §8 — the client holds no store credential), every blob
   goes DIRECT to the store (never a /blob/<sha> endpoint).

   ADDRESSED BY XXH3-128, SEALED BY SHA-256 (WIRE.md §5, §7 — the v2 wire, eve.net.route). A caller names a block by its
   SEAL (64 hex: the SHA-256 of its body, the 32 bytes its parent's slot carries; a set root's XOR 0xEE…) and gets its
   BODY back; the store names it by its ADDRESS (32 hex: the XXH3-128 of the stored blob, body ‖ route trailer). The
   ROUTE INDEX (cfg :routes, an atom of seal → address: with-routes) turns one into the other. It learns from the
   trailer of a blob whose body was believed, a reference's pair, and a blob this client routed; the first route learned
   for a seal is kept. The trailer is outside the seal, so a blob whose trailer lies can only misroute a child — and
   the child it misroutes fails its own seal check: a misroute is refused, never believed. A fetched blob is believed iff its XXH3-128 is the address it was
   GET from AND its body's SHA-256 is the seal that named it: THE SEAL IS THE CHECK, the address only routes (XXH3 has no
   adversarial collision resistance). Uploads HEAD first and skip a blob the store holds (the dedup of P2).

   Config: the wire's {:endpoint :domain-id :api-key}, :routes (with-routes adds it), and optional :gak, the domain's
   32-byte group key: with it every blob is stored ENCRYPTED (G4, eve.net.crypto) under the block key HKDF(gak, nonce =
   the blob's 16-byte address, page 0, slot 0) — any reader holding the gak derives it from the address alone — and
   decrypted on fetch before the checks (the address and the seal are the plaintext's).

   BYTES ARE BINARIES (eve.bin, eve.net.bytes): a GET asks the host for the body's bytes (:as :bytes) and views the
   host's array where it lies (no copy); the body, band, header and routes a blob is believed by are views of it; a PUT
   hands the host the binary's own array (:body-as :bytes). No base64 and no byte vector between the store and a body.

   PRESIGNED URLS ARE KEPT AND FETCHED AHEAD (MEASURED 2026-12-09: a live v2 mirror click spent 16.5 s of 45.4 s in one
   /presign call a fetch round, 0.4 to 2.7 s each; the client still holds no store key, WIRE.md §8). cfg's :urls cache
   holds each read URL with its expiry — the clock read just BEFORE the /presign call was sent, plus wire/PRESIGN-TTL —
   and a round uses a cached URL only while URL-MARGIN-MS or more of its life remains at the moment its GET batch is
   sent (a URL past expiry answers 403 \"Request has expired\": never sent). When a round's blobs are believed, the
   addresses their trailers route (the next round's likely reads) are presigned IN THE BACKGROUND (eve.net.run's :start)
   while the caller adopts; the next round joins that call and finds its URLs cached. A round's misses are presigned in
   one requests step, PRESIGN-BATCH keys a call. A platform with no clock (:now-ms) caches nothing and presigns each
   chunk just before its GETs, as before.

   A RECORD's attestation rides beside its image, never on it (a binary carries no metadata: eve.net.codec): cfg's
   band index (:bands, an atom {seal band}) holds the band of every record blob believed or routed here, and
   (attest-of cfg) answers a decode the attestation a record's seal names — a seal is SHA-256(image ‖ band), so the band
   a seal was believed with is the only one it names.

   NAMED LIMIT: the route index is never trimmed while the handle lives (as vs.base.net.tree's registry): one entry per
   block the handle read or wrote."
  (:require [eve.net.run :as r]
            [eve.net.wire :as wire]
            [eve.net.bytes :as b]
            [eve.net.crypto :as crypto]
            [eve.net.codec :as codec]
            [eve.net.route :as route]))

;; ── the route index: seal → address ──────────────────────────────────────────────────────────────────────────────

(defn with-routes
  "cfg with a route index (:routes, an atom {seal-hex address-hex}), an inline index (:inline, an atom {seal-hex
   bytes}: the small value children a packed parent carried, eve.net.route kind 5), a band index (:bands, an atom
   {seal-hex band}: the records' attested bands) and a read-URL cache (:urls, an atom {:fresh {address {:url :exp}}
   :pending [background presign …]}) when it has none"
  [cfg]
  (cond-> cfg
    (not (:routes cfg)) (assoc :routes (atom {}))
    (not (:inline cfg)) (assoc :inline (atom {}))
    (not (:bands cfg)) (assoc :bands (atom {}))
    (not (:urls cfg)) (assoc :urls (atom {:fresh {} :pending []}))))

(defn- inline-index [cfg] (:inline cfg))

(defn learn-inline! "the {seal bytes} added to cfg's inline index" [cfg m]
  (when-let [ix (inline-index cfg)]
    (when (seq m) (swap! ix merge m)))
  nil)

(defn inline-of "the bytes cfg's inline index holds for a seal (a value child its parent carried), or nil" [cfg seal]
  (when-let [ix (inline-index cfg)] (get @ix seal)))

(defn learn-bands! "the {seal band} of records added to cfg's band index" [cfg m]
  (when-let [ix (:bands cfg)]
    (when (seq m) (swap! ix merge m)))
  nil)

(defn band-of-seal "the attested band cfg's band index holds for a record's seal, or nil (not a record, or not seen)" [cfg seal]
  (when-let [ix (:bands cfg)] (get @ix seal)))

(defn attest-of
  "a function of a seal to the attestation of the record under it (eve.net.codec/band-attestation of its band), or nil
   — the attest-of eve.net.codec's decode / decode-rec / value-of-band take, over cfg's band index"
  [cfg]
  (fn [seal] (when-let [bd (band-of-seal cfg seal)] (codec/band-attestation bd))))

(defn attested-bands
  "{seal band} of {seal attestation} (eve.net.codec's encode :attested, encode-rec's third): the bands route-blocks!
   stores each record with"
  [attested]
  (into {} (map (fn [[k at]] [k (codec/attest-band at)])) attested))

(defn- index "cfg's route index, or nil (a config with none learns nothing and routes nothing)" [cfg] (:routes cfg))

(defn learn! "the [seal address] pairs added to cfg's route index — a seal it routes already keeps its route" [cfg pairs]
  (when-let [ix (index cfg)]
    (when (seq pairs)
      (swap! ix (fn [m] (reduce (fn [m [s a]] (if (contains? m s) m (assoc m s a))) m pairs)))))
  nil)

(defn address-of "the address cfg's route index holds for a seal, or nil" [cfg seal]
  (when-let [ix (index cfg)] (get @ix seal)))

(defn- route-of! [cfg seal]
  (or (address-of cfg seal)
      (throw (ex-info (str "eve.net.blobs: no route for seal " seal) {:type :no-route :seal seal}))))

(defn- ctx-of [cfg addr] {:gak (:gak cfg) :nonce (b/unhex addr) :page-id 0 :slot-idx 0})

(defn- stored-bytes "the bytes stored for the blob at addr: encrypted when cfg has a gak" [cfg addr bs]
  (if (:gak cfg) (crypto/encrypt-blob (ctx-of cfg addr) bs) bs))

(defn- plain-bytes "the plaintext of stored bytes" [cfg addr bs]
  (if (:gak cfg) (crypto/decrypt-blob (ctx-of cfg addr) bs) bs))

(defn key-of
  "the SEAL of a body: its SHA-256 hex — XOR 0xEE… when `set-root?` (the key a parent's slot and the kernel's SHA table
   name it by; its store key is its blob's address)"
  [_cfg bs set-root?]
  (b/hex (if set-root? (b/xor-byte (route/seal bs) 0xEE) (route/seal bs))))

(defn address-ok?
  "do the bytes answer to the key: an ADDRESS (32 hex) — a stored blob whose XXH3-128 it is; a SEAL (64 hex) — a body
   whose SHA-256 it is (a set root's XOR 0xEE…); a REFERENCE (96 hex) — a stored blob answering to both"
  [_cfg k bs]
  (cond (route/address? k) (= k (route/address-hex bs))
        (route/seal? k) (route/seal-ok? k bs)
        (route/ref? k) (try (route/ref-ok? k bs) (catch #?(:clj Exception :cljs :default) _ false))
        :else false))

(defn- inline-body? "is a block body one a packed parent carries inline: a value block of at most INLINE-MAX bytes" [body]
  (and (<= (b/bcount body) route/INLINE-MAX) (= :value (codec/block-kind body))))

(defn route-blocks!
  "{seal {:address :blob}} of the tree blocks ({seal body}: collection and value blocks, their seals named by
   eve.net.codec/child-keys) routed bottom-up — a child outside them by cfg's route index — and learned. bands ({seal
   band}: attested-bands of encode's :attested, or a host's) names the records among them: each a RECORD blob
   (eve.net.route kind 4, its band beside its image, its seal the record's digest), its band learned"
  ([cfg blocks] (route-blocks! cfg blocks {}))
  ([cfg blocks bands]
   (learn-bands! cfg bands)
   (let [rs (route/route-all blocks codec/child-keys (fn [s] (address-of cfg s)) bands
                             {:inline? (fn [_s body] (inline-body? body))
                              :inline-of (fn [s] (inline-of cfg s))})]
     (learn! cfg (map (fn [[s {:keys [address]}]] [s address]) rs))
     ;; the small values a parent carried inline, remembered: a later swap that keeps one carries it inline again
     (learn-inline! cfg (into {} (filter (fn [[_ body]] (inline-body? body))) blocks))
     rs)))

(def PARALLEL "requests sent together — 32 at a time" 32)

(defn- in-batches
  "one requests step per PARALLEL-wide chunk of xs, (reqs-of chunk) its requests, folding (f acc chunk answers)"
  [xs reqs-of f init]
  (letfn [(go [left acc]
            (if (empty? left)
              (r/done acc)
              (let [chunk (vec (take PARALLEL left))]
                (r/requests (reqs-of chunk) (fn [resps] (go (drop PARALLEL left) (f acc chunk resps)))))))]
    (go (seq xs) init)))

(defn- presigned
  "(step urls chunk) for each wire/PRESIGN-BATCH-wide chunk of xs in turn, the chunk presigned (mode) just before its
   step runs, folding (f acc step's-answer) — a URL is used within its own chunk's few batches, never after the whole
   set's (MEASURED 2026-12-09: the m9k import presigned a channel's thousands of PUTs in one go, and the PUTs sent after
   the 300 s URLs expired answered 403)"
  [cfg mode xs step f init]
  (letfn [(go [left acc]
            (if (empty? left)
              (r/done acc)
              (let [chunk (vec (take wire/PRESIGN-BATCH left))]
                (r/then (wire/presign cfg mode chunk)
                        (fn [urls] (r/then (step urls chunk)
                                           (fn [v] (go (drop wire/PRESIGN-BATCH left) (f acc v)))))))))]
    (go (seq (vec (distinct xs))) init)))

(defn- short-key "k's first 16 characters (all of a shorter one), for a message" [k]
  (let [k (str k)] (if (< 16 (count k)) (str (subs k 0 16) "…") k)))

(defn- got
  "the plaintext blob a GET of address a answered (:as :bytes: the host's array, viewed where it lies — no copy), its
   XXH3-128 checked against a; throws on a failed GET or a mismatch (a misfiled object: the address routes, it vouches
   for nothing)"
  [cfg a resp]
  (let [s (:status resp)]
    (when (or (contains? resp :error) (nil? s) (< s 200) (>= s 300))
      (throw (ex-info (str "Blob fetch failed: " (short-key a) " -> " (or s (:error resp))) {:status s :address a})))
    (let [bs (plain-bytes cfg a (b/as-bin (:body resp)))]
      (if (= a (route/address-hex bs))
        bs
        (throw (ex-info (str "blob address mismatch: asked for " a ", received " (route/address-hex bs)) {:address a}))))))

(defn- believe-parts
  "the parts of blob bs for seal k (eve.net.route/parts) — the SHA-256 of what its seal covers (its body; a record's
   image ‖ band) checked against k (THE CHECK), its trailer's routes learned (kids names the seals of the body, the image
   alone at a record); throws ex-info {:sha k} when the blob is not the one k names"
  [cfg k bs kids]
  (let [p (route/parts bs)
        sealed (route/sealed p)]
    (when-not (route/seal-ok? k sealed)
      (throw (ex-info (str "blob hash mismatch: asked for " k ", received " (route/seal-hex sealed)) {:sha k :type :seal-mismatch})))
    (let [ks (kids (:body p))]
      (learn! cfg (route/learned ks (:routes p)))
      (when (seq (:inline p)) (learn-inline! cfg (route/learned-inline ks (:inline p)))))
    p))

(defn- believe
  "the body of blob bs for seal k (believe-parts' checks): a record's image, its band learned into cfg's band index
   (attest-of: decode gives the record its attestation, and encode keys it by its digest again)"
  [cfg k bs kids]
  (let [p (believe-parts cfg k bs kids)]
    (when-let [band (:band p)] (learn-bands! cfg {k band}))
    (:body p)))

(defn- get-addresses
  "{address blob} of every address: each 100 presigned (one call), then their presigned GETs, PARALLEL at a time, each
   blob's XXH3-128 checked against its address — the path of a platform with no clock"
  [cfg as]
  (presigned cfg :read as
             (fn [urls as]
               (doseq [a as]
                 (when (nil? (get urls a)) (throw (ex-info (str "no presigned URL for " (short-key a)) {:address a}))))
               (in-batches as
                           (fn [chunk] (mapv (fn [a] {:method "GET" :url (get urls a) :headers {} :body nil :as :bytes}) chunk))
                           (fn [acc chunk resps] (reduce (fn [acc [a resp]] (assoc acc a (got cfg a resp))) acc (map vector chunk resps)))
                           {}))
             merge {}))

;; ── the read-URL cache and the background presign ───────────────────────────────────────────────────────────────

(def URL-MARGIN-MS "a cached URL is sent only while this much of its life remains (ms)" 60000)
(def PREFETCH-MAX "the most addresses one round presigns ahead for the next" 1000)

(defn- url-cache [cfg] (:urls cfg))

(defn- live-urls
  "{address {:url :exp}} of the addrs cfg's cache holds a URL for with URL-MARGIN-MS or more of its life left at t"
  [cfg addrs t]
  (let [m (:fresh @(url-cache cfg))]
    (into {} (keep (fn [a] (when-let [u (get m a)] (when (<= (+ t URL-MARGIN-MS) (:exp u)) [a u])))) addrs)))

(defn- cache-urls!
  "{address {:url :exp}} of urls ({address url}) signed by a call sent at t0, added to cfg's cache (the expired dropped)"
  [cfg urls t0]
  (let [exp (+ t0 (* 1000 wire/PRESIGN-TTL))
        got (into {} (map (fn [[a u]] [a {:url u :exp exp}])) urls)]
    (swap! (url-cache cfg) update :fresh (fn [m] (merge (into {} (filter (fn [[_ u]] (< t0 (:exp u)))) m) got)))
    got))

(defn- join-pending
  "a step answering nil once every background presign of cfg's cache naming one of addrs is joined, its URLs cached
   (one that failed is dropped: it was a guess, and the round presigns what it still lacks)"
  [cfg addrs]
  (let [c (url-cache cfg)
        want (set addrs)
        ps (filterv (fn [p] (some want (:addrs p))) (:pending @c))]
    (reduce (fn [step p]
              (r/then step
                      (fn [_]
                        (r/join (:join p)
                                (fn [resps]
                                  (swap! c update :pending (fn [v] (filterv (fn [q] (not (identical? q p))) v)))
                                  (try (cache-urls! cfg (wire/presign-urls (:rks p) resps) (:t0 p))
                                       (catch #?(:clj Exception :cljs :default) _ nil))
                                  (r/done nil))))))
            (r/done nil) ps)))

(defn- presign-now
  "a step answering {address {:url :exp}} of addrs presigned at t (one requests step, PRESIGN-BATCH a call), cached"
  [cfg addrs t]
  (if (empty? addrs)
    (r/done {})
    (r/fmap (wire/presign cfg :read addrs) (fn [urls] (cache-urls! cfg urls t)))))

(defn- prefetch
  "a step that starts the background presign of the addresses of addrs cfg's cache neither holds live nor awaits (at
   most PREFETCH-MAX: the next round's likely reads) and answers nil at once"
  [cfg addrs t]
  (let [c (url-cache cfg)
        awaited (into #{} (mapcat :addrs) (:pending @c))
        live (live-urls cfg addrs t)
        want (vec (take PREFETCH-MAX (remove (fn [a] (or (contains? live a) (contains? awaited a))) (distinct addrs))))]
    (if (empty? want)
      (r/done nil)
      (let [rks (wire/presign-requests cfg :read want)]
        (r/start (mapv first rks)
                 (fn [p]
                   (swap! c update :pending
                          (fn [v] (conj (filterv (fn [q] (< t (+ (:t0 q) (* 1000 wire/PRESIGN-TTL)))) v)
                                        {:addrs (set want) :t0 t :rks rks :join p})))
                   (r/done nil)))))))

(defn- get-batches
  "{address value} of as GET PARALLEL at a time by urls ({address {:url :exp}}) — a batch's URL with under
   URL-MARGIN-MS left at its send signed again first — each blob through (on-blob a blob) → [value next-addresses];
   then the next addresses presigned in the background"
  [cfg as urls on-blob]
  (letfn [(send [chunk urls]
            (doseq [a chunk]
              (when (nil? (get urls a)) (throw (ex-info (str "no presigned URL for " (short-key a)) {:address a}))))
            (r/requests (mapv (fn [a] {:method "GET" :url (:url (get urls a)) :headers {} :body nil :as :bytes}) chunk)
                        (fn [resps] (r/done (mapv (fn [a resp] (on-blob a (got cfg a resp))) chunk resps)))))
          (go [left urls acc nexts]
            (if (empty? left)
              (r/now (fn [t] (r/then (prefetch cfg (remove (set as) nexts) t) (fn [_] (r/done acc)))))
              (let [chunk (vec (take PARALLEL left))]
                (r/now
                 (fn [tb]
                   (let [stale (filterv (fn [a] (let [u (get urls a)] (or (nil? u) (< (:exp u) (+ tb URL-MARGIN-MS))))) chunk)]
                     (r/then (presign-now cfg stale tb)
                             (fn [again]
                               (let [urls (merge urls again)]
                                 (r/then (send chunk urls)
                                         (fn [vs]
                                           (go (drop PARALLEL left) urls
                                               (into acc (map (fn [a [v _]] [a v]) chunk vs))
                                               (into nexts (mapcat second) vs)))))))))))))]
    (go (seq as) urls {} [])))

(defn- get-round
  "{address value} of a ROUND's addresses: each GET by a cached URL or one presigned now (the round's misses in one
   requests step, after joining the background presign that named them), get-batches' sends and checks, (on-blob a
   blob) → [value next-addresses] for each. With no clock or no cache: get-addresses, nothing kept, nothing ahead"
  [cfg as on-blob]
  (let [as (vec (distinct as))]
    (r/now
     (fn [t]
       (if (or (nil? t) (nil? (url-cache cfg)))
         (r/fmap (get-addresses cfg as) (fn [blobs] (into {} (map (fn [a] [a (first (on-blob a (get blobs a)))])) as)))
         (r/then (join-pending cfg as)
                 (fn [_]
                   (let [have (live-urls cfg as t)]
                     (r/then (presign-now cfg (vec (remove have as)) t)
                             (fn [fresh] (get-batches cfg as (merge have fresh) on-blob)))))))))))

(defn- next-addresses
  "the addresses cfg's route index holds for the seals (the inline ones carried, never fetched)"
  [cfg seals]
  (keep (fn [s] (when-not (inline-of cfg s) (address-of cfg s))) seals))

(defn- by-address
  "get-round's on-blob for the keys of k->a ({key address}): {key (believe key blob)} for EVERY key routed to the
   address (each checked on its own: a lying trailer that routes a second seal to a blob is refused, never believed),
   and the addresses of the seals (kids value) names — what comes next"
  [cfg k->a believe kids]
  (let [a->ks (reduce (fn [m [k a]] (update m a (fnil conj []) k)) {} k->a)]
    (fn [a bs] (let [vs (into {} (map (fn [k] [k (believe k bs)])) (get a->ks a))]
                 [vs (next-addresses cfg (mapcat kids (vals vs)))]))))

(defn fetch-blocks
  "{seal body} of every seal (tree blocks: collections and value blocks) — each routed by cfg's route index (a seal with
   no route throws :no-route), GET from the store by its address, and believed only when the SHA-256 of what its seal
   covers is the seal; the routes its trailer names are learned. A record's body is its image (fetch-block-parts for its
   band)"
  [cfg ks]
  (let [ks (vec (distinct ks))
        inl (into {} (keep (fn [k] (when-let [bs (inline-of cfg k)] [k bs]))) ks)
        addr (into {} (keep (fn [k] (when-not (contains? inl k) [k (route-of! cfg k)]))) ks)]
    (r/fmap (get-round cfg (vals addr) (by-address cfg addr (fn [k bs] (believe cfg k bs codec/child-keys)) codec/child-keys))
            (fn [vs] (into inl (map (fn [[k a]] [k (get-in vs [a k])])) addr)))))

(defn fetch-block-parts
  "{seal {:body :band}} of every seal — fetch-blocks' routes and checks, a record's band beside its image (:band nil at
   every other kind): what an adopt of a record needs (its digest covers the band)"
  [cfg ks]
  (let [ks (vec (distinct ks))
        inl (into {} (keep (fn [k] (when-let [bs (inline-of cfg k)] [k {:body bs :band nil}]))) ks)
        addr (into {} (keep (fn [k] (when-not (contains? inl k) [k (route-of! cfg k)]))) ks)]
    (r/fmap (get-round cfg (vals addr) (by-address cfg addr (fn [k bs] (select-keys (believe-parts cfg k bs codec/child-keys) [:body :band]))
                                                   (fn [v] (codec/child-keys (:body v)))))
            (fn [vs] (into inl (map (fn [[k a]] [k (get-in vs [a k])])) addr)))))

(defn fetch-refs
  "{reference body} of every reference (a root key, a graft key: address ‖ seal) — GET by its address and believed only
   when its body's SHA-256 is its seal; (kids body) the seals the body names (its trailer's routes, learned)"
  [cfg refs kids]
  (let [refs (vec (distinct refs))]
    (doseq [x refs]
      (when-not (route/ref? x)
        (throw (ex-info (str "eve.net.blobs: not a reference (written before the 2026-12-07 break?): " (pr-str x))
                        {:type :old-format :key x}))))
    (r/fmap (get-round cfg (map route/ref-address refs)
                       (by-address cfg (into {} (map (fn [x] [x (route/ref-address x)])) refs)
                                   (fn [x bs] (believe cfg (route/ref-seal x) bs kids)) kids))
            (fn [vs] (into {} (map (fn [x] [x (get-in vs [(route/ref-address x) x])])) refs)))))

(defn fetch-ref-blobs
  "{reference blob} of every reference — fetch-refs' checks (its XXH3-128 the reference's address, its body's SHA-256
   the seal, its routes learned), answering the whole stored blob (a stamped root's own header with it: route/parts)"
  [cfg refs kids]
  (let [refs (vec (distinct refs))]
    (doseq [x refs]
      (when-not (route/ref? x)
        (throw (ex-info (str "eve.net.blobs: not a reference (written before the 2026-12-07 break?): " (pr-str x))
                        {:type :old-format :key x}))))
    (r/fmap (get-round cfg (map route/ref-address refs)
                       (by-address cfg (into {} (map (fn [x] [x (route/ref-address x)])) refs)
                                   (fn [x bs] [bs (believe cfg (route/ref-seal x) bs kids)]) (fn [[_ body]] (kids body))))
            (fn [vs] (into {} (map (fn [x] [x (first (get-in vs [(route/ref-address x) x]))])) refs)))))

(defn believe-ref
  "the body of the stored blob bs for the reference x — its XXH3-128 checked against x's address and its body's SHA-256
   against x's seal, its routes learned (kids names the body's seals); throws ex-info {:type :root-mismatch}"
  [cfg x bs kids]
  (when-not (route/ref? x)
    (throw (ex-info (str "eve.net.blobs: not a reference (written before the 2026-12-07 break?): " (pr-str x))
                    {:type :old-format :key x})))
  (when-not (= (route/ref-address x) (route/address-hex bs))
    (throw (ex-info (str "the blob does not hash to the address of " x) {:type :root-mismatch :key x})))
  (try (believe cfg (route/ref-seal x) bs kids)
       (catch #?(:clj Exception :cljs :default) e
         (if (= :seal-mismatch (:type (ex-data e)))
           (throw (ex-info (str "the blob's body does not hash to the seal of " x) {:type :root-mismatch :key x}))
           (throw e)))))

(defn- head-missing
  "the keys whose presigned HEAD does not answer 200, PARALLEL HEADs at a time"
  [heads ks]
  (in-batches ks
              (fn [chunk] (mapv (fn [k] {:method "HEAD" :url (get heads k) :headers {} :body nil}) chunk))
              (fn [missing chunk resps]
                (into missing (keep (fn [[k resp]] (when-not (= 200 (:status resp)) k)) (map vector chunk resps))))
              []))

(defn- put-all
  "a presigned PUT of each missing address's blob (encrypted under a gak), PARALLEL at a time — each batch's bodies
   built first, then its URLs signed, then sent, so a URL is never older than its own batch's requests (MEASURED
   2026-12-09: the m9k import's 221 KB blob, its URL signed before its batch's bodies were built, answered the store's
   'AccessDenied: Request has expired' over five minutes later); throws on a non-2xx. The addresses PUT"
  [cfg blobs missing]
  (letfn [(go [left]
            (if (empty? left)
              (r/done (vec missing))
              (let [chunk (vec (take PARALLEL left))
                    bodies (mapv (fn [a] (b/host-bytes (stored-bytes cfg a (get blobs a)))) chunk)]
                (r/then (wire/presign cfg :write chunk)
                        (fn [puts]
                          (r/requests (mapv (fn [a body] {:method "PUT" :url (get puts a) :body body :body-as :bytes
                                                          :headers {"Content-Type" "application/octet-stream"}})
                                            chunk bodies)
                                      (fn [resps]
                                        (doseq [[a resp] (map vector chunk resps)]
                                          (let [s (:status resp)]
                                            (when (or (nil? s) (< s 200) (>= s 300))
                                              (throw (ex-info (str "Blob upload failed: " (short-key a) " -> "
                                                                   (or s (:error resp)))
                                                              {:status s :address a})))))
                                        (go (drop PARALLEL left)))))))))]
    (go (seq missing))))

(defn upload-blobs
  "PUTs every {address blob} of blobs the store does not hold yet (a presigned HEAD each first; 200 skips), and every
   one of fresh — blobs no store holds yet (a swap's graft: its epoch and roots name the swap) — with no HEAD: the
   addresses PUT"
  ([cfg blobs] (upload-blobs cfg blobs {}))
  ([cfg blobs fresh]
   (let [as (vec (keys blobs))
         all (merge blobs fresh)
         put! (fn [missing]
                (let [ps (into (vec missing) (remove (set missing) (keys fresh)))]
                  (if (empty? ps)
                    (r/done [])
                    (put-all cfg all (vec (distinct ps))))))]
     (if (empty? as)
       (put! [])
       (r/then (presigned cfg :head as head-missing into []) put!)))))

(defn upload-blocks
  "the tree blocks ({seal body}) routed (route-blocks!: a child outside them by the route index; bands the records
   among them) and uploaded as upload-blobs does; fresh ({seal body}) blobs with no routes PUT with no HEAD — the
   addresses PUT"
  ([cfg blocks] (upload-blocks cfg blocks {} {}))
  ([cfg blocks fresh] (upload-blocks cfg blocks fresh {}))
  ([cfg blocks fresh bands]
   (let [rs (route-blocks! cfg blocks bands)
         fr (into {} (map (fn [[s body]] (let [bl (route/blob body [])] [s {:address (route/address-hex bl) :blob bl}]))) fresh)]
     (learn! cfg (map (fn [[s {:keys [address]}]] [s address]) fr))
     (upload-blobs cfg (into {} (map (fn [[_ {:keys [address blob]}]] [address blob])) rs)
                   (into {} (map (fn [[_ {:keys [address blob]}]] [address blob])) fr)))))
