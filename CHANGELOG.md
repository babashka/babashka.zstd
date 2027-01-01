# Changelog

[babashka.zstd](https://github.com/babashka/babashka.zstd): Zstandard compression for Clojure and babashka

## Unreleased

- The `decompress` function allocates a smaller buffer for values below 128 KB
- The `decompress` function uses one buffer for a larger value if its size is in the frame header and is at most 100 times the input size

## 0.1.0

- Initial release
