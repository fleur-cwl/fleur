(ns fleur.export
  "EXPERIMENTAL: the provenance of runs as a SQLite database, to query many
   runs together (`docs/export.md`): the runs, their tasks, and the files each
   was given and made. The schema, with a comment per column, is
   `resources/fleur/export.sql`.

   This only reads what finished (or going) runs have recorded, and nothing
   else in Fleur depends on it. A run is replaced whole each time it is
   exported, so exporting it again brings it up to date. The database can always
   be made again from the runs, so there are no migrations: one with another
   `schema-version` is refused."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.location :as loc]
            [fleur.report :as report]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.sql Connection PreparedStatement SQLException]
           [java.time Instant ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util Properties]
           [org.sqlite JDBC]))

(def schema-version "SQLite's `user_version`: increase it with every change to `export.sql`." 1)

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
  "The File and Directory objects in the value map `values`, as [param object],
   with their secondaryFiles."
  [values]
  (letfn [(walk [param v]
            (cond
              (and (map? v) (#{"File" "Directory"} (:class v)))
              (cons [param v] (mapcat #(walk param %) (:secondaryFiles v)))
              (map? v) (mapcat #(walk param %) (vals v))
              (sequential? v) (mapcat #(walk param %) v)))]
    (mapcat (fn [[k v]] (walk (name k) v)) values)))

(defn- run-files [run-id direction values]
  (map-indexed (fn [i [param v]]
                 (let [path (or (loc/object-path v) (:location v))]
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

(defn- read-json [^File f]
  (when (.exists f) (json/read-str (slurp f) :key-fn keyword)))

(defn run-rows
  "The rows of run `rec` (from `fleur.history`) of `workdir`, by table."
  [workdir rec]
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
            :started_at (utc (or (:start run) (:start rec)))
            :ended_at (utc (or (:end run) (:end rec)))
            :inputs (to-json inputs)
            :outputs (to-json (:outputs run))}]
     :run_file (concat (run-files id "input" inputs) (run-files id "output" (:outputs run)))
     :task (for [[n t spec] tasks] (task-row id n t spec live?))
     :task_file (mapcat (fn [[n t spec]]
                          (concat (task-files id n "input" (:inputs t) (host-files spec))
                                  (task-files id n "output" (:outputs t) {})))
                        tasks)}))

;;; ---------------------------------------------------------------------------
;;; The database
;;; ---------------------------------------------------------------------------

(defn- execute! [^Connection c ^String sql]
  (with-open [s (.createStatement c)] (.executeUpdate s sql)))

(defn- query-long [^Connection c ^String sql]
  (with-open [s (.createStatement c), r (.executeQuery s sql)] (.next r) (.getLong r 1)))

(defn- insert! [^Connection c table rows]
  (when-let [columns (keys (first rows))]
    (with-open [^PreparedStatement s
                (.prepareStatement c (str "INSERT INTO " (name table) " (" (str/join ", " (map name columns))
                                          ") VALUES (" (str/join ", " (repeat (count columns) "?")) ")"))]
      (doseq [row rows]
        (doseq [[i k] (map-indexed vector columns)] (.setObject s (int (inc i)) (get row k)))
        (.addBatch s))
      (.executeBatch s))))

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
   SQLite database `file`, made if it isn't there. All of them are written or,
   if something is wrong, none. Returns the file's absolute path."
  [workdir recs file]
  (let [file (.getAbsoluteFile (io/file file))
        path (.getPath file)
        ;; first, so that a problem reading a run leaves no empty database
        runs (mapv #(run-rows workdir %) recs)]
    (io/make-parents file)
    (try
      (with-open [c (open path)]
        (.setAutoCommit c false)
        (prepare! c path)
        (doseq [rows runs]
          (with-open [s (.prepareStatement c "DELETE FROM run WHERE run_id = ?")]
            (.setString s 1 (:run_id (first (:run rows))))
            (.executeUpdate s))
          (doseq [table [:run :run_file :task :task_file]] (insert! c table (get rows table))))
        (.commit c))
      (catch SQLException e
        (throw (ex-info (str "could not write " path ": " (ex-message e)) {:file path} e))))
    path))
