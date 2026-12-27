(ns fleur.source
  "Where a step of a recorded run is defined: its entry in the workflow's CWL
   file and the tool it runs. Reads the files as they are on disk now (plain
   YAML, not preprocessed), so what you see is what you would edit. Tools
   referenced by URL come from the copy the run downloaded (`fleur.remote`)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.cache :as cache]
            [fleur.location :as loc]
            [fleur.remote :as remote]
            [fleur.yaml :as cwl])
  (:import [java.io File]
           [java.net URI]
           [java.security MessageDigest]
           [java.util.concurrent TimeUnit]))

(def ^:private parsed
  ;; path -> [mtime value]: a view of many tasks reads the same few files
  (atom {}))

(defn- read-cwl [path]
  (let [f (io/file path)
        stamp (.lastModified f)
        [t v] (get @parsed path)]
    (if (and t (= t stamp))
      v
      (let [v (when (.isFile f) (try (cwl/parse-cwl (slurp f)) (catch Exception _ nil)))]
        (swap! parsed #(assoc (if (< (count %) 200) % {}) path [stamp v]))
        v))))

(defn- short-id
  "`#main/align` and `align` both name `align`."
  [id]
  (last (str/split (str (if (keyword? id) (subs (str id) 1) id)) #"[#/]")))

(defn- named
  "The entry `id` of `coll`: a map by id, or a list of maps with an `:id`."
  [coll id]
  (if (map? coll)
    (some (fn [[k v]] (when (= id (short-id k)) v)) coll)
    (some #(when (= id (short-id (:id %))) %) coll)))

(defn- process-at
  "The process at `location` (a path or URL, maybe with a `#fragment`):
   `{:location :file :process}`; `:file` is what to read it from."
  [location workdir]
  (let [[loc frag] (str/split location #"#" 2)
        file (if (remote/remote? loc)
               (str (remote/cache-file (remote/cache-dir workdir) loc))
               loc)
        doc (read-cwl file)]
    {:location location :file file
     :process (if-let [graph (:$graph doc)]
                (named graph (short-id (or (not-empty frag) "main")))
                doc)}))

(defn- resolve-ref
  "The location `ref` names when used in the document at `location`."
  [ref location]
  (let [[base] (loc/split-fragment location)
        [ref-base frag] (loc/split-fragment ref)
        ;; a reference is a URI: `my%20tool.cwl` names `my tool.cwl`
        path #(cond-> (loc/location->path ref-base) frag (str "#" frag))]
    (cond
      (remote/remote? ref)          ref
      (str/starts-with? ref "#")    (str base ref)
      (= "file" (loc/scheme ref))   (path)
      (remote/remote? base)         (str (.resolve (URI. base) ^String ref))
      (.isAbsolute (io/file ref))   (path)
      :else (str (.normalize (.toPath (io/file (.getParentFile (io/file base)) (path))))))))

(defn- run-target
  "The process a step definition runs, as `process-at` returns it; an inline
   one belongs to the same file."
  [step at workdir]
  (let [r (:run step)]
    (cond
      (map? r)    (assoc at :process r :inline? true)
      (string? r) (process-at (resolve-ref r (:location at)) workdir))))

(defn abstract-steps
  "The paths (`\"sub/align\"`) of the steps of `workflow` that are certain to
   reach an abstract `Operation`, sub-workflows included. `location` is the
   document's path, for relative references. Left out: anything under a step
   with a `when` (it may be skipped), and references that can't be read here
   (a URL not downloaded yet, say)."
  [workflow location workdir]
  (letfn [(walk [at path seen]
            (let [steps (get-in at [:process :steps])]
              (mapcat (fn [[id step]]
                        (when (and (map? step) (nil? (:when step)))
                          (let [target (try (run-target step at workdir)
                                            (catch Exception _ nil))
                                path (conj path (short-id id))
                                loc (when-not (:inline? target) (:location target))]
                            (case (some-> target :process :class name)
                              "Operation" [(str/join "/" path)]
                              "Workflow"  (when-not (contains? seen loc)
                                            (walk (dissoc target :inline?) path
                                                  (cond-> seen loc (conj loc))))
                              nil))))
                      (if (map? steps) steps (map (juxt :id identity) steps)))))]
    (vec (walk {:location (str location) :process workflow} [] #{}))))

(defn find-source
  "The source of the step or tool at `path` (a task or step path; scatter
   indices are ignored) of a run of `document`, or nil when it cannot be
   found (say, the file has moved):

     {:workflow \"/…/wf.cwl\"     ; the file the step is defined in
      :step     {:run … :in …}   ; its definition there
      :run      \"/…/tool.cwl\"}  ; the tool's file or URL, or the inline tool

   For the document itself (a tool run on its own), only `:run`. `:run-file`
   in the metadata is the local file to read it from."
  [document path workdir]
  (try
    (when document
      (loop [at (process-at document workdir)
             [id & more] (filter string? path)]
        (cond
          (nil? (:process at)) nil
          (nil? id) (with-meta {:run (:location at)} {:run-file (:file at)})
          :else
          (when-let [step (named (get-in at [:process :steps]) id)]
            (let [target (run-target step at workdir)]
              (if more
                (when target (recur target more))
                (with-meta (cond-> {:workflow (:location at) :step step}
                             target (assoc :run (if (:inline? target) (:process target) (:location target))))
                  {:run-file (:file target) :workflow-file (:file at)})))))))
    (catch Exception _ nil)))

;;; ---------------------------------------------------------------------------
;;; Which version of a workflow
;;; ---------------------------------------------------------------------------

(def ^:private max-hashed-bytes
  "Larger files (a reference genome as a default, say) count by their size."
  (* 16 1024 1024))

(defn- references
  "What the parsed CWL `doc` refers to, as [kind reference]: `:cwl` for other
   CWL files (to be followed), `:file` for files used as they are (a script
   that is an input's default, `$include`)."
  [doc]
  (let [static? #(and (string? %) (not (re-find #"\$[({]" %)))]
    (mapcat (fn [m]
              (concat
               (for [k [:run :$import :$mixin] :let [v (k m)] :when (static? v)] [:cwl v])
               (when (static? (:$include m)) [[:file (:$include m)]])
               (when (#{"File" "Directory"} (:class m))
                 (when-let [v (some #(when (static? %) %) [(:location m) (:path m)])] [[:file v]]))))
            (filter map? (tree-seq coll? seq doc)))))

(defn- regular-files [^File f]
  (filter #(.isFile ^File %) (if (.isDirectory f) (file-seq f) [f])))

(defn- definition-files
  "The local files that make up the CWL document at `path`: itself and all that
   it refers to, directly or not. A reference by URL is only text in the file
   it is in. Throws if a CWL file can't be read, as some would be missing."
  [path]
  (loop [[[kind ^File f] & more] [[:cwl (io/file path)]] seen #{} found []]
    (cond
      (nil? f) found
      (or (seen f) (not (.exists f))) (recur more seen found)
      :else
      (let [refs (when (and (= kind :cwl) (.isFile f))
                   (for [[k ref] (references (or (read-cwl (.getPath f))
                                                 (throw (ex-info (str "can't read " f) {}))))
                         :when (not (str/starts-with? ref "#"))
                         :let [to (try (resolve-ref ref (.getPath f)) (catch Exception _ nil))]
                         :when (and to (loc/local? to))]
                     [k (io/file (first (loc/split-fragment to)))]))]
        (recur (concat more refs) (conj seen f) (into found (regular-files f)))))))

(defn- sha256 [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn- git
  "The output of a git command in `dir`; nil if it fails, is slow, or there is
   no git."
  [dir & args]
  (try
    (let [pb (doto (ProcessBuilder. ^java.util.List (into ["git" "-C" (str dir)] args))
               (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
          _ (.put (.environment pb) "GIT_OPTIONAL_LOCKS" "0")
          p (.start pb)
          ;; on a virtual thread: a `future` would keep the JVM from exiting
          out (promise)]
      (Thread/startVirtualThread #(deliver out (try (slurp (.getInputStream p)) (catch Exception _ ""))))
      (if (.waitFor p 5 TimeUnit/SECONDS)
        (when (zero? (.exitValue p)) (str/trim @out))
        (do (.destroyForcibly p) nil)))
    (catch Exception _ nil)))

(defn definition
  "Which version of a workflow the CWL file `document` is now:

     {:hash     \"…\"   ; SHA-256 over all its files (CWL, scripts, …) and their
                       ; paths from the document: the same wherever they are
      :files    12     ; how many those are
      :commit   \"…\"   ; the git commit they are at, if they are in git
      :modified? true} ; whether any of them differs from that commit

   nil if the document can't be read. Images and URLs count as they are
   written: a tag or a branch that moves goes unnoticed."
  [document]
  (try
    (let [[path fragment] (loc/split-fragment (str document))
          path (.getAbsoluteFile (io/file path))
          dir (.getParentFile path)
          files (sort-by str (distinct (map #(.normalize (.toPath ^File %)) (definition-files path))))
          entry (fn [^java.nio.file.Path p]
                  (let [f (.toFile p)]
                    (str (.relativize (.normalize (.toPath dir)) p) "\t"
                         (if (< max-hashed-bytes (.length f)) (str "size " (.length f)) (cache/content-hash f)))))
          commit (when (seq files) (git dir "rev-parse" "HEAD"))
          changes (when commit (apply git dir "status" "--porcelain" "--ignored" "--" (map str files)))]
      (when (seq files)
        (cond-> {:hash (sha256 (str/join "\n" (cond-> (vec (sort (map entry files))) fragment (conj (str "#" fragment)))))
                 :files (count files)}
          changes (assoc :commit commit :modified? (not= "" changes)))))
    (catch Exception _ nil)))
