(ns fleur.run-state
  "A run's live state as a value: a pure fold (`apply-event`) over the run's
   events (`fleur.events`, which records them). It depends on nothing but
   Clojure, and compiles to ClojureScript too: a web page that is sent the
   events builds the same state as Fleur does.

   The state (version `state-version`):

     {:version 1
      :seq     n                       ; last event applied
      :updated <ms>
      :run     {:run-id :name :status (:running|:succeeded|:failed|:cancelled)
                :start :end :msecs :workdir :executor :container-engine
                :cache-mode :resumed-from :profiles :error
                :outputs}                ; the output object, on success
      :counts  {:steps-total :steps-done :tasks-executed :tasks-cached
                :tasks-failed :retries}
      :workflows {\"<path>\" {:path [..] :name :n-steps :steps :start :end :msecs}}
      :steps   {\"<path>\" {:path [..] :name :class :start :end :msecs :n-tasks
                          :status (:running|:done|:skipped|:cancelled)
                          :scatter {:n :done :method}}}
      :step-order [\"<path>\" ...]       ; in start order
      :tasks   {\"<workdir>\" {:workdir :path [..] :label :attempt :hash
                             :cache-key :resources :start :end :msecs :exit
                             :status (:submitted|:queued|:running|:succeeded|
                                      :failed|:retried|:cached|:cancelled)
                             :job-id :queue (:pending|:running) :reason
                             :usage {:wall-secs :user-secs :sys-secs :max-rss-kib}
                             :inputs  [{:param :class :path :size :mtime :checksum}]
                             :outputs [{:param :class :path :size :checksum}]}}
      :task-order [\"<workdir>\" ...]
      :images  {\"<image>\" {:status (:pulling|:ready) :path}}
      :warnings [{:t :kind :message} ...]}  ; the last `max-warnings`

   Paths are task paths: a top-level step `[\"align\"]`, a scatter job's
   process `[\"align\" 2]`, a step of a scattered sub-workflow
   `[\"align\" 2 \"sort\"]`; map keys join them with `/`. A task's `:path`
   is the path of the step (and scatter index) that ran it."
  (:require [clojure.string :as str]))

(def state-version 1)

(def max-warnings 200)

;;; ---------------------------------------------------------------------------
;;; Reducer
;;; ---------------------------------------------------------------------------

(defn initial-state []
  {:version state-version
   :seq 0
   :run {}
   :counts {:steps-total 0 :steps-done 0 :tasks-executed 0 :tasks-cached 0
            :tasks-failed 0 :retries 0}
   :workflows {}
   :steps {}
   :step-order []
   :tasks {}
   :task-order []
   :images {}
   :warnings []})

(defn path-key
  "The map key for a task path: its elements joined with `/` (`\"\"` for the
   top level)."
  [path]
  (cond
    (nil? path) ""
    (string? path) path
    :else (str/join "/" path)))

(defn- kw [x] (when (some? x) (keyword (name x))))

(defn- path-vec [p]
  (cond (nil? p) []
        (string? p) (if (str/blank? p) [] (mapv #(if (re-matches #"\d+" %) (parse-long %) %) (str/split p #"/")))
        :else (vec p)))

(defn- warn [state t kind message]
  (update state :warnings
          (fn [ws] (let [ws (conj (or ws []) {:t t :kind kind :message message})]
                     (if (> (count ws) max-warnings) (vec (take-last max-warnings ws)) ws)))))

(defn- upsert-task [state wd m]
  (if (nil? wd)
    state
    (cond-> (update-in state [:tasks wd] merge m)
      (not (contains? (:tasks state) wd)) (update :task-order conj wd))))

(defn- end-open
  "At the end of a failed run, mark what was still running as cancelled."
  [state]
  (-> state
      (update :steps (fn [steps]
                       (into {} (map (fn [[k s]] [k (cond-> s (= :running (:status s)) (assoc :status :cancelled))]))
                             steps)))
      (update :tasks (fn [tasks]
                       (into {} (map (fn [[k t]] [k (cond-> t (#{:submitted :queued :running} (:status t))
                                                            (assoc :status :cancelled))]))
                             tasks)))))

(defn apply-event
  "Fold one recorded event `{:seq :t :event :data}` into `state`. Pure, and
   accepts events read back from JSON (string values for keywords, string
   event names)."
  [state {n :seq :keys [t event data]}]
  (let [d data
        state (assoc state :seq (or n (inc (:seq state 0))) :updated t)]
    (case (some-> event name)
      "run-start"
      (update state :run merge
              (cond-> {:run-id (:run-id d) :name (:name d) :status :running :start t
                       :workdir (:workdir d) :cache-mode (kw (:cache-mode d))
                       :executor (kw (:executor d)) :container-engine (kw (:container-engine d))}
                (:resumed-from d) (assoc :resumed-from (:resumed-from d))
                (:cwd d) (assoc :cwd (:cwd d))
                (:rerunnable d) (assoc :rerunnable true)
                (seq (:profiles d)) (assoc :profiles (vec (:profiles d)))))

      "run-summary"
      (let [status (kw (:status d))]
        (cond-> (update state :run merge
                        (cond-> {:status status :end t :msecs (:run-msecs d)}
                          (:error d) (assoc :error (:error d))))
          (#{:failed :cancelled} status) end-open))

      "run-outputs"
      (assoc-in state [:run :outputs] (:outputs d))

      "workflow-start"
      (let [k (path-key (:path d))]
        (-> state
            (assoc-in [:workflows k] (cond-> {:path (path-vec (:path d)) :name (:name d)
                                              :n-steps (:n-steps d) :start t}
                                       (:steps d) (assoc :steps (vec (:steps d)))))
            (update-in [:counts :steps-total] + (or (:n-steps d) 0))))

      "workflow-done"
      (update-in state [:workflows (path-key (:path d))] merge {:end t :msecs (:run-msecs d)})

      "step-start"
      (let [k (path-key (:path d))]
        (-> state
            (assoc-in [:steps k] {:path (path-vec (:path d)) :name (:step d) :class (:class d)
                                  :status :running :start t})
            (update :step-order (fn [o] (conj (vec (remove #{k} o)) k)))))

      "step-done"
      (-> state
          (update-in [:steps (path-key (:path d))] merge
                     (cond-> {:status :done :end t :msecs (:run-msecs d)}
                       (:n-tasks d) (assoc :n-tasks (:n-tasks d))))
          (update-in [:counts :steps-done] inc))

      "step-skipped"
      (-> state
          (update-in [:steps (path-key (:path d))] merge {:status :skipped :end t})
          (update-in [:counts :steps-done] inc))

      ("scatter-start" "scatter-progress")
      (let [k (path-key (:path d))]
        (if (get-in state [:steps k])
          (update-in state [:steps k :scatter] merge
                     (cond-> {:n (:n d) :done (:done d 0)}
                       (:method d) (assoc :method (kw (:method d)))))
          state))

      "scatter-done"
      (let [k (path-key (:path d))]
        (if (get-in state [:steps k])
          (update-in state [:steps k :scatter] merge {:n (:n d) :done (:n d) :msecs (:run-msecs d)})
          state))

      "task-start"
      (upsert-task state (:workdir d)
                   (cond-> {:workdir (:workdir d) :path (path-vec (:path d)) :label (:step d)
                            :attempt (or (:attempt d) 0) :hash (:hash d) :cache-key (:cache-key d)
                            :status :submitted :start t}
                     (:tag d) (assoc :tag (:tag d))
                     (:resources d) (assoc :resources (:resources d))
                     (:inputs d) (assoc :inputs (vec (:inputs d)))))

      "task-outputs"
      (upsert-task state (:workdir d) {:outputs (vec (:outputs d))})

      "task-submitted"
      (upsert-task state (:workdir d) {:job-id (:job-id d) :status :queued})

      "task-running"
      ;; a task admitted just as the run failed is reported after the
      ;; run's end; it is cancelled, not running
      (upsert-task state (:workdir d)
                   {:status (if (#{:failed :cancelled} (get-in state [:run :status]))
                              :cancelled
                              :running)
                    :running-at t})

      "task-state"
      (let [q (kw (:state d))]
        (upsert-task state (:workdir d)
                     (cond-> {:queue q}
                       (= q :running) (assoc :status :running
                                             :running-at (or (get-in state [:tasks (:workdir d) :running-at]) t))
                       (= q :pending) (assoc :status :queued))))

      "task-done"
      (let [ok? (if (contains? d :success?) (:success? d) (= 0 (:exit d)))]
        (-> state
            (upsert-task (:workdir d)
                         (cond-> {:status (if ok? :succeeded :failed) :exit (:exit d)
                                  :end t :msecs (:run-msecs d) :queue nil}
                           (:job-id d) (assoc :job-id (:job-id d))
                           (:reason d) (assoc :reason (kw (:reason d)))
                           (:usage d) (assoc :usage (:usage d))))
            ;; executed = ran and succeeded, as the engine counts it (and the
            ;; CLI summary prints); failed attempts count as retries/failures
            (cond-> ok? (update-in [:counts :tasks-executed] inc))))

      "task-cached"
      (-> state
          (upsert-task (:workdir d) (cond-> {:workdir (:workdir d) :path (path-vec (:path d)) :label (:step d)
                                             :cache-key (:cache-key d) :status :cached :start t :end t
                                             :resumed-from (:resumed-from d)}
                                      (seq (:inputs d)) (assoc :inputs (vec (:inputs d)))
                                      (:tag d) (assoc :tag (:tag d))))
          (update-in [:counts :tasks-cached] inc))

      "task-retry"
      (-> state
          (upsert-task (:workdir d) (cond-> {:status :retried}
                                      (:reason d) (assoc :reason (kw (:reason d)))))
          (update-in [:counts :retries] inc))

      "tool-failed"
      (-> state
          (upsert-task (:workdir d) (cond-> {:status :failed :exit (:exit d)}
                                      (:reason d) (assoc :reason (kw (:reason d)))
                                      (:timed-out? d) (assoc :timed-out? true)))
          (update-in [:counts :tasks-failed] inc))

      "image-pull"
      (assoc-in state [:images (str (:image d))] {:status :pulling :start t})

      "image-ready"
      (update-in state [:images (str (:image d))] merge {:status :ready :path (:path d) :end t})

      ("config-warning" "cache-warning" "executor-warning" "remote-warning")
      (warn state t (keyword (str/replace (name event) #"-warning$" "")) (:message d))

      "resources-clamped"
      (warn state t :resources (str (:step d) ": requested " (:requested d) ", clamped to " (:clamped d)))

      ;; command, tool-stderr, ...: in the event log only
      state)))

(defn reduce-events
  "Fold `events` into a fresh state."
  [events]
  (reduce apply-event (initial-state) events))
