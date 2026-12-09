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
  "cfg with a route index (:routes, an atom {seal-hex address-hex}) and an inline index (:inline, an atom {seal-hex
   bytes}: the small value children a packed parent carried, eve.net.route kind 5) when it has none"
  [cfg]
  (cond-> cfg
    (not (:routes cfg)) (assoc :routes (atom {}))
    (not (:inline cfg)) (assoc :inline (atom {}))))

(defn- inline-index [cfg] (:inline cfg))

(defn learn-inline! "the {seal bytes} added to cfg's inline index" [cfg m]
  (when-let [ix (inline-index cfg)]
    (when (seq m) (swap! ix merge m)))
  nil)

(defn inline-of "the bytes cfg's inline index holds for a seal (a value child its parent carried), or nil" [cfg seal]
  (when-let [ix (inline-index cfg)] (get @ix seal)))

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

(defn- meta-bands
  "{seal band} of the records among blocks that carry their attestation in their metadata (eve.net.codec's encode: an
   attested record's image, ::attest)"
  [blocks]
  (into {} (keep (fn [[s img]] (when-let [at (codec/attestation img)] [s (codec/attest-band at)]))) blocks))

(defn- inline-body? "is a block body one a packed parent carries inline: a value block of at most INLINE-MAX bytes" [body]
  (and (<= (b/bcount body) route/INLINE-MAX) (= :value (codec/block-kind body))))

(defn route-blocks!
  "{seal {:address :blob}} of the tree blocks ({seal body}: collection and value blocks, their seals named by
   eve.net.codec/child-keys) routed bottom-up — a child outside them by cfg's route index — and learned. bands ({seal
   band}, and the attestation an image carries in its metadata) names the records among them: each a RECORD blob
   (eve.net.route kind 4, its band beside its image, its seal the record's digest)"
  ([cfg blocks] (route-blocks! cfg blocks {}))
  ([cfg blocks bands]
   (let [rs (route/route-all blocks codec/child-keys (fn [s] (address-of cfg s)) (merge (meta-bands blocks) bands)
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
  "the body of blob bs for seal k (believe-parts' checks): a record's image, carrying the attestation its band names
   (eve.net.codec/with-band: decode gives the record its attestation, and encode keys it by its digest again)"
  [cfg k bs kids]
  (let [p (believe-parts cfg k bs kids)]
    (if-let [band (:band p)] (codec/with-band (:body p) band) (:body p))))

(defn- get-addresses
  "{address blob} of every address: each 100 presigned (one call), then their presigned GETs, PARALLEL at a time, each
   blob's XXH3-128 checked against its address"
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

(defn fetch-blocks
  "{seal body} of every seal (tree blocks: collections and value blocks) — each routed by cfg's route index (a seal with
   no route throws :no-route), GET from the store by its address, and believed only when the SHA-256 of what its seal
   covers is the seal; the routes its trailer names are learned. A record's body is its image (fetch-block-parts for its
   band)"
  [cfg ks]
  (let [ks (vec (distinct ks))
        inl (into {} (keep (fn [k] (when-let [bs (inline-of cfg k)] [k bs]))) ks)
        addr (into {} (keep (fn [k] (when-not (contains? inl k) [k (route-of! cfg k)]))) ks)]
    (r/fmap (get-addresses cfg (vals addr))
            (fn [blobs] (into inl (map (fn [[k a]] [k (believe cfg k (get blobs a) codec/child-keys)])) addr)))))

(defn fetch-block-parts
  "{seal {:body :band}} of every seal — fetch-blocks' routes and checks, a record's band beside its image (:band nil at
   every other kind): what an adopt of a record needs (its digest covers the band)"
  [cfg ks]
  (let [ks (vec (distinct ks))
        inl (into {} (keep (fn [k] (when-let [bs (inline-of cfg k)] [k {:body bs :band nil}]))) ks)
        addr (into {} (keep (fn [k] (when-not (contains? inl k) [k (route-of! cfg k)]))) ks)]
    (r/fmap (get-addresses cfg (vals addr))
            (fn [blobs] (into inl (map (fn [[k a]] [k (select-keys (believe-parts cfg k (get blobs a) codec/child-keys)
                                                                    [:body :band])]))
                              addr)))))

(defn fetch-refs
  "{reference body} of every reference (a root key, a graft key: address ‖ seal) — GET by its address and believed only
   when its body's SHA-256 is its seal; (kids body) the seals the body names (its trailer's routes, learned)"
  [cfg refs kids]
  (let [refs (vec (distinct refs))]
    (doseq [x refs]
      (when-not (route/ref? x)
        (throw (ex-info (str "eve.net.blobs: not a reference (written before the 2026-12-07 break?): " (pr-str x))
                        {:type :old-format :key x}))))
    (r/fmap (get-addresses cfg (map route/ref-address refs))
            (fn [blobs] (into {} (map (fn [x] [x (believe cfg (route/ref-seal x) (get blobs (route/ref-address x)) kids)])) refs)))))

(defn fetch-ref-blobs
  "{reference blob} of every reference — fetch-refs' checks (its XXH3-128 the reference's address, its body's SHA-256
   the seal, its routes learned), answering the whole stored blob (a stamped root's own header with it: route/parts)"
  [cfg refs kids]
  (let [refs (vec (distinct refs))]
    (doseq [x refs]
      (when-not (route/ref? x)
        (throw (ex-info (str "eve.net.blobs: not a reference (written before the 2026-12-07 break?): " (pr-str x))
                        {:type :old-format :key x}))))
    (r/fmap (get-addresses cfg (map route/ref-address refs))
            (fn [blobs] (into {} (map (fn [x] (let [bs (get blobs (route/ref-address x))]
                                                (believe cfg (route/ref-seal x) bs kids)
                                                [x bs])))
                              refs)))))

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
