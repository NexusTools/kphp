package com.nexustools.kphp.sapi

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpFileLoader

@JestSuite
val kphpCliTestSuite: JestSuiteNode = jestSuite("KphpCliTestSuite") {
    describe("KphpCli and KphpCompileCli flags and execution") {
        val cli = KphpCli()

        it("supports -r inline execution, -d INI overrides, and script argv/argc") {
            val res = cli.execute(
                args = listOf(
                    "-d", "display_errors=1",
                    "-d", "memory_limit=256M",
                    "-r", "echo ini_get('memory_limit') . ':' . (${'$'}argc ?? 0) . ':' . (${'$'}argv[1] ?? '');",
                    "--",
                    "argOne"
                )
            )
            expect(res.exitCode).toBe(0)
            expect(res.stdout).toBe("256M:2:argOne")
        }

        it("supports -f file execution and stdin script execution") {
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/app/greet.php" to "<?php echo 'File:' . (${'$'}argv[1] ?? 'none');"
                )
            )
            val fileRes = cli.execute(
                args = listOf("-f", "/app/greet.php", "nexus"),
                fileLoader = loader
            )
            expect(fileRes.exitCode).toBe(0)
            expect(fileRes.stdout).toBe("File:nexus")

            val stdinRes = cli.execute(
                args = emptyList(),
                stdinContent = "<?php echo 'stdin:' . (20 + 22);"
            )
            expect(stdinRes.exitCode).toBe(0)
            expect(stdinRes.stdout).toBe("stdin:42")
        }

        it("supports -l syntax lint check for valid and invalid PHP files") {
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/app/ok.php" to "<?php function f() { return 1; }",
                    "/app/bad.php" to "<?php function broken( { return 1; }"
                )
            )
            val ok = cli.execute(args = listOf("-l", "/app/ok.php"), fileLoader = loader)
            expect(ok.exitCode).toBe(0)
            expect(ok.lintValid).toBe(true)
            expect(ok.stdout).toContain("No syntax errors detected")

            val bad = cli.execute(args = listOf("-l", "/app/bad.php"), fileLoader = loader)
            expect(bad.exitCode).toBe(255)
            expect(bad.lintValid).toBe(false)
            expect(bad.stdout).toContain("Parse error")
        }

        it("supports -v/--version and -m module listing") {
            val ver = cli.execute(args = listOf("-v"))
            expect(ver.exitCode).toBe(0)
            expect(ver.stdout).toContain("PHP 8.5.0-kphp")

            val mods = cli.execute(args = listOf("-m"))
            expect(mods.exitCode).toBe(0)
            expect(mods.stdout).toContain("[PHP Modules]")
            expect(mods.stdout).toContain("Core")
        }

        it("supports kphp-compile wrapper generation and noop reporting") {
            val compileCli = KphpCompileCli()
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/app/Service.php" to """
                        <?php
                        class DemoService {
                            public function ping(): string { return 'pong'; }
                        }
                        echo (new DemoService())->ping();
                    """.trimIndent(),
                    "/app/Noop.php" to "<?php function helperOnly(): int { return 1; }"
                )
            )
            val ktRes = compileCli.run(
                args = listOf("--target=kotlin", "/app/Service.php"),
                fileLoader = loader
            )
            expect(ktRes.exitCode).toBe(0)
            expect(ktRes.isNoop).toBe(false)
            expect(ktRes.stdout).toContain("KOTLIN_WRAPPERS")

            val noopRes = compileCli.run(
                args = listOf("--target=java", "/app/Noop.php"),
                fileLoader = loader
            )
            expect(noopRes.exitCode).toBe(0)
            expect(noopRes.isNoop).toBe(true)
        }
    }
}
