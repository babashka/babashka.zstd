# ADR 0001: One-shot functions and java.io streams

## Status

Accepted and implemented 2027-01-01.

## Context

babashka.zstd binds libzstd with babashka.ffi and downloads the binary with
babashka.artifact. It runs on babashka and on the JVM. The main use is
one-shot compression and server-sent events (SSE), where each event must reach
the client at once and later events should compress against earlier ones.

### Servers and frameworks

| Consumer | What it gives the compressor | What it calls |
|---|---|---|
| hyper on Jetty | the response OutputStream | write and flush per event |
| Datastar SDK, Ring adapter | the response OutputStream | write and flush per event |
| Datastar SDK, http-kit adapter | a ByteArrayOutputStream | write and flush per event, then `send!` with the bytes |
| http-kit without a framework | nothing, `send!` takes bytes | up to the user |

hyper compresses into a ByteArrayOutputStream with brotli4j, copies the bytes
out after each flush and writes them to the response.

The Datastar SDK (commit 6326a63) configures compression with a write profile.
Its `wrap-output-stream` key is a function from OutputStream to a Writer. The
gzip and brotli profiles both wrap a java.io stream. The http-kit adapter
creates the ByteArrayOutputStream itself, so a profile is the same for every
server.

### http-kit

These facts come from the http-kit source, `AsyncChannel.java` and
`RingHandler.java`:

- `send!` accepts a byte array and ignores an empty chunk after the first
  write.
- `send!` returns false on a closed channel. It does not throw.
- A client disconnect runs the close handler on a worker thread.
- A server close marks the channel closed before it runs the close handler, so
  `send!` in that handler sends nothing.

The Datastar adapter sends events under a lock and closes the writer from the
close handler without that lock. Two consequences follow. A close can run
during a write on another thread. The end of the zstd frame never reaches the
client, because the adapter produces it after the channel is closed.

The adapter also skips the close if the client disconnects before the adapter
has created its send function. The stream is then never closed.

### Other libraries

Python 3.14 `compression.zstd` has one-shot functions, a file object and a
`ZstdCompressor` with the modes `CONTINUE`, `FLUSH_BLOCK` and `FLUSH_FRAME`.
zstd-jni has static functions and java.io streams. `GZIPOutputStream` in the
JDK is the stream that the Datastar SDK names as the model for other
compressors. A Clojars search for zstd found no documented Clojure wrapper.

## Decision

The namespace `babashka.zstd` has four functions:

```clojure
(compress data)          ; byte array or string, returns a byte array
(compress data opts)
(decompress bytes)       ; returns a byte array
(decompress bytes opts)
(output-stream out)      ; returns a java.io.OutputStream
(output-stream out opts)
(input-stream in)        ; returns a java.io.InputStream
(input-stream in opts)
```

| Option | Functions | Meaning | Default |
|---|---|---|---|
| `:level` | compress, output-stream | compression level | 3 |
| `:window-log` | compress, output-stream | window size as a power of 2 | from the level, at most 23 |
| `:checksum` | compress, output-stream | write a content checksum | false |
| `:max-size` | decompress | throw if the output is larger, in bytes | no limit |
| `:window-log-max` | decompress, input-stream | reject a frame with a larger window | 27, from libzstd |

An unknown option throws. Options are a trailing map, as in babashka.sqlite.

### Usage

Datastar SDK, for every adapter:

```clojure
(def zstd-profile
  {ac/wrap-output-stream
   (fn [os] (-> os zstd/output-stream ac/->os-writer))
   ac/write! (ac/->write-with-temp-buffer!)
   ac/content-encoding "zstd"})
```

The SDK does not read `Accept-Encoding`. The handler must use this profile only
if the request accepts zstd, and another profile otherwise.

hyper, on the response stream:

```clojure
(with-open [out (zstd/output-stream os)]
  (.write out (.getBytes sse-payload "UTF-8"))
  (.flush out))
```

http-kit without a framework:

```clojure
(let [baos (ByteArrayOutputStream.)
      out  (zstd/output-stream baos)]
  (.write out (.getBytes event "UTF-8"))
  (.flush out)
  (http/send! ch (.toByteArray baos) false)
  (.reset baos))
```

### Stream behavior

