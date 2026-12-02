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
