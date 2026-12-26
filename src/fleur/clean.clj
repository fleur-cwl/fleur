(ns fleur.clean
  "`fleur clean`: deletes the task directories of old runs.

   Runs share task directories (a resumed run reuses those of the run before),
   and without `--outdir` a run's results exist only in them. So `plan` works
   out, for the runs chosen, which directories nothing else needs. It keeps

   - every directory that a run not chosen mentions: its tasks, the inputs and
     outputs of those, and its own inputs;
   - every directory holding a run's results, the chosen runs included, unless
     `:results?`.

   A run that is still going is never chosen by age or number, nor is the run
   it resumes from, whose tasks it may yet reuse. The record of a run
   (`.fleur/runs/<id>/`) is small and stays, so it can still be listed and
   reported on.

   Task directories are identified by `<hh>/<30 hex digits>`, not by their full
   path: a work directory may have been moved, or be mounted elsewhere."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [fleur.cache :as cache]
            [fleur.events :as events]
            [fleur.files :as files]
            [fleur.history :as hist]
            [fleur.trace :as trace])
  (:import [java.io File]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels SocketChannel]
           [java.nio.file Files LinkOption Path]
           [java.time Instant ZoneId]
           [java.time.format DateTimeFormatter]))

;;; ---------------------------------------------------------------------------
;;; Task directories
;;; ---------------------------------------------------------------------------

