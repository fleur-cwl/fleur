(ns fleur.events
  "A run's lifecycle as an event stream, and its live state as a value.

   Every lifecycle event Fleur emits (the `fleur.log` vocabulary:
   `step-start!`, `task-done!`, ...) is also *recorded* into the current
   run's **sink**, bound by `fleur.engine/with-run` in `*sink*` (the engine's
   virtual threads convey it). Recording an event:

   1. stamps it as `{:seq n :t <epoch ms> :event \"step-start\" :data {...}}`;
   2. folds it into the run's **state** atom with the pure `apply-event`;
   3. appends it as one JSON line to `<workdir>/.fleur/runs/<run-id>/events.jsonl`.

   All three happen under one lock, so the file order, the `:seq` numbers and
   the state agree. `apply-event` uses only the event (its `:t`, never the
   clock), so replaying `events.jsonl` (`replay`) rebuilds exactly the state
   the live run had: a finished run can be inspected the same way as a live
   one.

   The state and the reducer are in `fleur.run-state`, which also compiles to
   ClojureScript, so that a browser can follow a run too."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.run-state :as run-state])
  (:import [java.io File Writer]))

;; the reducer, as part of this namespace's API
(def state-version run-state/state-version)
(def max-warnings run-state/max-warnings)
(def initial-state run-state/initial-state)
(def path-key run-state/path-key)
(def apply-event run-state/apply-event)
(def reduce-events run-state/reduce-events)

;;; ---------------------------------------------------------------------------
;;; JSON lines
;;; ---------------------------------------------------------------------------

(defn- json-value [_k v]
  (cond
    (keyword? v) (name v)
    (symbol? v) (str v)
    (instance? File v) (str v)
    (instance? Throwable v) (str (.getMessage ^Throwable v))
    (or (map? v) (sequential? v) (set? v) (string? v) (number? v) (boolean? v) (nil? v)) v
    :else (str v)))

(defn event->json
  "One recorded event as a JSON line (no trailing newline)."
  [ev]
  (json/write-str ev :value-fn json-value :escape-slash false :escape-unicode false))

(defn json->event
  "Parse one JSON line back into an event map (keyword keys)."
  [line]
  (json/read-str line :key-fn keyword))

(defn read-events
  "The events of an `events.jsonl` file, in order. A torn last line (a run
   killed mid-write) is skipped."
  [f]
  (with-open [r (io/reader f)]
    (vec (keep (fn [line]
                 (when-not (str/blank? line)
                   (try (json->event line) (catch Exception _ nil))))
               (line-seq r)))))

(defn replay
  "The state of a run rebuilt from its `events.jsonl`."
  [f]
  (reduce-events (read-events f)))

;;; ---------------------------------------------------------------------------
;;; Sinks
;;; ---------------------------------------------------------------------------

(def ^:dynamic *sink*
  "The current run's event sink (see `sink`), bound by
   `fleur.engine/with-run`; nil outside a run."
  nil)

(defn sink
  "A sink for run `run-id`: a state atom (`state`, or a fresh one) and, when
   `file` is given, an append-only `events.jsonl` writer. Close it with
   `close!`."
  [{:keys [run-id file state]}]
  {:run-id run-id
   :state (or state (atom (initial-state)))
   :seq (atom 0)
   :lock (Object.)
   :listeners (atom {})
   :file (some-> file io/file)
   :writer (when file
             (io/make-parents (io/file file))
             (io/writer (io/file file) :append true :encoding "UTF-8"))})

(defn record!
  "Record event `id` (a keyword; its name is the event name) with `data` into
   `snk` (default `*sink*`): stamp it, fold it into the state, append it to
   the file. A failure to write the file never fails the run. Returns the
   event, or nil without a sink."
  ([id data] (record! *sink* id data))
  ([snk id data]
   (when snk
     (locking (:lock snk)
       (let [ev {:seq (swap! (:seq snk) inc)
                 :t (System/currentTimeMillis)
                 :event (name id)
                 :data (or data {})}]
         (swap! (:state snk) apply-event ev)
         (when-let [^Writer w (:writer snk)]
           (try (.write w (str (event->json ev) "\n"))
                (.flush w)
                (catch Exception _ nil)))
         (doseq [f (vals @(:listeners snk))]
           (try (f ev) (catch Exception _ nil)))
         ev)))))

(defn subscribe!
  "Call `f` with every event recorded into `snk` from now on, after first
   calling it with the already-recorded events whose `:seq` is above `since`
   (read back from the events file), all in order with no gap or
   duplicate. `f` runs under the sink's lock, so it must not block (queue
   the event). Returns the seq of the last event delivered before live ones.
   `k` identifies the subscription for `unsubscribe!`."
  [snk k f since]
  (locking (:lock snk)
    (let [backlog (when-let [file (:file snk)]
                    (when (.exists ^File file)
                      (filter #(> (:seq %) since) (read-events file))))]
      (doseq [ev backlog] (f ev))
      (swap! (:listeners snk) assoc k f)
      @(:seq snk))))

(defn unsubscribe!
  [snk k]
  (swap! (:listeners snk) dissoc k))

(defn close!
  "Close a sink's file writer."
  [snk]
  (when-let [^Writer w (:writer snk)]
    (locking (:lock snk)
      (try (.close w) (catch Exception _ nil)))))

(defn current-state
  "The state of the current run (`*sink*`), or nil outside a run."
  []
  (some-> *sink* :state deref))
