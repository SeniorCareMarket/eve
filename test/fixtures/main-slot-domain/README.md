# A disk domain written by `main` (slot atoms)

Written 2026-12-02 by eve `5fd292e` (`release/eve-view-type`, before FORMAT-DECISIONS §13) on the JVM, with
`gen.clj` here:

```
clojure -M gen.clj <dir>/main-slots
```

Two named atoms, each a slot of the root's table (slots 1 and 2): `fixture/a` = `{:n 2 :tags [:x :y]}` (made
`{:n 1 :tags [:x :y]}`, then `(swap! x update :n inc)`) and `fixture/b` = `[1 2 3]`. The domain is journaled
(`:jlog-slots 16`) and was closed cleanly. `test/eve/atom_block_disk_test.clj` copies it to a scratch path, opens it
with this build (recovery from the log: no process holds it), reads and writes the slot atoms, and makes block atoms
beside them.

Since 2026-12-08 this domain is the **old format**: its root magic is V2 (`0x524F4F55`) and its maps and sets navigate
by Murmur3_x86_32, where this build's tries navigate by `eve.hamt-util/key-hash` (the int32 fold of XXH3-128) and its
domains carry V3 (`0x524F4F56`). The test now pins that the open is refused by name (`:eve.atom/murmur-domain`) and
that not one byte of the copy is written. Do not regenerate it: it is the refusal's input.
