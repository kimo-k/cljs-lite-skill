# SSR + Lazy ESM CSR

> Apps that do server-side string rendering on the initial load and then lazily
> hydrate with a rich client-side renderer (e.g. replicant). Most lite-mode users
> don't need this — a single build is simpler.

## The Problem

If your app has an `:ssr` module (lite-mode, fast initial load) and a `:csr`
module (uses replicant or another lib that references `PersistentHashMap`), Shadow
CLJS's Lowest Common Ancestor algorithm **puts `PersistentHashMap` in the shared
parent module** — the one that loads up front. The size benefit of lite-mode is
lost for the initial load.

Verified experimentally:

| Build structure | ssr.js initial | csr.js lazy |
|---|---|---|
| `:csr` depends on `:ssr` | 33k brotli | 20k brotli |
| Sibling `:base {}` / `:ssr` / `:csr` | 32k (base) + 2k (ssr) = 34k | 20k brotli |
| **ESM split (solution below)** | **20k brotli** | **50k brotli** |

The sibling `:base` structure doesn't help: `cljs/core.cljs` is one source file,
placed in `:base` because both modules need it. Since `:csr` needs
`PersistentHashMap` (which lives in `cljs/core.cljs`), Closure keeps it in
`:base`. Cross-chunk code motion (`:cross-chunk-method-motion true`) did not move
it in practice.

## The Solution: `:target :esm` for CSR

Build `:ssr` as a normal `:target :browser` (lite-mode, 20k) and `:csr` as
`:target :esm`. ES modules are **module-scoped**: all top-level `var` declarations
are scoped to the module, not the global object. This means the `:csr` build's own
copy of `goog`, `cljs.core`, and `PersistentHashMap` never conflicts with `:ssr`'s
globals. No "already declared" errors.

**shadow-cljs.edn:**

```clojure
:ssr {:target      :browser
      :modules     {:ssr {:init-fn your.app.main/main}}
      :output-dir  "resources/public/js"
      :release     {:compiler-options {:lite-mode       true
                                       :elide-to-string true}}}

:csr {:target      :esm
      :modules     {:csr {:init-fn your.app.csr/start!}}
      :output-dir  "resources/public/js"
      :release     {:compiler-options {}}}
```

**index.html:**

```html
<script src="/js/ssr.js"></script>
<script type="module" src="/js/csr.js"></script>
```

The `type="module"` attribute is what enforces the ES module scope. Without it
the goog conflict returns.

## Why This Works

Shadow's ESM target patches `goog.global` to use `globalThis` (via
`replace-goog-global*` in `shadow.build.targets.esm`) so goog works correctly
inside module scope. The `:csr` module emits `export const $APP = {}` at the top,
confirming module semantics.

## State Sharing

With this split, `:ssr` and `:csr` have separate `system` atoms. This is fine
as long as the initial CSR state is derived deterministically (e.g.
`(demo/init-state {})` produces the same value on both sides). `:csr` does not
need to import any state from `:ssr`; it initialises independently and replicant
takes over the DOM from the SSR-rendered HTML.

If you do need to pass state across the boundary, export from `:ssr`:

```clojure
;; in ssr init-fn
(set! js/window.APP_STATE @system)
```

And read in `:csr`:

```clojure
;; in csr start!
(reset! system (js/window.APP_STATE))
```

## Tradeoffs

| Concern | ESM split | Single split-module build |
|---|---|---|
| Initial load | **20k** ✓ | 33–34k |
| Lazy CSR load | 50k | **20k** ✓ |
| Total bytes | 70k | 53k |
| Goog conflict risk | None (module scope) | None (same build) |
| Build complexity | Two separate builds | One build |

The ESM split wins on what matters for perceived performance (initial render
speed) at the cost of ~17k extra total bytes. The CSR payload is larger because
it contains a full self-contained cljs.core rather than just the delta over the
shared parent module.
