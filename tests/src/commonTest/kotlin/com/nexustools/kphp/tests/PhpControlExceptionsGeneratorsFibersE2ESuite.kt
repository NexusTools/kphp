package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.stdlib.FiberStdlib

@JestSuite
val phpControlExceptionsGeneratorsFibersE2ESuite: JestSuiteNode = jestSuite("PhpControlExceptionsGeneratorsFibersE2ESuite") {
    describe("Exceptions, Generators (yield/yield from/send/throw/getReturn), and Fibers across all tiers") {
        it("handles multi-catch, custom Exception hierarchy, finally, and set_exception_handler") {
            val php = """
                <?php
                class AppException extends Exception {
                    public function tag(): string { return 'APP'; }
                }
                ${'$'}trace = [];
                try {
                    try {
                        throw new AppException('bad-input', 400);
                    } catch (InvalidArgumentException | AppException ${'$'}e) {
                        ${'$'}trace[] = ${'$'}e->tag() . ':' . ${'$'}e->getMessage() . ':' . ${'$'}e->getCode();
                        throw new RuntimeException('wrapped');
                    } finally {
                        ${'$'}trace[] = 'inner-finally';
                    }
                } catch (RuntimeException ${'$'}outer) {
                    ${'$'}trace[] = 'outer:' . ${'$'}outer->getMessage();
                } finally {
                    ${'$'}trace[] = 'outer-finally';
                }
                echo implode('->', ${'$'}trace);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "APP:bad-input:400->inner-finally->outer:wrapped->outer-finally"
            )

            val handlerPhp = """
                <?php
                set_exception_handler(function (Throwable ${'$'}ex): void {
                    echo 'caught-top:' . ${'$'}ex->getMessage();
                });
                throw new RuntimeException('uncaught-ok');
            """.trimIndent()
            val handlerResults = KphpE2ETestSupport.runPhpAcrossTiers(handlerPhp)
            KphpE2ETestSupport.expectAllTiersOutput(handlerResults, "caught-top:uncaught-ok")
        }

        it("executes generators with yield, yield from, send(), throw(), and getReturn() across all tiers") {
            val php = """
                <?php
                function subGen(): Generator {
                    yield 's1' => 10;
                    yield 's2' => 20;
                }
                function interactiveGen(): Generator {
                    ${'$'}x = yield 'first' => 1;
                    try {
                        ${'$'}y = yield 'second' => (${'$'}x + 5);
                    } catch (RuntimeException ${'$'}e) {
                        ${'$'}y = 100;
                    }
                    yield from subGen();
                    return ${'$'}y + 7;
                }

                ${'$'}g = interactiveGen();
                ${'$'}k1 = ${'$'}g->key();
                ${'$'}v1 = ${'$'}g->current();
                ${'$'}v2 = ${'$'}g->send(10);
                ${'$'}v3 = ${'$'}g->throw(new RuntimeException('abort-step'));
                ${'$'}rest = [];
                while (${'$'}g->valid()) {
                    ${'$'}rest[] = ${'$'}g->key() . '=' . ${'$'}g->current();
                    ${'$'}g->next();
                }
                echo "${'$'}k1:${'$'}v1|v2=${'$'}v2|v3=${'$'}v3|" . implode(',', ${'$'}rest) . '|ret=' . ${'$'}g->getReturn();
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "first:1|v2=15|v3=10|s1=10,s2=20|ret=107"
            )
        }

        it("executes PHP Fiber lifecycle and coroutine-backed PhpFiber suspend/resume/throw") {
            val php = """
                <?php
                ${'$'}fiber = new Fiber(function (string ${'$'}seed): string {
                    ${'$'}cur = Fiber::getCurrent();
                    return (${'$'}cur !== null ? 'in:' : 'out:') . ${'$'}seed;
                });
                ${'$'}before = ${'$'}fiber->isStarted() ? 'Y' : 'N';
                ${'$'}fiber->start('kphp-fiber');
                ${'$'}after = ${'$'}fiber->isTerminated() ? 'T' : 'R';
                echo "${'$'}before|${'$'}after|" . ${'$'}fiber->getReturn();
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(results, "N|T|in:kphp-fiber")

            // Coroutine-backed multi-suspend PhpFiber verification
            val ctx = PhpEngine().createContext()
            val fiber = PhpValue.PhpFiber(ctx) { args ->
                val base = args.firstOrNull()?.get()?.toPhpInt() ?: 0L
                val r1 = FiberStdlib.suspend(ctx, PhpValue.PhpInt(base + 1L)).toPhpInt()
                val r2 = try {
                    FiberStdlib.suspend(ctx, PhpValue.PhpInt(r1 * 2L)).toPhpInt()
                } catch (ex: PhpException) {
                    if (ex.getPhpMessage() == "recover") 50L else throw ex
                }
                PhpValue.PhpInt(r2 + 9L)
            }
            expect(fiber.start(listOf(PhpLiteralCell(PhpValue.PhpInt(4L)))).toPhpInt()).toBe(5L)
            expect(fiber.isSuspended()).toBe(true)
            expect(fiber.resume(PhpValue.PhpInt(6L)).toPhpInt()).toBe(12L)
            expect(fiber.isSuspended()).toBe(true)
            expect(fiber.throwException(PhpException("recover"))).toBe(PhpValue.PhpNull)
            expect(fiber.isTerminated()).toBe(true)
            expect(fiber.getReturn().toPhpInt()).toBe(59L)
        }
    }

    describe("Attributes, Reflection API, and Error Handling across all tiers") {
        it("reflects #[Attribute], classes, methods, properties, parameters, types, and enums") {
            val php = """
                <?php
                #[Attribute]
                class Route {
                    public function __construct(public string ${'$'}path, public string ${'$'}method = 'GET') {}
                }
                enum Priority: int {
                    case Low = 1;
                    case High = 10;
                }
                #[Route('/users', 'POST')]
                class UsersController {
                    public readonly string ${'$'}prefix;
                    public function __construct(string ${'$'}prefix = 'u') {
                        ${'$'}this->prefix = ${'$'}prefix;
                    }
                    public function show(int ${'$'}id, string ${'$'}tag = 'def'): string {
                        return ${'$'}this->prefix . ':' . ${'$'}id . ':' . ${'$'}tag;
                    }
                }

                ${'$'}rc = new ReflectionClass('UsersController');
                ${'$'}attrs = ${'$'}rc->getAttributes('Route');
                ${'$'}routeObj = ${'$'}attrs[0]->newInstance();
                ${'$'}rm = ${'$'}rc->getMethod('show');
                ${'$'}params = ${'$'}rm->getParameters();
                ${'$'}rp = ${'$'}rc->getProperty('prefix');
                ${'$'}ctrl = ${'$'}rc->newInstance('user');
                ${'$'}invoked = ${'$'}rm->invoke(${'$'}ctrl, 42, 'vip');
                ${'$'}re = new ReflectionEnum('Priority');

                echo implode('|', [
                    ${'$'}attrs[0]->getName(),
                    ${'$'}routeObj->path . ':' . ${'$'}routeObj->method,
                    ${'$'}rp->isReadOnly() ? 'ro' : 'rw',
                    ${'$'}params[0]->getName() . ':' . ${'$'}params[0]->getType()->getName(),
                    ${'$'}params[1]->isOptional() ? ${'$'}params[1]->getDefaultValue() : 'req',
                    ${'$'}invoked,
                    ${'$'}re->isBacked() ? ${'$'}re->getBackingType()->getName() : 'unit',
                    count(${'$'}re->getCases()),
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "Route|/users:POST|ro|id:int|def|user:42:vip|int|2"
            )
        }

        it("supports set_error_handler, restore_error_handler, @ suppression, ini_set, and debug_backtrace") {
            val php = """
                <?php
                ${'$'}oldMem = ini_set('memory_limit', '768M');
                ${'$'}newMem = ini_get('memory_limit');

                set_error_handler(function (int ${'$'}errno, string ${'$'}errstr, string ${'$'}errfile, int ${'$'}errline): bool {
                    throw new ErrorException(${'$'}errstr, 0, ${'$'}errno, ${'$'}errfile, ${'$'}errline);
                });
                ${'$'}caught = '';
                try {
                    trigger_error('low-disk', E_USER_WARNING);
                } catch (ErrorException ${'$'}e) {
                    ${'$'}caught = ${'$'}e->getMessage();
                }
                restore_error_handler();

                ${'$'}suppressed = false;
                set_error_handler(function (): bool {
                    global ${'$'}suppressed;
                    ${'$'}suppressed = true;
                    return true;
                });
                @trigger_error('muted', E_USER_NOTICE);
                restore_error_handler();

                function bt3(): array { return debug_backtrace(DEBUG_BACKTRACE_IGNORE_ARGS); }
                function bt2(): array { return bt3(); }
                function bt1(): array { return bt2(); }
                ${'$'}bt = bt1();

                echo "${'$'}oldMem:${'$'}newMem|${'$'}caught|" . (${'$'}suppressed ? 'called' : 'quiet') . ':' . (error_get_last()['message'] ?? '') . '|' . ${'$'}bt[0]['function'] . ',' . ${'$'}bt[1]['function'] . ',' . ${'$'}bt[2]['function'];
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "512M:768M|low-disk|quiet:muted|bt3,bt2,bt1"
            )
        }
    }
}
