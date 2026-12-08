(ns eve.xxh3
  "eve's xxh3 feature (adapters/README.md), the inbuilt root: no host XXH3. xxh3-128-over is nil, so eve.hamt-util
   registers nothing and its portable XXH3-128 (u64s as u32 limbs) serves. A host with 64-bit integers names its own
   root before this one (adapters/xxh3/jvm: the JVM and babashka); its xxh3-128-over takes eve.hamt-util's 192-byte
   secret and returns a byte array -> 16-byte digest fn, held by test/eve/xxh3_kat_test.cljc to the portable digest.")

(def xxh3-128-over
  "nil: this host has no native XXH3-128 (eve.hamt-util's portable one serves)"
  nil)
