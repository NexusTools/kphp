package com.nexustools.kphp.parser

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpParserTestSuite: JestSuiteNode = jestSuite("PhpParserSuite") {
    describe("Lexer tags, trailing-newline stripping, comments, and literals") {
        it("handles inline HTML, <?php, <?=, <?, and strips single trailing newline after ?>") {
            val code = "<div><?php echo 1; ?>\n<span><?= \$x, \$y ?>\r\n<? \$a = 2; ?>"
            val program = PhpParser(code, "index.php").parse()
            expect(program.statements.size).toBe(5)
            expect((program.statements[0] as PhpInlineHtmlStmt).html).toBe("<div>")
            expect(program.statements[1]).toBeInstanceOf(PhpEchoStmt::class)
            expect((program.statements[2] as PhpInlineHtmlStmt).html).toBe("<span>")
            val shortEcho = program.statements[3] as PhpEchoStmt
            expect(shortEcho.expressions.size).toBe(2)
            val assign = (program.statements[4] as? PhpExpressionStmt)?.expression as? PhpAssignExpr
            expect((assign?.target as? PhpVariableExpr)?.name).toBe("a")
        }

        it("parses exact statement count when ?> strips trailing newline cleanly") {
            val code = "A<?php \$a = 1; ?>\nB<?php \$b = 2; ?>\r\nC"
            val program = PhpParser(code, "tags.php").parse()
            expect(program.statements.size).toBe(5)
            expect((program.statements[0] as PhpInlineHtmlStmt).html).toBe("A")
            expect((program.statements[2] as PhpInlineHtmlStmt).html).toBe("B")
            expect((program.statements[4] as PhpInlineHtmlStmt).html).toBe("C")
        }

        it("handles numeric literals with underscores, hex, binary, explicit octal, legacy octal, and scientific floats") {
            val code = """
                <?php
                ${'$'}a = 1_000_000;
                ${'$'}b = 0xFF_0A;
                ${'$'}c = 0b1010_0101;
                ${'$'}d = 0o7_5_5;
                ${'$'}e = 0755;
                ${'$'}f = 1_2.3_4e+2;
            """.trimIndent()
            val stmts = PhpParser(code).parse().statements
            fun rhs(idx: Int): PhpExpression = ((stmts[idx] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect((rhs(0) as PhpIntLit).value).toBe(1_000_000L)
            expect((rhs(1) as PhpIntLit).value).toBe(0xFF0AL)
            expect((rhs(2) as PhpIntLit).value).toBe(0b10100101L)
            expect((rhs(3) as PhpIntLit).value).toBe(493L)
            expect((rhs(4) as PhpIntLit).value).toBe(493L)
            expect((rhs(5) as PhpFloatLit).value).toBeCloseTo(1234.0, 4)
        }

        it("parses single/double-quoted strings, escapes, interpolation, backticks, and flexible heredoc/nowdoc") {
            val code = """
                <?php
                ${'$'}s1 = 'a\'b\\c\n';
                ${'$'}s2 = "hello \n ${'$'}name, ${'$'}obj->prop, ${'$'}arr[0], {${'$'}a + 1}, \${'$'}{idx}";
                ${'$'}cmd = `ls -la ${'$'}dir`;
                ${'$'}hd = <<<EOF
                    line1 ${'$'}x
                    line2
                    EOF;
                ${'$'}nd = <<<'NOW'
                    raw ${'$'}x \n
                    NOW;
            """.trimIndent()
            val stmts = PhpParser(code).parse().statements
            fun rhs(idx: Int): PhpExpression = ((stmts[idx] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect((rhs(0) as PhpStringLit).value).toBe("a'b\\c\\n")
            val enc = rhs(1) as PhpEncapsedStringExpr
            expect(enc.kind).toBe("double_quote")
            expect(enc.parts.any { it is PhpPropertyFetchExpr }).toBe(true)
            expect(enc.parts.any { it is PhpArrayDimFetchExpr }).toBe(true)
            val bt = rhs(2) as PhpEncapsedStringExpr
            expect(bt.kind).toBe("backtick")
            val hd = rhs(3) as PhpEncapsedStringExpr
            expect(hd.kind).toBe("heredoc")
            expect((hd.parts[0] as PhpStringLit).value).toBe("line1 ")
            val nd = rhs(4) as PhpStringLit
            expect(nd.value).toBe("raw \$x \\n")
        }

        it("ends single-line comments at ?> and parses __halt_compiler()") {
            val code = "<?php // comment ?>hello<?php __halt_compiler();RAW_DATA"
            val stmts = PhpParser(code).parse().statements
            expect((stmts[0] as PhpInlineHtmlStmt).html).toBe("hello")
            val halt = stmts[1] as PhpHaltCompilerStmt
            expect(halt.remainingContent).toBe("RAW_DATA")
        }
    }

    describe("PHP 7.4 - 8.5 Declarations, Types, Hooks, Enums, Attributes, & Pipe Operator") {
        it("parses namespaces, grouped use aliases, attributes, DNF types, and functions") {
            val code = """
                <?php
                namespace App\Core;
                use Vendor\Pkg\{Service as Svc, function helperFn, const MAX_SIZE};

                #[Route('/users', methods: ['GET'])]
                function handle((Countable&Traversable)|string|null ${'$'}input, int ...${'$'}flags): ?string {
                    return null;
                }
            """.trimIndent()
            val prog = PhpParser(code).parse()
            val ns = prog.statements[0] as PhpNamespaceStmt
            expect(ns.name).toBe("App\\Core")
            val useStmt = ns.statements[0] as PhpUseStmt
            expect(useStmt.prefix).toBe("Vendor\\Pkg")
            expect(useStmt.aliases.size).toBe(3)
            expect(useStmt.aliases[0].alias).toBe("Svc")
            expect(useStmt.aliases[1].kind).toBe("function")
            val fn = ns.statements[1] as PhpFunctionDecl
            expect(fn.attributes.size).toBe(1)
            expect(fn.attributes[0].name).toBe("Route")
            expect(fn.params[0].type).toBeInstanceOf(PhpUnionTypeNode::class)
            val union = fn.params[0].type as PhpUnionTypeNode
            expect(union.types[0]).toBeInstanceOf(PhpIntersectionTypeNode::class)
            expect(fn.params[1].variadic).toBe(true)
            expect(fn.returnType).toBeInstanceOf(PhpNullableTypeNode::class)
        }

        it("parses classes with property hooks, asymmetric visibility, typed class constants, traits, and semi-reserved members") {
            val code = """
                <?php
                readonly class User extends BaseEntity implements JsonSerializable {
                    use LoggerTrait, CacheTrait {
                        LoggerTrait::log insteadof CacheTrait;
                        CacheTrait::log as protected cacheLog;
                    }
                    public final const string VERSION = '1.0';
                    public private(set) string ${'$'}name {
                        get => strtoupper(${'$'}this->name);
                        set(string ${'$'}value) {
                            ${'$'}this->name = trim(${'$'}value);
                        }
                    }
                    public function __construct(public private(set) int ${'$'}id) {}
                    public function match(): void {}
                }
            """.trimIndent()
            val cls = PhpParser(code).parse().statements[0] as PhpClassDecl
            expect(cls.modifiers.contains("readonly")).toBe(true)
            expect(cls.extendsName).toBe("BaseEntity")
            expect(cls.implementsNames).toEqual(listOf("JsonSerializable"))
            val traitUse = cls.members[0] as PhpTraitUseStmt
            expect(traitUse.adaptations.size).toBe(2)
            val constDecl = cls.members[1] as PhpClassConstDecl
            expect((constDecl.type as PhpNamedTypeNode).name).toBe("string")
            val prop = cls.members[2] as PhpPropertyDecl
            expect(prop.visibility).toBe("public")
            expect(prop.setVisibility).toBe("private")
            expect(prop.hooks.size).toBe(2)
            expect(prop.hooks[0].name).toBe("get")
            expect(prop.hooks[1].name).toBe("set")
            val ctor = cls.members[3] as PhpMethodDecl
            expect(ctor.params[0].visibility).toBe("public")
            expect(ctor.params[0].setVisibility).toBe("private")
            val semiReservedMethod = cls.members[4] as PhpMethodDecl
            expect(semiReservedMethod.name).toBe("match")
        }

        it("parses backed enums, interfaces, anonymous classes, match, closures, arrow functions, and pipe operator") {
            val code = """
                <?php
                enum Status: int implements Stringable {
                    case Ok = 200;
                    case NotFound = 404;
                }
                ${'$'}anon = new readonly class(1) extends Base {};
                ${'$'}out = "  Hello  " |> trim(...) |> strtolower(...);
                ${'$'}label = match(${'$'}code) {
                    200, 201 => 'success',
                    default => throw new RuntimeException('fail'),
                };
                ${'$'}fn = static fn(int ${'$'}x): int => ${'$'}x * 2;
                ${'$'}cl = function (&${'$'}x) use (${'$'}y): void { ${'$'}x += ${'$'}y; };
            """.trimIndent()
            val stmts = PhpParser(code).parse().statements
            val enumDecl = stmts[0] as PhpEnumDecl
            expect((enumDecl.backingType as PhpNamedTypeNode).name).toBe("int")
            expect((enumDecl.members[0] as PhpEnumCaseDecl).name).toBe("Ok")

            val anonExpr = ((stmts[1] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpNewExpr
            expect(anonExpr.anonymousClass?.modifiers?.contains("readonly")).toBe(true)

            val pipeExpr = ((stmts[2] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpPipeExpr
            expect(pipeExpr.left).toBeInstanceOf(PhpPipeExpr::class)
            expect((pipeExpr.right as PhpCallExpr).isFirstClassCallable).toBe(true)

            val matchExpr = ((stmts[3] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpMatchExpr
            expect(matchExpr.arms.size).toBe(2)
            expect(matchExpr.arms[1].body).toBeInstanceOf(PhpThrowExpr::class)

            val arrow = ((stmts[4] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpArrowFunctionExpr
            expect(arrow.isStatic).toBe(true)
            val closure = ((stmts[5] as PhpExpressionStmt).expression as PhpAssignExpr).value as PhpClosureExpr
            expect(closure.uses[0].name).toBe("y")
        }

        it("parses alternate control syntax, try/multi-catch/finally, switch, loops, declare, and goto") {
            val code = """
                <?php
                declare(strict_types=1);
                if (${'$'}a):
                    echo 1;
                elseif (${'$'}b):
                    echo 2;
                else:
                    echo 3;
                endif;
                try {
                    foreach (${'$'}items as ${'$'}k => &${'$'}v) {
                        continue 1;
                    }
                } catch (InvalidArgumentException | LogicException ${'$'}e) {
                    goto done;
                } finally {
                    unset(${'$'}items[0]);
                }
                done:
                switch (${'$'}x):
                    case 1:
                        break;
                    default:
                        return;
                endswitch;
            """.trimIndent()
            val stmts = PhpParser(code).parse().statements
            expect(stmts[0]).toBeInstanceOf(PhpDeclareStmt::class)
            val ifStmt = stmts[1] as PhpIfStmt
            expect(ifStmt.isAlternateSyntax).toBe(true)
            expect(ifStmt.elseIfs.size).toBe(1)
            val tryStmt = stmts[2] as PhpTryStmt
            expect(tryStmt.catches[0].types.size).toBe(2)
            expect(tryStmt.finallyStatements?.size).toBe(1)
            expect(stmts[3]).toBeInstanceOf(PhpLabelStmt::class)
            expect((stmts[4] as PhpSwitchStmt).isAlternateSyntax).toBe(true)
        }

        it("parses omitted empty slots in short-array destructuring, nested list, and foreach") {
            val code = """
                <?php
                [${'$'}first, , ${'$'}third] = [10, 20, 30];
                [, ${'$'}b] = ${'$'}arr;
                [, [${'$'}x, ${'$'}y]] = ${'$'}nested;
                list(${'$'}a, , [${'$'}c, ]) = ${'$'}arr;
                foreach (${'$'}rows as [${'$'}id, , ${'$'}name]) {}
            """.trimIndent()
            val stmts = PhpParser(code).parse().statements
            val s0 = (stmts[0] as PhpExpressionStmt).expression as PhpAssignExpr
            val list0 = s0.target as PhpListExpr
            expect(list0.isShortSyntax).toBe(true)
            expect(list0.items.size).toBe(3)
            expect((list0.items[0]?.value as PhpVariableExpr).name).toBe("first")
            expect(list0.items[1]).toBeNull()
            expect((list0.items[2]?.value as PhpVariableExpr).name).toBe("third")

            val s1 = (stmts[1] as PhpExpressionStmt).expression as PhpAssignExpr
            val list1 = s1.target as PhpListExpr
            expect(list1.items.size).toBe(2)
            expect(list1.items[0]).toBeNull()
            expect((list1.items[1]?.value as PhpVariableExpr).name).toBe("b")

            val s2 = (stmts[2] as PhpExpressionStmt).expression as PhpAssignExpr
            val list2 = s2.target as PhpListExpr
            expect(list2.items[0]).toBeNull()
            expect(list2.items[1]?.value).toBeInstanceOf(PhpListExpr::class)

            val s3 = (stmts[3] as PhpExpressionStmt).expression as PhpAssignExpr
            val list3 = s3.target as PhpListExpr
            expect(list3.isShortSyntax).toBe(false)
            expect(list3.items[1]).toBeNull()
            expect(list3.items[2]?.value).toBeInstanceOf(PhpListExpr::class)

            val fe = stmts[4] as PhpForeachStmt
            val feList = fe.valueVar as PhpListExpr
            expect(feList.items.size).toBe(3)
            expect(feList.items[1]).toBeNull()
        }
    }
}
