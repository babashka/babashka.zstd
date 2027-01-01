# Table of contents
-  [`babashka.zstd`](#babashka.zstd)  - Zstandard compression.
    -  [`compress`](#babashka.zstd/compress) - Returns <code>data</code> compressed as one zstd frame in a byte array.
    -  [`decompress`](#babashka.zstd/decompress) - Returns the decompressed content of <code>bs</code> in a byte array.
    -  [`input-stream`](#babashka.zstd/input-stream) - Returns a <code>java.io.InputStream</code> that reads zstd compressed data from <code>in</code>.
    -  [`output-stream`](#babashka.zstd/output-stream) - Returns a <code>java.io.OutputStream</code> that writes zstd compressed data to <code>out</code>.

-----
# <a name="babashka.zstd">babashka.zstd</a>


Zstandard compression.

  Compress and decompress a value:

      (require '[babashka.zstd :as zstd])
      (zstd/decompress (zstd/compress "hello"))

  Compress and decompress a stream:

      (require '[clojure.java.io :as io])
      (with-open [out (zstd/output-stream (io/output-stream "data.zst"))]
        (io/copy (io/file "data") out))
      (with-open [in (zstd/input-stream (io/input-stream "data.zst"))]
        (slurp in))




## <a name="babashka.zstd/compress">`compress`</a>
``` clojure
(compress data)
(compress data opts)
```
Function.

Returns `data` compressed as one zstd frame in a byte array.
  `data` is a byte array, or a string that is encoded as UTF-8.

  Options:

  - `:level`: the compression level, 3 by default.
    The maximum is 22.
    A higher level takes more time and usually returns fewer bytes.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 31.
    The default depends on the level and is at most 23, which is 8 MB.
    To decompress data with a value above 27, set `:window-log-max`.
  - `:checksum`: if true, adds a checksum of the content. false by default.
<p><sub><a href="https://github.com/babashka/babashka.zstd/blob/main/src/babashka/zstd.clj#L160-L185">Source</a></sub></p>

## <a name="babashka.zstd/decompress">`decompress`</a>
``` clojure
(decompress bs)
(decompress bs opts)
```
Function.

Returns the decompressed content of `bs` in a byte array.
  `bs` is a byte array with one or more zstd frames.
  Throws an `ex-info` if `bs` is not valid or not complete.

  A small input can decompress to a very large output.
  Set `:max-size` for data from an untrusted source.

  Options:

  - `:max-size`: the largest output to return, in bytes. No limit by default.
    Throws an `ex-info` if the output is larger.
  - `:window-log-max`: the largest window size to accept as a power of 2, from
    10 to 31. 27 by default, which is 128 MB.
<p><sub><a href="https://github.com/babashka/babashka.zstd/blob/main/src/babashka/zstd.clj#L360-L406">Source</a></sub></p>

## <a name="babashka.zstd/input-stream">`input-stream`</a>
``` clojure
(input-stream in)
(input-stream in opts)
```
Function.

Returns a `java.io.InputStream` that reads zstd compressed data from `in`.
  Reads several frames in a row as one stream.

  A read returns data as soon as it can be decompressed.
  Throws an `EOFException` if `in` ends before the end of a frame, after returning
  the data before it.
  Throws an `IOException` if the data is not valid.

  A small input can decompress to a very large output.
  The stream does not limit the output size.
  For data from an untrusted source, limit the number of bytes you read.

  Closing the stream closes `in` and frees native memory.

  Options:

  - `:window-log-max`: the largest window size to accept as a power of 2, from
    10 to 31. 27 by default, which is 128 MB.
    A frame can make the reader allocate a window of this size.
    For data from HTTP, 23 is enough.
<p><sub><a href="https://github.com/babashka/babashka.zstd/blob/main/src/babashka/zstd.clj#L271-L344">Source</a></sub></p>

## <a name="babashka.zstd/output-stream">`output-stream`</a>
``` clojure
(output-stream out)
(output-stream out opts)
```
Function.

Returns a `java.io.OutputStream` that writes zstd compressed data to `out`.

  Flushing the stream writes everything so far to `out` and flushes `out`.
  The reader can decompress it without waiting for more.
  Later data still compresses against earlier data.
  Flush once per message, since each flush adds a few bytes.

  Closing the stream ends the zstd frame, closes `out` and frees native memory.
  If another thread is writing to the stream, close waits for that write.
  Writing to a closed stream throws an `IOException`.

  An open stream at level 3 allocates up to 4 MB of native memory.
  For many open streams, use `:level` 1 and `:window-log` 18, which takes about
  0.5 MB per stream.

  Options:

  - `:level`: the compression level, 3 by default.
    The maximum is 22.
    A higher level takes more time and memory and usually writes fewer bytes.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 31.
    The default depends on the level and is at most 23, which is 8 MB.
    HTTP does not allow a larger window.
    To decompress data with a value above 27, set `:window-log-max`.
  - `:checksum`: if true, adds a checksum of the content. false by default.
<p><sub><a href="https://github.com/babashka/babashka.zstd/blob/main/src/babashka/zstd.clj#L187-L269">Source</a></sub></p>
