# LSP + Source Map Reverse Call Tracer

Answers the question: **"what code in my build keeps this banned lite-mode type alive?"**

Given a mangled JS symbol (e.g. `$cljs$core$ChunkedCons$$`), the tracer walks backwards
through the call graph of the Closure-compiled diag artifact, crossing from the JS layer
into the original CLJS source map, and stops when it finds callers that live outside
`cljs/core` and `goog/`. Those callers are the userland entry points that transitively
retain the leaked type.

This is implemented as `bb lite.bb trace <symbol> [label]`. The algorithm is documented
below for reference and debugging.

---

## Why not just use LSP call hierarchy?

Closure advanced-mode output makes standard `callHierarchy/incomingCalls` useless:
prototype methods are emitted as **anonymous** functions:

```javascript
$proto$$.$cljs$core$ISeqable$_seq$arity$1$ = function() { ... };
```

`prepareCallHierarchy` only recognises **named** function expressions — of which only
~13 exist in the entire artifact. Everything else is invisible to LSP call hierarchy.

Instead we use `textDocument/documentSymbol` (which does capture anonymous prototype
method bodies via their assignment targets) combined with text search and source map
lookup. No LSP call is needed after the initial `documentSymbol` request.

---

## Algorithm

### Step 1 — documentSymbol (one LSP call, ~3s)

Spawns `typescript-language-server --stdio`, opens the diag JS file, and requests
`textDocument/documentSymbol` with `hierarchicalDocumentSymbolSupport: true`. The
response is a tree of symbols with `range` (full body extent) and `children`.

The tree is flattened to a list of `(name, parent, start_line, end_line)` tuples:

```python
def flatten_syms(syms, parent=None):
    for s in syms:
        start = s["range"]["start"]["line"] + 1   # 1-based
        end   = s["range"]["end"]["line"] + 1
        yield (s["name"], parent, start, end)
        yield from flatten_syms(s.get("children", []), s["name"])
```

This captures everything: top-level `var` declarations, named function expressions,
and anonymous prototype method bodies. The `var $name$$ = function(...)` form (used
for dispatch helpers like `$cljs$core$_seq$$`) is included here but would be missed
by a brace-tracking named-expression approach.

### Step 2 — source map parse (no network, ~0.5s)

The diag slot always has a `.js.map` alongside the `.js`. Shadow-cljs emits an
**indexed** source map (`{sections: [{offset: {line, column}, map: {...}}]}`). Each
section is a standard flat source map; the section `offset` is added to all generated
line numbers from that section.

```python
def parse_flat_map(inner, line_offset=0):
    # Decodes VLQ-encoded `mappings` string into:
    # line_index: gen_line → sorted [(gen_col, src, orig_line, orig_col, name)]
    ...

def load_sourcemap(path):
    sm = json.load(open(path))
    if "sections" in sm:    # indexed format
        merge sections with their line offsets
    else:
        return parse_flat_map(sm)
```

Lookup: nearest column at or before the query column on the query line (binary search).
Returns `(src, orig_line, orig_col, name)` or `None` if no mapping exists.

### Step 3 — grep + enclosing resolution + trace

For each occurrence of the target symbol in the JS text:
- Skip the **definition site**: the occurrence immediately followed by `= function`
- Count newlines to get the line number
- Find the **innermost** `documentSymbol` range containing that line → the "caller"
- If the caller equals the target → self-reference, skip

Then recursively trace each unique caller, with two stopping conditions:

**Source map boundary (primary stop)**  
Look up where the caller is *defined* via source map. If the definition maps to a file
outside `cljs/`, `goog/`, `clojure/`, `shadow$` → it is userland. Print `[USERLAND]`
with the original file and line, do not recurse.

**Terminal JS patterns (secondary stop)**  
Some symbols fan out to the entire codebase and are not informative. These are printed
with `[terminal]` and not recursed:

