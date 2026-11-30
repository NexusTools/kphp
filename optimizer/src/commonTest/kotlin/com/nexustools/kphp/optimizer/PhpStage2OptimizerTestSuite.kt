package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpStage2OptimizerTestSuite: JestSuiteNode = jestSuite("PhpStage2OptimizerSuite") {
    describe("Stage 2 PhpWholeProgramOptimizer entry-file static import and multistate optimization") {
        it("prunes dead driver requires without ever loading or parsing dead files and strips precalculated ifs/defines") {
            val loadCounts = HashMap<String, Int>()
            val files = mapOf(
                "/app/index.php" to """
                    <?php
                    define('APP_DIR', __DIR__);
                    define('DRIVER', 'sqlite');
                    if (!defined('CACHE_MODE')) {
                        define('CACHE_MODE', 'memory');
                    }
                    require_once APP_DIR . '/drivers/' . DRIVER . '.php';
                    if (DRIVER === 'mysql') {
                        require_once APP_DIR . '/drivers/mysql.php';
                    } elseif (DRIVER === 'postgres') {
                        require_once APP_DIR . '/drivers/postgres.php';
                    }
                    echo driver_name() . ':' . CACHE_MODE;
                """.trimIndent(),
                "/app/drivers/sqlite.php" to """
                    <?php
                    function driver_name(): string { return 'sqlite'; }
                    function unused_helper(): int { return 123; }
                """.trimIndent(),
                "/app/drivers/mysql.php" to "<?php SYNTAX ERROR IF PARSED ??? {{{",
                "/app/drivers/postgres.php" to "<?php SYNTAX ERROR IF PARSED ??? {{{"
            )
            val countingLoader = PhpFileLoader { path ->
                val norm = PhpFileLoader.canonicalizePath(path)
                loadCounts[norm] = (loadCounts[norm] ?: 0) + 1
                files[norm]
            }

            val linked = PhpWholeProgramOptimizer().optimize("/app/index.php", countingLoader)
            expect(loadCounts["/app/drivers/mysql.php"]).toBeNull()
            expect(loadCounts["/app/drivers/postgres.php"]).toBeNull()
            expect(loadCounts["/app/drivers/sqlite.php"]).toBe(1)
            expect(linked.report.loadedFiles).toEqual(listOf("/app/index.php", "/app/drivers/sqlite.php"))
            expect(linked.report.prunedFiles).toContain("/app/drivers/mysql.php")
            expect(linked.report.prunedFiles).toContain("/app/drivers/postgres.php")
            expect(linked.report.strippedDefines).toContain("DRIVER")
            expect(linked.report.strippedDefines).toContain("CACHE_MODE")
            expect(linked.report.treeShakenSymbols).toContain("unused_helper")
            expect(linked.report.isClosedWorld).toBe(true)

            // Precalculated if-branches & dead defines should be stripped, leaving driver_name() and echo
            expect(linked.statements.any { it is PhpIfStmt }).toBe(false)
            val echoStmt = linked.statements.filterIsInstance<PhpEchoStmt>().single()
            val echoExpr = echoStmt.expressions.single() as PhpBinaryExpr
            expect((echoExpr.right as PhpStringLit).value).toBe(":memory")
        }

        it("elides duplicate *_once includes across transitive files and handles cyclic *_once safely") {
            val loadCounts = HashMap<String, Int>()
            val files = mapOf(
                "/srv/main.php" to """
                    <?php
                    require_once __DIR__ . '/a.php';
                    require_once __DIR__ . '/b.php';
                    require_once __DIR__ . '/a.php';
                    echo ping();
                """.trimIndent(),
                "/srv/a.php" to """
                    <?php
                    require_once __DIR__ . '/b.php';
                    function ping(): string { return 'pong'; }
                """.trimIndent(),
                "/srv/b.php" to """
                    <?php
                    require_once __DIR__ . '/a.php';
                    define('B_LOADED', true);
                """.trimIndent()
            )
            val loader = PhpFileLoader { path ->
                val norm = PhpFileLoader.canonicalizePath(path)
                loadCounts[norm] = (loadCounts[norm] ?: 0) + 1
                files[norm]
            }

            val linked = PhpWholeProgramOptimizer().optimize("/srv/main.php", loader)
            expect(loadCounts["/srv/a.php"]).toBe(1)
            expect(loadCounts["/srv/b.php"]).toBe(1)
            expect(linked.report.elidedOnceIncludes).toContain("/srv/a.php")
            expect(linked.report.elidedOnceIncludes.size).toBeGreaterThanOrEqual(2)
        }

        it("soundly invalidates constants defined conditionally across dynamic branches at branch join") {
            val files = mapOf(
                "/app/entry.php" to """
                    <?php
                    define('ALWAYS_SET', 'yes');
                    if (${'$'}runtimeFlag) {
                        define('CONDITIONAL_CONST', 'alpha');
                        define('AGREED_CONST', 42);
                    } else {
                        define('AGREED_CONST', 42);
                    }
                    ${'$'}a = ALWAYS_SET;
                    ${'$'}b = CONDITIONAL_CONST;
                    ${'$'}c = AGREED_CONST;
                    ${'$'}d = defined('CONDITIONAL_CONST');
                """.trimIndent()
            )
            val linked = PhpWholeProgramOptimizer().optimize("/app/entry.php", PhpFileLoader.inMemory(files))

            val assigns = linked.statements.filterIsInstance<PhpExpressionStmt>()
                .mapNotNull { it.expression as? PhpAssignExpr }
            val aVal = assigns.first { (it.target as PhpVariableExpr).name == "a" }.value
            val bVal = assigns.first { (it.target as PhpVariableExpr).name == "b" }.value
            val cVal = assigns.first { (it.target as PhpVariableExpr).name == "c" }.value
            val dVal = assigns.first { (it.target as PhpVariableExpr).name == "d" }.value

            expect((aVal as PhpStringLit).value).toBe("yes")
            expect(bVal).toBeInstanceOf(PhpNameExpr::class) // DynamicUnknown -> NOT folded!
            expect((cVal as PhpIntLit).value).toBe(42L) // Agreed across all branches -> folded!
            expect(dVal).toBeInstanceOf(PhpCallExpr::class) // defined('CONDITIONAL_CONST') -> Leave!
        }

        it("enforces STRICT vs HYBRID_BOUNDARY on unresolvable dynamic imports") {
            val files = mapOf(
                "/app/main.php" to """
                    <?php
                    define('LOCAL_CONST', 'hello');
                    require ${'$'}dynamicModule;
                    ${'$'}x = defined('UNKNOWN_AFTER_BOUNDARY');
                    ${'$'}y = LOCAL_CONST;
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)

            expect {
                PhpWholeProgramOptimizer(
                    PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT)
                ).optimize("/app/main.php", loader)
            }.toThrow(UnresolvableDynamicImportException::class)

            val hybrid = PhpWholeProgramOptimizer(
                PhpWholeProgramOptions(policy = StaticImportPolicy.HYBRID_BOUNDARY)
            ).optimize("/app/main.php", loader)

            expect(hybrid.report.isClosedWorld).toBe(false)
            expect(hybrid.report.dynamicBoundaries.size).toBe(1)
            expect(hybrid.statements.any { it is PhpExpressionStmt && it.expression is PhpIncludeExpr }).toBe(true)
            // After dynamic boundary, closed-world negative defined() must NOT fold to false
            val assigns = hybrid.statements.filterIsInstance<PhpExpressionStmt>()
                .mapNotNull { it.expression as? PhpAssignExpr }
            val xVal = assigns.first { (it.target as PhpVariableExpr).name == "x" }.value
            val yVal = assigns.first { (it.target as PhpVariableExpr).name == "y" }.value
            expect(xVal).toBeInstanceOf(PhpCallExpr::class)
            expect((yVal as PhpStringLit).value).toBe("hello")
        }

        it("folds constant return includes and creates helper units for non-constant value includes") {
            val files = mapOf(
                "/app/index.php" to """
                    <?php
                    ${'$'}cfg = require __DIR__ . '/const_cfg.php';
                    ${'$'}dyn = require __DIR__ . '/dyn_cfg.php';
                    echo ${'$'}cfg['mode'];
                """.trimIndent(),
                "/app/const_cfg.php" to """
                    <?php
                    return ['mode' => 'prod', 'port' => 8080];
                """.trimIndent(),
                "/app/dyn_cfg.php" to """
                    <?php
                    ${'$'}x = 1;
                    return ['time' => ${'$'}x];
                """.trimIndent()
            )
            val linked = PhpWholeProgramOptimizer().optimize("/app/index.php", PhpFileLoader.inMemory(files))
            val assigns = linked.statements.filterIsInstance<PhpExpressionStmt>()
                .mapNotNull { it.expression as? PhpAssignExpr }
            val cfgVal = assigns.first { (it.target as PhpVariableExpr).name == "cfg" }.value
            expect(cfgVal).toBeInstanceOf(PhpArrayExpr::class)
            expect(linked.helperUnits.size).toBe(1)
            expect(linked.helperUnits[0].sourcePath).toBe("/app/dyn_cfg.php")
        }
    }
}
