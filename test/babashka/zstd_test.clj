(ns babashka.zstd-test
  (:require
   [babashka.zstd :as zstd]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]])
  (:import
   [java.io ByteArrayInputStream ByteArrayOutputStream EOFException InputStream IOException
    OutputStream PipedInputStream PipedOutputStream]
   [java.util Arrays Random]))

(defn- utf8 ^bytes [^String s] (.getBytes s "UTF-8"))

(defn- text [^bytes bs] (String. bs "UTF-8"))

(defn- random-bytes ^bytes [n]
  (let [bs (byte-array n)]
    (.nextBytes (Random. 42) bs)
    bs))

(defn- same? [^bytes a ^bytes b] (Arrays/equals a b))

(defn- compress-stream ^bytes [^bytes bs opts]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [out (zstd/output-stream baos opts)]
      (.write out bs))
    (.toByteArray baos)))

(defn- decompress-stream ^bytes [^bytes bs]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [in (zstd/input-stream (ByteArrayInputStream. bs))]
      (io/copy in baos))
    (.toByteArray baos)))

(defn- take-bytes ^bytes [^bytes bs n] (Arrays/copyOf bs (int n)))

(defn- concat-bytes ^bytes [& arrays]
  (let [baos (ByteArrayOutputStream.)]
    (doseq [^bytes bs arrays] (.write baos bs 0 (alength bs)))
    (.toByteArray baos)))

(defn- window-size
  "Returns the window size in the header of a frame without content size."
  [^bytes frame]
  (let [b (bit-and 0xff (aget frame 5))
        base (bit-shift-left 1 (+ 10 (bit-shift-right b 3)))]
    (+ base (* (quot base 8) (bit-and b 7)))))

