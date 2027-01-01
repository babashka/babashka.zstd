# babashka.zstd

[![Clojars Project](https://img.shields.io/clojars/v/org.babashka/zstd.svg)](https://clojars.org/org.babashka/zstd)
[![bb compatible](https://raw.githubusercontent.com/babashka/babashka/master/logo/badge.svg)](https://book.babashka.org#badges)

[Zstandard](https://facebook.github.io/zstd/) compression for
[babashka](https://github.com/babashka/babashka) and Clojure on the JVM, built on
[babashka.ffi](https://github.com/babashka/ffi).

## Install

Add the library to `bb.edn` or `deps.edn`:

```clojure
{:deps {org.babashka/zstd {:mvn/version "0.1.0"}}}
```

This library requires babashka 1.13.233 or newer, or JDK 25 or newer. On the
JVM, start with `--enable-native-access=ALL-UNNAMED`.

On first use, [babashka.artifact](https://github.com/babashka/babashka.artifact)
downloads the zstd library for your platform. To use another build of zstd, set
the `BABASHKA_ZSTD_NATIVE_LIB` environment variable or the
`babashka.zstd.native-lib` system property to the path of the library.

[API.md](API.md) lists every public var with its arities and docstring.

## Compressing a value

```clojure
(require '[babashka.zstd :as zstd])

(def bs (zstd/compress "hello"))
(String. (zstd/decompress bs) "UTF-8")
;;=> "hello"
```

The `compress` function accepts a byte array or a string. Both functions return
a byte array.

To get smaller output, use a higher level. The default is 3 and the highest is
22:

```clojure
(zstd/compress "hello" {:level 19})
```

To decompress data from an untrusted source, set a limit on the output size. A
small input can decompress to a very large output:

```clojure
(zstd/decompress bs {:max-size 10000000})
```

## Compressing a file

```clojure
(require '[clojure.java.io :as io])

(with-open [out (zstd/output-stream (io/output-stream "data.json.zst"))]
  (io/copy (io/file "data.json") out))

(with-open [in (zstd/input-stream (io/input-stream "data.json.zst"))]
  (slurp in))
```

## Streaming responses

To send events to a client as they happen, write each event to an
`output-stream` and flush it. Each event compresses against the earlier ones.

Send zstd only if the `Accept-Encoding` header of the request contains `zstd`.
Some browsers do not support it. Set the `Content-Encoding` header of the response
to `zstd`, so the client decompresses it.

On a server that gives you an `OutputStream`, wrap it:

```clojure
(with-open [out (zstd/output-stream response-stream)]
  (doseq [event events]
    (.write out (.getBytes event "UTF-8"))
    (.flush out)))
```

With [http-kit](https://github.com/http-kit/http-kit), compress into a
`ByteArrayOutputStream` and send its bytes after the headers:

```clojure
(let [baos (java.io.ByteArrayOutputStream.)
      out (zstd/output-stream baos)
      send! (fn []
              (http/send! ch (.toByteArray baos) false)
              (.reset baos))]
  (http/send! ch {:headers {"Content-Type" "text/event-stream"
                            "Content-Encoding" "zstd"}}
              false)
  (doseq [event events]
    (.write out (.getBytes event "UTF-8"))
    (.flush out)
    (send!))
  (.close out)
  (send!)
  (http/close ch))
```

With the [Datastar SDK](https://github.com/starfederation/datastar-clojure), use
a write profile:

```clojure
(require '[starfederation.datastar.clojure.adapter.common :as ac])

(def zstd-profile
  {ac/wrap-output-stream (fn [os] (-> os zstd/output-stream ac/->os-writer))
   ac/write! (ac/->write-with-temp-buffer!)
   ac/content-encoding "zstd"})
```

## Memory use

An open stream at level 3 allocates up to 4 MB of native memory. To keep many
streams open, use a lower level and a smaller window, which takes about 0.5 MB
per stream:

```clojure
(zstd/output-stream out {:level 1 :window-log 18})
```

With a smaller window, large events that repeat earlier content compress less.

Close each stream to free its memory. The memory of a stream that is not closed
is freed after garbage collection.

## Test

```shell
bb test:bb
bb test:jvm
```

## License

MIT License. See [LICENSE](LICENSE).

The zstd library is distributed under the
[BSD license](https://github.com/facebook/zstd/blob/dev/LICENSE).
