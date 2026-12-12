package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val classWrapperInteropTestSuite: JestSuiteNode = jestSuite("ClassWrapperInteropTestSuite") {
    describe("1:1 Kotlin/Java wrapper emission and DynamoClassController") {
        val sampleClassPhp = """
            <?php
            class Calculator {
                public int ${'$'}base = 10;
                public function __construct(int ${'$'}initial = 10) {
                    ${'$'}this->base = ${'$'}initial;
                }
                public function add(int ${'$'}delta): int {
                    return ${'$'}this->base + ${'$'}delta;
                }
            }
            ${'$'}c = new Calculator(25);
            echo "calc=" . ${'$'}c->add(17);
        """.trimIndent()

        it("generates 1:1 COMPILED_BACKED and STANDALONE_AOT Kotlin and Java wrapper classes") {
            val compiler = KphpCompiler(engine = PhpEngine())
            val result = compiler.compileSource(sampleClassPhp, filePath = "/app/Calculator.php")
            try {
                val ktBacked = compiler.generateKotlinWrappers(result.module, DynamoWrapperMode.COMPILED_BACKED)
                val javaBacked = compiler.generateJavaWrappers(result.module, DynamoWrapperMode.COMPILED_BACKED)
                expect(ktBacked.keys.any { it.endsWith("Calculator.kt") }).toBe(true)
                expect(javaBacked.keys.any { it.endsWith("Calculator.java") }).toBe(true)

                val ktSource = ktBacked.entries.first { it.key.endsWith("Calculator.kt") }.value
                val javaSource = javaBacked.entries.first { it.key.endsWith("Calculator.java") }.value
                expect(ktSource).toContain("class Calculator")
                expect(ktSource).toContain("DynamoClassController")
                expect(javaSource).toContain("class Calculator")
                expect(javaSource).toContain("DynamoClassController")
            } finally {
                result.close()
            }
        }

        it("supports live tier switching on DynamoClassController for compiled PHP scripts") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = DynamoExecutionTier.INTERPRETER,
                    allowInterpreterFallback = false
                )
            )
            val result = compiler.compileSource(sampleClassPhp, filePath = "/app/Calculator.php")
            try {
                val controller = compiler.createClassController(result)
                expect(controller.currentTier).toBe(DynamoExecutionTier.INTERPRETER)

                val targetTier = KphpCompiler.defaultTier()
                val switched = controller.switchTier(targetTier)
                expect(switched.tier).toBe(targetTier)
                expect(controller.currentTier).toBe(targetTier)

                val ctx = engine.createContext()
                val hooks = result.hooks!!
                hooks.context = ctx
                hooks.compiledModule = switched
                switched.executeTopLevelInit()
                expect(ctx.outputText).toBe("calc=42")
            } finally {
                result.close()
            }
        }
    }
}
