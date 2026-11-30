package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.compiler.PhpSharedNoopUnit
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.PhpNoopReason
import com.nexustools.kphp.runtime.PhpEngine

@JestSuite
val noopDismissalSoundnessSuite: JestSuiteNode = jestSuite("NoopDismissalSoundnessSuite") {
    describe("PhpSharedNoopUnit standalone dismissal vs Stage 2 include soundness") {
        it("dismisses empty, declarations-only, guard-exit, and constant-branch-noop files into shared PhpSharedNoopUnit") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)

            val emptyRes = compiler.compileSource("<?php\n", filePath = "/app/empty.php")
            expect(emptyRes.isNoop).toBe(true)
            expect(emptyRes.noopReason).toBe(PhpNoopReason.EMPTY_FILE)
            expect(emptyRes.module === PhpSharedNoopUnit.SHARED_IR_MODULE).toBe(true)
            expect(emptyRes.compiledModule === PhpSharedNoopUnit.SHARED_COMPILED_MODULE).toBe(true)

            val emptyRes2 = compiler.compileSource("<?php /* comment only */", filePath = "/app/empty2.php")
            expect(emptyRes2.noopUnit === emptyRes.noopUnit).toBe(true)

            val declSrc = """
                <?php
                const LIB_VERSION = '2.0';
                interface PluginHook {}
                trait LoggerTrait {
                    public function logTag(): string { return 'log'; }
                }
                enum Mode: string {
                    case Fast = 'fast';
                }
                function libFormat(string ${'$'}s): string {
                    return '[' . ${'$'}s . ':' . LIB_VERSION . ']';
                }
                class LibBox implements PluginHook {
                    use LoggerTrait;
                    public function modeLabel(): string { return Mode::Fast->value; }
                }
            """.trimIndent()
            val declRes = compiler.compileSource(declSrc, filePath = "/app/lib.php")
            expect(declRes.isNoop).toBe(true)
            expect(declRes.noopReason).toBe(PhpNoopReason.DECLARATIONS_ONLY)
            expect(declRes.module === PhpSharedNoopUnit.SHARED_IR_MODULE).toBe(true)

            val guardSrc = """
                <?php
                if (!defined('ABSPATH')) {
                    exit(0);
                }
                function guardedHelper(): string {
                    return 'guarded-ok';
                }
            """.trimIndent()
            val guardRes = compiler.compileSource(guardSrc, filePath = "/app/guarded.php")
            expect(guardRes.isNoop).toBe(true)
            expect(guardRes.noopReason).toBe(PhpNoopReason.GUARD_EXIT)
            expect(guardRes.module === PhpSharedNoopUnit.SHARED_IR_MODULE).toBe(true)

            val branchNoopRes = compiler.compileSource(
                "<?php\nif (false) { echo 'dead'; }\nwhile (false) { echo 'dead'; }",
                filePath = "/app/branch_noop.php"
            )
            expect(branchNoopRes.isNoop).toBe(true)
            expect(branchNoopRes.noopReason).toBe(PhpNoopReason.CONSTANT_BRANCH_NOOP)

            for (res in listOf(emptyRes, declRes, guardRes, branchNoopRes)) {
                val ctx = engine.createContext()
                res.execute(ctx)
                expect(ctx.outputText).toBe("")
                ctx.destroy()
            }
        }

        it("still imports functions, classes, and constants when a noop-dismissible file is included via Stage 2") {
            val libFile = """
                <?php
                const SHARED_PREFIX = 'INC';
                function formatItem(string ${'$'}item): string {
                    return SHARED_PREFIX . ':' . ${'$'}item;
                }
                class ItemBox {
                    public function label(): string { return formatItem('box'); }
                }
            """.trimIndent()
            val guardedFile = """
                <?php
                if (!defined('APP_BOOTSTRAPPED')) {
                    return;
                }
                function guardedAction(): string {
                    return 'active';
                }
            """.trimIndent()
            val files = mapOf(
                "/app/lib.php" to libFile,
                "/app/guarded.php" to guardedFile,
                "/app/entry.php" to """
                    <?php
                    define('APP_BOOTSTRAPPED', true);
                    require_once __DIR__ . '/lib.php';
                    require_once __DIR__ . '/guarded.php';
                    echo (new ItemBox())->label() . '|' . guardedAction();
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)

            // Direct standalone execution of lib.php and guarded.php must dismiss as noop
            val standaloneCompiler = KphpCompiler(PhpEngine())
            expect(standaloneCompiler.compileFile("/app/lib.php", fileLoader = loader).isNoop).toBe(true)
            expect(standaloneCompiler.compileFile("/app/guarded.php", fileLoader = loader).isNoop).toBe(true)

            // Entrypoint including those exact same files with Stage 2 enabled must execute completely
            val results = KphpE2ETestSupport.runFileAcrossTiers(
                entryFilePath = "/app/entry.php",
                fileLoader = loader,
                optimizeStage2 = true
            )
            for (r in results) {
                expect(r.isNoop).toBe(false)
                expect(r.output).toBe("INC:box|active")
            }
        }

        it("never falsely marks scripts with echo, print, I/O, superglobal writes, headers, or exit(1) as noop") {
            val nonNoopCases = listOf(
                "/app/echo.php" to "<?php echo 'hi';",
                "/app/print.php" to "<?php print 'hi';",
                "/app/inline_html.php" to "hello",
                "/app/io.php" to "<?php file_put_contents('/tmp/x.txt', '1');",
                "/app/superglobal_write.php" to "<?php ${'$'}_SESSION['user'] = 'ada';",
                "/app/get_write.php" to "<?php ${'$'}_GET['injected'] = '1';",
                "/app/http_code.php" to "<?php http_response_code(404);",
                "/app/header.php" to "<?php header('X-Test: 1');",
                "/app/trigger_err.php" to "<?php trigger_error('warn', E_USER_WARNING);",
                "/app/exit_nonzero.php" to "<?php exit(1);",
                "/app/exit_msg.php" to "<?php exit('bye');",
                "/app/fn_call.php" to "<?php function side() {} side();"
            )
            val compiler = KphpCompiler(
                engine = PhpEngine(),
                options = KphpCompilerOptions(
                    enableNoopBypass = true,
                    isStandaloneEntrypoint = true
                )
            )
            for ((path, src) in nonNoopCases) {
                val res = compiler.compileSource(src, filePath = path)
                try {
                    expect(res.isNoop).toBe(false)
                } finally {
                    res.close()
                }
            }
        }
    }
}
