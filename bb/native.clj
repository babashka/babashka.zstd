(ns native
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :refer [shell]]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def zstd-version "1.6.0")
(def source-sha256 "2ba599ae2a257976278e7e71e998433a387bfd18aa7b78678229fd5d84f5e9b8")
;; the zstd version and a build number, increment it for each release
(def version (str zstd-version "-1"))
(def tag (str "native-" version))

(def zstd-releases
  (str "https://github.com/facebook/zstd/releases/download/v" zstd-version))

(def repo "babashka/babashka.zstd")

(def manifest-dir "resources/META-INF/babashka/artifacts/org.babashka/zstd")

(def images
  "Images with an old libc, so the library runs on older Linux distributions."
  {:glibc "quay.io/pypa/manylinux_2_28_"
   :musl "quay.io/pypa/musllinux_1_2_"})

(defn- archive-name [{:keys [os arch libc]}]
  (str/join "-" (map name (remove nil? ["zstd" version os arch libc]))))

(defn- lib-name [{:keys [os]}]
  (if (= :macos os) "libzstd.dylib" "libzstd.so"))

(defn- platform [{:keys [libc]}]
  (let [{:keys [os arch]} (artifact/platform)]
    (case os
      :macos {:os os :arch arch}
      :linux {:os os :arch arch :libc (or libc :glibc)}
      (throw (ex-info (str "The binaries for " (name os) " come from the zstd release") {:babashka/exit 1})))))

(defn- fetch-source
  "Downloads the zstd source to target/ and returns its directory."
  []
  (let [dir-name (str "zstd-" zstd-version)
        tar (fs/path "target" (str dir-name ".tar.gz"))]
    (fs/create-dirs "target")
    (when-not (fs/exists? tar)
      (fs/write-bytes tar (:body (http/get (str zstd-releases "/" dir-name ".tar.gz") {:as :bytes}))))
    (when-not (= source-sha256 (artifact/sha256 tar))
      (throw (ex-info (str "Unexpected SHA-256 of " tar) {:babashka/exit 1})))
    (shell {:dir "target"} "tar" "xzf" (str dir-name ".tar.gz"))
    (fs/path "target" dir-name)))

(defn- sources [src]
  (sort (map str (mapcat #(fs/glob (fs/path src "lib" %) "*.{c,S}")
                         ["common" "compress" "decompress" "dictBuilder"]))))

(defn build
  "Builds libzstd for this platform into a zip file in target/.
  On Linux, compiles in a container for :libc."
  {:org.babashka/cli {:spec {:libc {:coerce :keyword :desc "glibc or musl, on Linux"}}}}
  [opts]
  (let [{:keys [os arch libc] :as platform} (platform opts)
        src (fetch-source)
        archive (archive-name platform)
        out (fs/path "target" archive)
        zip (fs/path "target" (str archive ".zip"))
        cc (concat ["cc" "-O3" "-shared" "-fPIC" "-pthread" "-fvisibility=hidden"
                    "-DZSTD_MULTITHREAD" "-DZSTD_LEGACY_SUPPORT=0"
                    "-o" (str (fs/path out "lib" (lib-name platform)))]
                   (if (= :macos os)
                     ["-install_name" "@rpath/libzstd.dylib"]
                     ["-s" "-Wl,-soname,libzstd.so" "-Wl,-z,noexecstack"])
                   (sources src))]
    (fs/delete-tree out)
    (fs/create-dirs (fs/path out "lib"))
    (if (= :macos os)
      (apply shell {:extra-env {"MACOSX_DEPLOYMENT_TARGET" "11.0"}} cc)
      (let [dir (str (fs/absolutize "."))]
        (apply shell "docker" "run" "--rm" "-v" (str dir ":" dir) "-w" dir
               (str (images libc) (if (= :aarch64 arch) "aarch64" "x86_64"))
               cc)))
    (fs/copy (fs/path src "LICENSE") out)
    (fs/delete-if-exists zip)
    (fs/zip zip [(str out)] {:root "target"})
    (println (str zip))))

