package com.nexustools.kphp.compiler

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine

@JestSuite
val compilerTierTestSuite: JestSuiteNode = jestSuite("CompilerTierTestSuite") {
    describe("KphpCompiler execution across Interpreter, JVM Bytecode, and Native JIT tiers") {
        fun runPhpAcrossTiers(source: String): List<String> {
            val outputs = mutableListOf<String>()
            for (tier in KphpCompiler.supportedTiers()) {
                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = tier,
                        allowInterpreterFallback = false
                    )
                )
                val compiled = compiler.compileSource(source, filePath = "/app/tier_test.php")
                try {
                    expect(compiled.tier).toBe(tier)
                    expect(compiled.isNoop).toBe(false)
                    val ctx = engine.createContext()
                    compiled.execute(ctx)
                    outputs.add(ctx.outputText)
                } finally {
                    compiled.close()
                }
            }
            return outputs
        }

        it("executes control flow, match, nullsafe, heredoc/nowdoc, string interpolation, and pipes") {
            val php = """
                <?php
                ${'$'}obj = new class {
                    public function label(): string { return 'ready'; }
                };
                ${'$'}nullObj = null;
                ${'$'}a = ${'$'}nullObj?->label() ?? 'fallback';
                ${'$'}b = match (2) {
                    1 => 'one',
                    2, 3 => 'two-or-three',
                    default => 'other',
                };
                ${'$'}name = "KPHP";
                ${'$'}interp = "Hi ${'$'}name!";
                ${'$'}heredoc = <<<TXT
                H:${'$'}name
                TXT;
                ${'$'}nowdoc = <<<'NOW'
                N:${'$'}name
                NOW;
                ${'$'}piped = "  hello world  " |> trim(...) |> strtoupper(...);
                echo "${'$'}a|${'$'}b|${'$'}interp|${'$'}heredoc|${'$'}nowdoc|${'$'}piped";
            """.trimIndent()
            val outputs = runPhpAcrossTiers(php)
            expect(outputs.isNotEmpty()).toBe(true)
            for (out in outputs) {
                expect(out).toBe("fallback|two-or-three|Hi KPHP!|H:KPHP|N:\$name|HELLO WORLD")
            }
        }

        it("executes COW arrays, by-ref cells, list destructuring, closures use (&\$x), and arrow fns") {
            val php = """
                <?php
                ${'$'}arr1 = [10, 20, 30];
                ${'$'}arr2 = ${'$'}arr1;
                ${'$'}arr2[1] = 99;
                [${'$'}first, , ${'$'}third] = ${'$'}arr1;

                ${'$'}counter = 5;
                ${'$'}inc = function (int ${'$'}delta) use (&${'$'}counter): int {
                    ${'$'}counter += ${'$'}delta;
                    return ${'$'}counter;
                };
                ${'$'}mul = 3;
                ${'$'}scale = fn(int ${'$'}v): int => ${'$'}v * ${'$'}mul;

                ${'$'}v1 = ${'$'}inc(7);
                ${'$'}v2 = ${'$'}scale(4);
                echo "${'$'}{arr1[1]}:${'$'}{arr2[1]}:${'$'}first:${'$'}third:${'$'}v1:${'$'}counter:${'$'}v2";
            """.trimIndent()
            val outputs = runPhpAcrossTiers(php)
            for (out in outputs) {
                expect(out).toBe("20:99:10:30:12:12:12")
            }
        }

        it("executes generators with yield and yield from across all native/jvm/interpreter tiers") {
            val php = """
                <?php
                function innerGen(): Generator {
                    yield 'a' => 1;
                    yield 'b' => 2;
                }
                function outerGen(): Generator {
                    yield 'start' => 0;
                    yield from innerGen();
                    yield 'end' => 3;
                    return 42;
                }
                ${'$'}gen = outerGen();
                ${'$'}parts = [];
                foreach (${'$'}gen as ${'$'}k => ${'$'}v) {
                    ${'$'}parts[] = "${'$'}k=${'$'}v";
                }
                echo implode(',', ${'$'}parts) . '|ret=' . ${'$'}gen->getReturn();
            """.trimIndent()
            val outputs = runPhpAcrossTiers(php)
            for (out in outputs) {
                expect(out).toBe("start=0,a=1,b=2,end=3|ret=42")
            }
        }

        it("executes classes, inheritance, interfaces, traits, backed enums, static vars, and try/catch/finally") {
            val php = """
                <?php
                enum Status: string {
                    case Active = 'active';
                    case Paused = 'paused';
                }
                interface Describable {
                    public function describe(): string;
                }
                trait Tagger {
                    public function tag(): string { return 'tag-A'; }
                }
                trait OtherTagger {
                    public function tag(): string { return 'tag-B'; }
                    public function greet(): string { return 'hello'; }
                }
                class BaseItem {
                    public function __construct(public string ${'$'}name) {}
                }
                class Item extends BaseItem implements Describable {
                    use Tagger, OtherTagger {
                        OtherTagger::tag insteadof Tagger;
                        Tagger::tag as oldTag;
                    }
                    public Status ${'$'}status = Status::Active;
                    public function describe(): string {
                        return ${'$'}this->name . ':' . ${'$'}this->status->value . ':' . ${'$'}this->tag() . ':' . ${'$'}this->oldTag();
                    }
                }
                function nextCounter(): int {
                    static ${'$'}n = 0;
                    ${'$'}n++;
                    return ${'$'}n;
                }
                ${'$'}trace = [];
                try {
                    ${'$'}trace[] = 'try';
                    throw new RuntimeException('boom', 7);
                } catch (RuntimeException ${'$'}e) {
                    ${'$'}trace[] = 'catch:' . ${'$'}e->getMessage() . ':' . ${'$'}e->getCode();
                } finally {
                    ${'$'}trace[] = 'finally';
                }
                ${'$'}item = new Item('widget');
                echo ${'$'}item->describe() . '|' . nextCounter() . ',' . nextCounter() . '|' . implode('->', ${'$'}trace);
            """.trimIndent()
            val outputs = runPhpAcrossTiers(php)
            for (out in outputs) {
                expect(out).toBe("widget:active:tag-B:tag-A|1,2|try->catch:boom:7->finally")
            }
        }

        it("supports eval() dynamic code execution through compiled hooks") {
            val php = """
                <?php
                ${'$'}x = 21;
                ${'$'}res = eval('return ${'$'}x * 2;');
                echo "eval=" . ${'$'}res;
            """.trimIndent()
            val outputs = runPhpAcrossTiers(php)
            for (out in outputs) {
                expect(out).toBe("eval=42")
            }
        }
    }
}