(def ^:private dir-key-re
  ;; JSON may write / as \/
  #"(?<![0-9a-f])([0-9a-f]{2})\\?/([0-9a-f]{30})(?![0-9a-f])")

(defn- dir-keys
  "The task directories named in the text `s`, as `hh/rest` keys."
  [s]
  (into #{} (map (fn [[_ a b]] (str a "/" b))) (re-seq dir-key-re (str s))))

(defn- file-keys
  "The task directories named in file `f`, read line by line."
  [^File f]
  (if (.isFile f)
    (with-open [r (io/reader f)]
      (into #{} (mapcat dir-keys) (line-seq r)))
    #{}))

(defn- dir-of ^File [workdir k] (io/file workdir k))

(defn- all-dirs
  "Every task directory in `workdir`."
  [workdir]
  (into #{}
        (for [^File a (.listFiles (io/file workdir))
              :when (and (re-matches #"[0-9a-f]{2}" (.getName a)) (.isDirectory a))
              ^File b (.listFiles a)
              :when (and (re-matches #"[0-9a-f]{30}" (.getName b)) (.isDirectory b))]
          (str (.getName a) "/" (.getName b)))))

(def ^:private no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- real-dir? [^File f]
  (and (.isDirectory f) (not (Files/isSymbolicLink (.toPath f)))))

(defn- tree
  "The paths under `f`, itself included, without following symbolic links.
   Directories that can't be read count as empty."
  [f]
  (map #(.toPath ^File %) (tree-seq real-dir? #(seq (.listFiles ^File %)) f)))

(defn- file-stats
  "`[inode links bytes]` of each file in task directory `k`."
  [workdir k]
  (for [^Path p (tree (dir-of workdir k))
        :let [a (try (Files/readAttributes p "unix:dev,ino,nlink,size,isDirectory" ^"[Ljava.nio.file.LinkOption;" no-follow)
                     (catch java.nio.file.NoSuchFileException _ nil))]
        :when (and a (not (get a "isDirectory")))]
    [[(get a "dev") (get a "ino")] (get a "nlink") (get a "size")]))

(defn- freed
  "The bytes that deleting directories `ks` frees. A file with another hard
   link elsewhere (results published to an `--outdir`) frees nothing."
  [stats ks]
  (->> (mapcat stats ks)
       (group-by first)
       vals
       (keep (fn [links]
               (let [[_ nlink size] (first links)]
                 (when (>= (count links) nlink) size))))
       (reduce + 0)))

;;; ---------------------------------------------------------------------------
;;; What a run uses
;;; ---------------------------------------------------------------------------

(defn- real-keys
  "The task directories that the file or directory at `path` is really in,
   following symbolic links, also those inside a directory."
  [path]
  (let [f (files/file-of path)
        real (fn [^File x] (dir-keys (.getCanonicalPath x)))]
    (if (.isDirectory f)
      (into (real f)
            (comp (filter #(Files/isSymbolicLink ^Path %))
                  (mapcat #(real (.toFile ^Path %))))
            (tree (.getCanonicalFile f)))
      (real f))))

(defn- object-keys
  "The task directories used by the File and Directory objects in the JSON
   file `f` (a run's inputs or outputs)."
  [^File f]
  (if (.isFile f)
    (into (file-keys f)
          (mapcat real-keys)
          (cache/output-paths (json/read-str (slurp f) :key-fn keyword)))
    #{}))

(defn- index-keys
  "The task directories in a run's cache index."
  [workdir run-id]
  (into #{} (mapcat file-keys)
        (filter #(str/ends-with? (.getName ^File %) ".edn")
                (file-seq (io/file (hist/run-dir workdir run-id) "cache")))))

(defn- run-use
  "What run `rec` uses: `:tasks` (the directories of its tasks, reused ones
   included), `:mentions` (all that its record names) and `:results` (those
   holding its results)."
  [workdir {:keys [run-id]}]
  (let [ef (hist/events-file workdir run-id)
        evs (when (.isFile ef) (events/read-events ef))
        index (index-keys workdir run-id)
        outputs (some #(when (= "run-outputs" (name (:event %))) (:outputs (:data %))) evs)
        results (-> (object-keys (hist/outputs-file workdir run-id))
                    (into (mapcat #(into (dir-keys %) (real-keys %))) (cache/output-paths outputs)))
        tasks (into index
                    (comp (filter #(#{"task-start" "task-cached"} (name (:event %))))
                          (mapcat #(dir-keys (:workdir (:data %)))))
                    evs)]
    {:tasks tasks
     :results results
     :mentions (set/union tasks results (file-keys ef)
                          (object-keys (hist/inputs-file workdir run-id)))}))

(defn- answers?
  "Is the run's control socket answering? Only runs on this machine do."
  [workdir run-id]
  (let [c (io/file (hist/run-dir workdir run-id) "control.json")]
    (boolean
     (when (.isFile c)
       (try
         (let [{:keys [socket]} (json/read-str (slurp c) :key-fn keyword)]
           (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
             (.connect ch (UnixDomainSocketAddress/of ^String socket))))
         (catch Exception _ false))))))

;;; ---------------------------------------------------------------------------
;;; The plan
;;; ---------------------------------------------------------------------------

(defn- choose
  "The ids of the runs that `opts` choose; throws on an unknown run, or a named
   one that is still going."
  [workdir runs {:keys [refs older-than keep-last now]}]
  (let [named (set (for [ref refs]
                     (let [rec (or (hist/find-run workdir ref)
                                   (throw (ex-info (str "no run " (pr-str ref) " in " workdir) {})))]
                       (when (and (= :running (:status rec)) (answers? workdir (:run-id rec)))
                         (throw (ex-info (str (:name rec) " is still running") {})))
                       (:run-id rec))))
        busy (filter #(and (= :running (:status %)) (not (:cleaned %)) (not (named (:run-id %)))) runs)
        needed (into (set (map :run-id busy)) (keep #(get-in % [:resumed-from :run-id])) busy)
        _ (when-let [r (first (filter #(and (named (:run-id %)) (needed (:run-id %))) runs))]
            (throw (ex-info (str (:name r) " is needed by a run that is still going") {})))
        recent (set (map :run-id (when keep-last (take-last keep-last runs))))
        old? (fn [{:keys [run-id start end]}]
               (and (or older-than keep-last)
                    (not (recent run-id))
                    (or (nil? older-than) (< (or end start) (- now (* 1000 older-than))))))]
    (into named
          (comp (remove #(needed (:run-id %))) (filter old?) (map :run-id))
          runs)))

(defn plan
  "What cleaning `workdir` would delete. Options choose the runs: `:refs` (run
   names or ids), `:older-than` (seconds since they ended), `:keep-last` (all
   but the last n); with both of the last two, a run must be old and not among
   the last n. `:results?` also deletes results that are only in the work
   directory. Without any choice every run is described but none is chosen.

     {:runs [{:run <record> :chosen? :tasks n :bytes n  ; all of its tasks
              :delete n :shared n :results n}]  ; chosen runs: directories
      :delete #{\"ab/cdef\" ...} :bytes n    ; to delete, and what it frees
      :keep #{...}                             ; what must stay
      :unclaimed n}                            ; directories of no known run"
  [workdir {:keys [results?] :as opts}]
  (let [opts (merge {:now (System/currentTimeMillis)} opts)
        runs (hist/list-runs workdir)
        chosen (choose workdir runs opts)
        chosen? #(contains? chosen (:run-id %))
        use (into {} (map (juxt :run-id #(run-use workdir %))) runs)
        on-disk (all-dirs workdir)
        needed (into #{} (comp (remove chosen?) (remove :cleaned) (mapcat #(:mentions (use (:run-id %))))) runs)
        results (into #{} (comp (remove #(and results? (chosen? %)))
                                (mapcat #(:results (use (:run-id %)))))
                      runs)
        tasks-of (fn [r] (set/intersection on-disk (:tasks (use (:run-id r)))))
        stats (memoize #(vec (file-stats workdir %)))
        delete (set/difference (into #{} (comp (filter chosen?) (mapcat tasks-of)) runs) needed results)]
    {:runs (vec (for [r runs :let [ts (tasks-of r)]]
                  (cond-> {:run r :chosen? (chosen? r) :tasks (count ts) :bytes (freed stats ts)}
                    (chosen? r) (assoc :delete (count (set/intersection ts delete))
                                       :shared (count (set/intersection ts needed))
                                       :results (count (set/difference (set/intersection ts results) needed))))))
     :delete delete
     :keep (into needed results)
     :bytes (freed stats delete)
     :unclaimed (count (reduce #(set/difference %1 (:tasks %2)) on-disk (vals use)))}))

;;; ---------------------------------------------------------------------------
;;; Deleting
;;; ---------------------------------------------------------------------------

(defn- delete-tree!
  "Delete `f` and all under it. Symbolic links are deleted, not followed."
  [^File f]
  (when (real-dir? f)
    ;; tools may leave read-only directories
    (doto f (.setReadable true) (.setWritable true) (.setExecutable true))
    (run! delete-tree! (.listFiles f)))
  (Files/deleteIfExists (.toPath f)))

(defn- forget-tasks!
  "Drop the entries of run `run-id`'s cache index for the directories `ks`, so
   that no run starts to reuse them."
  [workdir run-id ks]
  (doseq [^File f (file-seq (io/file (hist/run-dir workdir run-id) "cache"))
          :when (and (.isFile f) (some ks (file-keys f)))]
    (.delete f)))

(defn clean!
  "Carry out `plan`, made for `workdir` with `opts`. Runs may have started since
   it was made, so what must stay is worked out again, and wins. Returns
   `{:deleted n :kept n :failed [[dir message] ...]}`; `:kept` counts
   directories that came into use meanwhile."
  [workdir {:keys [runs delete]} opts]
  (let [ids (map (comp :run-id :run) (filter :chosen? runs))
        ;; also throws if a run now needs one of these
        again #(:keep (plan workdir (assoc (select-keys opts [:results?]) :refs ids)))]
    (when (seq ids)
      (again)
      (doseq [id ids] (forget-tasks! workdir id delete))
      (let [now-used (again)
            ks (remove now-used (sort delete))]
        (doseq [id ids]
          (hist/write-edn! (io/file (hist/run-dir workdir id) "run.edn")
                           (assoc (hist/read-run workdir id) :cleaned (System/currentTimeMillis))))
        (let [failed (vec (keep (fn [k]
                                  (try (delete-tree! (dir-of workdir k)) nil
                                       (catch java.io.IOException e
                                         [(.getPath (dir-of workdir k)) (str e)])))
                                ks))]
          {:deleted (- (count ks) (count failed))
           :kept (- (count delete) (count ks))
           :failed failed})))))

;;; ---------------------------------------------------------------------------
;;; As text
;;; ---------------------------------------------------------------------------

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn dirs
  "`n` task directories, in words."
  [n]
  (if (= 1 n) "1 task directory" (str n " task directories")))

(def ^:private ^DateTimeFormatter day (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm"))

(defn- table [rows]
  (let [widths (apply map (fn [& cells] (apply max (map count cells))) rows)]
    (for [row rows]
      (str/trimr (str/join "  " (map (fn [w s] (format (str "%-" (max 1 w) "s") s)) widths row))))))

(defn describe
  "The plan as text for a terminal."
  [{:keys [runs delete bytes unclaimed]}]
  (let [chosen (filter :chosen? runs)
        ;; not the runs cleaned before with nothing more to delete
        shown (or (seq (remove #(and (:cleaned (:run %)) (= 0 (:delete %))) chosen))
                  (when (empty? chosen) runs))
        note (fn [{:keys [run chosen? shared results]}]
               (str/join ", "
                         (remove nil?
                                 [(when (:cleaned run) "already cleaned")
                                  ;; a run on another machine can't be asked
                                  (when (and chosen? (= :running (:status run)))
                                    "MAY STILL BE RUNNING on another machine")
                                  (when (and chosen? (pos? shared)) (str "keeps " shared " used by other runs"))
                                  (when (and chosen? (pos? results)) (str "keeps " results " with its results"))])))
        row (fn [{:keys [run tasks bytes] :as r}]
              [(:name run)
               (.format day (.atZone (Instant/ofEpochMilli (:start run)) (ZoneId/systemDefault)))
               (name (:status run)) (str tasks) (trace/format-bytes bytes)
               (if (:chosen? r) (str (:delete r)) "") (note r)])]
    (str/join
     "\n"
     (remove
      nil?
      (concat
       (cond
         (empty? runs) ["No runs here."]
         (seq shown)
         (table (cons ["RUN" "STARTED" "STATUS" "TASKS" "SIZE" (if (seq chosen) "DELETE" "") ""] (map row shown))))
       (when (seq chosen)
         [(when (seq shown) "") (if (seq delete)
                                  (str "Cleaning " (plural (count chosen) "run") " would delete " (dirs (count delete))
                                       " and free " (trace/format-bytes bytes) ".")
                                  "Nothing to delete.")])
       (when (pos? unclaimed)
         ["" (str (dirs unclaimed) (if (= 1 unclaimed) " belongs" " belong")
                  " to no run recorded here, and " (if (= 1 unclaimed) "is" "are") " left alone.")]))))))