| Case | Behavior |
|---|---|
| write | compresses, may write nothing to `out` yet |
| flush | writes all input so far as complete blocks (`ZSTD_e_flush`), then flushes `out`, and keeps the frame open |
| flush without new input | writes no bytes, flushes `out` |
| close | ends the frame, closes `out`, frees native memory |
| close if `out` throws | frees native memory, closes `out`, throws the IOException |
| second close | does nothing |
| write or flush after close | throws IOException |
| close during a write on another thread | waits for the write |
| read at the end of a flushed block | returns the bytes, without waiting for more input |
| input ends inside a frame | returns all decoded bytes, then throws EOFException |
| input with several frames | reads them as one stream |
| empty input | throws EOFException, as the zstd CLI rejects it |
| corrupt input | throws IOException with the libzstd error name |
| write or flush after a failed write | throws IOException |
| close after a failed write | frees native memory and closes `out`, without ending the frame |

Stream errors are IOExceptions because hyper and the Datastar SDK treat an
IOException as a closed connection. `compress` and `decompress` throw ex-info.

### Memory and threads

Each stream takes a lock in write, flush, read and close. A confined arena is
ruled out, since http-kit closes on a worker thread and a confined pointer
throws WrongThreadException there.

The context belongs to an `auto-arena` through `ffi/reinterpret` with a cleanup
function. Close frees it at once. The cleanup function frees it after garbage
collection if close never ran. An atom makes sure it is freed once.

The input and output buffers and the two structs for `ZSTD_compressStream2` are
in a shared arena, which the same function closes. An `auto-arena` cannot be
closed, so buffers allocated in it would stay until garbage collection.

Closing an input stream closes `in` before it takes the lock, so a read that
blocks on a socket in another thread ends.

Streams use buffers of 32 KB. With 128 KB, an event of 100 KB took 22 us instead
of 36 us on bb, and events up to 20 KB took the same time.

### Window size

RFC 9659 forbids a window above 8 MB, `:window-log` 23, for the HTTP content
coding. The zstd CLI 1.5.7 uses 2 MB at level 3, 8 MB at level 19, and 32, 64
and 128 MB at levels 20, 21 and 22. Without `:window-log`, the library limits
the window to 23 at every level. An explicit `:window-log` is used as given.

The examples use the default window of level 3, which is 2 MB. With
`:window-log` 18, the size hyper uses for brotli, large renders took 7 times as
many bytes and 3 times as long.

### Output size limit

`decompress` has no default limit. Its docstring must state that a small input
can expand until memory runs out, and that untrusted input needs `:max-size`.

### Binary

zstd 1.6.0 publishes binaries for Windows only, and the manifest refers to
those. The project builds libzstd for macOS and for Linux with glibc and musl in
CI. The Linux builds run in manylinux_2_28 and musllinux_1_2 containers, so they
work on older distributions. CI publishes the archives under a
`native-<version>-<build>` tag, as babashka.tinycc does. The environment
variable `BABASHKA_ZSTD_NATIVE_LIB` and the system property
`babashka.zstd.native-lib` select another library file, as in babashka.sqlite.
The library loads on first use.

## Measurements

Measured on one Mac with libzstd 1.5.7 from Homebrew, zstd-jni 1.5.7-4 and
brotli4j 1.20.0. Each event is a render of a synthetic HTML table in which about
2% of the rows, at least one, changed since the previous render. Each event ends
with a flush. The ffi stream is an OutputStream proxy with a lock, as in this
design. Times are the median of 9 passes, after 12 warmup passes on the JVM and
1 on bb. gzip uses `GZIPOutputStream` with sync flush.

Bytes per event after the first:

| Codec | Window | 2 KB | 21 KB | 106 KB |
|---|---|---|---|---|
| gzip | 32 KB | 84 | 439 | 30925 |
| zstd level 1 | 256 KB | 78 | 383 | 8143 |
| zstd level 3 | 256 KB | 78 | 384 | 8090 |
| zstd level 3 | 2 MB | 76 | 179 | 1168 |
| brotli quality 5 | 256 KB | 68 | 160 | 822 |
| brotli quality 5 | 2 MB | 68 | 159 | 656 |

babashka.ffi and zstd-jni produce the same number of bytes.

Microseconds per event:

| Host | Codec | Window | 2 KB | 21 KB | 106 KB |
|---|---|---|---|---|---|
| bb | gzip | 32 KB | 13.1 | 103 | 1414 |
| bb | zstd level 3, ffi | 256 KB | 4.7 | 10.8 | 115 |
| bb | zstd level 3, ffi | 2 MB | 4.7 | 9.1 | 38.5 |
| JVM | gzip | 32 KB | 13.2 | 104 | 1429 |
| JVM | zstd level 3, ffi | 256 KB | 2.7 | 8.2 | 101 |
| JVM | zstd level 3, ffi | 2 MB | 2.4 | 6.2 | 31.6 |
| JVM | zstd level 3, zstd-jni | 2 MB | 2.1 | 6.3 | 32.1 |
| JVM | brotli quality 5 | 256 KB | 14.7 | 38.5 | 183 |

