# Extensions, Optimization SPI & C ABI v2 (`kphp`)

Reference for `:extensions`, `:extension-abi`, pluggable IR passes, and native C/C++ shared library extensions.

---

## 1. Built-In Modular Extensions (`:extensions`)

`kphp` ships 12 modular PHP extensions backed by portable Kotlin Multiplatform + `knode` APIs:

| Extension Subproject | Built-In Optimization Pass / Capabilities |
| :--- | :--- |
| `:extensions:curl` | HTTP client bindings via `knode` networking |
| `:extensions:gd` | 2D image manipulation primitives |
| `:extensions:hash` | **`HashIrOptimizationPass`** (`POST_IPSCCP`): Folds constant `md5`, `sha1`, `crc32`, `hash`, `hash_hmac` and hoists `kphp.hash.algo` precompiled descriptors to `__kphp_hash*_planned` |
| `:extensions:json` | **`JsonIrOptimizationPass`** (`POST_IPSCCP`): Folds constant `json_encode`, scalar `json_decode`, `json_validate` and hoists `kphp.json.plan` descriptors to `__kphp_json_*_planned` |
| `:extensions:mbstring` | Multi-byte UTF-8 / encoding string functions |
| `:extensions:mysqli` | MySQL client protocol integration over `knode` |
| `:extensions:openssl` | Cryptographic primitives, digests, ciphers, certificates |
| `:extensions:pcre` | **`PcreIrOptimizationPass`** (`POST_IPSCCP`): Folds constant `preg_quote`, `preg_match`, `preg_match_all`, `preg_replace`/`preg_filter`, `preg_split` and hoists `kphp.pcre.pattern` `LOAD_PRECOMPILED_OBJECT` descriptors to `__kphp_pcre_*_precompiled` |
| `:extensions:pdo` | PDO database abstraction layer |
| `:extensions:session` | PHP session handler & storage SPI |
| `:extensions:spl` | Standard PHP Library interfaces, iterators, and exceptions |
| `:extensions:xml` | XML parsing / DOM integration |

On desktop native targets with `splitNativeSharedLibs = true`, each enabled extension emits its own modular shared library (`kphp-ext-<name>.dll` / `libkphp-ext-<name>.so` / `libkphp-ext-<name>.dylib`). On JVM, Android, iOS, and Web, extensions embed statically into the single output artifact.

---

## 2. Kotlin / JVM Extension & Optimization SPI (`:extension-abi`)

External JVM/KMP extensions implement **`KphpExtensionProvider`** (or **`KphpOptimizingExtension`**) and register via `ServiceLoader` (`META-INF/services/com.nexustools.kphp.abi.KphpExtensionProvider`) or load dynamically through `KphpExtensionLoader.loadJvmPlugin(...)` (`URLClassLoader`).

### Optimization Registration (`KphpOptimizationRegistrar` / `KphpDefaultOptimizationRegistrar`)
Extensions can contribute optimization hooks into Stage 1 AST optimization and `jitdynamo`'s `O3` IR pipeline:
- **`KphpAstOptimizationPass`**: Custom PHP AST pass sorted deterministically by `(priority, id)`.
- **`DynamoIrOptimizationPass` + `DynamoPureIntrinsicEvaluator`**: Custom `jitdynamo` IR optimization pass + CTFE evaluator wired into `KphpCompiler`.
- **`DynamoFunctionEffects`**: Purity/throw metadata for registered functions.
- **`KphpArtifactMaterializer`**: Runtime materializer for `LOAD_PRECOMPILED_OBJECT` constant-pool descriptors.

---

## 3. Native C ABI v2 (`kphp_extension_abi.h`)

Desktop native consumer extensions (`.dll` / `.so` / `.dylib`) link against `extension-abi/src/nativeMain/resources/include/kphp_extension_abi.h` (`#define KPHP_EXTENSION_ABI_VERSION 2`) and are loaded by `KphpExtensionLoader` (`LoadLibrary` / `dlopen`) + `KphpNativeHostAbiBridge`.

### Entry Points
```c
int32_t kphp_extension_init(const KphpHostAbiTable* abi);   /* or kphp_ext_<name>_init */
void    kphp_extension_shutdown(void);
```

### Function Effect Flags (ABI v2)
- `KPHP_FN_NONE` (`0`)
- `KPHP_FN_PURE` (`1 << 0`)
- `KPHP_FN_NO_THROW` (`1 << 1`)
- `KPHP_FN_IDEMPOTENT` (`1 << 2`)
- `KPHP_FN_READ_ONLY` (`1 << 3`)
- `KPHP_FN_NO_ALLOC` (`1 << 4`)
- `KPHP_FN_LEAF` (`1 << 5`)

### `KphpHostAbiTable` Capabilities
- **v1 Slots**: `register_constant_null`, `register_constant_bool`, `register_constant_int`, `register_constant_float`, `register_constant_string`, `register_function`, `register_ini_default`, `log_message`, `set_last_error`, `alloc_return_string`.
- **v2 Optimization Slots** (`abi_version >= 2`):
  - `register_function_with_effects(registrar, name, fn, user_data, effect_flags)`
  - `register_optimization_descriptor(registrar, kind_tag, key, payload_ptr, payload_len)`
