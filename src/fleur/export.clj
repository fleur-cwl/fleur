(ns fleur.export
  "EXPERIMENTAL: the provenance of runs as a SQLite database, to query many
   runs together (`docs/export.md`): the runs, their tasks, and the files each
   was given and made, and with a mapping file its results (`fleur.results`).
   The schema, with a comment per column, is `resources/fleur/export.sql`.

   This only reads what finished (or going) runs have recorded, and nothing
   else in Fleur depends on it. Exporting a run again brings it up to date, but
   nothing is lost that can't be read any more: what came from the directory of
   a task that was cleaned since, and the results if their files changed or are
   gone. There are no migrations: a database with another `schema-version` is
   refused."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.location :as loc]
            [fleur.report :as report]
            [fleur.results :as results]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.sql Connection PreparedStatement SQLException]
           [java.time Instant ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util Properties]
           [org.sqlite JDBC]))

(def schema-version "SQLite's `user_version`: increase it with every change to `export.sql`." 2)

(def ^:private application-id
  "SQLite's `application_id`, which tells our databases from others (\"flur\")."
  0x666c7572)

;;; ---------------------------------------------------------------------------
;;; Rows: {table [{column value} ...]}
;;; ---------------------------------------------------------------------------

(def ^:private ^DateTimeFormatter timestamp
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'") ZoneOffset/UTC))

(defn- utc [ms] (when ms (.format timestamp (Instant/ofEpochMilli ms))))

(defn- to-json [v] (when (some? v) (json/write-str v :escape-slash false)))

(defn- text [x] (cond (nil? x) nil, (keyword? x) (name x), :else (str x)))

(defn- file-name [path] (some-> path io/file .getName))

(defn- files-in
  "The File and Directory objects in the value map `values`, as [param object
   secondary?], with their secondaryFiles."
  [values]
  (letfn [(walk [param secondary? v]
            (cond
              (and (map? v) (#{"File" "Directory"} (:class v)))
              (cons [param v secondary?] (mapcat #(walk param true %) (:secondaryFiles v)))
              (map? v) (mapcat #(walk param secondary? %) (vals v))
              (sequential? v) (mapcat #(walk param secondary? %) v)))]
    (mapcat (fn [[k v]] (walk (name k) false v)) values)))

(defn- object-ref [v] (or (loc/object-path v) (:location v)))

(defn- run-files [run-id direction values]
  (map-indexed (fn [i [param v]]
                 (let [path (object-ref v)]
                   {:run_id run-id :direction direction :position (inc i) :param param
                    :class (:class v) :path path :name (or (:basename v) (file-name path))
                    :size (:size v) :checksum (:checksum v)}))
               (files-in values)))

(defn- host-files
  "Before 0.4.2, the events of a task in a container gave its inputs by their
   paths there, without sizes. The task's own record `spec` (`.task.edn`) has
   both: {path in the container or not: known facts}."
  [spec]
  (let [known (into {} (for [[_ v] (files-in (:inputs spec)) :let [p (loc/object-path v)] :when p]
                         [p (merge {:path p} (select-keys v [:size :checksum]))]))
        inside (set/map-invert (get-in spec [:container :path-map]))]
    (merge known (into {} (for [[c host] inside] [c (get known host {:path host})])))))

(defn- task-files [run-id task-no direction entries known]
  (map-indexed (fn [i e]
                 (let [e (merge (get known (:path e)) (cond-> e (contains? known (:path e)) (dissoc :path)))]
                   {:run_id run-id :task_no task-no :direction direction :position (inc i)
                    :param (:param e) :class (:class e) :path (:path e) :name (file-name (:path e))
                    :size (:size e) :modified_at (utc (:mtime e)) :checksum (:checksum e)}))
               entries))

(defn- status
  "Without an end, a run and its tasks are going on, or were killed."
  [s live?]
  (if (or live? (not (#{:running :submitted :queued} s))) (name s) "stopped"))

(defn- task-row [run-id n t spec live?]
  (let [cached? (= :cached (:status t))
        usage (if cached? (some-> (:workdir t) wd/read-usage) (:usage t))
        {:keys [cores ram time-limit]} (or (:resources t) (:resources spec))]
    {:run_id run-id
     :task_no n
     :step (report/step-key (:path t))
     :path (events/path-key (:path t))
     :tag (:tag t)
     :status (status (:status t) live?)
     :attempt (when-not cached? (max 1 (:attempt t 1)))
     :exit_code (if cached? 0 (:exit t))
     :reason (text (:reason t))
     :command (to-json (:argv spec))
     :image (get-in spec [:container :image])
     :cores cores
     :ram_mib ram
     :time_limit_sec time-limit
     :submitted_at (when-not cached? (utc (:start t)))
     :started_at (when-not cached? (utc (report/run-start t (:end t))))
     :ended_at (when-not cached? (utc (:end t)))
     :wall_sec (:wall-secs usage)
     :cpu_sec (when (:user-secs usage) (+ (:user-secs usage) (:sys-secs usage 0)))
     :max_rss_kib (:max-rss-kib usage)
     :job_id (text (:job-id t))
     :cache_key (:cache-key t)
     :workdir (:workdir t)}))

(defn- run-results
  "The results of a run that has the output object `outputs`, as
   `{:tables [{:name :output :columns :rows}]}` (`fleur.results`), or
   `{:problem message}` if they can't be read; nil if there are none to export:
   it has no outputs, or the workflow no mapping (`mapping`, else the file
   beside `document`)."
  [outputs tasks document mapping]
  (when-let [file (when outputs (or mapping (let [f (results/mapping-file document)] (when (some-> f .isFile) f))))]
    (try
      (let [files (keep-indexed (fn [i [param v secondary?]]
                                  (when (and (= "File" (:class v)) (not secondary?))
                                    {:position (inc i) :param param :path (object-ref v) :checksum (:checksum v)}))
                                (files-in outputs))
            made (group-by :checksum (mapcat :outputs tasks))
            copies (fn [checksum] (when checksum (map :path (made checksum))))]
        {:tables (vec (for [t (:tables (results/read-mapping file))]
                        (assoc t :rows (results/load-rows t files copies (map name (keys outputs))))))})
      (catch Exception e {:problem (ex-message e)}))))

(defn- read-json [^File f]
  (when (.exists f) (json/read-str (slurp f) :key-fn keyword)))

(defn run-rows
  "The rows of run `rec` (from `fleur.history`) of `workdir`, by table, and its
   `:results` (`run-results`)."
  [workdir rec mapping]
  (let [id (:run-id rec)
        ev (hist/events-file workdir id)
        _ (when-not (.exists ev)
            (throw (ex-info (str "run " (:name rec) " has no recorded events, so there is nothing to export")
                            {:run-id id})))
        {:keys [run workflows tasks task-order]} (events/replay ev)
        live? (.exists (io/file (hist/run-dir workdir id) "control.json"))
        inputs (read-json (hist/inputs-file workdir id))
        tasks (map-indexed (fn [i dir] [(inc i) (get tasks dir) (hist/read-edn (io/file dir ".task.edn"))])
                           task-order)]
    {:run [{:run_id id
            :name (:name rec)
            :status (status (:status run (:status rec)) live?)
            :error (or (:error run) (:error rec))
            :document (:document rec)
            :title (or (get-in workflows ["" :name]) (file-name (:document rec)))
            :command_line (to-json (:command-line rec))
            :cwd (or (:cwd run) (:cwd rec))
            :workdir (:workdir run)
            :executor (text (:executor run))
            :container_engine (text (:container-engine run))
            :cache_mode (text (or (:cache-mode run) (:cache-mode rec)))
            :resumed_from (get-in rec [:resumed-from :run-id])
            :fleur_version (:fleur-version rec)
            :workflow_hash (get-in rec [:definition :hash])
            :workflow_commit (get-in rec [:definition :commit])
            :workflow_modified (some-> (get-in rec [:definition :modified?]) {true 1 false 0})
            :started_at (utc (or (:start run) (:start rec)))
            :ended_at (utc (or (:end run) (:end rec)))
            :inputs (to-json inputs)
            :outputs (to-json (:outputs run))}]
     :run_file (concat (run-files id "input" inputs) (run-files id "output" (:outputs run)))
     :task (for [[n t spec] tasks] (task-row id n t spec live?))
     :task_file (mapcat (fn [[n t spec]]
                          (concat (task-files id n "input" (:inputs t) (host-files spec))
                                  (task-files id n "output" (:outputs t) {})))
                        tasks)
     :results (run-results (:outputs run) (map second tasks) (:document rec) mapping)}))

;;; ---------------------------------------------------------------------------
;;; The database
;;; ---------------------------------------------------------------------------

(defn- execute! [^Connection c ^String sql]
  (with-open [s (.createStatement c)] (.executeUpdate s sql)))

(defn- query-long [^Connection c ^String sql]
  (with-open [s (.createStatement c), r (.executeQuery s sql)] (.next r) (.getLong r 1)))

(defn- query-strings [^Connection c ^String sql & args]
  (with-open [s (.prepareStatement c sql)]
    (doseq [[i a] (map-indexed vector args)] (.setString s (int (inc i)) a))
    (with-open [r (.executeQuery s)]
      (loop [xs []] (if (.next r) (recur (conj xs (.getString r 1))) xs)))))

(defn- quoted [column] (str "\"" column "\""))

(defn- insert!
  "Insert `rows`, each the values of `columns`. `more` ends the statement."
  [^Connection c table columns rows & [more]]
  (when (seq rows)
    (with-open [^PreparedStatement s
                (.prepareStatement c (str "INSERT INTO " (quoted table) " (" (str/join ", " (map quoted columns))
                                          ") VALUES (" (str/join ", " (repeat (count columns) "?")) ")" more))]
      (doseq [row rows]
        (doseq [[i v] (map-indexed vector row)] (.setObject s (int (inc i)) v))
        (.addBatch s))
      (.executeBatch s))))

(defn- insert-maps! [c table rows & [more]]
  (when-let [columns (keys (first rows))]
    (insert! c (name table) (map name columns) (map (apply juxt columns) rows) more)))

(defn- delete-run! [^Connection c table run-id]
  (with-open [s (.prepareStatement c (str "DELETE FROM " (quoted table) " WHERE run_id = ?"))]
    (.setString s 1 run-id)
    (.executeUpdate s)))

(defn- upsert-maps!
  "Insert `rows`, or update those with the same `key` columns. A column in
   `kept` keeps the value it has where the new one is null."
  [c table key rows & [kept]]
  (when-let [columns (keys (first rows))]
    (insert-maps! c table rows
                  (str " ON CONFLICT (" (str/join ", " (map name key)) ") DO UPDATE SET "
                       (str/join ", " (for [k (remove (set key) columns) :let [col (name k)]]
                                        (if (contains? kept k)
                                          (str col " = coalesce(excluded." col ", " col ")")
                                          (str col " = excluded." col))))))))

(def ^:private from-task-dir
  "The columns of `task` that are (also) read from the task's directory."
  #{:command :image :cores :ram_mib :time_limit_sec :wall_sec :cpu_sec :max_rss_kib})

(defn- write-run!
  "Bring what the database has about a run, but for its results, up to date.
   Rows are updated in place: deleting the run would delete its results too, and
   the tasks what can't be read again if their directories were cleaned. A
   run's record only grows, so no row becomes obsolete."
  [c {[run] :run :as rows}]
  (upsert-maps! c :run [:run_id] [run])
  (delete-run! c "run_file" (:run_id run))
  (insert-maps! c :run_file (:run_file rows))
  (upsert-maps! c :task [:run_id :task_no] (:task rows) from-task-dir)
  (let [cleaned (into #{} (comp (remove :command) (map :task_no)) (:task rows))
        {gone true there false} (group-by #(contains? cleaned (:task_no %)) (:task_file rows))]
    (upsert-maps! c :task_file [:run_id :task_no :direction :position] there)
    ;; `host-files` can't correct these any more, but may have before
    (insert-maps! c :task_file gone " ON CONFLICT DO NOTHING")))

;;; ---------------------------------------------------------------------------
;;; Results: tables that workflows name
;;; ---------------------------------------------------------------------------

(defn- table-columns
  "{lower-case column [name type]} of a table; empty if there is none."
  [c table]
  (zipmap (query-strings c "SELECT lower(name) FROM pragma_table_info(?)" table)
          (map vector
               (query-strings c "SELECT name FROM pragma_table_info(?)" table)
               (query-strings c "SELECT lower(type) FROM pragma_table_info(?)" table))))

(defn- conflict
  "Why the results `table` can't go into this database, or nil."
  [c {:keys [name columns]}]
  (if (and (seq (query-strings c "SELECT name FROM sqlite_master WHERE name = ? COLLATE NOCASE" name))
           (empty? (query-strings c "SELECT name FROM result_table WHERE name = ?" name)))
    (str "the database has something else called " name "; give the table another name")
    (let [there (table-columns c name)]
      (some (fn [{col :name type :type}]
              (when-let [[_ t] (there (str/lower-case col))]
                (when (not= t type)
                  (str name "." col " is " t " in the database, not " type
                       "; give the column or the table another name"))))
            columns))))

(defn- ensure-table!
  "Create the results `table`, or add the columns it doesn't have yet: other
   workflows, or other versions of this one, may write to it too."
  [c {:keys [name columns]}]
  (let [definition (fn [{:keys [name type]}] (str (quoted name) " " (str/upper-case type)))
        there (table-columns c name)]
    (if (empty? there)
      (do (execute! c (str "CREATE TABLE " (quoted name) " (\n"
                           "  run_id TEXT NOT NULL REFERENCES run ON DELETE CASCADE,\n"
                           "  file_position INTEGER NOT NULL,\n  row_no INTEGER NOT NULL,\n"
                           (apply str (map #(str "  " (definition %) ",\n") columns))
                           "  PRIMARY KEY (run_id, file_position, row_no)\n)"))
          (insert! c "result_table" ["name"] [[name]]))
      (doseq [col columns :when (not (there (str/lower-case (:name col))))]
        (execute! c (str "ALTER TABLE " (quoted name) " ADD COLUMN " (definition col)))))))

(defn- write-results!
  "Replace a run's results with `tables`."
  [c run-id tables]
  (doseq [t (query-strings c "SELECT table_name FROM result_load WHERE run_id = ?" run-id)] (delete-run! c t run-id))
  (delete-run! c "result_load" run-id)
  (doseq [{:keys [name output columns rows] :as t} tables]
    (ensure-table! c t)
    (insert! c name (into ["run_id" "file_position" "row_no"] (map :name) columns) (map #(cons run-id %) rows))
    (insert! c "result_load" ["run_id" "table_name" "output" "rows"] [[run-id name output (count rows)]])))

;;; ---------------------------------------------------------------------------
;;; Exporting
;;; ---------------------------------------------------------------------------

(defn- prepare!
  "Create the tables in an empty database, or check that it is one of ours."
  [c file]
  (let [refuse #(throw (ex-info (str file " " %) {:file file}))]
    (cond
      (zero? (query-long c "SELECT count(*) FROM sqlite_master"))
      (do (execute! c (slurp (io/resource "fleur/export.sql")))
          (execute! c (str "PRAGMA application_id = " application-id))
          (execute! c (str "PRAGMA user_version = " schema-version)))

      (not= application-id (query-long c "PRAGMA application_id"))
      (refuse "is a database that Fleur didn't make; choose another file")

      (not= schema-version (query-long c "PRAGMA user_version"))
      (refuse (str "was made by another version of Fleur, with other tables; export to a new file")))))

(defn- open ^Connection [file]
  (.connect (JDBC.) (str "jdbc:sqlite:" file)
            (doto (Properties.)
              (.setProperty "foreign_keys" "true")
              ;; wait for another export to the same file (ms); take the write
              ;; lock at the start, as a transaction that read first can't wait
              (.setProperty "busy_timeout" "60000")
              (.setProperty "transaction_mode" "IMMEDIATE"))))

(defn export!
  "Write the runs `recs` (records from `fleur.history`) of `workdir` to the
   SQLite database `file`, made if it isn't there: all of them or, if something
   is wrong, none. Only a problem with a run's results doesn't stop it: what the
   database had of them stays.

   `:mapping` is the file that says which outputs are results; without it, the
   one beside each run's workflow, if there is one. Returns
   `{:file path :rows {results-table n} :problems [[run-name message] ...]}`."
  [workdir recs file & {:keys [mapping]}]
  (let [file (.getAbsoluteFile (io/file file))
        path (.getPath file)
        ;; first, so that a problem reading a run leaves no empty database
        runs (mapv #(run-rows workdir % mapping) recs)]
    (io/make-parents file)
    (try
      (with-open [c (open path)]
        (.setAutoCommit c false)
        (prepare! c path)
        (let [done (reduce
                    (fn [done {[{id :run_id run-name :name}] :run {:keys [tables problem]} :results :as rows}]
                      (write-run! c rows)
                      (if-let [p (or problem (some #(conflict c %) tables))]
                        (update done :problems conj [run-name p])
                        (do (when tables (write-results! c id tables))
                            (reduce #(update-in %1 [:rows (:name %2)] (fnil + 0) (count (:rows %2))) done tables))))
                    {:file path :rows {} :problems []}
                    runs)]
          (.commit c)
          done))
      (catch SQLException e
        (throw (ex-info (str "could not write " path ": " (ex-message e)) {:file path} e))))))