Growth in peak resident memory per open stream, over 200 JVM streams that each
received 600 KB:

| Codec | Window | KB |
|---|---|---|
| gzip | 32 KB | 79 |
| zstd level 1, ffi | 256 KB | 483 |
| zstd level 3, ffi | 256 KB | 1354 |
| zstd level 3, ffi | 2 MB | 1530 |
| zstd level 3, zstd-jni | 2 MB | 1648 |
| brotli quality 5 | 256 KB | 1246 |

After 3 MB per stream, zstd level 3 with a 2 MB window took 2212 KB, zstd level
1 with 256 KB took 478 KB, and brotli took 1344 KB.

`ZSTD_sizeof_CCtx` reports 3577 KB for the context with a 2 MB window, and the
two buffers add 256 KB. Not all of that memory was resident. The gzip figure is
not reliable, since the run with 3 MB reported 0 KB.

The zstd CLI decoded every flushed event of an unclosed frame and then reported
a premature end. The cleanup function freed 100 of 100 unreachable contexts
after garbage collection, on bb and on the JVM. In bb, a `proxy` of OutputStream
worked under OutputStreamWriter and BufferedWriter.

### End-to-end test

A scratch stream with this design, with buffers from C `malloc`, ran under the
Datastar http-kit adapter with the write profile above, on bb 1.13.232 and on
the JVM with http-kit 2.9.0-beta4. The results were the same on both hosts.

| Scenario | Result |
|---|---|
| 20 events, 20 ms apart | each event arrived on its own, the CLI decoded all 20, then reported a premature end |
| 200 clients that disconnect while the server writes | 200 streams created, 200 freed by close |
| 50 clients that disconnect before `on-open` | 50 streams created, 0 closed, 50 freed after garbage collection |
| 300 closes during a write, without a Writer | 300 freed once, each writer got an IOException |

In the second scenario the lock was never contended, because OutputStreamWriter
has its own lock. In the last one it was contended on both hosts.

### Browsers

A page read 20 events, 20 ms apart, from http-kit on localhost. The server sent
them uncompressed, as a complete zstd frame, and through the Datastar adapter
without the end of the frame. Chrome 159 and Firefox 128 ran headless.

Both browsers gave the same result for all three responses. `fetch` returned 20
events and ended without an error. `EventSource` returned 20 events per
connection and then reconnected, as it does for an uncompressed response.

The Datastar client retries a request if reading the body throws, and ends it
otherwise. The missing frame end does not cause a retry in these two browsers.

Safari 27.2 sent `Accept-Encoding: gzip, deflate` to this server, without zstd
or br. The test sent zstd anyway. `EventSource` then returned no events for
either zstd response, and `fetch` found 1 of 20. The uncompressed response
worked. Safari over HTTPS is not tested.

## Alternatives

A public compressor object, with a function from chunk to bytes, saves the
ByteArrayOutputStream for direct http-kit users. hyper and the Datastar SDK
would not use it. It can be added later without a change to the four functions.

Ring middleware would have to choose between encodings, set `Vary` and skip
encoded responses. hyper and the Datastar SDK already decide this themselves.

A Datastar profile in this library would add a dependency on the SDK. The
README can show the profile above.

`ZSTD_e_end` on each flush gives a complete frame per event. Each frame then
starts with an empty window, so similar events no longer compress against each
other.

zstd-jni is as fast as babashka.ffi on the JVM and does not need JDK 25, but it
does not load in babashka. This library gives both hosts the same API.

## Consequences

An open stream at level 3 allocates 3.8 MB of native memory, of which 2.2 MB was
resident after 3 MB of traffic. 1000 connections take 2.2 to 3.8 GB. The
docstring of `output-stream` must state this and recommend level 1 with
`:window-log` 18 for many connections. In the measurements that took 0.5 MB per
stream.

On bb, zstd sends 26 times fewer bytes than gzip for 106 KB renders. For 2 KB
events the sizes are about equal and zstd takes about a third of the time.

For hyper, zstd takes about a sixth of the time of brotli on 106 KB renders and
sends about 40% more bytes.

Clients of http-kit streams see a frame without an end. Chrome and Firefox
accept it. Strict decoders such as the zstd CLI return all events and then
report an error.

The JVM needs JDK 25 and `--enable-native-access`, so hyper would need to keep
zstd optional or raise its minimum JDK.

New features such as dictionaries and worker threads become new options.

## Open questions

- Whether Safari accepts zstd over HTTPS, and then a frame without an end.
