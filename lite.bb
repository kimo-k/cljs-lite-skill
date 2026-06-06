#!/usr/bin/env bb
;; lite.bb -- standalone lite-mode diagnostic tool for ClojureScript projects
;;
;; Usage: bb /path/to/lite.bb <command> [args...]
;;   validate                           check for :cljs-lite-skill/build in shadow-cljs.edn
;;   clean                              remove all slots
;;   build <label> [--exp <n>] [cmd...] compile measure + diagnostic slots
;;   check [label]                      analyze slot for label (default: advanced)
;;   diff  <a> <b>                      compare two labels: size from measure, analysis from diag
;;   report [label]                     post-DCE bytes per source from measure slot's report.html
;;   names [label] [--exp <n>]          dump all pseudo-names from diag slot
;;   sym   <query> [label]              workspace/symbol search in diag artifact via TypeScript LSP
;;   refs  <line> <char> [label]        find references at position in diag artifact via LSP
;;   trace <symbol-name> [label]        trace callers back to userland CLJS entry points
;;
;; :cljs-lite-skill/build is the single fixed build key. Both runs use it:
;;   measure: --config-merge {:output-dir "..."}
;;   diag:    --config-merge {:output-dir "..." :compiler-options {:source-map true :pseudo-names true}}
;;
;; State is tracked in .cljs-lite-skill/latest.edn:
;;   {:latest 2
;;    1 {:before {:measure "before-1" :diag "diag-before-1"}
;;       :after  {:measure "after-1"  :diag "diag-after-1"}}
;;    2 {:advanced {:measure "advanced-2" :diag "diag-advanced-2"}}}
;;
;; Each build defaults to a new experiment (increments :latest). Pass --exp <n> to
;; add a label to an existing experiment instead.
;;
;; Example:
;;   bb ~/cljs-lite-skill/lite.bb build advanced clojure -M:demo:shadow

(ns lite
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.java.shell :as jsh]
            [clojure.set :as set]
            [clojure.string :as str]))

;; ---- constants ----

(def +banned-fns+
  {"set"         "(reduce conj #{} coll)"
   "hash-map"    "{k v ...} literal"
   "array-map"   "{k v ...} literal"
   "sorted-map"  "avoid sorted-map"
   "sorted-set"  "avoid sorted-set"
   "zipmap"      "(into {} (map vector ks vs))"
   "frequencies" "inline with reduce"
   "group-by"    "inline with reduce"
   "doseq"       "(run! fn coll)"
   "for"         "(map fn coll)"
   "ex-info"     "js/Error. + (set! (.-data e) data)"
   "pr-str"      "custom serializer or js/console.log"
   "prn"         "js/console.log"
   "println"     "js/console.log (str x)"
   "vec"         "(or (:key m) []) or [] literal"})

(def +artifact-banned+
  {"cljs$core$set$$"         "set"
   "cljs$core$hash_map$$"    "hash-map"
   "cljs$core$array_map$$"   "array-map"
   "cljs$core$sorted_map$$"  "sorted-map"
   "cljs$core$sorted_set$$"  "sorted-set"
   "cljs$core$zipmap$$"      "zipmap"
   "cljs$core$frequencies$$" "frequencies"
   "cljs$core$group_by$$"    "group-by"
   "cljs$core$doseq$$"       "doseq"
   "cljs$core$ex_info$$"     "ex-info"
   "cljs$core$pr_str$$"      "pr-str"
   "cljs$core$prn$$"         "prn"
   "cljs$core$println$$"     "println"})

(def +dirty-pattern+ (re-pattern "Persistent|ChunkedSeq|ChunkedCons"))


;; ---- state ----

(def state-file ".cljs-lite-skill/latest.edn")

(defn read-state []
  (if (fs/exists? state-file)
    (read-string (slurp state-file))
    {:latest 0}))

(defn write-state [state]
  (fs/create-dirs ".cljs-lite-skill")
  (spit state-file (pr-str state)))

(defn get-slots
  "Look up measure+diag slot names for label in experiment n (defaults to :latest)."
  ([label] (get-slots label nil))
  ([label exp-num]
   (let [state (read-state)
         n     (or exp-num (:latest state))
         slots (get-in state [n (keyword label)])]
     (when-not slots
       (println (str "ERROR: no slot for label '" label "' in experiment " n " -- run 'build' first."))
       (System/exit 1))
     slots)))

