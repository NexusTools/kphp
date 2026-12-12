# Architecture Overview (`kphp`)

> *Human developer architecture guide complementing the concise root [`ARCHITECTURE.md`](../ARCHITECTURE.md) specification (built on Kotlin `2.5.0`, Gradle `9.9.3`, AGP `9.5.3`, and JaCoCo `0.8.16` under `D:\Projects\kphp`).*

Detailed architecture of `kphp` covering parsing, canonical symbol contracts, low-allocation runtime containers, two-stage optimization, `jitdynamo` IR lowering & caching, and SAPI drivers.

---

## 1. Parser & Canonical Lowercase Symbol Contract (`:parser`, `:runtime`, `:extension-abi`)

- **`PhpLexer` & `PhpParser`**: Pure-Kotlin tokenizer and recursive-descent parser targeting PHP 7.4–8.5 (`PhpProgram`, typed properties, property hooks, enums, traits, attributes, `match`, alternate control-flow syntax, pipe operator `|>`).
- **Pre-Canonicalized Keys (`PhpIdentifiers`)**: Functions, classes, interfaces, traits, enums, methods, INI keys, extension names, and optimization registrar keys are normalized at parse/registration time to lowercase `ns$$sub$$name` form (without leading `\`), avoiding repeated case-folding lookups during execution.
- **Compliance Validation (`KphpLowercaseContractValidator`)**: Enforces lowercase canonical compliance across built-in modules and external extensions.
- **Exact Case-Sensitive Constants (`PhpIdentifiers.normalizeConstantName`)**: Follows PHP 8 semantics by lowercasing only the namespace prefix (`ns$$`) while preserving exact case on the constant leaf name (`CONST_NAME` / `ns$$CONST_NAME`). `PhpEngine.registerConstant` performs single-insertion updates across `constants`, `defines`, and `constantOriginalNames`.

---

## 2. Low-Allocation & Zero-Copy Runtime (`:runtime`)

| Component | Design |
| :--- | :--- |
| **`PhpValue`** | Implements `jitdynamo`'s `DynamoForeignValue` so `DynamoValueAdapter` and `jitdynamo` JIT tiers inspect PHP primitives, arrays, objects, and callables with zero eager serialization. |
| **`PhpInt`** | Pre-allocated integer cache for `-256L..4096L` via `PhpInt.of(...)`. |
| **`PhpString`** | `PhpString.fromPreencodedBytes(...)` wraps immutable constant/pool byte slices without copying and precomputes `cachedHashCode` plus strict/prefix numeric flags. |
| **`PhpArray`** | Dual-mode copy-on-write container (`share()`, `fromTemplate()`): starts in compact packed `Array<PhpValue?>` mode for `0..N-1` lists with O(1) append/cursor/pop, seamlessly upgrading to map mode (`LinkedHashMap`) on string keys, sparse integer keys, or out-of-order deletes. |
| **`PhpObject`** | Implements `DynamoShapeObject` for 4-way polymorphic inline caching (`DynamoPolymorphicIC`) across interpreter, JVM `invokedynamic`, and Native JIT. |
| **`PhpOverlayMap`** | Per-request mutable overlay backed by immutable shared `PhpEngine` tables, allocating local entries/tombstones lazily only on request mutations. |
| **`PhpFrameMetadata` & `PhpTraceSnapshot`** | Parallel primitive arrays on `PhpContext` record active call frames with zero per-call object or string allocation, materializing human-readable traces only on `debug_backtrace()` or exception trace inspection. |

`PhpEngine`, `PhpContext`, and `KphpClassLoaderHandle` implement `AutoCloseable` for clean per-isolate teardown.

---

## 3. Two-Stage Optimizer & Standalone No-Op Dismissal (`:optimizer`)

1. **Stage 1 (`PhpIntraFileOptimizer`)**:
   - Collects file-local declarations via `PhpDeclaredSymbolCollector` to respect userland shadowing.
   - Folds magic constants (`__FILE__`, `__DIR__`, etc.), `PhpEngineCompileConfig` values, pure AST expressions, unary/binary/ternary/`match`/short-circuit logic, dead `if`/`switch`/`while(false)` branches, and compile-time PHP builtins via `PhpBuiltinOptFuns` (`PhpCompileTimeCrypto`, `PhpCompileTimePack`, `PhpCompileTimeValue`) plus extension `withAstOptimizer` hooks.
2. **Stage 2 (`PhpWholeProgramOptimizer` -> `PhpLinkedProgram`)**:
   - Resolves `require` / `include` / `*_once` edges under `StaticImportPolicy` (`STRICT` vs `HYBRID_BOUNDARY`), evaluating branch guards before parsing dead includes so unreachable files are never parsed or linked.
   - Propagates `define()` / `const` definitions across linked files with sound branch-merge joins and records `PhpOptimizationReport`.
   - `PhpStandaloneNoopAnalyzer` detects side-effect-free standalone entrypoints (`PhpSharedNoopUnit`), allowing compilers and SAPI servers to bypass unnecessary execution (`X-Kphp-Noop`) unless disabled.

---

## 4. `jitdynamo` Lowering, Direct Classes, & Two-Layer Caching (`:compiler`)

- **`PhpScopeUsageAnalyzer` & `PhpToDynamoIrLowerer`**:
  - Lowers PHP classes, interfaces, enums, and flattened traits directly into `jitdynamo` `DynamoClassDecl`, `DynamoInterfaceDecl`, and `DynamoEnumDecl` structures (`DynamoOptimizationLevel.O3` default).
  - Resolves `DYN_INSTANCEOF` directly against JVM/Kotlin classes (emitting native `0xC1 instanceof` on `:jvm` and Kotlin `is` in `:aot-kotlin`) and connects dynamic runtime semantics through `KphpDynamoRuntimeHooks`.
- **Two-Layer Incremental Caching**:
  - **Layer 1 (`PhpPerFileIrCache`)**: Caches Stage-1 file IR (`PhpFileIrCacheEntry` / `PhpFileFingerprint`), validating unchanged disk files via `(canonicalPath, mtimeMs, byteLength, contentSha256)` stat checks before re-parsing.
  - **Layer 2 (`PhpWholeProgramCache`)**: Keys linked whole-program compilation by `(entryFile, configSignature)`, tracking transitive `includedFiles`, `missingIncludeProbes`, and `noopUnitPaths`. When a dependency changes or `PhpEngine.invalidateFiles(...)` is called, obsolete `PhpWholeProgramCacheEntry` instances and their `KphpClassLoaderHandle`s (`DynamoClassLoader` on JVM, W^X `NativeCompiledModule` on Native) are evicted and closed cleanly.

---

## 5. SAPI Drivers (`:sapi`)

- **`KphpCli`**: Standard PHP CLI (`-r`, `-f`, `-l`, `-m`, `-v`, `-h`, `-d key=val`, `-S host:port`, `-t docroot`, `--extension`, `--tier`, `--allow-fallback`, stdin scripts, `$argv`/`$argc`).
- **`KphpCompileCli`**: Ahead-of-time CLI (`-o`, `--target jar|native|kotlin|java`, `--tier interpreter|jvm|native`, `--package`, `--module`, `--stage1`, `--stage2`, `--no-noop-bypass`, `--no-tree-shake`, `--extension`, `-O0..O3`).
- **`KphpFastCgiServer`**: Multiplexed FastCGI 1.0 server over `knode:modules:net` supporting `FCGI_BEGIN_REQUEST`, `FCGI_ABORT_REQUEST`, `FCGI_PARAMS`, `FCGI_STDIN`, `FCGI_STDOUT`, `FCGI_STDERR`, `FCGI_END_REQUEST`, `FCGI_GET_VALUES`, and `X-Kphp-Noop`.
- **`KphpHttpServer`**: Embedded HTTP/1.1 server on `knode:modules:http` supporting static assets, directory indexes, router scripts, custom PHP response status/headers, and `X-Kphp-Noop`.

---

## 6. Build & Unified `knode:jest` Testing

`kphp` builds with Kotlin `2.5.0`, Gradle `9.9.3`, and AGP `9.5.3`, linking `lib/jitdynamo` (`D:\Projects\jitdynamo`) and `lib/knode` (`D:\Projects\knode`) via `includeBuild(realBuildDir(...))`. Tests use `knode:jest` (`src/commonJest/kotlin`, `src/<target>Jest/kotlin`) and verify via `jest(Platform)(Arch)?`, `verifyKNodeJestOnlyTests`, and `jestCoverageReport` / `jestCoverageReportMerged -PkjestCoverage=true` (JaCoCo `0.8.16`).
