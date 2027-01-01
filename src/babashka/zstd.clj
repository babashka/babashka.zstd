(ns babashka.zstd
  "Zstandard compression.

  Compress and decompress a value:

      (require '[babashka.zstd :as zstd])
      (zstd/decompress (zstd/compress \"hello\"))

  Compress and decompress a stream:

      (with-open [out (zstd/output-stream (io/output-stream \"data.zst\"))]
        (io/copy (io/file \"data\") out))
      (with-open [in (zstd/input-stream (io/input-stream \"data.zst\"))]
        (slurp in))"
  (:require
   [babashka.artifact :as artifact]
   [babashka.ffi :as ffi :refer [defcfn]]
   [clojure.string :as str])
  (:import
   [java.io ByteArrayOutputStream EOFException InputStream IOException OutputStream]
   [java.util Arrays]))

(def ^:private lib
  (delay
    (ffi/load-library (or (System/getProperty "babashka.zstd.native-lib")
                          (System/getenv "BABASHKA_ZSTD_NATIVE_LIB")
                          (artifact/file 'org.babashka/zstd)))))

(defcfn ^:private c-error-name {:library lib} "ZSTD_getErrorName" [:size_t] :string)
(defcfn ^:private c-min-level {:library lib} "ZSTD_minCLevel" [] :int)
(defcfn ^:private c-max-level {:library lib} "ZSTD_maxCLevel" [] :int)
(defcfn ^:private c-compress-bound {:library lib} "ZSTD_compressBound" [:size_t] :size_t)
(defcfn ^:private c-create-cctx {:library lib} "ZSTD_createCCtx" [] :pointer)
(defcfn ^:private c-free-cctx {:library lib} "ZSTD_freeCCtx" [:pointer] :size_t)
(defcfn ^:private c-cctx-set {:library lib} "ZSTD_CCtx_setParameter" [:pointer :int :int] :size_t)
(defcfn ^:private c-compress2 {:library lib} "ZSTD_compress2"
  [:pointer :pointer :size_t :pointer :size_t] :size_t)
(defcfn ^:private c-compress-stream2 {:library lib} "ZSTD_compressStream2"
  [:pointer :pointer :pointer :int] :size_t)
(defcfn ^:private c-create-dctx {:library lib} "ZSTD_createDCtx" [] :pointer)
(defcfn ^:private c-free-dctx {:library lib} "ZSTD_freeDCtx" [:pointer] :size_t)
(defcfn ^:private c-dctx-set {:library lib} "ZSTD_DCtx_setParameter" [:pointer :int :int] :size_t)
(defcfn ^:private c-decompress-stream {:library lib} "ZSTD_decompressStream"
  [:pointer :pointer :pointer] :size_t)

(def ^:private c-level 100)
(def ^:private c-window-log 101)
(def ^:private c-checksum 201)
(def ^:private d-window-log-max 100)
(def ^:private op-continue 0)
(def ^:private op-flush 1)
(def ^:private op-end 2)

(def ^:private http-window-log 23)

(def ^:private stream-buffer-size 32768)
(def ^:private block-size 131072)

;; offsets in ZSTD_inBuffer and ZSTD_outBuffer
(def ^:private size-offset 8)
(def ^:private pos-offset 16)
(def ^:private buffer-struct-size 24)

(defn- error-name
  "Returns the libzstd error name for result, or nil if result is not an error."
  [result]
  (when (neg? (long result))
    (c-error-name result)))

(defn- check [result]
  (if-let [message (error-name result)]
    (throw (ex-info (str "zstd: " message) {:error message}))
    result))

(defn- check-io [result]
  (if-let [message (error-name result)]
    (throw (IOException. (str "zstd: " message)))
    (long result)))

(defn- invalid [k v expected]
  (throw (ex-info (str "Invalid " k ", expected " expected ": " (pr-str v)) {:option k :value v})))

(defn- check-keys [opts allowed]
  (when-not (or (nil? opts) (map? opts))
    (throw (ex-info (str "Options must be a map: " (pr-str opts)) {:options opts})))
  (doseq [k (keys opts)]
    (when-not (contains? allowed k)
      (throw (ex-info (str "Unknown option " (pr-str k) ", expected one of "
                           (str/join ", " (sort allowed)))
                      {:option k})))))

(defn- check-int [opts k lo hi]
  (when-some [v (get opts k)]
    (when-not (and (int? v) (<= lo v hi))
      (invalid k v (str "an integer from " lo " to " hi)))))

(defn- check-compress-opts [opts]
  (check-keys opts #{:level :window-log :checksum})
  (check-int opts :level (c-min-level) (c-max-level))
  (check-int opts :window-log 10 31)
  (when-not (contains? #{nil true false} (:checksum opts))
    (invalid :checksum (:checksum opts) "true or false")))

(defn- check-decompress-opts [opts allowed]
  (check-keys opts allowed)
  (check-int opts :window-log-max 10 31)
  (check-int opts :max-size 0 Long/MAX_VALUE))

(defn- set-compress-opts [ctx {:keys [level window-log checksum]}]
  (when level
    (check (c-cctx-set ctx c-level level)))
  ;; levels above 19 default to a window that HTTP clients reject
  (when-let [window-log (or window-log (when (and level (> level 19)) http-window-log))]
    (check (c-cctx-set ctx c-window-log window-log)))
  (when checksum
    (check (c-cctx-set ctx c-checksum 1))))

(defn- set-decompress-opts [ctx {:keys [window-log-max]}]
  (when window-log-max
    (check (c-dctx-set ctx d-window-log-max window-log-max))))

(defn- create-ctx [create]
  (let [ctx (create)]
    (when (ffi/null? ctx)
      (throw (ex-info "zstd: cannot allocate a context" {:error "Out of memory"})))
    ctx))

(defn- native-state
  "Returns a zstd context with an input and output buffer.
  The :free! function releases them once.
  They are also released after :ctx is garbage collected."
  [create free configure]
  (let [arena (ffi/shared-arena)
        lock (Object.)
        live? (atom true)
        free! (fn [ctx]
                (locking lock
                  (when (compare-and-set! live? true false)
                    (try (free ctx)
                         (finally (.close ^java.lang.AutoCloseable arena))))))
        ctx (try (ffi/reinterpret (create-ctx create) 1 (ffi/auto-arena) free!)
                 (catch Throwable e
                   (.close ^java.lang.AutoCloseable arena)
                   (throw e)))]
    (try
      (configure ctx)
      (let [src (ffi/alloc arena stream-buffer-size)
            dst (ffi/alloc arena stream-buffer-size)
            in (ffi/alloc arena buffer-struct-size 8)
            out (ffi/alloc arena buffer-struct-size 8)]
        (ffi/write in :pointer src)
        (ffi/write out :pointer dst)
        {:ctx ctx :src src :dst dst :in in :out out
         :lock lock :live? live? :free! (fn [] (free! ctx))})
      (catch Throwable e
        (free! ctx)
        (throw e)))))

(defn- set-input! [in size]
  (ffi/write in :size_t size size-offset)
  (ffi/write in :size_t 0 pos-offset))

(defn- input-left? [in]
  (< (long (ffi/read in :size_t pos-offset)) (long (ffi/read in :size_t size-offset))))

(defn- set-output! [out size]
  (ffi/write out :size_t size size-offset)
  (ffi/write out :size_t 0 pos-offset))

;; copies twice, see https://github.com/babashka/ffi/issues/62
(defn- write-slice! [src ^bytes bs off n]
  (let [off (int off)
        n (int n)]
    (ffi/write-array src :byte (if (and (zero? off) (= n (alength bs)))
                                 bs
                                 (Arrays/copyOfRange bs off (int (+ off n)))))))

(defn- check-range [^bytes bs off len]
  (when (or (neg? (long off)) (neg? (long len)) (> (+ (long off) (long len)) (alength bs)))
    (throw (IndexOutOfBoundsException.
            (str "offset " off ", length " len ", array length " (alength bs))))))

(defn- class-name [x]
  (if (nil? x) "nil" (.getName (class x))))

(defn- ->bytes ^bytes [data]
  (cond (bytes? data) data
        (string? data) (.getBytes ^String data "UTF-8")
        :else (throw (ex-info (str "Expected a byte array or a string, got " (class-name data))
                              {:data data}))))

(defn compress
  "Returns data compressed as one zstd frame in a byte array.
  data is a byte array, or a string that is encoded as UTF-8.

  Options:

  - `:level`: the compression level, 3 by default.
    A higher level takes more time and usually returns fewer bytes.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 31.
    The default depends on the level and is at most 23, which is 8 MB.
    To decompress data with a value above 27, set `:window-log-max`.
  - `:checksum`: if true, adds a checksum of the content. false by default."
  ([data] (compress data nil))
  ([data opts]
   (check-compress-opts opts)
   (let [bs (->bytes data)
         size (alength bs)
         ctx (create-ctx c-create-cctx)]
     (try
       (set-compress-opts ctx opts)
       (with-open [arena (ffi/confined-arena)]
         (let [src (ffi/alloc arena (max 1 size))
               bound (check (c-compress-bound size))
               dst (ffi/alloc arena bound)]
           (ffi/write-array src :byte bs)
           (ffi/read-array dst :byte (check (c-compress2 ctx dst bound src size)))))
       (finally (c-free-cctx ctx))))))

(defn output-stream
  "Returns a java.io.OutputStream that writes zstd compressed data to out.

  Flushing the stream writes everything so far to out and flushes out.
  The reader can decompress it without waiting for more.
  Later data still compresses against earlier data.
  Flush once per message, since each flush adds a few bytes.

  Closing the stream ends the zstd frame, closes out and frees native memory.
  Writing to a closed stream throws an IOException.

  An open stream at level 3 allocates up to 4 MB of native memory.
  For many open streams, use `:level` 1 and `:window-log` 18, which takes about
  0.5 MB per stream.

  Options:

  - `:level`: the compression level, 3 by default.
    A higher level takes more time and memory and usually writes fewer bytes.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 31.
    The default depends on the level and is at most 23, which is 8 MB.
    HTTP does not allow a larger window.
    To decompress data with a value above 27, set `:window-log-max`.
  - `:checksum`: if true, adds a checksum of the content. false by default."
  (^OutputStream [out] (output-stream out nil))
  (^OutputStream [^OutputStream out opts]
   (check-compress-opts opts)
   (let [state (native-state c-create-cctx c-free-cctx #(set-compress-opts % opts))
         {:keys [ctx src dst in lock live? free!]} state
         out-struct (:out state)
         failed? (atom false)
         step! (fn [op]
                 (loop []
                   (set-output! out-struct stream-buffer-size)
                   (let [left (long (check-io (c-compress-stream2 ctx out-struct in op)))
                         n (long (ffi/read out-struct :size_t pos-offset))]
                     (when (pos? n)
                       (.write out ^bytes (ffi/read-array dst :byte n) 0 (int n)))
                     (when (if (= op-continue op) (input-left? in) (pos? left))
                       (recur)))))
         finish! (fn [op]
                   (set-input! in 0)
                   (step! op))
         attempt! (fn [f]
                    (locking lock
                      (when-not @live? (throw (IOException. "Stream closed")))
                      (when @failed? (throw (IOException. "An earlier write failed")))
                      (try (f)
                           (catch Throwable e
                             (reset! failed? true)
                             (throw e)))))
         write! (fn [^bytes bs off len]
                  (check-range bs off len)
                  (let [end (+ (long off) (long len))]
                    (attempt!
                     (fn []
                       (loop [off (long off)]
                         (when (< off end)
                           (let [n (min (- end off) (long stream-buffer-size))]
                             (write-slice! src bs off n)
                             (set-input! in n)
                             (step! op-continue)
                             (recur (+ off n)))))))))]
     (proxy [OutputStream] []
       (write
         ([b]
          (if (bytes? b)
            (write! b 0 (alength ^bytes b))
            (write! (byte-array [(unchecked-byte (int b))]) 0 1)))
         ([b off len] (write! b off len)))
       (flush []
         (attempt! (fn []
                     (finish! op-flush)
                     (.flush out))))
       (close []
         (locking lock
           (when @live?
             (try
               (when-not @failed? (finish! op-end))
               (finally
                 (try (free!)
                      (finally (.close out))))))))))))

(defn input-stream
  "Returns a java.io.InputStream that reads zstd compressed data from in.
  Reads several frames in a row as one stream.

  A read returns data as soon as it can be decompressed.
  Throws an EOFException if in ends before the end of a frame, after returning
  the data before it.
  Throws an IOException if the data is not valid.

  A small input can decompress to a very large output.
  The stream does not limit the output size.
  For data from an untrusted source, limit the number of bytes you read.

  Closing the stream closes in and frees native memory.

  Options:

  - `:window-log-max`: the largest window size to accept as a power of 2, from
    10 to 31. 27 by default, which is 128 MB.
    A frame can make the reader allocate a window of this size.
    For data from HTTP, 23 is enough."
  (^InputStream [in] (input-stream in nil))
  (^InputStream [^InputStream in opts]
   (check-decompress-opts opts #{:window-log-max})
   (let [state (native-state c-create-dctx c-free-dctx #(set-decompress-opts % opts))
         {:keys [ctx src dst out lock live? free!]} state
         in-struct (:in state)
         buf (byte-array stream-buffer-size)
         ;; true at the start, so empty input throws
         in-frame? (atom true)
         pending? (atom false)
         fill! (fn []
                 (let [n (.read in buf 0 (alength buf))]
                   (when (pos? n)
                     (write-slice! src buf 0 n)
                     (set-input! in-struct n))
                   n))
         decode! (fn [b off len]
                   (let [size (min (long len) (long stream-buffer-size))]
                     (set-output! out size)
                     (let [hint (long (check-io (c-decompress-stream ctx out in-struct)))
                           n (long (ffi/read out :size_t pos-offset))]
                       (reset! in-frame? (pos? hint))
                       (reset! pending? (and (pos? hint) (= n size)))
                       (when (pos? n)
                         ;; copies twice, see https://github.com/babashka/ffi/issues/61
                         (System/arraycopy (ffi/read-array dst :byte n) 0 b (int off) (int n)))
                       n)))
         read! (fn [b off len]
                 (check-range b off len)
                 (locking lock
                   (when-not @live? (throw (IOException. "Stream closed")))
                   (if (zero? (long len))
                     0
                     (loop []
                       (cond (or @pending? (input-left? in-struct))
                             (let [n (long (decode! b off len))]
                               (if (pos? n) n (recur)))
                             (not (neg? (long (fill!)))) (recur)
                             @in-frame? (throw (EOFException. "zstd: input ends before the end of a frame"))
                             :else -1)))))]
     (set-input! in-struct 0)
     (proxy [InputStream] []
       (read
         ([] (let [b (byte-array 1)]
               (if (neg? (long (read! b 0 1)))
                 -1
                 (bit-and 0xff (aget b 0)))))
         ([b] (read! b 0 (alength ^bytes b)))
         ([b off len] (read! b off len)))
       (available [] 0)
       (close []
         ;; closing in first ends a read that blocks on another thread
         (try (.close in)
              (finally (free!))))))))

(defn decompress
  "Returns the decompressed content of bs in a byte array.
  bs is a byte array with one or more zstd frames.
  Throws an ex-info if bs is not valid or not complete.

  A small input can decompress to a very large output.
  Set `:max-size` for data from an untrusted source.

  Options:

  - `:max-size`: the largest output to return, in bytes. No limit by default.
    Throws an ex-info if the output is larger.
  - `:window-log-max`: the largest window size to accept as a power of 2, from
    10 to 31. 27 by default, which is 128 MB."
  ([bs] (decompress bs nil))
  ([bs opts]
   (check-decompress-opts opts #{:max-size :window-log-max})
   (when-not (bytes? bs)
     (throw (ex-info (str "Expected a byte array, got " (class-name bs)) {:data bs})))
   (let [max-size (:max-size opts)
         size (alength ^bytes bs)
         result (ByteArrayOutputStream.)
         ctx (create-ctx c-create-dctx)]
     (try
       (set-decompress-opts ctx opts)
       (with-open [arena (ffi/confined-arena)]
         (let [src (ffi/alloc arena (max 1 size))
               dst (ffi/alloc arena block-size)
               in (ffi/alloc arena buffer-struct-size 8)
               out (ffi/alloc arena buffer-struct-size 8)]
           (ffi/write-array src :byte bs)
           (ffi/write in :pointer src)
           (ffi/write out :pointer dst)
           (set-input! in size)
           (loop []
             (set-output! out block-size)
             (let [hint (long (check (c-decompress-stream ctx out in)))
                   n (long (ffi/read out :size_t pos-offset))]
               (when (and max-size (> (+ (.size result) n) (long max-size)))
                 (throw (ex-info (str "zstd: output is larger than :max-size " max-size)
                                 {:max-size max-size})))
               (when (pos? n)
                 (.write result ^bytes (ffi/read-array dst :byte n) 0 (int n)))
               (cond (or (input-left? in) (and (pos? hint) (= n block-size))) (recur)
                     (pos? hint) (throw (ex-info "zstd: input ends before the end of a frame"
                                                 {:error "Truncated input"})))))
           (.toByteArray result)))
       (finally (c-free-dctx ctx))))))