(defn parse-label
  "Parse 'label' or 'label@N' into [label exp-num-or-nil]."
  [s]
  (let [[label exp] (str/split s #"@" 2)]
    [label (when exp (Integer/parseInt exp))]))

;; ---- helpers ----

(defn size-kb [path]
  (str (int (/ (fs/size path) 1024)) "k"))

(defn read-shadow-config []
  (when (fs/exists? "shadow-cljs.edn")
    (read-string (slurp "shadow-cljs.edn"))))

(defn has-lite-mode? [b]
  ;; tree-seq needed: :lite-mode can appear at multiple nesting levels
  ;; (:release :compiler-options, :dev :compiler-options, top-level, etc.)
  (some #{true} (map :lite-mode (tree-seq map? vals b))))

(defn browser-builds []
  (when-let [cfg (read-shadow-config)]
    (->> (get cfg :builds {})
         (filter (fn [[_ b]] (= :browser (:target b))))
         (sort-by key))))

(defn extract-names [js]
  (->> (re-seq (re-pattern "\\$[a-zA-Z0-9$]+\\$\\$") js)
       (into (sorted-set))))

(defn lite-kondo
  "Run clj-kondo over files listed in the source map, return banned-fn violations."
  [map-path]
  (when (and map-path (fs/exists? map-path))
    (let [m     (json/parse-string (slurp map-path))
          srcs  (get-in m ["sections" 0 "map" "sources"])
          files (->> srcs
                     (map (fn [s] (str "src/" s)))
                     (filter fs/exists?)
                     vec)]
      (when (seq files)
        (let [args   (into ["clj-kondo"
                            "--config" "{:output {:analysis true :format :json}}"
                            "--lang" "cljs"
                            "--lint"] files)
              result (apply jsh/sh args)
              data   (json/parse-string (:out result) true)]
          (->> (get-in data [:analysis :var-usages])
               (filter (fn [{:keys [to name lang]}]
                         (and (not= (str lang) "clj")
                              (contains? #{"cljs.core" "clojure.core"} (str to))
                              (contains? +banned-fns+ (str name)))))
               (map (fn [{:keys [filename row col name]}]
                      {:file    (str/replace (str filename)
                                             (re-pattern "^.*/src/") "src/")
                       :line    row
                       :col     col
                       :fn-name (str name)}))
               (sort-by (juxt :file :line))))))))

;; ---- report parsing ----

(defn parse-report-edn [html-path]
  (let [html  (slurp html-path)
        tag   "<script type=\"shadow/build-report\">"
        start (.indexOf html tag)]
    (when (neg? start)
      (println (str "No shadow/build-report script tag found in " html-path))
      (System/exit 1))
    (let [end (.indexOf html "</script>" start)]
      (read-string (subs html (+ start (count tag)) end)))))

;; ---- LSP helpers ----

(defn lsp-encode [obj]
  (let [body  (json/generate-string obj)
        bytes (.getBytes body "UTF-8")]
    (str "Content-Length: " (count bytes) "\r\n\r\n" body)))

(defn- read-line-bytes
  "Read one CRLF-terminated line from InputStream as a String."
  [^java.io.InputStream is]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop []
      (let [b (.read is)]
        (cond
          (= b -1)  (when (pos? (.size out)) (.toString out "UTF-8"))
          (= b 13)  (let [b2 (.read is)]  ; \r -- consume the following \n
                      (if (= b2 10)
                        (.toString out "UTF-8")
                        (do (.write out b)
                            (when (not= b2 -1) (.write out b2))
                            (if (= b2 -1) (.toString out "UTF-8") (recur)))))
          (= b 10)  (.toString out "UTF-8")  ; bare \n
          :else     (do (.write out b) (recur)))))))

(defn lsp-read-msg [^java.io.InputStream is]
  (loop [len nil]
    (let [line (read-line-bytes is)]
      (cond
        (nil? line) nil
        (str/blank? line)
        (when len
          (let [buf (byte-array len)]
            (loop [off 0]
              (let [n (.read is buf off (- len off))]
                (when (and (pos? n) (< (+ off n) len))
                  (recur (+ off n)))))
            (json/parse-string (String. buf "UTF-8") true)))
        (str/starts-with? (str/lower-case line) "content-length:")
        (recur (Integer/parseInt (str/trim (second (str/split line #":" 2)))))
        :else (recur len)))))

(defn lsp-drain-until [is pred]
  (loop []
    (let [r (lsp-read-msg is)]
      (cond (nil? r) nil
            (pred r) r
            :else    (recur)))))

(defn with-lsp-client [js-path f]
  (let [abs-js   (str (fs/absolutize js-path))
        file-uri (str "file://" abs-js)
        root-uri (str "file://" (str (fs/parent (fs/absolutize js-path))))
        p        (proc/process ["typescript-language-server" "--stdio"]
                               {:err :discard})
        in-s     (:out p)
        out-s    (:in p)
        ;; Reader thread: continuously drain server stdout into a queue.
        ;; Without this, the OS pipe buffer (64KB) fills with diagnostics
        ;; while we sleep, blocking the server and causing a deadlock.
        msg-q    (java.util.concurrent.LinkedBlockingQueue.)
        reader-t (doto (Thread.
                         (fn []
                           (try
                             (loop []
                               (let [m (lsp-read-msg in-s)]
                                 (when m (.put msg-q m) (recur))))
                             (catch Exception _))))
                   (.setDaemon true)
                   .start)
        next-id  (atom 0)
        send!    (fn [obj]
                   (let [msg (.getBytes (lsp-encode obj) "UTF-8")]
                     (.write out-s msg)
                     (.flush out-s)))
        req!     (fn [method params]
                   (let [id (swap! next-id inc)]
                     (send! {:jsonrpc "2.0" :id id :method method :params params})
                     id))
        drain!   (fn [pred]
                   (loop []
                     (let [r (.poll msg-q 120 java.util.concurrent.TimeUnit/SECONDS)]
                       (cond (nil? r) nil (pred r) r :else (recur)))))]
    (try
      (let [init-id (req! "initialize"
                          {:processId    0
                           :rootUri      root-uri
                           :capabilities {:workspace    {:symbol {:dynamicRegistration true}}
                                          :textDocument {:documentSymbol {:hierarchicalDocumentSymbolSupport true}}}
                           :initializationOptions {}})]
        (drain! #(= (:id %) init-id))
        (send! {:jsonrpc "2.0" :method "initialized" :params {}})
        (send! {:jsonrpc "2.0" :method "textDocument/didOpen"
                :params {:textDocument {:uri        file-uri
                                        :languageId "javascript"
                                        :version    1
                                        :text       (slurp abs-js)}}})
        (Thread/sleep 3000)
        (f {:req! req! :drain! drain! :uri file-uri}))
      (finally
        (.destroy ^Process (:proc p))))))

(defn diag-js-path [label]
  (let [{:keys [diag]} (get-slots label)
        js-path (first (fs/glob (str ".cljs-lite-skill/" diag) "*.js"))]
    (when-not js-path
      (println (str "No artifact in diag slot '" diag "' -- run 'build' first."))
      (System/exit 1))
    (str js-path)))

(defn lsp-sym! [label query]
  (println (str "workspace/symbol " (pr-str query) " [" label "] ..."))
  (with-lsp-client (diag-js-path label)
    (fn [{:keys [req! drain! uri]}]
      (let [id  (req! "workspace/symbol" {:query query})
            res (drain! #(= (:id %) id))
            syms (or (:result res) [])]
        (if (empty? syms)
          (println "No symbols found.")
          (doseq [sym syms]
            (let [start (get-in sym [:location :range :start])]
              (println (format "  line=%-5d char=%-5d %s"
                               (inc (:line start 0))
                               (inc (:character start 0))
                               (:name sym))))))))))


;; ---- trace helpers ----

(def ^:private vlq-b64 "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")

(defn- decode-vlq [^String s]
  (loop [i 0 result [] shift 0 value 0]
    (if (>= i (.length s))
      result
      (let [d    (.indexOf vlq-b64 (int (.charAt s i)))
            cont (bit-and d 0x20)
            d    (bit-and d 0x1f)
            v    (bit-or value (bit-shift-left d shift))]
        (if (zero? cont)
          (recur (inc i) (conj result (if (odd? v) (- (bit-shift-right v 1)) (bit-shift-right v 1))) 0 0)
          (recur (inc i) result (+ shift 5) v))))))

(defn- parse-flat-map [inner ^long line-offset]
  (let [sources    (vec (get inner "sources" []))
        names      (vec (get inner "names" []))
        mappings   (str (get inner "mappings" ""))
        index      (atom {})
        src-idx    (atom 0) orig-line (atom 0) orig-col (atom 0) name-state (atom 0)]
    (loop [line-strs (seq (.split mappings ";" -1)) gen-line 0]
      (when line-strs
        (let [line-str (first line-strs)
              abs-line (+ gen-line 1 line-offset)]
          (when-not (str/blank? line-str)
            (loop [segs (seq (.split ^String line-str "," -1)) gen-col 0]
              (when segs
                (let [seg (first segs)]
                  (if (str/blank? seg)
                    (recur (next segs) gen-col)
                    (let [f      (decode-vlq seg)
                          new-gc (+ gen-col (nth f 0 0))]
                      (when (>= (count f) 4)
                        (let [si (swap! src-idx   + (nth f 1))
                              ol (swap! orig-line  + (nth f 2))
                              _  (swap! orig-col   + (nth f 3))
                              ns (when (>= (count f) 5) (swap! name-state + (nth f 4)))]
                          (swap! index update abs-line (fnil conj [])
                                 [new-gc (get sources si) (inc ol) (when ns (get names ns))])))
                      (recur (next segs) new-gc)))))))
          (recur (next line-strs) (inc gen-line)))))
    (into {} (map (fn [[k v]] [k (sort-by first v)]) @index))))

(defn- load-sourcemap [sm]
  (if-let [secs (get sm "sections")]
    (reduce (fn [merged sec]
              (let [offset  (get-in sec ["offset" "line"] 0)
                    entries (parse-flat-map (get sec "map") offset)]
                (merge-with (fn [a b] (sort-by first (concat a b))) merged entries)))
            {} secs)
    (parse-flat-map sm 0)))

(defn- sm-lookup [index gen-line gen-col]
  (when-let [entries (get index gen-line)]
    (let [best (reduce (fn [best [ec & _ :as e]]
                         (if (and (<= ec gen-col) (or (nil? best) (> ec (first best)))) e best))
                       nil entries)]
      (when best (rest best)))))

(defn- flatten-syms [syms parent]
  (mapcat (fn [s]
            (let [start (inc (get-in s [:range :start :line]))
                  end   (inc (get-in s [:range :end :line]))]
              (cons [(:name s) parent start end]
                    (flatten-syms (:children s []) (:name s)))))
          syms))

(defn- find-enclosing [flat line-num]
  (let [hits (filter (fn [[n _ s e]] (and (<= s line-num e) (not= n "<function>"))) flat)]
    (when (seq hits)
      (first (apply min-key (fn [[_ _ s e]] (- e s)) hits)))))

(defn- build-line-index
  "Returns an int-array of char offsets where each line starts (0-indexed)."
  [^String text]
  (let [out (java.util.ArrayList.)]
    (.add out (int 0))
    (loop [i 0]
      (when (< i (.length text))
        (when (= (.charAt text i) \newline) (.add out (int (inc i))))
        (recur (inc i))))
    (let [arr (int-array (.size out))]
      (dotimes [i (.size out)] (aset arr i (int (.get out i))))
      arr)))

(defn- line-at
  "1-based line number for char offset pos using a precomputed line-start index."
  ^long [^ints idx ^long pos]
  (let [n (alength idx)]
    (loop [lo 0 hi n]
      (if (= lo (dec hi))
        (inc lo)
        (let [mid (quot (+ lo hi) 2)]
          (if (<= (aget idx mid) pos) (recur mid hi) (recur lo mid)))))))

(defn- trace-col-of ^long [^String text ^long pos]
  (- pos (.lastIndexOf text "\n" (max 0 (dec pos))) 1))

(def ^:private re-trace-defn     #"^\s*=\s*function")
(def ^:private re-trace-proto    #"^\$cljs\$core\$I[A-Z].*\$arity\$\d+\$$")
(def ^:private re-trace-dispatch #"^\$cljs\$core\$_[a-z_]+\$\$$")
(def ^:private re-trace-generic  #"^\$(G__|args|or__|and__|temp__)")
(def ^:private trace-core-prefixes ["cljs/" "goog/" "clojure/" "shadow$"])

(defn- trace-userland? [src]
  (when src
    (let [s (str/replace src #"^(\.\./)*" "")]
      (not (some #(str/starts-with? s %) trace-core-prefixes)))))

(defn- trace-terminal? [name]
  (boolean (or (re-find re-trace-proto name)
               (re-find re-trace-dispatch name)
               (re-find re-trace-generic name))))

(defn- trace-def-pos [^String text ^ints lidx sym]
  (let [pat     (java.util.regex.Pattern/compile (java.util.regex.Pattern/quote sym))
        matcher (.matcher pat text)
        tlen    (.length text)]
    (loop []
      (when (.find matcher)
        (let [end   (.end matcher)
              after (subs text end (min (+ end 20) tlen))]
          (if (re-find re-trace-defn after)
            [(line-at lidx (.start matcher)) (trace-col-of text (.start matcher))]
            (recur)))))))

(defn- do-trace [sym flat ^String text ^ints lidx sm-idx visited depth]
  (when (and (not (@visited sym)) (<= depth 5))
    (swap! visited conj sym)
    (let [pat     (java.util.regex.Pattern/compile (java.util.regex.Pattern/quote sym))
          matcher (.matcher pat text)
          tlen    (.length text)
          callers (atom {})]
      (while (.find matcher)
        (let [end   (.end matcher)
              after (subs text end (min (+ end 20) tlen))]
          (when-not (re-find re-trace-defn after)
            (let [ln  (line-at lidx (.start matcher))
                  enc (find-enclosing flat ln)]
              (when (not= enc sym)
                (swap! callers update enc (fnil conj []) ln))))))
      (let [ind (str/join (repeat (* depth 2) " "))]
        (doseq [[caller lines] (sort-by (fn [[k _]] [(some? k) k]) @callers)]
          (if (nil? caller)
            (println (str ind "[DCE-root]  lines=" lines))
            (let [pos    (trace-def-pos text lidx caller)
                  origin (when pos (sm-lookup sm-idx (first pos) (second pos)))
                  src    (first origin)
                  ol     (second origin)]
              (cond
                (trace-userland? src)
                (println (str ind caller "  -> " src ":" ol "  [USERLAND]"))

                (trace-terminal? caller)
                (println (str ind caller "  [terminal]  lines=" lines))

                :else
                (do (println (str ind caller (if src (str "  (" src ":" ol ")") "") "  lines=" lines))
                    (do-trace caller flat text lidx sm-idx visited (inc depth)))))))))))

(defn lsp-trace! [label query]
  (let [js-path (diag-js-path label)
        sm-path (str js-path ".map")]
    (when-not (fs/exists? sm-path)
      (println (str "No source map at " sm-path " -- rebuild with :source-map true"))
      (System/exit 1))
    (println (str "Tracing userland paths to " (pr-str query) " [" label "] ...\n"))
    (with-lsp-client js-path
      (fn [{:keys [req! drain! uri]}]
        (let [ds-id  (req! "textDocument/documentSymbol" {:textDocument {:uri uri}})
              result (or (:result (drain! #(= (:id %) ds-id))) [])
              flat   (vec (flatten-syms result nil))
              text   (slurp js-path)
              lidx   (build-line-index text)
              sm-idx (load-sourcemap (json/parse-string (slurp sm-path)))]
          (do-trace query flat text lidx sm-idx (atom #{}) 0))))))

(defn lsp-refs! [label line char]
  (println (str "textDocument/references line=" line " char=" char " [" label "] ..."))
  (with-lsp-client (diag-js-path label)
    (fn [{:keys [req! drain! uri]}]
      (let [id  (req! "textDocument/references"
                      {:textDocument {:uri uri}
                       :position     {:line (dec line) :character (dec char)}
                       :context      {:includeDeclaration false}})
            res (drain! #(= (:id %) id))
            refs (or (:result res) [])]
        (if (empty? refs)
          (println "No references found.")
          (doseq [ref refs]
            (let [start (get-in ref [:range :start])]
              (println (format "  line=%-5d char=%d"
                               (inc (:line start 0))
                               (inc (:character start 0)))))))))))

;; ---- commands ----

(defn check-path [tool]
  (if-let [path (fs/which tool)]
    (println (str "  " tool "  (ok)  " path))
    (println (str "  " tool "  MISSING"))))

(defn validate! []
  (println "PATH:")
  (run! check-path ["clj-kondo" "brotli"])
  (println)
  (if-not (fs/exists? "shadow-cljs.edn")
    (do (println "ERROR: No shadow-cljs.edn found in current directory.")
        (System/exit 1))
    (let [builds    (browser-builds)
          build-map (into {} builds)
          has-build? (contains? build-map :cljs-lite-skill/build)]
      (if (empty? builds)
        (do (println "No :browser target builds found in shadow-cljs.edn.")
            (System/exit 1))
        (do
          (println "Available builds:")
          (doseq [[k b] builds]
            (let [kstr (if (namespace k) (str (namespace k) "/" (name k)) (name k))
                  mods (keys (:modules b))
                  mod-str (if (= 1 (count mods))
                            (str "(module: " (name (first mods)) ")")
                            (str "(modules: " (str/join ", " (map name mods)) ")"))
                  opts (get-in b [:release :compiler-options])]
              (println (str "  " kstr "  " mod-str
                            (when (:lite-mode opts) "  :lite-mode (ok)")
                            (when (:elide-to-string opts) "  :elide-to-string (ok)")))))
          (println)
          (if has-build?
            (println "  :cljs-lite-skill/build found (ok)")
            (let [candidates (->> builds
                                   (remove (fn [[k _]] (= (namespace k) "cljs-lite-skill"))))
                  [_ pb] (or (first (filter (fn [[_ b]] (has-lite-mode? b)) candidates))
                             (first candidates))
                  mods       (when pb (:modules pb))
                  multi?     (and pb (> (count mods) 1))
                  [root-kw root-mod] (when pb
                                       (if multi?
                                         (->> mods
                                              (filter (fn [[_ m]] (empty? (:depends-on m))))
                                              first)
                                         (first mods)))]
              (println "MISSING: :cljs-lite-skill/build not found in shadow-cljs.edn")
              (println)
              (println "NOTE: Before adding this build, confirm with the user which entry point")
              (println "and modules should be measured. The template below is auto-derived from")
              (println "the first available browser build -- verify it matches what you need.")
              (println)
              (println "Suggested addition to shadow-cljs.edn :builds:")
              (println)
              (println "  :cljs-lite-skill/build")
              (println "  {:target      :browser")
              (if multi?
                (println (str "   :modules     " (pr-str mods)))
                (println (str "   :modules     {" (pr-str root-kw) " {:init-fn " (pr-str (:init-fn root-mod)) "}}")))
              (println "   :output-dir  \".cljs-lite-skill/manual\"")
              (println "   :build-hooks [(shadow.cljs.build-report/hook)]")
              (println "   :release     {:compiler-options {:lite-mode true :elide-to-string true}}}")
              (println)))
          (println "Next: bb lite.bb build <label> [--exp <n>] [cmd-prefix...]")
          (println "  cmd-prefix defaults to: npx shadow-cljs")
          (println "  example:  bb lite.bb build advanced clojure -M:demo:shadow"))))))

(defn run-build! [slot-label diag? cmd-prefix]
  (when-not (fs/exists? "shadow-cljs.edn")
    (println "No shadow-cljs.edn found.")
    (System/exit 1))
  (let [slot-dir  (str ".cljs-lite-skill/" slot-label)
        merge-cfg (cond-> {:output-dir slot-dir}
                    diag? (assoc :compiler-options {:source-map true :pseudo-names true}))
        prefix    (if (seq cmd-prefix) (vec cmd-prefix) ["npx" "shadow-cljs"])
        cmd       (conj prefix "release" "cljs-lite-skill/build" "--config-merge" (pr-str merge-cfg))]
    (println (str "  Building -> " slot-dir " ..."))
    (fs/create-dirs slot-dir)
    (apply proc/shell cmd)
    (doseq [js (fs/glob slot-dir "*.js")]
      (jsh/sh "brotli" "-9" "-f" (str js) "-o" (str js ".br")))
    (when-let [js (first (fs/glob slot-dir "*.js"))]
      (let [br (str js ".br")]
        (print (str "  Done: " (size-kb (str js))))
        (when (fs/exists? br) (print (str "  " (size-kb br) " brotli")))
        (println)))))

(defn clean! []
  (if (fs/exists? ".cljs-lite-skill")
    (do (fs/delete-tree ".cljs-lite-skill")
        (println "Cleaned .cljs-lite-skill/"))
    (println "Nothing to clean.")))

(defn build! [label exp-num cmd-prefix]
  (let [state        (read-state)
        n            (or exp-num (inc (:latest state)))
        measure-slot (str label "-" n)
        diag-slot    (str "diag-" label "-" n)]
    (println (str "Building [exp " n "] ..."))
    (println "  [measure]")
    (run-build! measure-slot false cmd-prefix)
    (println "  [diagnostic]")
    (run-build! diag-slot true cmd-prefix)
    (write-state (-> state
                     (assoc :latest n)
                     (assoc-in [n (keyword label)] {:measure measure-slot :diag diag-slot})))
    (println (str "Slots: " measure-slot "  |  " diag-slot))))

(defn analyze-slot
  "Returns analysis results for a slot, or exits if no artifact found."
  [slot-label]
  (let [slot-dir (str ".cljs-lite-skill/" slot-label)
        js-path  (first (fs/glob slot-dir "*.js"))
        map-path (first (fs/glob slot-dir "*.js.map"))]
    (when-not (and js-path (fs/exists? js-path))
      (println (str "No artifact in slot '" slot-label "' -- run 'build' first."))
      (System/exit 1))
    (let [js    (slurp (str js-path))
          names (extract-names js)
          br    (str js-path ".br")]
      {:js-path      (str js-path)
       :br-path      (when (fs/exists? br) br)
       :names        names
       :leaked       (->> names (filter (fn [n] (re-find +dirty-pattern+ n))) sort)
       :found-banned (->> +artifact-banned+
                          (filter (fn [[k _]] (str/includes? js k)))
                          (into (sorted-map)))
       :violations   (lite-kondo (when map-path (str map-path)))})))

(defn print-check [label {:keys [js-path br-path names leaked found-banned violations]}]
  (println (str "\n=== " label " ==="))
  (print (str "Size: " (size-kb js-path)))
  (when br-path (print (str " | " (size-kb br-path) " brotli")))
  (println "\n")
  (if (empty? leaked)
    (println "CLEAN -- no Persistent/Chunked types\n")
    (do (println (str "DIRTY -- " (count leaked) " leaked type(s):"))
        (run! (fn [n] (println (str "  " n))) leaked)
        (println)))
  (when (seq found-banned)
    (println "Banned functions in artifact:")
    (doseq [[k fn-name] found-banned]
      (println (str "  " k))
      (println (str "    -> replace with: " (get +banned-fns+ fn-name "?"))))
    (println))
  (when (seq violations)
    (println "Source violations (clj-kondo):")
    (doseq [[file hits] (->> violations (group-by :file) (sort-by key))]
      (println (str "  " file))
      (doseq [{:keys [line col fn-name]} hits]
        (println (str "    :" line ":" col "  (" fn-name ")  -> "
                      (get +banned-fns+ fn-name "?")))))
    (println))
  (println (str "Names: " (count names))))

(defn check! [label]
  (let [{:keys [measure diag]} (get-slots label)
        n      (:latest (read-state))
        m-data (analyze-slot measure)
        d-data (analyze-slot diag)]
    (println (str "Experiment " n ": measure=" measure " diag=" diag))
    (print-check label (assoc d-data
                              :js-path  (:js-path m-data)
                              :br-path  (:br-path m-data)))))

(defn names! [label exp-num]
  (let [{:keys [diag]} (get-slots label exp-num)
        {:keys [names]} (analyze-slot diag)]
    (run! println (sort names))))

(defn diff! [label-a label-b]
  (when-not (and label-a label-b)
    (println "Usage: bb lite.bb diff <a> <b>  (use label@N for cross-experiment, e.g. advanced@4)")
    (System/exit 1))
  (let [[label-a exp-a] (parse-label label-a)
        [label-b exp-b] (parse-label label-b)
        state    (read-state)
        n        (:latest state)
        slots-a  (get-slots label-a exp-a)
        slots-b  (get-slots label-b exp-b)
        measure-a (analyze-slot (:measure slots-a))
        measure-b (analyze-slot (:measure slots-b))
        diag-a    (analyze-slot (:diag slots-a))
        diag-b    (analyze-slot (:diag slots-b))]
    (println (str "\n=== diff: " label-a (when exp-a (str "@" exp-a)) " -> " label-b (when exp-b (str "@" exp-b)) " ===\n"))
    ;; size from measure slots
    (let [sa (fs/size (:js-path measure-a))
          sb (fs/size (:js-path measure-b))
          d  (- sb sa)]
      (print (str "JS: " (size-kb (:js-path measure-a)) " -> " (size-kb (:js-path measure-b))
                  " (" (if (neg? d) "-" "+") (int (/ (Math/abs d) 1024)) "k)"))
      (when (and (:br-path measure-a) (:br-path measure-b))
        (let [bra (fs/size (:br-path measure-a))
              brb (fs/size (:br-path measure-b))
              bd  (- brb bra)]
          (print (str " | brotli: " (size-kb (:br-path measure-a)) " -> " (size-kb (:br-path measure-b))
                      " (" (if (neg? bd) "-" "+") (int (/ (Math/abs bd) 1024)) "k)"))))
      (println))
    ;; leaked types from diag slots
    (let [la (set (:leaked diag-a))
          lb (set (:leaked diag-b))]
      (cond
        (and (empty? la) (empty? lb)) (println "Leaked: CLEAN (both)")
        (empty? lb)                   (println "Leaked: DIRTY -> CLEAN")
        (empty? la)                   (println "Leaked: CLEAN -> DIRTY")
        :else
        (do (println "Leaked: still dirty")
            (run! (fn [n] (println (str "  FIXED: " n))) (sort (set/difference la lb)))
            (run! (fn [n] (println (str "  NEW:   " n))) (sort (set/difference lb la)))))
      (println))
    ;; banned functions from diag slots
    (let [ba    (into #{} (keys (:found-banned diag-a)))
          bb    (into #{} (keys (:found-banned diag-b)))
          fixed (set/difference ba bb)
          added (set/difference bb ba)]
      (when (or (seq fixed) (seq added))
        (println "Banned functions:")
        (run! (fn [k] (println (str "  FIXED: " k))) (sort fixed))
        (run! (fn [k] (println (str "  NEW:   " k))) (sort added))
        (println)))
    ;; name count from diag slots
    (let [na  (:names diag-a)
          nb  (:names diag-b)
          rm  (set/difference na nb)
          add (set/difference nb na)]
      (println (str "Names: " (count na) " -> " (count nb)
                    " | -" (count rm) " +" (count add)))
      (when (seq rm)
        (println "  Removed:")
        (run! (fn [n] (println (str "    " n))) (sort rm)))
      (when (seq add)
        (println "  Added:")
        (run! (fn [n] (println (str "    " n))) (sort add))))))

(defn report! [label]
  (let [{:keys [measure]} (get-slots label)
        html-path (str ".cljs-lite-skill/" measure "/report.html")]
    (when-not (fs/exists? html-path)
      (println (str "No report.html in " measure " -- rebuild first (measure builds write the report)."))
      (System/exit 1))
    (let [data      (parse-report-edn html-path)
          module    (first (:build-modules data))
          src-bytes (:source-bytes module)
          src-info  (into {} (map (fn [s] [(:resource-name s) s]) (:build-sources data)))
          entries   (->> src-bytes
                         (filter (fn [[_ sz]] (pos? sz)))
                         (sort-by val >))
          total     (reduce + (map val entries))
          col-w     58]
      (println (str "\n=== report: " measure " (post-DCE bytes) ===\n"))
      (println (format (str "%-" col-w "s  %7s  %s") "source" "bytes" "type"))
      (println (str/join "" (repeat (+ col-w 22) "-")))
      (doseq [[rname sz] entries]
        (let [{:keys [type fs-root]} (src-info rname)
              tag (cond fs-root (str (name type) " [" fs-root "]")
                        type    (name type)
                        :else   "?")]
          (println (format (str "%-" col-w "s  %7d  %s") rname sz tag))))
      (println (str/join "" (repeat (+ col-w 22) "-")))
      (println (format (str "%-" col-w "s  %7d") "TOTAL" total)))))

;; ---- dispatch ----

(defn parse-build-args [args]
  (let [exp-idx (.indexOf (vec args) "--exp")
        exp-num (when (>= exp-idx 0) (Integer/parseInt (nth (vec args) (inc exp-idx))))
        args'   (if (>= exp-idx 0)
                  (into (vec (take exp-idx args)) (drop (+ exp-idx 2) args))
                  (vec args))
        [label & cmd-prefix] args']
    (when-not label
      (println "Usage: bb lite.bb build <label> [--exp <n>] [cmd-prefix...]")
      (System/exit 1))
    [label exp-num cmd-prefix]))

(let [[cmd & args] *command-line-args*]
  (case cmd
    "validate" (validate!)
    "clean"    (clean!)
    "build"    (let [[label exp-num cmd-prefix] (parse-build-args args)]
                 (build! label exp-num cmd-prefix))
    "check"    (check! (or (first args) "advanced"))
    "diff"     (diff! (first args) (second args))
    "names"    (let [[label & rest] args
                     exp-num (when (= "--exp" (first rest))
                               (Integer/parseInt (second rest)))]
                 (names! (or label "advanced") exp-num))
    "report"   (report! (or (first args) "advanced"))
    "trace"    (let [[query label] args]
                 (when-not query
                   (println "Usage: bb lite.bb trace <symbol-name> [label]")
                   (System/exit 1))
                 (lsp-trace! (or label "advanced") query))
    "sym"      (let [[query label] args]
                 (when-not query
                   (println "Usage: bb lite.bb sym <query> [label]")
                   (System/exit 1))
                 (lsp-sym! (or label "advanced") query))
    "refs"     (let [[line char label] args]
                 (when-not (and line char)
                   (println "Usage: bb lite.bb refs <line> <char> [label]")
                   (System/exit 1))
                 (lsp-refs! (or label "advanced")
                             (Integer/parseInt line)
                             (Integer/parseInt char)))
    (println "Usage: bb lite.bb <command> [args...]
  validate                                   check for :cljs-lite-skill/build in shadow-cljs.edn
  clean                                      remove all slots (.cljs-lite-skill/)
  build <label> [--exp <n>] [cmd...]         compile measure + diagnostic slots
  check [label]                              analyze diagnostic slot for label (default: advanced)
  diff  <a> <b>                              compare two labels (use label@N for cross-experiment)
  names [label] [--exp <n>]                 dump all pseudo-names from diag slot, one per line
  report [label]                             post-DCE bytes per source (default: advanced)
  sym   <query> [label]                      workspace/symbol filtered by query string
  refs  <line> <char> [label]               textDocument/references at position
  trace <symbol-name> [label]               trace callers back to userland CLJS entry points")))