(defn- unzipped-lib [platform]
  (let [archive (archive-name platform)
        dir (fs/path "target" "test")]
    (fs/delete-tree dir)
    (fs/unzip (fs/path "target" (str archive ".zip")) dir)
    (str (fs/absolutize (fs/path dir archive "lib" (lib-name platform))))))

(defn run-tests
  "Runs the tests with the archive for this platform.
  With :libc :musl, runs them on the JVM in an Alpine container."
  {:org.babashka/cli {:spec {:jvm {:coerce :boolean :desc "Run on the JVM"}
                             :libc {:coerce :keyword :desc "glibc or musl, on Linux"}}}}
  [{:keys [jvm] :as opts}]
  (let [{:keys [libc] :as platform} (platform opts)
        env {"BABASHKA_ZSTD_NATIVE_LIB" (unzipped-lib platform)}]
    (if (= :musl libc)
      (let [dir (str (fs/absolutize "."))
            home (str (fs/home))
            cp (str/trim (:out (shell {:out :string} "clojure" "-Spath" "-A:test")))]
        (shell "docker" "run" "--rm" "-v" (str dir ":" dir) "-v" (str home ":" home ":ro") "-w" dir
               "-e" (str "BABASHKA_ZSTD_NATIVE_LIB=" (get env "BABASHKA_ZSTD_NATIVE_LIB"))
               "eclipse-temurin:25-alpine" "java" "--enable-native-access=ALL-UNNAMED"
               "-cp" cp "clojure.main" "-m" "cognitect.test-runner"))
      (shell {:extra-env env} "bb" (if jvm "test:jvm" "test:bb")))))

(def built-platforms
  [{:os :macos :arch :aarch64}
   {:os :macos :arch :x86_64}
   {:os :linux :arch :aarch64 :libc :glibc}
   {:os :linux :arch :x86_64 :libc :glibc}
   {:os :linux :arch :aarch64 :libc :musl}
   {:os :linux :arch :x86_64 :libc :musl}])

(def windows-artifacts
  "The Windows binaries of the zstd release."
  (for [[arch suffix sha256] [[:x86_64 "win64" "d1b4337932739f4dca65c9e98517d1dc6724d6f378dfff2ebb0ead81b9e6d4f2"]
                              [:aarch64 "win-arm64" "e9c300262f6c37a7540713c99f032a6b85b6899b52d5c1ca785c1cfd8759b510"]]
        :let [dir (str "zstd-v" zstd-version "-" suffix)]]
    {:os :windows
     :arch arch
     :url (str zstd-releases "/" dir ".zip")
     :sha256 sha256
     :file (str dir "/dll/libzstd.dll")}))

(defn manifest
  "Prints the babashka.artifact manifest for the archives in dir.
  Throws if tag is not native- and the version."
  {:org.babashka/cli {:spec {:tag {:require true :desc "Release tag"}
                             :dir {:default "target" :desc "Directory with the archives"}}}}
  [{:keys [tag dir]}]
  (when-not (= native/tag tag)
    (throw (ex-info (str "Expected tag " native/tag ", got " tag) {:babashka/exit 1})))
  (pprint/pprint
   {:artifacts
    (into (vec (for [platform built-platforms
                     :let [archive (archive-name platform)]]
                 (assoc platform
                        :url (str "https://github.com/" repo "/releases/download/" tag "/" archive ".zip")
                        :sha256 (artifact/sha256 (fs/path dir (str archive ".zip")))
                        :file (str archive "/lib/" (lib-name platform)))))
          windows-artifacts)}))

(defn release
  "Tags the current commit with the version of the binaries and pushes the tag."
  [_]
  (shell "git" "tag" tag)
  (shell "git" "push" "origin" tag))

(defn download-manifest
  "Writes the manifest of the release for tag to resources/."
  [_]
  (shell "gh" "release" "download" tag "-R" repo "-p" "manifest.edn" "--clobber" "-D" manifest-dir))
