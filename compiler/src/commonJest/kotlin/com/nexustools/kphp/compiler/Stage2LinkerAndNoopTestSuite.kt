package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.PhpNoopReason
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.PhpFunctionDecl
import com.nexustools.kphp.runtime.PhpEngine

@JestSuite
val stage2LinkerAndNoopTestSuite: JestSuiteNode = jestSuite("Stage2LinkerAndNoopTestSuite") {
    describe("Stage 2 static-import linker, PhpSharedNoopUnit, and PhpScopeUsageAnalyzer") {
        it("links reachable includes, prunes dead branches before file load, elides once, and propagates constants") {
            val files = mapOf(
                "/app/main.php" to """
                    <?php
                    require_once __DIR__ . '/defs.php';
                    include_once __DIR__ . '/side.php';
                    include_once __DIR__ . '/side.php';
                    if (false) {
                        require __DIR__ . '/missing_dead_file.php';
                    }
                    echo APP_MODE . ':' . ${'$'}hits;
                """.trimIndent(),
                "/app/defs.php" to """
                    <?php
                    define('APP_MODE', 'prod');
                """.trimIndent(),
                "/app/side.php" to """
                    <?php
                    if (!isset(${'$'}hits)) { ${'$'}hits = 0; }
                    ${'$'}hits++;
                """.trimIndent()
            )
            var loadedMissing = false
            val loader = PhpFileLoader { path ->
                if (path.contains("missing_dead_file")) loadedMissing = true
                PhpFileLoader.inMemory(files).load(path)
            }
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    optimizeStage2 = true,
                    allowInterpreterFallback = false
                )
            )
            val compiled = compiler.compileFile("/app/main.php", fileLoader = loader)
            try {
                expect(loadedMissing).toBe(false)
                expect(compiled.isNoop).toBe(false)
                val ctx = engine.createContext()
                compiled.execute(ctx)
                expect(ctx.outputText).toBe("prod:1")
            } finally {
                compiled.close()
            }
        }

        it("dismisses standalone noop entrypoints via PhpSharedNoopUnit while executing included files normally") {
            val noopSrc = """
                <?php
                if (!defined('EXT_GUARD')) {
                    return;
                }
                function helperDecl(): string {
                    return 'ok';
                }
                class HelperBox {
                    public function value(): int { return 99; }
                }
            """.trimIndent()

            val declOnlySrc = """
                <?php
                function makeGreeting(string ${'$'}who): string {
                    return "Hello, " . ${'$'}who;
                }
            """.trimIndent()

            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)

            val guardNoop = compiler.compileSource(noopSrc, filePath = "/app/guard.php")
            expect(guardNoop.isNoop).toBe(true)
            expect(guardNoop.noopReason).toBe(PhpNoopReason.GUARD_EXIT)
            val guardCtx = engine.createContext()
            guardNoop.execute(guardCtx)
            expect(guardCtx.outputText).toBe("")

            val declNoop = compiler.compileSource(declOnlySrc, filePath = "/app/lib.php")
            expect(declNoop.isNoop).toBe(true)
            expect(declNoop.noopReason).toBe(PhpNoopReason.DECLARATIONS_ONLY)

            val files = mapOf(
                "/app/caller.php" to """
                    <?php
                    require __DIR__ . '/lib.php';
                    echo makeGreeting('World');
                """.trimIndent(),
                "/app/lib.php" to declOnlySrc
            )
            val callerCompiled = compiler.compileFile(
                entryFilePath = "/app/caller.php",
                fileLoader = PhpFileLoader.inMemory(files)
            )
            try {
                expect(callerCompiled.isNoop).toBe(false)
                val ctx = engine.createContext()
                callerCompiled.execute(ctx)
                expect(ctx.outputText).toBe("Hello, World")
            } finally {
                callerCompiled.close()
            }
        }

        it("analyzes by-ref cells, closure captures, superglobals, and deopt flags in PhpScopeUsageAnalyzer") {
            val program = PhpParser(
                """
                <?php
                function testScope(${'$'}a, &${'$'}byRefParam) {
                    global ${'$'}g;
                    ${'$'}x = 1;
                    ${'$'}fn = function () use (&${'$'}x, ${'$'}a) {
                        return ${'$'}x + ${'$'}a;
                    };
                    ${'$'}v = ${'$'}_GET['id'] ?? 0;
                    return ${'$'}fn();
                }
                function testDeopt() {
                    ${'$'}k = 'foo';
                    return ${'$'}${'$'}k;
                }
                """.trimIndent(),
                "/app/scope.php"
            ).parse()
            val analyzer = PhpScopeUsageAnalyzer()
            val fn1 = program.statements[0] as PhpFunctionDecl
            val report1 = analyzer.analyzeFunction(fn1)
            expect(report1.byRefVars.contains("byRefParam")).toBe(true)
            expect(report1.byRefVars.contains("x")).toBe(true)
            expect(report1.byRefVars.contains("g")).toBe(true)
            expect(report1.globalBindings.contains("g")).toBe(true)
            expect(report1.superglobalsUsed.contains("_GET")).toBe(true)
            expect(report1.deoptRequired).toBe(false)

            val fn2 = program.statements[1] as PhpFunctionDecl
            val report2 = analyzer.analyzeFunction(fn2)
            expect(report2.deoptRequired).toBe(true)
            expect(report2.usesVariableVariables).toBe(true)
        }
    }
}
