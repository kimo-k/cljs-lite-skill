# Rationale

If you serve a Clojurescript application, [lite-mode](https://convivialcomputing.net/posts/2026-05-20-lite-mode.html) 
lets you reduce the size of the Javascript bundle that the Clojurescript compiler outputs. 
Smaller bundles can improve UX, especially for first-time visitors, and especially when your bundle
is already small by design - for instance, with a server-side-rendered application.

It's straightforward to start using lite-mode (just pass compiler options [:lite-mode](https://clojurescript.org/reference/compiler-options#lite-mode) 
and optionally [:elide-to-string](https://clojurescript.org/reference/compiler-options#elide-to-string)), but I found it difficult
to reliably get the small bundle that lite-mode offers. An ordinary Clojure expression in your source can regress
your build back to a large bundle, without any errors or warnings to indicate which expression caused it, or why.

That's because lite-mode was designed as a low-impact change to the compiler. It achieves the size reduction by
providing alternative implementations of core interfaces like `map` & `vector`. If your code conforms a subset 
of `clojure.core` names and patterns, the compiler can use these alternate impls exclusively, and the full impls 
can be [tree-shaken](https://en.wikipedia.org/wiki/Tree_shaking). But if anything can't be tree-shaken, then it 
gracefully, invisibly, builds a regular large bundle.

Some "violations" are obvious, but others come from subtle interactions between core fns. You often have to inspect
the compiled javascript to deduce what caused a regression and what will fix it. That's a great job for an LLM.
This skill helps the LLM observe your Clojure code and its compiled output from multiple perspectives, so you can 
pair with it to scientifically shave your bundle down to its smallest possible size.

# Usage
- Install CLI tools: `babashka`, `brotli`, `clj-kondo` and `typescript-language-server`
- Clone this repo locally
- Ask an AI assistant to "invoke cljs-lite-skill/SKILL.md"

This skill assumes you're using Claude Code & shadow-cljs, but if you use a different
setup, it can probably figure that out too.

# Disclaimer

WARNING: everything in this repo is experimental and probably insecure.
I'm not responsible for your agent doing strange and reckless things.
**Please run this skill within a secure sandbox!**