(defn- error-data [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest round-trip-test
  (doseq [size [0 1 1000 4095 4096 4097 32767 32768 32769 131071 131072 131073 500000]
          [kind bs] {:random (random-bytes size)
                     :repeated (byte-array size (byte 7))}]
    (testing (str kind " " size)
      (is (same? bs (zstd/decompress (zstd/compress bs))))
      (is (same? bs (decompress-stream (zstd/compress bs))))
      (is (same? bs (zstd/decompress (compress-stream bs nil))))
      (is (same? bs (decompress-stream (compress-stream bs nil)))))))

(deftest compress-test
  (testing "a string is encoded as UTF-8"
    (is (= "h\u00e9llo" (text (zstd/decompress (zstd/compress "h\u00e9llo"))))))
  (testing ":level 19 returns fewer bytes than :level 1"
    (let [data (str/join " " (map #(* % %) (range 20000)))]
      (is (< (alength (zstd/compress data {:level 19}))
             (alength (zstd/compress data {:level 1}))))))
  (testing ":checksum adds 4 bytes"
    (is (= 4 (- (alength (zstd/compress "hello" {:checksum true}))
                (alength (zstd/compress "hello")))))))

(deftest window-size-test
  (testing "the default window is at most 8 MB at every level"
    (doseq [level (range 1 23)]
      (is (<= (window-size (compress-stream (utf8 "hello") {:level level})) 8388608) level)))
  (testing ":window-log sets the window"
    (is (= 262144 (window-size (compress-stream (utf8 "hello") {:window-log 18}))))
    (is (= 16777216 (window-size (compress-stream (utf8 "hello") {:window-log 24})))))
  (testing ":window-log-max rejects a larger window"
    (let [frame (compress-stream (utf8 "hello") {:window-log 24})]
      (is (= "hello" (text (zstd/decompress frame {:window-log-max 24}))))
      (is (:error (error-data #(zstd/decompress frame {:window-log-max 23}))))
      (is (thrown? IOException
                   (slurp (zstd/input-stream (ByteArrayInputStream. frame) {:window-log-max 23})))))))

(deftest window-log-max-content-size-test
  (testing ":window-log-max 17 rejects 300000 bytes with a known content size"
    (let [bs (random-bytes 300000)
          frame (zstd/compress bs)]
      (is (:error (error-data #(zstd/decompress frame {:window-log-max 17}))))
      (is (same? bs (zstd/decompress frame {:window-log-max 19}))))))

(deftest decompress-test
  (let [frame (zstd/compress (byte-array 300000))]
    (testing ":max-size allows output of that size"
      (is (= 300000 (alength (zstd/decompress frame {:max-size 300000})))))
    (testing ":max-size throws on larger output"
      (is (= {:max-size 299999} (error-data #(zstd/decompress frame {:max-size 299999}))))))
  (testing ":max-size throws for random data"
    (is (= {:max-size 499999}
           (error-data #(zstd/decompress (zstd/compress (random-bytes 500000)) {:max-size 499999})))))
  (testing "several frames decompress as one"
    (is (= "ab" (text (zstd/decompress (concat-bytes (zstd/compress "a") (zstd/compress "b")))))))
  (testing "a large frame after a small or empty frame decompresses"
    (let [bs (random-bytes 500000)]
      (doseq [small ["" "a"]]
        (is (same? (concat-bytes (utf8 small) bs)
                   (zstd/decompress (concat-bytes (zstd/compress small) (zstd/compress bs))))))))
  (testing "invalid input throws"
    (is (:error (error-data #(zstd/decompress (utf8 "this is not zstd"))))))
  (testing "truncated input throws"
    (let [frame (zstd/compress (random-bytes 1000))]
      (doseq [n [0 3 10 (dec (alength frame))]]
        (is (= {:error "Truncated input"} (error-data #(zstd/decompress (take-bytes frame n)))) n))))
  (testing "a changed byte fails the checksum"
    (let [frame (zstd/compress (random-bytes 1000) {:checksum true})]
      (aset-byte frame 500 (unchecked-byte (inc (aget frame 500))))
      (is (:error (error-data #(zstd/decompress frame)))))))

(deftest output-size-test
  (doseq [[content-size size max-size expected]
          [[-1 1000 nil 131072]
           [0 10 nil 4096]
           [5000 10 nil 5000]
           [131072 10 nil 131072]
           [131073 10 nil 131072]
           [1000000 10000 nil 1000000]
           [1000001 10000 nil 131072]
           [1000000 10000 1000000 1000000]
           [1000000 10000 999999 131072]]]
    (is (= expected (#'zstd/output-size content-size size max-size))
        (str [content-size size max-size]))))

(deftest flush-test
  (let [baos (ByteArrayOutputStream.)
        out (zstd/output-stream baos)
        event (utf8 (str/join " " (range 300)))
        sizes (vec (for [_ (range 3)]
                     (do (.write out event)
                         (.flush out)
                         (.size baos))))]
    (testing "flush makes all data readable while the frame is open"
      (let [in (zstd/input-stream (ByteArrayInputStream. (.toByteArray baos)))
            bs (byte-array (* 3 (alength event)))]
        (is (= (alength bs) (.readNBytes ^InputStream in bs 0 (alength bs))))
        (is (same? (concat-bytes event event event) bs))
        (is (thrown? EOFException (.read ^InputStream in)))))
    (testing "a repeated event takes fewer bytes than the first"
      (is (< (- (sizes 1) (sizes 0)) (quot (sizes 0) 10))))
    (testing "a flush without new data writes nothing"
      (.flush out)
      (is (= (sizes 2) (.size baos))))
    (.close out)))

(deftest read-does-not-wait-for-more-input-test
  (let [pipe-in (PipedInputStream. 65536)
        pipe-out (PipedOutputStream. pipe-in)
        out (zstd/output-stream pipe-out)
        in (zstd/input-stream pipe-in)
        buf (byte-array 100)]
    (doseq [message ["one" "two"]]
      (.write out (utf8 message))
      (.flush out)
      (let [n (deref (future (.read ^InputStream in buf)) 5000 :timeout)]
        (is (= 3 n))
        (is (= message (text (take-bytes buf 3))))))
    (.close out)
    (is (= -1 (.read ^InputStream in)))
    (.close in)))

(deftest output-stream-test
  (testing "single bytes and slices"
    (let [baos (ByteArrayOutputStream.)]
      (with-open [out (zstd/output-stream baos)]
        (.write out (int 104))
        (.write out (utf8 "xxellox") 2 4))
      (is (= "hello" (text (zstd/decompress (.toByteArray baos)))))))
  (testing "a writer on top"
    (let [baos (ByteArrayOutputStream.)]
      (with-open [w (io/writer (zstd/output-stream baos))]
        (.write w "hello"))
      (is (= "hello" (text (zstd/decompress (.toByteArray baos)))))))
  (testing "a range outside the array throws"
    (with-open [out (zstd/output-stream (ByteArrayOutputStream.))]
      (is (thrown? IndexOutOfBoundsException (.write out (byte-array 3) 2 2)))))
  (testing "close ends an empty frame"
    (is (= 0 (alength (zstd/decompress (compress-stream (byte-array 0) nil))))))
  (testing "a second close does nothing, write and flush after close throw"
    (let [baos (ByteArrayOutputStream.)
          out (zstd/output-stream baos)]
      (.close out)
      (let [size (.size baos)]
        (.close out)
        (is (= size (.size baos))))
      (is (thrown? IOException (.write out (byte-array 1))))
      (is (thrown? IOException (.flush out))))))

(deftest failing-output-test
  (let [closed (atom 0)
        target (proxy [OutputStream] []
                 (write
                   ([_] (throw (IOException. "broken pipe")))
                   ([_ _ _] (throw (IOException. "broken pipe"))))
                 (flush [])
                 (close [] (swap! closed inc)))
        out (zstd/output-stream target)]
    (.write out (utf8 "hello"))
    (is (thrown-with-msg? IOException #"broken pipe" (.flush out)))
    (testing "later writes throw"
      (is (thrown? IOException (.write out (utf8 "hello")))))
    (testing "close closes the target once"
      (.close out)
      (.close out)
      (is (= 1 @closed)))))

(deftest failing-close-test
  (let [closed (atom 0)
        target (proxy [OutputStream] []
                 (write
                   ([_] (throw (IOException. "broken pipe")))
                   ([_ _ _] (throw (IOException. "broken pipe"))))
                 (flush [])
                 (close [] (swap! closed inc)))
        out (zstd/output-stream target)]
    (.write out (utf8 "hello"))
    (is (thrown-with-msg? IOException #"broken pipe" (.close out)))
    (is (= 1 @closed))
    (is (thrown-with-msg? IOException #"closed" (.write out (utf8 "hello"))))))

(deftest input-stream-test
  (testing "single bytes, with values above 127"
    (with-open [in (zstd/input-stream (ByteArrayInputStream. (zstd/compress (byte-array [1 -1]))))]
      (is (= [1 255 -1 -1] (vec (repeatedly 4 #(.read ^InputStream in)))))))
  (testing "several frames"
    (is (= "ab" (text (decompress-stream (concat-bytes (zstd/compress "a") (zstd/compress "b")))))))
  (testing "invalid input throws an IOException"
    (is (thrown? IOException (decompress-stream (utf8 "this is not zstd")))))
  (testing "empty input throws an EOFException"
    (is (thrown? EOFException (decompress-stream (byte-array 0)))))
  (testing "read after close throws"
    (let [in (zstd/input-stream (ByteArrayInputStream. (zstd/compress "a")))]
      (.close in)
      (.close in)
      (is (thrown? IOException (.read ^InputStream in))))))

(deftest native-memory-test
  (let [freed (atom 0)
        free (fn [ctx] (#'zstd/c-free-cctx ctx) (swap! freed inc))
        create #(#'zstd/native-state @#'zstd/c-create-cctx free identity)]
    (testing ":free! frees once"
      (let [{:keys [free!]} (create)]
        (free!)
        (free!)
        (is (= 1 @freed))))
    (testing "garbage collection frees the rest"
      (dotimes [_ 20] (create))
      (loop [i 0]
        (when (and (< i 100) (< @freed 21))
          (System/gc)
          (Thread/sleep 20)
          (recur (inc i))))
      (is (= 21 @freed)))))

(deftest close-on-another-thread-test
  (testing "close during writes ends the writer with an IOException"
    (let [bs (random-bytes 50000)]
      (dotimes [i 50]
        (let [out (zstd/output-stream (ByteArrayOutputStream.))
              writer (future (try (loop []
                                    (.write out bs)
                                    (.flush out)
                                    (recur))
                                  (catch IOException e (ex-message e))))]
          (Thread/sleep (long (mod i 3)))
          (.close out)
          (is (= "Stream closed" (deref writer 5000 :timeout))))))))
