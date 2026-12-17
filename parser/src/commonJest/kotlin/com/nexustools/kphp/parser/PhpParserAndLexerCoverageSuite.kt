package com.nexustools.kphp.parser

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpParserAndLexerCoverageSuite: JestSuiteNode = jestSuite("PhpParserAndLexerCoverageSuite") {
    describe("PhpTokenType, PhpToken, PhpSourceSpan, and PhpParseException utilities") {
        it("checks isMagicConstant and PhpSourceSpan merge edge cases") {
            expect(PhpTokenType.MAGIC_PROPERTY.isMagicConstant()).toBe(true)
            expect(PhpTokenType.MAGIC_FILE.isMagicConstant()).toBe(true)
            expect(PhpTokenType.IDENT.isMagicConstant()).toBe(false)

            val s1 = PhpSourceSpan("a.php", 1, 1, 1, 5, 0, 4)
            val s2 = PhpSourceSpan("a.php", 2, 1, 2, 8, 10, 17)
            expect(PhpSourceSpan.UNKNOWN.merge(s1)).toEqual(s1)
            expect(s1.merge(PhpSourceSpan.UNKNOWN)).toEqual(s1)
            val merged = s2.merge(s1)
            expect(merged.startOffset).toBe(0)
            expect(merged.endOffset).toBe(17)
            expect(merged.startLine).toBe(1)
            expect(merged.endLine).toBe(2)

            val unknownFile = PhpSourceSpan("<unknown>", 1, 1, 1, 2, 0, 1)
            expect(unknownFile.merge(s2).file).toBe("a.php")

            val tok = PhpToken(PhpTokenType.IDENT, "foo")
            expect(tok.value).toBe("foo")
            expect(tok.isBinaryString).toBe(false)
            expect(tok.span).toEqual(PhpSourceSpan.UNKNOWN)

            val cause = IllegalStateException("root")
            val ex = PhpParseException("bad", s1, cause)
            expect(ex.span).toEqual(s1)
            expect(ex.cause).toBe(cause)
            expect(ex.message).toContain("a.php:1:1: bad")
        }
    }

    describe("PhpLexer complete token, string, heredoc, numeric, comment, and keyword coverage") {
        it("handles tokenizeAll, shortOpenTag=false, inline HTML with < before EOF, and # comments") {
            val noShort = PhpLexer("<div><? echo 1; ?><br>", "no_short.php", shortOpenTag = false).tokenizeAll()
            expect(noShort.first().type).toBe(PhpTokenType.INLINE_HTML)
            expect(noShort.first().value).toBe("<div><? echo 1; ?><br>")
            expect(noShort.last().type).toBe(PhpTokenType.EOF)

            val hashComment = PhpLexer("<?php # shell comment\n${'$'}x = 1; # end at tag ?>tail<br>", "hash.php").tokenizeAll()
            expect(hashComment.any { it.type == PhpTokenType.VARIABLE && it.value == "x" }).toBe(true)
            expect(hashComment.any { it.type == PhpTokenType.INLINE_HTML && it.value == "tail<br>" }).toBe(true)

            val unclosedBlock = PhpLexer("<?php /* unclosed comment", "unclosed.php").tokenizeAll()
            expect(unclosedBlock.last().type).toBe(PhpTokenType.EOF)
        }

        it("tokenizes binary strings, double-quote escapes, surrogate codepoints, and nested curly interpolation") {
            val code = """
                <?php
                ${'$'}b1 = b'raw\x\\';
                ${'$'}b2 = B"bin\n\r\t\v\e\f\\\"\$\`\x41\xZ\u{42}\u{1F600}\u{xyz}\u\101\z";
                ${'$'}b3 = b"interp ${'$'}x";
                ${'$'}b4 = "trail\$" . "nointerp${'$'}1" . "eof${'$'}";
                ${'$'}nested = "{${'$'}fn(function() { return 1; })}" . "a${'$'}obj?->prop" . "${'$'}arr[-1]${'$'}arr[${'$'}i]${'$'}arr[key]";
                ${'$'}bt = `echo \`ok\` ${'$'}obj?->cmd`;
            """.trimIndent()
            val tokens = PhpLexer(code, "escapes.php").tokenizeAll()
            val b1Tok = tokens.first { it.type == PhpTokenType.STRING_LITERAL && it.isBinaryString }
            expect(b1Tok.value).toBe("raw\\x\\")
            val strTokens = tokens.filter { it.type == PhpTokenType.STRING_LITERAL }
            expect(strTokens[1].isBinaryString).toBe(true)
            expect(strTokens[1].value).toContain("\u000B\u001B\u000C")
            expect(strTokens[1].value).toContain("A\\xZ")
            expect(strTokens[1].value).toContain("B")
            expect(strTokens[1].value).toContain("\uD83D\uDE00")
            expect(strTokens[1].value).toContain("\\u{xyz}\\uA\\z")
            expect(tokens.any { it.type == PhpTokenType.STRING_LITERAL && it.value == "nointerp${'$'}1" }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.NULLSAFE_ARROW }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.END_BACKTICK }).toBe(true)
        }

        it("tokenizes flexible heredoc/nowdoc with double-quoted labels, CRLF/CR, escapes, and empty bodies") {
            val cr = "\r"
            val crlf = "\r\n"
            val code = "<?php\n" +
                "${'$'}h1 = <<<\"HD\"$crlf  hello \\\"world\\\" {${'$'}a} ${'$'}{b} ${'$'}c[0] ${'$'}d->p ${'$'}e?->q$crlf  HD;$crlf" +
                "${'$'}h2 = <<<EMPTY$cr" +
                "EMPTY;$cr" +
                "${'$'}n1 = <<<'ND'$cr  line1$cr$cr  line2$cr  ND;$cr" +
                "${'$'}n2 = <<<'NEMPTY'\nNEMPTY;\n"
            val prog = PhpParser(code, "heredoc.php").parse()
            expect(prog.statements.size).toBe(4)
            val h1 = ((prog.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpEncapsedStringExpr
            expect(h1.parts.any { it is PhpNullsafePropertyFetchExpr }).toBe(true)
            val h2 = ((prog.statements[1] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpStringLit
            expect(h2.value).toBe("")
            val n1 = ((prog.statements[2] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpStringLit
            expect(n1.value).toContain("line1")
            val n2 = ((prog.statements[3] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpStringLit
            expect(n2.value).toBe("")
        }

        it("handles heredoc/string/number/operator lexer error spans and fallbacks") {
            expect { PhpLexer("<?php 'unterminated", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php 'unterminated\\", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \"unterminated", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \"unterminated ${'$'}a", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php `unterminated ${'$'}a", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php <<<EOF\nunterminated", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php <<<EOF\nbad\n  EOF;", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php 09;", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php 0x;", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \u0007;", "e.php").tokenizeAll() }.toThrow(PhpParseException::class)

            // Non-matching heredoc attempts fall back to LT/SHIFT_LEFT
            val fallbackTokens = PhpLexer("<?php 1 <<< 2; <<<123 <<<'123' <<<'A B'; <<<\"123\" <<<\"C D\"; <<<EOF", "fb.php").tokenizeAll()
            expect(fallbackTokens.any { it.type == PhpTokenType.SHIFT_LEFT }).toBe(true)
            expect { PhpLexer("<?php <<<'NOEND", "fb2.php").tokenizeAll() }.toThrow(PhpParseException::class)

            // Trailing backslash before EOF inside double quotes and VAR_OFFSET / LOOKING_FOR_PROPERTY fallback
            expect { PhpLexer("<?php \"${'$'}a\\", "e2.php").tokenizeAll() }.toThrow(PhpParseException::class)
            val propFallback = PhpLexer("<?php \"${'$'}a->\"", "pf.php").tokenizeAll()
            expect(propFallback.any { it.type == PhpTokenType.ENCAPSED_AND_WHITESPACE && it.value == "->" }).toBe(true)
            val varOffFallback = PhpLexer("<?php \"${'$'}a[!]\"", "vf.php").tokenizeAll()
            expect(varOffFallback.any { it.type == PhpTokenType.ENCAPSED_AND_WHITESPACE && it.value.contains("!]") }).toBe(true)
            expect { PhpLexer("<?php \"${'$'}a[", "ve.php").tokenizeAll() }.toThrow(PhpParseException::class)
        }

        it("tokenizes numeric edge cases (overflow to float, leading dot, trailing dot, exponents) and all operators") {
            val code = """
                <?php
                ${'$'}f1 = 0xFFFFFFFFFFFFFFFFF;
                ${'$'}f2 = 0b11111111111111111111111111111111111111111111111111111111111111111;
                ${'$'}f3 = 0o77777777777777777777777;
                ${'$'}f4 = 077777777777777777777777;
                ${'$'}f5 = 99999999999999999999999;
                ${'$'}f6 = .5 + 1. + 2e-3 + 3E+1;
                ${'$'}x **= 2; ${'$'}x <<= 1; ${'$'}x >>= 1;
                ${'$'}x += 1; ${'$'}x -= 1; ${'$'}x *= 2; ${'$'}x /= 2; ${'$'}x %= 2; ${'$'}x .= 'a';
                ${'$'}x &= 1; ${'$'}x |= 1; ${'$'}x ^= 1; ${'$'}x ??= 1;
                ${'$'}y = (${'$'}a == ${'$'}b) or (${'$'}a != ${'$'}b) xor (${'$'}a <> ${'$'}b) and (${'$'}a <= ${'$'}b) || (${'$'}a >= ${'$'}b);
                ${'$'}z = (~1 ^ 2 / 3) - --${'$'}x + ${'$'}x--;
            """.trimIndent()
            val tokens = PhpLexer(code, "ops.php").tokenizeAll()
            val floats = tokens.filter { it.type == PhpTokenType.FLOAT_LITERAL }
            expect(floats.size).toBe(9)
            expect(tokens.any { it.type == PhpTokenType.POW_ASSIGN }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.SHIFT_LEFT_ASSIGN }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.SHIFT_RIGHT_ASSIGN }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.COALESCE_ASSIGN }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.TILDE }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.CARET }).toBe(true)
        }

        it("exercises every keyword length branch and non-keyword identifier fallback in matchKeyword") {
            val code = """
                <?php
                as do fn if or xy az dx fx ix ox
                and die for new try use var xor ab ax dx fx nx tx ux vx xx
                case echo else enum eval exit goto list abcd cx ec el en ev ex gx lx
                array break catch class clone const empty endif final isset match print throw trait unset while yield
                abcde ax bx cx clx cox ex emx enx fx ix mx px thx trx ux wx yx
                elseif endfor global public return static switch abcdef exxxx elx enx gx px rx sx stx swx
                __dir__ declare default extends finally foreach include private require
                abcdefg _x dcx dfx ex fx fix fox ix px rx
                __file__ __line__ abstract callable continue endwhile function readonly
                abcdefgh __x __fx __lx ax cx cax cox ex fx rx
                __class__ __trait__ endswitch insteadof interface namespace protected
                abcdefghi __c __cx __tx ex ix isx itx nx px
                __method__ enddeclare endforeach implements instanceof
                abcdefghij __mx ex edx efx ix imx inx
                __function__ __property__ include_once require_once
                abcdefghijkl __fx __px ix rx
                __namespace__ abcdefghijklm __x
                __halt_compiler();
            """.trimIndent()
            val tokens = PhpLexer(code, "kw.php").tokenizeAll()
            expect(tokens.any { it.type == PhpTokenType.MAGIC_PROPERTY }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.KW_HALT_COMPILER }).toBe(true)
            expect(tokens.any { it.type == PhpTokenType.IDENT && it.value == "abcdefghijklm" }).toBe(true)
        }

        it("covers remaining lexer EOF state transitions, inline-html trailing '<', heredoc CRLF indents, and keyword non-matches") {
            // lexInitial trailing '<', non-matching '<?' with shortOpenTag=false, and LF/CRLF/CR tracking in advanceRange
            val trailingLt = PhpLexer("a\nb\r\nc\rd<", "trail.php").tokenizeAll()
            expect(trailingLt.first().type).toBe(PhpTokenType.INLINE_HTML)
            expect(trailingLt.first().value).toEqual("a\nb\r\nc\rd<")
            val shortDisabled = PhpLexer("x<?", "short_off.php", shortOpenTag = false).tokenizeAll()
            expect(shortDisabled.first().value).toEqual("x<?")

            // EOF inside VAR_OFFSET, LOOKING_FOR_PROPERTY, CURLY_INTERP, DOUBLE_QUOTES, and BACKTICK
            expect { PhpLexer("<?php \"${'$'}a[0", "eof_vo.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \"${'$'}a->", "eof_prop.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \"{${'$'}a", "eof_ci.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php \"abc", "eof_dq.php").tokenizeAll() }.toThrow(PhpParseException::class)
            expect { PhpLexer("<?php `abc", "eof_bt.php").tokenizeAll() }.toThrow(PhpParseException::class)

            // Heredoc multi-line indented CRLF body + non-ident after -> in heredoc
            val crlf = "\r\n"
            val hdCode = "<?php\n${'$'}h = <<<H$crlf  line1$crlf  line2$crlf  ${'$'}a->!$crlf  H;$crlf"
            val hdTokens = PhpLexer(hdCode, "hd_crlf.php").tokenizeAll()
            expect(hdTokens.any { it.type == PhpTokenType.START_HEREDOC }).toBe(true)
            expect(hdTokens.any { it.type == PhpTokenType.END_HEREDOC }).toBe(true)

            // Remaining matchKeyword non-keyword identifiers (lengths 4, 5, 6, 7, 8, 9)
            val nonKw = PhpLexer("<?php ebcd cluxy exabcd fabcdef customfn __unknown;", "nonkw.php").tokenizeAll()
            val idents = nonKw.filter { it.type == PhpTokenType.IDENT }.map { it.value }
            expect(idents).toEqual(listOf("ebcd", "cluxy", "exabcd", "fabcdef", "customfn", "__unknown"))
        }
    }

    describe("PhpParser complete AST statement, expression, type, declaration, and error coverage") {
        it("parses braced/global/multiple namespaces, block statements, and comma/grouped use imports") {
            val code = """
                <?php
                namespace App\One {
                    use \Vendor\Alpha as A, \Vendor\Beta;
                    use function Vendor\fn1, Vendor\fn2 as f2;
                    use const Vendor\C1, Vendor\C2 as C_TWO;
                    {
                        ${'$'}x = 1;
                    }
                }
                namespace {
                    echo 1;
                }
                namespace App\Two;
                echo 2;
                namespace App\Three;
                echo 3;
            """.trimIndent()
            val prog = PhpParser(code, "ns.php").parse()
            expect(prog.statements.size).toBe(4)
            val ns1 = prog.statements[0] as PhpNamespaceStmt
            expect(ns1.isBraced).toBe(true)
            expect((ns1.statements[0] as PhpUseStmt).aliases.size).toBe(2)
            expect(ns1.statements[3]).toBeInstanceOf(PhpBlockStmt::class)
            val nsGlobal = prog.statements[1] as PhpNamespaceStmt
            expect(nsGlobal.name).toBeNull()
            expect((prog.statements[2] as PhpNamespaceStmt).isBraced).toBe(false)
        }

        it("parses attributed declarations, closures, arrow functions, interfaces, traits, and unit enums") {
            val code = """
                <?php
                #[AttrA]
                fn(int ${'$'}x): int => ${'$'}x + 1;
                #[AttrB]
                static fn(): int => 2;
                #[AttrC]
                static function &(): int { static ${'$'}v = 1, ${'$'}w; return ${'$'}v; };
                function &namedRef(&${'$'}a): int { return ${'$'}a; }
                #[AttrD]
                interface Iface extends \BaseA, namespace\BaseB {
                    public function ping(): void;
                }
                #[AttrE]
                trait HelperTrait {
                    public function help(): void {}
                }
                #[AttrF]
                enum Color implements \Stringable {
                    case Red;
                    public function __toString(): string { return 'red'; }
                }
                enum(1);
            """.trimIndent()
            val stmts = PhpParser(code, "decls.php").parse().statements
            expect(((stmts[0] as PhpExpressionStmt).expression as PhpArrowFunctionExpr).attributes.size).toBe(1)
            expect(((stmts[1] as PhpExpressionStmt).expression as PhpArrowFunctionExpr).isStatic).toBe(true)
            val clStmt = (stmts[2] as PhpExpressionStmt).expression as PhpClosureExpr
            expect(clStmt.byRef).toBe(true)
            expect(clStmt.body[0]).toBeInstanceOf(PhpStaticVarStmt::class)
            expect((stmts[3] as PhpFunctionDecl).byRef).toBe(true)
            expect((stmts[4] as PhpInterfaceDecl).extendsNames).toEqual(listOf("\\BaseA", "namespace\\BaseB"))
            expect((stmts[5] as PhpTraitDecl).name).toBe("HelperTrait")
            expect((stmts[6] as PhpEnumDecl).backingType).toBeNull()
            expect((stmts[7] as PhpExpressionStmt).expression).toBeInstanceOf(PhpCallExpr::class)
        }

        it("parses class member modifiers, untyped consts, hooks, trait adaptations, and constructor promotion") {
            val code = """
                <?php
                abstract class BaseWidget {
                    use T1, T2;
                    use T3 {
                        foo as bar;
                        baz as protected;
                    }
                    var ${'$'}legacy;
                    public final readonly int ${'$'}ro = 1;
                    const UNTYPED = 1, SECOND = 2;
                    abstract public function run(): void;
                    public int ${'$'}hooked {
                        #[HookAttr]
                        final &get;
                    }
                    public function __construct(
                        #[ParamAttr]
                        public private(set) readonly final int ${'$'}id = 5 {
                            get => ${'$'}this->id;
                        }
                    ) {}
                }
            """.trimIndent()
            val cls = PhpParser(code, "cls.php").parse().statements[0] as PhpClassDecl
            val u1 = cls.members[0] as PhpTraitUseStmt
            expect(u1.adaptations.size).toBe(0)
            val u2 = cls.members[1] as PhpTraitUseStmt
            expect(u2.adaptations[0].traitName).toBeNull()
            expect(u2.adaptations[1].newVisibility).toBe("protected")
            expect((cls.members[2] as PhpPropertyDecl).visibility).toBe("public")
            val ro = cls.members[3] as PhpPropertyDecl
            expect(ro.isFinal && ro.isReadonly).toBe(true)
            val cnst = cls.members[4] as PhpClassConstDecl
            expect(cnst.type).toBeNull()
            expect(cnst.entries.size).toBe(2)
            expect((cls.members[5] as PhpMethodDecl).body).toBeNull()
            val hooked = cls.members[6] as PhpPropertyDecl
            expect(hooked.hooks[0].isFinal && hooked.hooks[0].byRef).toBe(true)
            expect(hooked.hooks[0].attributes.size).toBe(1)
            val ctor = cls.members[7] as PhpMethodDecl
            expect(ctor.params[0].isReadonly && ctor.params[0].isFinal && ctor.params[0].hooks.size == 1).toBe(true)
        }

        it("parses all control flow variants: while/do/for/foreach/switch/try/declare/break/continue/global/unset") {
            val code = """
                <?php
                global ${'$'}g, ${'$'}${'$'}dyn;
                unset(${'$'}a, ${'$'}b,);
                unset();
                while (${'$'}cond):
                    break 2;
                endwhile;
                do {
                    continue 2;
                } while (${'$'}cond);
                for (${'$'}i = 0, ${'$'}j = 1; ${'$'}i < 3; ${'$'}i++, ${'$'}j++):
                    echo ${'$'}i;
                endfor;
                foreach (${'$'}xs as ${'$'}k => ${'$'}v):
                    echo ${'$'}k;
                endforeach;
                switch (${'$'}s) {
                    ;
                    case 1;
                        echo 1;
                    ?>
                    <?php
                    default;
                        echo 2;
                }
                try {
                    throw new \Exception();
                } catch (\Throwable) {
                }
                try {
                    echo 1;
                } finally {
                    echo 2;
                }
                declare(ticks=1):
                    echo 3;
                enddeclare;
                declare(ticks=1) {
                    echo 4;
                }
                declare(ticks=1) echo 5;
            """.trimIndent()
            val stmts = PhpParser(code, "ctrl.php").parse().statements
            expect((stmts[0] as PhpGlobalStmt).variables.size).toBe(2)
            expect((stmts[1] as PhpUnsetStmt).variables.size).toBe(2)
            expect((stmts[2] as PhpUnsetStmt).variables.size).toBe(0)
            expect((stmts[3] as PhpWhileStmt).isAlternateSyntax).toBe(true)
            expect(stmts[4]).toBeInstanceOf(PhpDoWhileStmt::class)
            expect((stmts[5] as PhpForStmt).isAlternateSyntax).toBe(true)
            expect((stmts[6] as PhpForeachStmt).isAlternateSyntax).toBe(true)
            expect((stmts[7] as PhpSwitchStmt).cases.size).toBe(2)
            expect((stmts[8] as PhpTryStmt).catches[0].variable).toBeNull()
            expect((stmts[9] as PhpTryStmt).finallyStatements?.size).toBe(1)
            expect((stmts[10] as PhpDeclareStmt).isAlternateSyntax).toBe(true)
            expect((stmts[11] as PhpDeclareStmt).body?.size).toBe(1)
            expect((stmts[12] as PhpDeclareStmt).body?.size).toBe(1)
        }

        it("parses types, casts, arrays, list, variable-variables, match, yield, exit, eval, include, static/nullsafe calls") {
            val code = """
                <?php
                function typed(
                    (Foo) ${'$'}p1,
                    A&B ${'$'}p2,
                    \GlobalCls&namespace\RelCls ${'$'}p3,
                    callable&array ${'$'}p4
                ): static {
                    return ${'$'}this;
                }
                ${'$'}c = (integer)${'$'}a + (boolean)${'$'}b + (double)${'$'}c + (real)${'$'}d + (binary)${'$'}e + (object)${'$'}f + (unset)${'$'}g;
                ${'$'}interp = "${'$'}arr[-1] ${'$'}arr[${'$'}i] ${'$'}arr[key] ${'$'}obj?->prop ${'$'}{foo} ${'$'}{foo[0]} ${'$'}{'dyn'}";
                ${'$'}ref =& ${'$'}other;
                ${'$'}vv = ${'$'}${'$'}x + ${'$'}{'k'} + ${'$'}${'$'}${'$'}z;
                ${'$'}arr1 = [...${'$'}a, &${'$'}b, 'k' => &${'$'}v];
                ${'$'}arr2 = array(...${'$'}a, &${'$'}b, 'k' => &${'$'}v);
                list('k' => &${'$'}lv, , ${'$'}lw) = ${'$'}src;
                ${'$'}n1 = new (${'$'}cls)();
                ${'$'}n2 = new ${'$'}obj->prop[0];
                ${'$'}n3 = new ${'$'}obj?->prop;
                ${'$'}n4 = new Foo::${'$'}cls;
                ${'$'}m = match(${'$'}v) { default, => 1, };
                ${'$'}ok = isset(${'$'}a,) && !empty(${'$'}b) && eval('1;') && print('p') && @${'$'}w;
                ${'$'}inc = (include 'a.php') + (include_once 'b.php') + (require 'c.php') + (require_once 'd.php');
                function gen() {
                    yield;
                    yield 1;
                    yield 'k' => 2;
                    yield from [1, 2];
                }
                ${'$'}calls = [
                    ${'$'}obj->m(...),
                    ${'$'}obj?->m(...),
                    ${'$'}obj?->m(named: 1, ...${'$'}rest, &${'$'}r),
                    ${'$'}obj->{${'$'}k},
                    ${'$'}obj->${'$'}k,
                    ${'$'}obj->${'$'}${'$'}k,
                    Foo::${'$'}statProp,
                    Foo::${'$'}${'$'}dynStatProp,
                    Foo::${'$'}statCall(...),
                    Foo::${'$'}statCall(1),
                    Foo::${'$'}${'$'}dynCall(2),
                    Foo::{${'$'}m}(),
                    Foo::{'C'},
                    Foo::bar(...),
                    Foo::bar(1),
                    ${'$'}obj instanceof (${'$'}dyn),
                    namespace\relFn(),
                    ${'$'}idx++,
                ];
                exit;
                exit();
                exit(1);
            """.trimIndent()
            val stmts = PhpParser(code, "exprs.php").parse().statements
            val fn = stmts[0] as PhpFunctionDecl
            expect(fn.params[0].type).toBeInstanceOf(PhpNamedTypeNode::class)
            expect(fn.params[1].type).toBeInstanceOf(PhpIntersectionTypeNode::class)
            expect(fn.params[2].type).toBeInstanceOf(PhpIntersectionTypeNode::class)
            expect(fn.params[3].type).toBeInstanceOf(PhpIntersectionTypeNode::class)
            expect((fn.returnType as PhpNamedTypeNode).name).toBe("static")

            val callsAssign = stmts.first {
                it is PhpExpressionStmt &&
                    (it.expression as? PhpAssignExpr)?.target.let { t -> t is PhpVariableExpr && t.name == "calls" }
            } as PhpExpressionStmt
            val callsArr = (callsAssign.expression as PhpAssignExpr).value as PhpArrayExpr
            expect(callsArr.items.any { it.value is PhpStaticPropertyFetchExpr }).toBe(true)
            expect(callsArr.items.any { it.value is PhpNullsafeMethodCallExpr }).toBe(true)
            expect(callsArr.items.any { it.value is PhpStaticCallExpr }).toBe(true)
            expect(callsArr.items.any { it.value is PhpInstanceofExpr }).toBe(true)
        }

        it("throws PhpParseException with source span on malformed syntax") {
            val badInputs = listOf(
                "<?php #[A] static ${'$'}x = 1;",
                "<?php #[A] echo 1;",
                "<?php ${'$'}x = #[A] 1;",
                "<?php class C { use T { foo; } }",
                "<?php foreach (${'$'}a as &${'$'}k => ${'$'}v) {}",
                "<?php switch (${'$'}a) { echo 1; }",
                "<?php try { echo 1; }",
                "<?php ${'$'}x = ${'$'};",
                "<?php ${'$'}x = [ &${'$'}k => ${'$'}v ];",
                "<?php ${'$'}x = array( &${'$'}k => ${'$'}v );",
                "<?php list(&${'$'}k => ${'$'}v) = ${'$'}a;",
                "<?php ${'$'}x = new 123;",
                "<?php ${'$'}x = +;",
                "<?php echo 1 echo 2;",
                "<?php function 123() {}",
                "<?php if (${'$'}a) { echo 1;"
            )
            for (src in badInputs) {
                expect { PhpParser(src, "bad.php").parse() }.toThrow(PhpParseException::class)
            }

            // Additional PhpParser edge paths: attributed/static closures, static::call(), empty if-body, new $$cls, errors
            val edgeCode = """
                <?php
                #[AttrCl] function () {};
                function &() {};
                ${'$'}af = #[AttrAf] static fn() => 1;
                static::boot();
                if (${'$'}cond) ;
                ${'$'}dynNew = new ${'$'}${'$'}cls();
            """.trimIndent()
            val edgeStmts = PhpParser(edgeCode, "edges.php").parse().statements
            expect(edgeStmts.size).toEqual(6)
            expect((edgeStmts[0] as PhpExpressionStmt).expression).toBeInstanceOf(PhpClosureExpr::class)
            expect((edgeStmts[1] as PhpExpressionStmt).expression).toBeInstanceOf(PhpClosureExpr::class)
            expect(((edgeStmts[2] as PhpExpressionStmt).expression as PhpAssignExpr).value).toBeInstanceOf(PhpArrowFunctionExpr::class)
            expect((edgeStmts[3] as PhpExpressionStmt).expression).toBeInstanceOf(PhpStaticCallExpr::class)
            expect((edgeStmts[4] as PhpIfStmt).thenStatements.size).toEqual(0)
            expect(((edgeStmts[5] as PhpExpressionStmt).expression as PhpAssignExpr).value).toBeInstanceOf(PhpNewExpr::class)

            val moreBadInputs = listOf(
                "<?php global 123;",
                "<?php \"${'$'}a[1+1]\";",
                "<?php catch (\\Throwable ${'$'}e) {}",
                "<?php finally {}"
            )
            for (src in moreBadInputs) {
                expect { PhpParser(src, "more_bad.php").parse() }.toThrow(PhpParseException::class)
            }
        }
    }

    describe("AST node default constructors and accessor properties") {
        it("constructs all AST nodes with default arguments and checks accessor properties") {
            val v = PhpVariableExpr("x")
            val n = PhpNameExpr("Foo")
            val i = PhpIntLit(7L)
            val f = PhpFloatLit(1.5)
            val b = PhpBoolLit(true)
            val s = PhpStringLit("hi")
            val nl = PhpNullLit()
            val namedType = PhpNamedTypeNode("int")
            val nullableType = PhpNullableTypeNode(namedType)
            val unionType = PhpUnionTypeNode(listOf(namedType))
            val interType = PhpIntersectionTypeNode(listOf(namedType))
            val attr = PhpAttributeNode("Attr")
            val arg = PhpArgumentNode(v)
            val param = PhpParamNode("p")
            val closureUse = PhpClosureUseNode("u")
            val constItem = PhpConstItemNode("C", i)
            val propItem = PhpPropertyItemNode("p")
            val propHook = PhpPropertyHookNode("get")
            val staticVarItem = PhpStaticVarItemNode("sv")
            val declDir = PhpDeclareDirectiveNode("ticks", i)
            val elseIfNode = PhpElseIfNode(b, emptyList())
            val switchCase = PhpSwitchCaseNode(null, emptyList())
            val catchClause = PhpCatchClauseNode(listOf(namedType), body = emptyList())
            val matchArm = PhpMatchArmNode(null, i)
            val useAlias = PhpUseAliasNode("Bar")
            val traitAdapt = PhpTraitAdaptationNode(null, "m", "alias")
            val arrItem = PhpArrayItemNode(value = i)

            expect(namedType.isRelativeNamespace).toBe(false)
            expect(nullableType.inner).toEqual(namedType)
            expect(nullableType.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(unionType.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(interType.types).toEqual(listOf(namedType))
            expect(attr.isFullyQualified).toBe(false)
            expect(arg.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(param.attributes).toEqual(emptyList<PhpAttributeNode>())
            expect(closureUse.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(constItem.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(propItem.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(propHook.name).toEqual("get")
            expect(staticVarItem.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(declDir.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(elseIfNode.condition).toEqual(b)
            expect(switchCase.statements).toEqual(emptyList<PhpStatement>())
            expect(catchClause.variable).toBeNull()
            expect(matchArm.body).toEqual(i)
            expect(useAlias.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(traitAdapt.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(arrItem.value).toEqual(i)

            val arrow = PhpArrowFunctionExpr(body = v)
            expect(arrow.returnType).toBeNull()
            expect(arrow.byRef).toBe(false)
            val closure = PhpClosureExpr()
            expect(closure.returnType).toBeNull()
            expect(closure.attributes).toEqual(emptyList<PhpAttributeNode>())
            expect(f.raw).toEqual("1.5")
            expect(i.raw).toEqual("7")
            expect(s.isBinary).toBe(false)

            val clsConstDecl = PhpClassConstDecl(entries = listOf(constItem))
            expect(clsConstDecl.attributes).toEqual(emptyList<PhpAttributeNode>())
            expect(clsConstDecl.span).toEqual(PhpSourceSpan.UNKNOWN)
            val enumCase = PhpEnumCaseDecl("A")
            expect(enumCase.attributes).toEqual(emptyList<PhpAttributeNode>())
            expect(enumCase.span).toEqual(PhpSourceSpan.UNKNOWN)
            val iface = PhpInterfaceDecl("I")
            expect(iface.attributes).toEqual(emptyList<PhpAttributeNode>())
            val traitDecl = PhpTraitDecl("T")
            expect(traitDecl.attributes).toEqual(emptyList<PhpAttributeNode>())
            val methodDecl = PhpMethodDecl("m")
            expect(methodDecl.byRef).toBe(false)
            expect(methodDecl.attributes).toEqual(emptyList<PhpAttributeNode>())
            val propDecl = PhpPropertyDecl(entries = listOf(propItem))
            expect(propDecl.isAbstract).toBe(false)
            expect(propDecl.attributes).toEqual(emptyList<PhpAttributeNode>())
            expect(propDecl.span).toEqual(PhpSourceSpan.UNKNOWN)
            val traitUse = PhpTraitUseStmt(listOf("T"))
            expect(traitUse.span).toEqual(PhpSourceSpan.UNKNOWN)
            val useStmt = PhpUseStmt(aliases = listOf(useAlias))
            expect(useStmt.kind).toEqual("class")
            val contStmt = PhpContinueStmt()
            expect(contStmt.level).toBeNull()
            val nsCall = PhpNullsafeMethodCallExpr(v, n)
            expect(nsCall.isFirstClassCallable).toBe(false)
            val throwExpr = PhpThrowExpr(v)
            expect(throwExpr.expression).toEqual(v)

            val stmts: List<PhpStatement> = listOf(
                PhpBlockStmt(emptyList()),
                PhpBreakStmt(),
                PhpClassDecl(),
                clsConstDecl,
                PhpConstStmt(listOf(constItem)),
                contStmt,
                PhpDeclareStmt(listOf(declDir)),
                PhpDoWhileStmt(emptyList(), b),
                PhpEchoStmt(listOf(v)),
                enumCase,
                PhpEnumDecl("E"),
                PhpExpressionStmt(v),
                PhpForStmt(body = emptyList()),
                PhpForeachStmt(v, valueVar = n, body = emptyList()),
                PhpFunctionDecl("fn1"),
                PhpGlobalStmt(listOf(v)),
                PhpGotoStmt("lbl"),
                PhpHaltCompilerStmt(),
                PhpIfStmt(b, emptyList()),
                PhpInlineHtmlStmt("html"),
                iface,
                PhpLabelStmt("lbl"),
                methodDecl,
                PhpNamespaceStmt(),
                propDecl,
                PhpReturnStmt(),
                PhpStaticVarStmt(listOf(staticVarItem)),
                PhpSwitchStmt(v, emptyList()),
                PhpThrowStmt(v),
                traitDecl,
                traitUse,
                PhpTryStmt(emptyList()),
                PhpUnsetStmt(listOf(v)),
                useStmt,
                PhpWhileStmt(b, emptyList())
            )
            val exprs: List<PhpExpression> = listOf(
                PhpArrayDimFetchExpr(v),
                PhpArrayExpr(),
                arrow,
                PhpAssignExpr(v, i),
                PhpAssignRefExpr(v, v),
                PhpBinaryExpr(v, "+", i),
                PhpCallExpr(n),
                PhpCastExpr("int", v),
                PhpClassConstFetchExpr(n, n),
                PhpCloneExpr(v),
                closure,
                PhpCompoundAssignExpr(v, "+=", i),
                PhpEmptyExpr(v),
                PhpEncapsedStringExpr(listOf(s)),
                PhpEvalExpr(s),
                PhpExitExpr(),
                PhpIncludeExpr(PhpIncludeKind.INCLUDE, s),
                PhpInstanceofExpr(v, n),
                PhpIssetExpr(listOf(v)),
                PhpListExpr(listOf(null)),
                PhpMagicConstExpr("__LINE__"),
                PhpMatchExpr(v, emptyList()),
                PhpMethodCallExpr(v, n),
                PhpNewExpr(),
                nsCall,
                PhpNullsafePropertyFetchExpr(v, n),
                PhpPipeExpr(v, n),
                PhpPrintExpr(v),
                PhpPropertyFetchExpr(v, n),
                PhpSilenceExpr(v),
                PhpStaticCallExpr(n, n),
                PhpStaticPropertyFetchExpr(n, v),
                PhpTernaryExpr(b, null, i),
                throwExpr,
                PhpUnaryExpr("!", b),
                PhpVariableVariableExpr(v),
                PhpYieldExpr(),
                PhpYieldFromExpr(v),
                nl
            )
            val prog = PhpProgram(stmts)
            expect(prog.span).toEqual(PhpSourceSpan.UNKNOWN)
            expect(prog.statements.size).toEqual(35)
            expect(exprs.size).toEqual(39)
        }
    }
}
