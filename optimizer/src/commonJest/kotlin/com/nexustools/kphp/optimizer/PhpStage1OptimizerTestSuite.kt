package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpStage1OptimizerTestSuite: JestSuiteNode = jestSuite("PhpStage1OptimizerSuite") {
    describe("Stage 1 PhpIntraFileOptimizer parity and folding") {
        it("folds builtin optfuns, magic constants, ::class, pure expressions, and literal offsets") {
            val code = """
                <?php
                namespace App\Demo;
                class Widget {
                    public function info(): array {
                        ${'$'}len = strlen("hello");
                        ${'$'}sub = substr("abcdef", -3, 2);
                        ${'$'}cls = self::class;
                        ${'$'}dir = __DIR__;
                        ${'$'}arr = ['a' => 10, 'b' => 20];
                        ${'$'}val = ${'$'}arr['b'] + (1 << 2);
                        ${'$'}litOffset = ['a' => 10, 'b' => 20]['b'] + (1 << 2);
                        ${'$'}ext = extension_loaded('json');
                        ${'$'}cmp = version_compare('8.5.0', '8.2.0', '>=');
                        return [${'$'}len, ${'$'}sub, ${'$'}cls, ${'$'}dir, ${'$'}val, ${'$'}litOffset, ${'$'}ext, ${'$'}cmp];
                    }
                }
            """.trimIndent()
            val parsed = PhpParser(code, "/srv/app/src/Widget.php").parse()
            val optimized = PhpIntraFileOptimizer().optimize(parsed)
            val ns = optimized.statements[0] as PhpNamespaceStmt
            val cls = ns.statements[0] as PhpClassDecl
            val method = cls.members[0] as PhpMethodDecl
            val body = method.body!!

            fun assignedValue(idx: Int): PhpExpression =
                ((body[idx] as PhpExpressionStmt).expression as PhpAssignExpr).value

            expect((assignedValue(0) as PhpIntLit).value).toBe(5L)
            expect((assignedValue(1) as PhpStringLit).value).toBe("de")
            expect((assignedValue(2) as PhpStringLit).value).toBe("App\\Demo\\Widget")
            expect((assignedValue(3) as PhpStringLit).value).toBe("/srv/app/src")
            val valExpr = assignedValue(5) as PhpBinaryExpr
            expect((valExpr.right as PhpIntLit).value).toBe(4L)
            expect((assignedValue(6) as PhpIntLit).value).toBe(24L)
            expect((assignedValue(7) as PhpBoolLit).value).toBe(true)
            expect((assignedValue(8) as PhpBoolLit).value).toBe(true)
        }

        it("respects userland function shadowing and leaves unknown defined/class_exists calls untouched") {
            val code = """
                <?php
                function strlen(${'$'}s) { return 999; }
                ${'$'}a = strlen("hello");
                ${'$'}b = defined('UNKNOWN_FLAG');
                ${'$'}c = class_exists('CustomPluginClass');
            """.trimIndent()
            val parsed = PhpParser(code, "shadow.php").parse()
            val optimized = PhpIntraFileOptimizer().optimize(parsed)

            val assignA = ((optimized.statements[1] as PhpExpressionStmt).expression as PhpAssignExpr).value
            val assignB = ((optimized.statements[2] as PhpExpressionStmt).expression as PhpAssignExpr).value
            val assignC = ((optimized.statements[3] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect(assignA).toBeInstanceOf(PhpCallExpr::class)
            expect(assignB).toBeInstanceOf(PhpCallExpr::class)
            expect(assignC).toBeInstanceOf(PhpCallExpr::class)
        }

        it("folds engine-configured defines, constants, and custom withAstOptimizer hooks") {
            val config = PhpEngineCompileConfig.default()
                .withConstant("FEATURE_V2", PhpCompileTimeValue.BoolVal(true))
                .withAstOptimizer("double_it", PhpAstOptFun { _, args ->
                    val n = (args.firstOrNull() as? PhpCompileTimeValue.IntVal)?.value
                        ?: return@PhpAstOptFun PhpOptResult.Leave
                    PhpOptResult.Value(PhpCompileTimeValue.IntVal(n * 2L))
                })

            val code = """
                <?php
                if (defined('FEATURE_V2') && FEATURE_V2) {
                    ${'$'}x = double_it(21);
                } else {
                    ${'$'}x = 0;
                }
            """.trimIndent()
            val parsed = PhpParser(code, "custom.php").parse()
            val optimized = PhpIntraFileOptimizer(config).optimize(parsed)

            expect(optimized.statements.size).toBe(1)
            val assign = (optimized.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr
            expect((assign.value as PhpIntLit).value).toBe(42L)
        }

        it("eliminates dead if(false) / while(false) branches, unwraps live blocks, and strips post-return statements") {
            val code = """
                <?php
                function compute(): int {
                    while (false) {
                        echo "never";
                    }
                    if ("0") {
                        return 0;
                    } elseif (1 === 1) {
                        return 7;
                    }
                    echo "dead after return";
                }
            """.trimIndent()
            val parsed = PhpParser(code, "dce.php").parse()
            val optimized = PhpIntraFileOptimizer().optimize(parsed)
            val fn = optimized.statements[0] as PhpFunctionDecl
            expect(fn.body.size).toBe(1)
            val ret = fn.body[0] as PhpReturnStmt
            expect((ret.expression as PhpIntLit).value).toBe(7L)
        }

        it("preserves omitted slots in short-array destructuring without crashing during optimization") {
            val code = """
                <?php
                [${'$'}first, , ${'$'}third] = [10, 20, 30];
                [, ${'$'}second] = [1 + 1, 2 + 2];
            """.trimIndent()
            val parsed = PhpParser(code, "destructure.php").parse()
            val optimized = PhpIntraFileOptimizer().optimize(parsed)
            val a0 = (optimized.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr
            val list0 = a0.target as PhpListExpr
            expect(list0.items.size).toBe(3)
            expect(list0.items[1]).toBeNull()

            val a1 = (optimized.statements[1] as PhpExpressionStmt).expression as PhpAssignExpr
            val rhs1 = a1.value as PhpArrayExpr
            expect((rhs1.items[0].value as PhpIntLit).value).toBe(2L)
            expect((rhs1.items[1].value as PhpIntLit).value).toBe(4L)
        }
    }
}