| Pattern | Matches | Reason |
|---|---|---|
| `^\$cljs\$core\$I[A-Z].*\$arity\$\d+\$$` | Protocol method impls | Lateral — not the causal chain |
| `^\$cljs\$core\$_[a-z_]+\$\$$` | Protocol dispatch fns | Called from everywhere in core |
| `^\$(G__\|args\|or__\|and__\|temp__)` | Compiler-generated names | Noise |

**Known gap**: compiler-generated names with `$jscomp$` suffixes (e.g.
`$or__5162__auto__$jscomp$45$$`) don't match the IS_GENERIC pattern. They hit the
depth limit (5) rather than being marked terminal. Harmless but visible in output.

**`[DCE-root]`**: when `find_enclosing` returns `None`, the occurrence is at module
scope — a top-level side effect. Closure cannot eliminate these. They are printed as
`[DCE-root]` and not recursed.

---

## Reading the output

```
Userland paths to $cljs$core$ChunkedCons$$:

$cljs$core$INext$_next$arity$1$          [terminal]  lines=[742]
$cljs$core$IPrintWithWriter$$  (cljs/core.cljs:805)  lines=[887]
  $cljs$core$IPrintWithWriter$_pr_writer$arity$3$  [terminal]  lines=[882,883,...]
  $cljs$core$pr_writer_impl$$  (cljs/core.cljs:10444)  lines=[355,355,355]
    ...
  $com$cognitect$transit$types$TaggedValue$$  → com/cognitect/transit/types.js:36  [USERLAND]
$cljs$core$chunkIteratorSeq$$  (cljs/core.cljs:4307)  lines=[756]
  $cljs$core$ISeqable$_seq$arity$1$  [terminal]  lines=[900]
```

| Tag | Meaning | Action |
|---|---|---|
| `[USERLAND]` | Caller definition is in a non-core file. Printed with `src:line`. | This is the answer. Look here in your own code. |
| `[DCE-root]` | Occurrence is at module scope — unconditional side effect. | Cannot be DCE'd. Fix: guard with `^boolean LITE_MODE` or remove the dependency. |
| `[terminal]` | Recursion stopped by pattern match. | Usually safe to ignore. If it's the only path to a type, investigate the type's owner chain separately. |
| `(cljs/core.cljs:N)` | Caller maps to core; shown for orientation. | Recursion continues. |

### Common patterns and what they mean

**IPrintWithWriter chain** → a module-scope side effect in `cljs/core.cljs` assigns
printer methods for every CLJS type including the leaked one. Any library that calls
`pr-str`, `println`, or `ex-info` pulls this in. Trace back from the `[USERLAND]`
hit to find which library, then guard it with `^boolean LITE_MODE`.

**chunkIteratorSeq via Eduction._seq** → something in the build uses lazy sequences
that compile to `Eduction`. Common causes: `doseq`, `for`, or a third-party library
that uses standard CLJS sequence operations internally. The `[USERLAND]` hit will
point to the library or the specific file.

**`[DCE-root]` with no `[USERLAND]` anywhere in the subtree** → the type is kept alive
purely by a core side effect with no path back to your code. Usually means the type
is required unconditionally by something in the CLJS runtime itself. File a bug or
work around it at the source.

---

## LSP operations reference

| Operation | Works? | Notes |
|---|---|---|
| `textDocument/documentSymbol` | ✓ | Returns full hierarchy with ranges. The key primitive. |
| `workspace/symbol` | ✓ | Filters by query; returns location with line+char. Used by `bb lite.bb sym`. |
| `textDocument/references` | ✓ (partial) | Misses calls in anonymous fn bodies. Use as secondary check only. |
| `textDocument/hover` | ✓ | Reliable at any position. |
| `textDocument/prepareCallHierarchy` | ✓ (limited) | Only works at named fn expressions — ~13 exist in a full artifact. |
| `callHierarchy/incomingCalls` | ✗ | Returns empty. Callers are anonymous prototype methods, invisible to LSP. |
| `callHierarchy/outgoingCalls` | ✗ | Returns `.call` — misreads Closure's invocation pattern. |
