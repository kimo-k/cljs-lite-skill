# Lite-Mode Diagnostic Setup

`lite.bb` needs a single build key, `:cljs-lite-skill/build`, in `shadow-cljs.edn`.
Both the measure and diagnostic runs use this same key — `lite.bb` redirects output
and injects diagnostic compiler options at runtime via `--config-merge`.

---

## Requirements

- **Babashka** — `bb` on PATH
- **clj-kondo** — on PATH (for source violation analysis)
- **brotli** — on PATH (for compressed size reporting)
- **shadow-cljs** — via npm (`npx shadow-cljs`) or clojure deps

---

## 1. Check what's already there

```bash
bb /path/to/lite.bb validate
```

Reports whether `:cljs-lite-skill/build` exists. If missing, prints a suggested
template derived from the first available browser build.

**Important:** the auto-derived template is a starting point only. Before adding
`:cljs-lite-skill/build`, confirm with the user:
- Which entry point (`init-fn`) should be the root of the build?
- Should it mirror a multi-module production build, or is a single module enough?

The goal is a build that produces the artifact the user actually wants to optimize.

---

## 2. Add `:cljs-lite-skill/build` to shadow-cljs.edn

For a single-module app:

```edn
:cljs-lite-skill/build
{:target     :browser
 :modules    {:main {:init-fn your.ns/main}}
 :output-dir "resources/public/js"
 :build-hooks [(shadow.cljs.build-report/hook)]
 :release    {:compiler-options {:lite-mode true :elide-to-string true}}}
```

For a multi-module app, mirror the production build's modules exactly:

```edn
:cljs-lite-skill/build
{:target      :browser
 :modules     {:main {:init-fn your.ns/main}
               :lazy {:init-fn your.other.ns/start!, :depends-on #{:main}}}
 :output-dir  "resources/public/js"
 :build-hooks [(shadow.cljs.build-report/hook)]
 :release     {:compiler-options {:lite-mode true :elide-to-string true}}}
```

Note: the diagnostic run uses the same modules. `:pseudo-names true` causes Closure
to redistribute some symbols across module boundaries, which adds noise to non-root
modules — but `main.js` still contains all the relevant names for diagnosis.

---

## 3. Build and check

```bash
bb /path/to/lite.bb build advanced [cmd-prefix…]

# cmd-prefix is how to invoke shadow-cljs in this project.
# Default if omitted: npx shadow-cljs
# For clojure deps projects: clojure -M:<your-aliases>

bb /path/to/lite.bb check advanced
```

---

## 3b. Source root constraint

`lite.bb`'s clj-kondo integration assumes project sources live under `src/`. It
constructs file paths as `"src/" + <source-relative-path>` and silently skips any
path that doesn't exist on disk. If your project uses a different source root
(e.g. `sources/`, `src/cljs/`), kondo violations will not appear in `check` output.

In that case, disable the kondo step by leaving `clj-kondo` off PATH, or edit
`lite-kondo` in `lite.bb` to adjust the prefix.

## 4. Add .cljs-lite-skill/ to .gitignore

```
/.cljs-lite-skill/
```
