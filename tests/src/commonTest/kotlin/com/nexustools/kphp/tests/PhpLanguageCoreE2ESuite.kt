package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val phpLanguageCoreE2ESuite: JestSuiteNode = jestSuite("PhpLanguageCoreE2ESuite") {
    describe("PHP 8.5 Variables, Types, Casting, Operators, and Control Flow across all tiers") {
        it("evaluates variable types, casting, serialize/unserialize, get_object_vars, and references") {
            val php = """
                <?php
                ${'$'}i = (int) '42px';
                ${'$'}f = (float) '3.5';
                ${'$'}b = (bool) 'non-empty';
                ${'$'}s = (string) 100;
                ${'$'}arr = (array) 'only';
                ${'$'}obj = (object) array('k' => 'v');
                class PropsTarget {
                    public int ${'$'}pub = 42;
                    private string ${'$'}priv = 'secret';
                    protected string ${'$'}prot = 'guarded';
                    public static int ${'$'}shared = 99;
                }
                ${'$'}pt = new PropsTarget();
                ${'$'}pt->dyn = 'extra';
                ${'$'}vars = get_object_vars(${'$'}pt);

                ${'$'}x = 10;
                ${'$'}y =& ${'$'}x;
                ${'$'}y = 25;

                ${'$'}ser = serialize(array('ssl' => true, 'n' => 7));
                ${'$'}unser = unserialize(${'$'}ser);

                ${'$'}sharedVal = 'before';
                function restoreShared(): void {
                    global ${'$'}sharedVal;
                    ${'$'}sharedVal = 'after';
                }
                unset(${'$'}sharedVal);
                restoreShared();

                echo implode('|', [
                    is_int(${'$'}i) ? ${'$'}i : 0,
                    ${'$'}f,
                    ${'$'}b ? 'T' : 'F',
                    gettype(${'$'}s),
                    ${'$'}arr[0],
                    ${'$'}obj->k,
                    ${'$'}vars['pub'] . ':' . ${'$'}vars['dyn'] . ':' . count(${'$'}vars),
                    ${'$'}x,
                    ${'$'}unser['ssl'] ? 'ssl' : 'no',
                    ${'$'}unser['n'],
                    ${'$'}sharedVal,
                    is_numeric('123.5') ? 'num' : 'nan',
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "42|3.5|T|string|only|v|42:extra:2|25|ssl|7|after|num"
            )
        }

        it("evaluates operators, precedence, spaceship, null-coalescing, nullsafe, bitwise, and array union") {
            val php = """
                <?php
                ${'$'}prec = 2 + 3 * 4;
                ${'$'}sp = (10 <=> 20) . ',' . (20 <=> 20) . ',' . (30 <=> 20);
                ${'$'}cfg = ['host' => 'localhost'];
                ${'$'}port = ${'$'}cfg['port'] ?? 8080;
                ${'$'}cfg['port'] ??= 9090;
                ${'$'}nullObj = null;
                ${'$'}safe = ${'$'}nullObj?->nested?->label() ?? 'safe-default';
                ${'$'}bits = (0b1010 & 0b1100) . ':' . (0b1010 | 0b0101) . ':' . (1 << 4) . ':' . (32 >> 2);
                ${'$'}left = ['scheme' => 'http', 'host' => '127.0.0.1'];
                ${'$'}left += ['host' => 'ignored', 'path' => '/v1'];
                ${'$'}missing = null;
                ${'$'}issetChain = isset(${'$'}missing->a['b']) ? 'Y' : 'N';
                ${'$'}emptyChain = empty(${'$'}missing->a) ? 'E' : 'F';
                echo "${'$'}prec|${'$'}sp|${'$'}port|${'$'}{cfg['port']}|${'$'}safe|${'$'}bits|${'$'}{left['host']}:${'$'}{left['path']}|${'$'}issetChain:${'$'}emptyChain";
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "14|-1,0,1|8080|9090|safe-default|8:15:16:8|127.0.0.1:/v1|N:E"
            )
        }

        it("evaluates control flow, alternative syntax, break levels, switch, match(8.0), and goto") {
            val php = """
                <?php
                ${'$'}trace = [];
                if (false):
                    ${'$'}trace[] = 'bad';
                elseif (true):
                    ${'$'}trace[] = 'alt-if';
                endif;

                ${'$'}w = 0;
                while (${'$'}w < 3) {
                    ${'$'}trace[] = 'w' . ${'$'}w;
                    ${'$'}w++;
                }

                ${'$'}d = 0;
                do {
                    ${'$'}d++;
                } while (${'$'}d < 2);
                ${'$'}trace[] = 'd' . ${'$'}d;

                for (${'$'}i = 0; ${'$'}i < 3; ${'$'}i++) {
                    for (${'$'}j = 0; ${'$'}j < 3; ${'$'}j++) {
                        if (${'$'}i === 1 && ${'$'}j === 1) {
                            break 2;
                        }
                    }
                }
                ${'$'}trace[] = "brk=${'$'}i,${'$'}j";

                ${'$'}sw = 'b';
                switch (${'$'}sw) {
                    case 'a':
                        ${'$'}trace[] = 'sw-a';
                        break;
                    case 'b':
                    case 'c':
                        ${'$'}trace[] = 'sw-bc';
                        break;
                    default:
                        ${'$'}trace[] = 'sw-def';
                }

                ${'$'}status = 404;
                ${'$'}matched = match (${'$'}status) {
                    200, 201 => 'ok',
                    404 => 'not-found',
                    default => 'other',
                };
                ${'$'}trace[] = ${'$'}matched;

                goto jump_target;
                ${'$'}trace[] = 'skipped';
                jump_target:
                ${'$'}trace[] = 'landed';

                echo implode('|', ${'$'}trace);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "alt-if|w0|w1|w2|d2|brk=1,1|sw-bc|not-found|landed"
            )
        }
    }

    describe("Functions, Variadics, Named Args, First-Class Callables, Pipe |>, Closures, Namespaces, and Constants") {
        it("evaluates functions, by-ref params, variadics, named args, first-class callables, and |> pipes") {
            val php = """
                <?php
                function buildLabel(string ${'$'}prefix, string ${'$'}name = 'world', string ...${'$'}tags): string {
                    return ${'$'}prefix . ':' . ${'$'}name . ':' . implode(',', ${'$'}tags) . ':n=' . func_num_args();
                }
                function forwardRef(int &${'$'}target): void {
                    ${'$'}target += 15;
                }
                class Formatter {
                    public function wrap(string ${'$'}s): string { return '[' . ${'$'}s . ']'; }
                    public static function shout(string ${'$'}s): string { return strtoupper(${'$'}s); }
                }

                ${'$'}num = 5;
                forwardRef(${'$'}num);

                ${'$'}r1 = buildLabel(name: 'kphp', prefix: 'hi');
                ${'$'}extra = ['fast', 'typed'];
                ${'$'}r2 = buildLabel('go', 'php', ...${'$'}extra);

                ${'$'}fmt = new Formatter();
                ${'$'}trimFn = trim(...);
                ${'$'}wrapFn = ${'$'}fmt->wrap(...);
                ${'$'}shoutFn = Formatter::shout(...);

                ${'$'}piped = "  nexus  " |> ${'$'}trimFn |> ${'$'}shoutFn |> ${'$'}wrapFn;
                ${'$'}cuf = call_user_func(fn(${'$'}a, ${'$'}b) => ${'$'}a * ${'$'}b, 6, 7);
                ${'$'}cufa = call_user_func_array('str_replace', ['a', 'b', 'banana']);

                echo "${'$'}num|${'$'}r1|${'$'}r2|${'$'}piped|${'$'}cuf|${'$'}cufa";
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "20|hi:kphp::n=2|go:php:fast,typed:n=4|[NEXUS]|42|bbnbnb"
            )
        }

        it("evaluates closures use (&\$x), arrow functions, parent:: inside closures, and __invoke") {
            val php = """
                <?php
                class BaseClosureHost {
                    public function describe(string ${'$'}v): string { return 'base:' . ${'$'}v; }
                }
                class ChildClosureHost extends BaseClosureHost {
                    public function run(string ${'$'}v): string {
                        ${'$'}fn = function (string ${'$'}arg): string {
                            return parent::describe(${'$'}arg);
                        };
                        return ${'$'}fn(${'$'}v);
                    }
                }
                class Multiplier {
                    public function __construct(private int ${'$'}factor) {}
                    public function __invoke(int ${'$'}x): int { return ${'$'}x * ${'$'}this->factor; }
                }

                ${'$'}sum = 10;
                ${'$'}acc = function (int ${'$'}delta) use (&${'$'}sum): int {
                    ${'$'}sum += ${'$'}delta;
                    return ${'$'}sum;
                };
                ${'$'}bias = 3;
                ${'$'}arrow = fn(int ${'$'}x): int => (${'$'}x * 2) + ${'$'}bias;

                ${'$'}a = ${'$'}acc(5);
                ${'$'}b = ${'$'}acc(7);
                ${'$'}c = ${'$'}arrow(8);
                ${'$'}d = (new ChildClosureHost())->run('ok');
                ${'$'}mul = new Multiplier(4);
                ${'$'}e = ${'$'}mul(9);

                echo "${'$'}a:${'$'}b:${'$'}sum:${'$'}c:${'$'}d:${'$'}e";
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(results, "15:22:22:19:base:ok:36")
        }

        it("evaluates namespaces, use aliases, use function/const, and magic constants") {
            val php = """
                <?php
                namespace Core\Lib {
                    const LIB_TAG = 'v85';
                    function helper(string ${'$'}s): string { return 'lib:' . ${'$'}s; }
                    class Widget {
                        public function info(): string {
                            return __NAMESPACE__ . '|' . __CLASS__ . '|' . __METHOD__ . '|' . __FUNCTION__;
                        }
                    }
                }
                namespace App\Entry {
                    use Core\Lib\Widget as AliasedWidget;
                    use function Core\Lib\helper as libHelper;
                    use const Core\Lib\LIB_TAG as TAG;

                    define('RUNTIME_FLAG', 'enabled');
                    const LOCAL_NUM = 77;

                    ${'$'}w = new AliasedWidget();
                    ${'$'}clsName = AliasedWidget::class;
                    ${'$'}dyn = new ${'$'}clsName();
                    ${'$'}lineOk = __LINE__ > 0 ? 'L' : '0';
                    ${'$'}fileOk = basename(__FILE__) === 'ns_const.php' ? 'F' : basename(__FILE__);
                    ${'$'}dirOk = __DIR__ === '/app/sub' ? 'D' : __DIR__;

                    echo implode(';', [
                        TAG,
                        libHelper('ok'),
                        ${'$'}clsName,
                        ${'$'}w->info(),
                        ${'$'}dyn instanceof AliasedWidget ? 'inst' : 'no',
                        defined('RUNTIME_FLAG') ? constant('RUNTIME_FLAG') : 'missing',
                        LOCAL_NUM,
                        PHP_INT_SIZE,
                        ${'$'}lineOk . ${'$'}fileOk . ${'$'}dirOk,
                    ]);
                }
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php, filePath = "/app/sub/ns_const.php")
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "v85;lib:ok;Core\\Lib\\Widget;Core\\Lib|Core\\Lib\\Widget|Core\\Lib\\Widget::info|info;inst;enabled;77;8;LFD"
            )
        }
    }
}
