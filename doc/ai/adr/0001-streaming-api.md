# ADR 0001: One-shot functions and java.io streams

## Status

Accepted and implemented 2027-01-01.

## Context

babashka.zstd binds libzstd with babashka.ffi and downloads the binary with
babashka.artifact. It runs on babashka and on the JVM.

The main use is one-shot compression and server-sent events (SSE). Each event
must reach the client at once, and later events should compress against earlier
ones. hyper and the Datastar SDK both write and flush a java.io.OutputStream per
event. The Datastar http-kit adapter closes the stream on another thread, also
during a write, and skips the close if the client disconnects early.

## Decision

The namespace has four functions: `compress`, `decompress`, `output-stream` and
`input-stream`. Options are a trailing map. See [API.md](../../../API.md).

### Streams

- A flush uses `ZSTD_e_flush` and keeps the frame open. `ZSTD_e_end` would start
  each event with an empty window.
- A read returns decoded bytes before it waits for more input.
- Input that ends inside a frame throws an EOFException. This includes empty
  input, which the zstd CLI also rejects.
- Stream errors are IOExceptions, since hyper and the Datastar SDK treat an
  IOException as a closed connection. `compress` and `decompress` throw ex-info.

### Memory and threads

- Write, flush, read and close take a lock, so a close waits for a running write.
- Buffers are in a shared arena, since another thread can close the stream.
- Close frees the context and the buffers. A cleanup function frees them after
  garbage collection if close never ran. It frees them once.
- Closing an input stream closes `in` before it takes the lock. This ends a read
  that blocks in another thread.

### Limits

- The window is at most 8 MB by default, also above level 19. RFC 9659 forbids a
  larger window for the HTTP content coding.
- `decompress` has no default output limit. The docstring advises `:max-size` for
  untrusted input.

### Binaries

zstd publishes binaries for Windows only, and the manifest refers to those. CI
builds libzstd for macOS and for Linux with glibc and musl. The Linux builds run
in manylinux_2_28 and musllinux_1_2 containers, so they work on older
distributions.

## Alternatives

- A public compressor object, from chunk to bytes, saves a ByteArrayOutputStream
  for direct http-kit users. It can be added later.
- Ring middleware would have to choose between encodings. hyper and the Datastar
  SDK already do this.
- zstd-jni is as fast on the JVM and works before JDK 25. It does not load in
  babashka.

## Measurements

HTML renders with about 2% changed rows, with a flush per event, on one Mac with
libzstd 1.5.7. Sizes are bytes per event after the first. Times are for the JVM,
with bb in parentheses.

| Codec | Window | 2 KB | 106 KB | Time for 106 KB |
|---|---|---|---|---|
| gzip | 32 KB | 84 | 30925 | 1429 us (1414) |
| zstd level 3 | 256 KB | 78 | 8090 | 101 us (115) |
| zstd level 3 | 2 MB | 76 | 1168 | 31.6 us (38.5) |
| brotli quality 5 | 256 KB | 68 | 822 | 183 us |

An open stream at level 3 allocates 3.8 MB of native memory. Level 1 with
`:window-log` 18 takes about 0.5 MB.

## Consequences

- Clients of http-kit streams see a frame without an end. Chrome 159 and Firefox
  128 accept it. The zstd CLI returns all events and then reports an error.
- Safari 27.2 does not request zstd over plain HTTP and could not read it. Safari
  over HTTPS is not tested.
- The JVM needs JDK 25 and `--enable-native-access`.
