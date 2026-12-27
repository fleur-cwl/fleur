(ns fleur.location
  "Where files are: CWL locations (URIs) and local paths, and going from one to
   the other. Nothing here touches the disk.

   A File or Directory object has a `:location`, a URI that says what file it
   is, and a `:path`, where to open it. Everything that needs one from the
   other goes through this namespace, so that escapes (`%20`) are treated the
   same way everywhere, and so that there is one place to teach about other
   kinds of storage (`s3://`): for now only local files can be read."
  (:require [clojure.string :as str])
  (:import [java.net URI URLDecoder]))

(defn scheme
  "The scheme of a URI such as `s3://bucket/key` or `file:/x`, in lower case.
   nil for a path. (Other things with a colon, like `A:B` or a blank node
   `_:x`, are paths: only `file:` may do without the `//`.)"
  [s]
  (when (string? s)
    (some-> (or (second (re-find #"^([A-Za-z][A-Za-z0-9+.-]*)://" s))
                (second (re-find #"^([Ff][Ii][Ll][Ee]):" s)))
            str/lower-case)))

(defn local?
  "Whether `s`, a path or a location, names a file on this machine."
  [s]
  (contains? #{nil "file"} (scheme s)))

(defn- percent-decode
  "Decode %XX escapes (UTF-8) in a URI path, leaving `+` alone."
  [^String s]
  (if (str/includes? s "%")
    (try (URLDecoder/decode (str/replace s "+" "%2B") "UTF-8")
         (catch Exception _ s))
    s))

(defn- not-local [s]
  (ex-info (str "cannot read " s ": Fleur only reads local files, not " (scheme s) ":// locations."
                " Download it first, and give the path of the copy.")
           {:fleur/error :location :location s :scheme (scheme s)}))

(defn location->path
  "The local path for a CWL `location`. A location is a URI: `file://` URIs
   (and the `file:/x` form) become their path, and a relative location is
   percent-decoded (`A%3AB` -> `A:B`). Throws for one that isn't local
   (`s3://`, `https://`). Something other than a string is returned as is."
  [s]
  (cond
    (not (string? s))      s
    (not (local? s))       (throw (not-local s))
    (= "file" (scheme s))  (or (try (.getPath (URI. s)) (catch Exception _ nil))
                               (percent-decode (str/replace s #"(?i)^file:(//)?" "")))
    :else                  (percent-decode s)))

(defn as-path
  "The local path for `s`, which is a path or a URI. Unlike in a location,
   `%` in a path is just a character. Throws for a URI that isn't local."
  [s]
  (if (scheme s) (location->path s) s))

(defn path->location
  "A `file://` URI for an absolute local path (percent-encoding characters
   that are not legal in a URI path, such as spaces and `#`)."
  [path]
  (str "file://" (.getRawPath (URI. "file" nil (str path) nil))))

(defn object-path
  "The local path of a File or Directory object: its `:path`, else from its
   `:location`. nil when it has neither (a literal) or isn't local."
  [{:keys [path location]}]
  (cond
    path     (when (local? path) (as-path path))
    location (when (local? location) (location->path location))))

(defn split-fragment
  "`[location fragment]` of a reference like `tools.cwl#align`; the fragment is
   nil without a `#`."
  [s]
  (let [[base frag] (str/split s #"#" 2)] [base frag]))

(defn run-ref->path
  "The local path for a step's `run` reference (a path or a `file:` URI),
   keeping its `#fragment`."
  [ref]
  (let [[base frag] (split-fragment ref)]
    (cond-> (as-path base) frag (str "#" frag))))

(defn- file-object? [v]
  (and (map? v) (contains? #{"File" "Directory"} (some-> (:class v) name))))

(defn unreadable
  "The Files and Directories in `values` ({name value}) that aren't local, as
   `[parameter location]` pairs; the parameter is a path like `samples[2].r1`."
  [values]
  (letfn [(walk [at v]
            (cond
              (file-object? v)
              (concat (when-let [l (some #(when-not (local? %) %) [(:path v) (:location v)])]
                        ;; a local copy in :path is what gets read
                        (when-not (and (:path v) (local? (:path v))) [[at l]]))
                      (walk (str at ".secondaryFiles") (:secondaryFiles v))
                      (walk (str at ".listing") (:listing v)))
              (map? v)        (mapcat (fn [[k x]] (walk (str at "." (name k)) x)) v)
              (sequential? v) (mapcat (fn [i x] (walk (str at "[" i "]") x)) (range) v)))]
    (vec (mapcat (fn [[k v]] (walk (name k) v)) values))))

(defn check-readable!
  "Throw one error naming every input in `values` that isn't a local file."
  [values]
  (when-let [bad (seq (unreadable values))]
    (let [shown (take 5 bad)
          schemes (distinct (map #(str (scheme (second %)) "://") bad))]
      (throw (ex-info (str "Fleur only reads local files, not " (str/join " or " schemes) " locations:"
                           (apply str (for [[at l] shown] (str "\n  input " at ": " l)))
                           (when (> (count bad) 5) (str "\n  and " (- (count bad) 5) " more"))
                           "\nDownload " (if (next bad) "them" "it") " first, and give the path of the "
                           (if (next bad) "copies" "copy") ".")
                      {:fleur/error :location :locations (vec bad)})))))
