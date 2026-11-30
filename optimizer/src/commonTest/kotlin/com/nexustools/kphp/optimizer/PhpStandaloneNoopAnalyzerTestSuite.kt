package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.parser.PhpParser

@JestSuite
val phpStandaloneNoopAnalyzerTestSuite: JestSuiteNode = jestSuite("PhpStandaloneNoopAnalyzerSuite") {
    describe("PhpStandaloneNoopAnalyzer standalone entrypoint detection") {
        fun analyze(source: String, config: PhpEngineCompileConfig = PhpEngineCompileConfig.default()): PhpStandaloneNoopResult {
            val parsed = PhpParser(source, "entry.php").parse()
            val stage1 = PhpIntraFileOptimizer(config).optimize(parsed)
            return PhpStandaloneNoopAnalyzer(config).analyze(stage1)
        }

        it("detects empty and comment-only files as EMPTY_FILE") {
            expect(analyze("<?php\n// just a comment\n/* block */\n")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.EMPTY_FILE)
            )
            expect(analyze("")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.EMPTY_FILE)
            )
        }

        it("detects declaration-only files as DECLARATIONS_ONLY") {
            val code = """
                <?php
                declare(strict_types=1);
                namespace App\Models;
                use Countable;
                const LIMIT = 10;
                interface Identifiable { public function id(): int; }
                trait Timestamped { public int ${'$'}ts = 0; }
                enum Role: string { case Admin = 'admin'; }
                class User implements Identifiable {
                    use Timestamped;
                    public function id(): int { return 1; }
                }
                function build_user(): User { return new User(); }
            """.trimIndent()
            expect(analyze(code)).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.DECLARATIONS_ONLY)
            )
        }

        it("detects standalone guard exits and returns with arbitrary undefined constants as GUARD_EXIT") {
            expect(analyze("<?php\nif (!defined('APP_BOOTSTRAP')) exit;\necho 'protected';")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
            expect(analyze("<?php\nif (!defined('GUARD_TOKEN')) { die(); }\nrequire 'secret.php';")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
            expect(analyze("<?php\nif (!defined('RUNTIME_FLAG')) return;\necho 'after';")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
            expect(analyze("<?php\ndefined('CLI_ENTRY') || exit(0);\necho 'after';")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
            expect(analyze("<?php\nif (!class_exists('MissingAutoloadClass')) { exit; }")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
        }

        it("detects constant-false branch guards as CONSTANT_BRANCH_NOOP on unoptimized AST and EMPTY_FILE after Stage 1") {
            val rawAst = PhpParser("<?php\nif (false) { echo 'dead'; }", "entry.php").parse()
            expect(PhpStandaloneNoopAnalyzer().analyze(rawAst)).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.CONSTANT_BRANCH_NOOP)
            )
            expect(analyze("<?php\nif (false) { echo 'dead'; }")).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.EMPTY_FILE)
            )
        }

        it("returns NotNoop when observable output, HTTP headers, non-zero exit code, or prior define affects guard") {
            // Inline HTML
            expect(analyze("<div>hello</div>")).toBe(PhpStandaloneNoopResult.NotNoop)
            // echo / print
            expect(analyze("<?php echo 'hi';")).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(analyze("<?php print 'hi';")).toBe(PhpStandaloneNoopResult.NotNoop)
            // exit("msg") / die("msg")
            expect(analyze("<?php if (!defined('GUARD_TOKEN')) { die('Forbidden'); }")).toBe(PhpStandaloneNoopResult.NotNoop)
            // Non-zero exit code
            expect(analyze("<?php if (!defined('GUARD_TOKEN')) { exit(1); }")).toBe(PhpStandaloneNoopResult.NotNoop)
            // HTTP header / status mutation before exit
            expect(analyze("<?php if (!defined('GUARD_TOKEN')) { header('HTTP/1.1 403 Forbidden'); exit; }")).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(analyze("<?php if (!defined('GUARD_TOKEN')) { http_response_code(403); exit; }")).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(analyze("<?php if (!defined('GUARD_TOKEN')) { setcookie('a', 'b'); exit; }")).toBe(PhpStandaloneNoopResult.NotNoop)
            // Prior define affecting guard
            expect(analyze("<?php define('GUARD_TOKEN', true); if (!defined('GUARD_TOKEN')) { exit; } echo 'runs';")).toBe(PhpStandaloneNoopResult.NotNoop)
            // Engine-configured define makes guard not trigger
            val cfg = PhpEngineCompileConfig.default().withConstant("PREDEFINED_GUARD", PhpCompileTimeValue.BoolVal(true))
            expect(analyze("<?php if (!defined('PREDEFINED_GUARD')) { exit; } echo 'runs';", cfg)).toBe(PhpStandaloneNoopResult.NotNoop)
        }
    }
}
