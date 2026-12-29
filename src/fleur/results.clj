(ns fleur.results
  "EXPERIMENTAL, for `fleur.export`: which of a workflow's output tables go into
   which database tables. That is written in a file beside the workflow,
   `<workflow>.export.yml` (`docs/export.md`):

     tables:
       typing_summary:
         output: summary              # the workflow's output
         key: [sample]                # optional: unique within a run
         missing: [NA]                # optional: null, as empty cells are
         columns:
           sample: text
           bases: {type: integer, from: length}

   `read-mapping` reads and checks one, `load-rows` reads a run's files by it.
   Neither knows about databases. Both throw errors that name the file and what
   is wrong with it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.inputs :as in]
            [fleur.location :as loc]
            [fleur.staging :as stg]
            [fleur.yaml :as yaml])
  (:import [java.io File]))

(defn mapping-file
  "Where the mapping of the CWL file `document` is, if it has one."
  ^File [document]
  (when document
    (let [f (io/file (first (loc/split-fragment (str document))))]
      (io/file (.getParentFile f) (str (str/replace (.getName f) #"\.[^.]+$" "") ".export.yml")))))

(defn- fail! [file problems]
  (throw (ex-info (str file ": " (str/join "; " problems)) {:file (str file)})))

(defn- hint [s candidates]
  (when-let [c (in/did-you-mean s candidates)] (str " (did you mean " c "?)")))

;;; ---------------------------------------------------------------------------
;;; The mapping
;;; ---------------------------------------------------------------------------

(def ^:private reserved-columns #{"run_id" "file_position" "row_no"})

(defn- name-problem [what s]
  (cond
    (not (re-matches #"[A-Za-z][A-Za-z0-9_]*" s))
    [(str what " " (pr-str s) " needs a name of letters, digits and _")]
    (re-find #"(?i)^sqlite_" s)
    [(str what " " (pr-str s) " needs another name: SQLite keeps those with sqlite_ for itself")]))

(defn- unknown-keys [at m allowed]
  (for [k (map name (keys m)) :when (not (allowed k))]
    (str at " has an unknown setting " (pr-str k) (hint k allowed))))

(defn- strings [v] (cond (nil? v) [] (sequential? v) (mapv str v) :else [(str v)]))

(defn- column [[k v]]
  (let [m (if (map? v) v {:type v})]
    {:name (name k) :type (some-> (:type m) str) :from (str (or (:from m) (name k)))}))

(defn- column-problems [at [k v :as entry]]
  (let [{:keys [name type]} (column entry)
        at (str at "." name)]
    (concat (name-problem "column" name)
            (when (reserved-columns (str/lower-case name)) [(str at ": Fleur has a column of that name already")])
            (when (map? v) (unknown-keys at v #{"type" "from"}))
            (when-not (#{"text" "integer" "real"} type)
              [(str at " needs a type: text, integer or real"
                    (when type (str ", not " (pr-str type))))]))))

(defn- repeated
  "The names in `xs` that SQLite, which ignores case, takes for another's."
  [xs]
  (for [[_ same] (group-by str/lower-case xs) :when (next same)] (first same)))

(defn- table-problems [[k t]]
  (let [at (name k)]
    (if-not (map? t)
      [(str at " needs an output and columns")]
      (let [columns (when (map? (:columns t)) (:columns t))
            names (map name (keys columns))]
        (concat (name-problem "table" at)
                (unknown-keys at t #{"output" "key" "missing" "columns"})
                (when-not (string? (:output t)) [(str at " needs an output: the workflow output to load")])
                (if (empty? columns)
                  [(str at " needs columns, such as columns: {sample: text}")]
                  (mapcat #(column-problems at %) columns))
                (for [c (repeated names)] (str at " has two columns called " c))
                (for [c (strings (:key t)) :when (not (some #{c} names))]
                  (str at ": the key " (pr-str c) " is not one of its columns" (hint c names))))))))

(defn read-mapping
  "The mapping in `file`: `{:file :tables [{:name :output :key [column ...]
   :missing #{text ...} :columns [{:name :type :from}]}]}`."
  [file]
  (let [m (try (yaml/parse-cwl (slurp (io/file file)))
               (catch Exception e (fail! file [(ex-message e)])))
        tables (when (map? m) (:tables m))]
    (when-not (and (map? tables) (seq tables)) (fail! file ["it needs tables: (see docs/export.md)"]))
    (when-let [ps (seq (concat (unknown-keys "the file" m #{"tables"})
                               (mapcat table-problems tables)
                               (for [t (repeated (map name (keys tables)))] (str "there are two tables called " t))))]
      (fail! file ps))
    {:file (str file)
     :tables (vec (for [[k t] tables]
                    {:name (name k) :output (:output t) :key (strings (:key t))
                     :missing (set (strings (:missing t))) :columns (mapv column (:columns t))}))}))

;;; ---------------------------------------------------------------------------
;;; Rows
;;; ---------------------------------------------------------------------------

(defn- convert [type s]
  (case type
    "text" s
    "integer" (parse-long (str/trim s))
    ;; not NaN, which SQLite hasn't, nor what only Java takes for a number: 5d, 0x1p3
    "real" (when-not (re-find #"(?i)\d[df]\s*$|x" s)
             (when-let [d (parse-double (str/trim s))] (when-not (Double/isNaN d) d)))))

(defn- file-rows
  "The rows of one file, as [line [value ...]] in the order of the table's
   columns. `label` names the file in errors: `path` may be another copy."
  [{:keys [columns missing]} path label]
  (let [[[_ header] & rows] (in/parse-delimited (slurp (io/file path)) (if (re-find #"(?i)\.csv$" label) \, \tab))
        index (vec (for [{:keys [from]} columns]
                     (let [at (keep-indexed #(when (= from %2) %1) header)]
                       (case (count at)
                         1 (first at)
                         0 (fail! label [(str "there is no column " (pr-str from) (hint from header))])
                         (fail! label [(str "there are " (count at) " columns " (pr-str from))])))))]
    (vec (for [[line cells] rows]
           (do
             (when (not= (count cells) (count header))
               (fail! label [(str "line " line " has " (count cells) " cells, the header " (count header))]))
             [line (mapv (fn [{:keys [from type]} i]
                           (let [s (nth cells i)]
                             (when-not (or (str/blank? s) (missing s))
                               (or (convert type s)
                                   (fail! label [(str "line " line ", " from ": " (pr-str s) " is not "
                                                      (if (= type "integer") "an integer" "a number")
                                                      " (if it means there is no value, add it to `missing`)")])))))
                         columns index)])))))

(defn- check-key! [{:keys [name key columns]} rows]
  (when (seq key)
    (let [index (mapv #(.indexOf ^java.util.List (mapv :name columns) %) key)]
      (reduce (fn [seen [label line values]]
                (let [k (mapv values index)
                      at (str label " line " line)]
                  (when (some nil? k)
                    (fail! at [(str "the key of " name " (" (str/join ", " key) ") is empty")]))
                  (when-let [other (seen k)]
                    (fail! at [(str (str/join ", " (map str k)) " is on " other " too, but (" (str/join ", " key)
                                    ") is the key of " name)]))
                  (assoc seen k at)))
              {} rows))))

(defn- intact
  "Where the contents of the output `file` ({:path :checksum}) are: its path, or
   one of `copies`. A file that changed since the run is not its result."
  [{:keys [path checksum]} copies]
  (let [there? #(and % (loc/local? %) (.isFile (io/file %)))]
    (or (some #(when (and (there? %) (or (nil? checksum) (= checksum (stg/sha1-checksum %)))) %)
              (cons path copies))
        (fail! path [(if (there? path) "it has changed since the run" "it is no longer there")]))))

(defn load-rows
  "The rows of `table` (from `read-mapping`) in the run's output `files`, each
   `{:position :param :path :checksum}`: `[[position row-no value ...] ...]`,
   values in the order of the table's columns. `copies` gives other places
   where the contents with some checksum may be. `outputs` are the names of the
   run's outputs."
  [table files copies outputs]
  (when-not (some #{(:output table)} outputs)
    (throw (ex-info (str (:name table) ": the workflow has no output " (pr-str (:output table))
                         (hint (:output table) outputs))
                    {})))
  (let [files (filter #(= (:output table) (:param %)) files)
        rows (doall (for [{:keys [path position] :as f} files
                          [i [line values]] (map-indexed vector (file-rows table (intact f (copies (:checksum f))) path))]
                      {:position position :row-no (inc i) :line line :label path :values values}))]
    (check-key! table (map (juxt :label :line :values) rows))
    (mapv #(into [(:position %) (:row-no %)] (:values %)) rows)))
