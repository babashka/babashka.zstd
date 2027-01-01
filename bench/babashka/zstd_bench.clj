(ns babashka.zstd-bench
  "Compares babashka.zstd with zstd-jni on the JVM. Run with bb bench."
  (:require
   [babashka.zstd :as zstd]
   [clojure.string :as str]
   [criterium.core :as crit])
  (:import
   [com.github.luben.zstd Zstd ZstdInputStream ZstdOutputStream]
   [java.io ByteArrayInputStream ByteArrayOutputStream InputStream OutputStream]
   [java.util Arrays Locale Random]))

(def level 3)

(defn- row [^Random random i]
  (format "<tr id=\"row-%d\"><td>%s</td><td class=\"amount\">%d</td></tr>\n"
          i (Long/toHexString (.nextLong random)) (.nextInt random 100000)))

(defn- html-events
  "Returns n HTML tables as byte arrays of about size bytes.
  About 2% of the rows change between tables."
  [n size]
  (let [random (Random. 42)
        row-count (quot size (count (row random 1000)))
        changes (max 1 (quot row-count 50))
        update-rows (fn [rows]
                      (reduce (fn [rows _]
                                (let [i (.nextInt random row-count)]
                                  (assoc rows i (row random i))))
                              rows (range changes)))]
    (->> (mapv #(row random %) (range row-count))
         (iterate update-rows)
         (take n)
         (mapv #(.getBytes ^String (str/join %) "UTF-8")))))

(defn- jni-compress ^bytes [^bytes bs]
  (Zstd/compress bs (int level)))

(defn- jni-decompress ^bytes [^bytes bs]
  (Zstd/decompress bs (int (Zstd/getFrameContentSize bs))))

(defn- write-events ^bytes [wrap events]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [^OutputStream out (wrap baos)]
      (doseq [^bytes event events]
        (.write out event)
        (.flush out)))
    (.toByteArray baos)))

(defn- read-all ^long [wrap ^bytes bs]
  (let [buf (byte-array 8192)]
    (with-open [^InputStream in (wrap (ByteArrayInputStream. bs))]
      (loop [total 0]
        (let [n (.read in buf)]
          (if (neg? n)
            total
            (recur (+ total n))))))))

(defn- cases []
  (let [events (html-events 50 10000)
        written (write-events #(zstd/output-stream % {:level level}) events)
        jni-written (write-events #(ZstdOutputStream. ^OutputStream % (int level)) events)]
    (assert (Arrays/equals written jni-written))
    (concat
     (for [size [1000 100000 1000000]
           :let [data (first (html-events 1 size))
                 compressed (zstd/compress data {:level level})]
           case [{:name (str "compress " (quot size 1000) " KB")
                  :ffi #(zstd/compress data {:level level})
                  :jni #(jni-compress data)}
                 {:name (str "decompress " (quot size 1000) " KB")
                  :ffi #(zstd/decompress compressed)
                  :jni #(jni-decompress compressed)}]]
       (do (assert (Arrays/equals compressed (jni-compress data)))
           (assert (Arrays/equals ^bytes data (jni-decompress compressed)))
           case))
     [{:name "write and flush 50 events of 10 KB"
       :ffi #(write-events (fn [out] (zstd/output-stream out {:level level})) events)
       :jni #(write-events (fn [^OutputStream out] (ZstdOutputStream. out (int level))) events)}
      {:name "read 50 events of 10 KB"
       :ffi #(read-all zstd/input-stream written)
       :jni #(read-all (fn [^InputStream in] (ZstdInputStream. in)) written)}])))

(defn- mean-us [f]
  (let [result (crit/quick-benchmark* f {:samples 10
                                         :target-execution-time 100000000
                                         :warmup-jit-period 1000000000})]
    (* 1e6 (first (:mean result)))))

(defn -main [& _]
  (println "| Operation | babashka.zstd (us) | zstd-jni (us) | Ratio |")
  (println "|---|---|---|---|")
  (doseq [{:keys [name ffi jni]} (cases)]
    (let [ffi-us (mean-us ffi)
          jni-us (mean-us jni)]
      (println (String/format Locale/ROOT "| %s | %.1f | %.1f | %.2f |"
                              (to-array [name ffi-us jni-us (/ ffi-us jni-us)])))
      (flush)))
  (shutdown-agents))
