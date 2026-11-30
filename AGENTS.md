# kphp — Agent Rules (`AGENTS.md`)

`com.nexustools.kphp` — see [`ARCHITECTURE.md`](ARCHITECTURE.md) for module, canonical-key, runtime, optimizer, ABI, and compiler topology. Never read or reference legacy `D:\IdeaProjects\KPHP`.

## 1. File, Dependency, & Packaging Discipline
1. **1 Public Type / `.kt` File**: Max 1 public top-level `class`/`interface`/`object`/`enum class` per file (`<TypeName>.kt`). File-private helpers are permitted.
2. **Symlinks**: `lib/jitdynamo` -> `D:\GitHub\jitdynamo`, `lib/knode` -> `D:\IdeaProjects\knode`. Guard `includeBuild`s with `parentHasIncludedBuild(...)`; unique jest plugin name `kphp-knode-jest-gradle-plugin`.
3. **Modular Extensions & Consumer ABI (`:extension-abi`, `:extensions:<name>`)**:
   - Every one of the 12 built-in PHP extensions (1:1 with `node-jsphp`'s default extensions; Node.js interop is intentionally omitted) lives in its own subproject `:extensions:<name>` (`curl`, `gd`, `hash`, `json`, `mbstring`, `mysqli`, `openssl`, `pcre`, `pdo`, `session`, `spl`, `xml`) implementing `KphpExtensionProvider` (and optionally `KphpOptimizingExtension`) + exporting `@CName("kphp_ext_<name>_init")` / `@CName("kphp_ext_<name>_shutdown")`.
   - Desktop Native builds `kphp.dll`/`libkphp.so`/`libkphp.dylib` and per-extension `kphp-ext-<ext>.dll`/`libkphp-ext-<ext>.so`/`libkphp-ext-<ext>.dylib` (dynamically loadable by consumer apps via `KphpExtensionLoader` + C ABI v2 `kphp_extension_abi.h`); JVM embeds into 1 JAR; Android/iOS embed portable modules (`:parser`, `:optimizer`, `:extension-abi`, `:runtime`, `:compiler`, `:extensions:*`) into 1 package.

## 2. Canonical Symbol & PHP 8 Constant Contracts
1. **Mandatory Lowercase Canonical Keys (`KphpLowercaseContractValidator`)**:
   - Functions, classes, interfaces, traits, enums, methods, extension descriptors, INI defaults, and optimization registrar keys (`astOptFuns`, `functionEffects`, `namedPureIntrinsicEvaluators`) MUST be strictly pre-lowercased with canonical `$$` namespace separators (`ns$$sub$$name`, no leading or embedded `\`) across `:parser`, `:optimizer`, `:compiler`, `:runtime`, `:extension-abi`, and all 12 `:extensions:*`.
2. **PHP 8 Exact Case-Sensitive Constants**:
   - Constants follow PHP 8 semantics: only the namespace prefix (`ns$$`) is lowercased while the leaf constant name preserves exact casing (`ns$$CONST_NAME` or `CONST_NAME`). Legacy case-insensitive `define()` flags are unsupported, and `PhpEngine.registerConstant` performs single-insertion registration (`constants`, `defines`, `constantOriginalNames`).

## 3. Anti-Gaming, Anti-Speedrun, Anti-Cheat Mandate
1. **ZERO Framework/App Fast-Paths (WordPress Ban)**: Zero WordPress-specific fast-paths, hooks, constants, path heuristics, or symbol checks anywhere in main sources (`:parser`, `:optimizer`, `:extension-abi`, `:runtime`, `:compiler`, `:extensions:*`, `:sapi`, `:gradle-plugin`). Enforced by `checkNoFrameworkFastpaths`. Unmodified WordPress is an E2E test only.
2. **ZERO Stubs**: Every runtime module and extension must be genuinely implemented (no dummy session IDs, no-op `ini_set`, pixel-less `gd`, or raw-string `SimpleXMLElement`).
3. **Sound Two-Stage Optimizer, CTFE, & Incremental Caching**:
   - Stage 1 (`PhpIntraFileOptimizer`): Single-file + `PhpEngineCompileConfig` constants + synchronous `PhpAstOptFun` (`PhpBuiltinOptFuns` CTFE + extension `withAstOptimizer`, `Leave` on unknown userland symbols).
   - Stage 2 (`PhpWholeProgramOptimizer`): Entry-file whole-program static-import optimizer with sound dynamic-branch constant joins, dead-branch file pruning (dead files never parsed), `*_once` elision, and `STRICT` vs `HYBRID_BOUNDARY` dynamic-include policies.
   - `PhpStandaloneNoopAnalyzer`: Detects declaration-only / empty / standalone guard-exit files (`PhpSharedNoopUnit`) only when guaranteed zero output and zero side effects.
   - `KphpCompiler` defaults to `DynamoOptimizationLevel.O3` (`KphpCompilerOptions`), manages `AutoCloseable` `PhpEngine`/`PhpContext` scopes (`KphpClassLoaderHandle` unloadable `DynamoClassLoader`s and Native W^X `NativeCompiledModule` reclamation), and maintains `PhpPerFileIrCache` + `PhpWholeProgramCache` with transitive `include`/`require` invalidation.
4. **KJest-Only & Honest Execution**: `com.nexustools.knode.jest` with `forbidLegacyJUnit = true` (zero JUnit/`kotlin.test`). Backend tests MUST verify real JVM bytecode (`0xC1 instanceof`, unloadable `DynamoClassLoader`s), real Native JIT (`allowInterpreterFallback = false`, W^X reclamation), and real dynamic `.dll`/`.jar` consumer extensions, targeting `>= 90%` line coverage.
