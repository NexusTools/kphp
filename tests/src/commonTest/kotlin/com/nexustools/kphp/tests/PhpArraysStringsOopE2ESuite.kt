package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val phpArraysStringsOopE2ESuite: JestSuiteNode = jestSuite("PhpArraysStringsOopE2ESuite") {
    describe("Arrays (COW, unpacking, destructuring, stdlib) and Strings across all tiers") {
        it("evaluates COW arrays, nested offsets, unpacking, list destructuring, and array_* functions") {
            val php = """
                <?php
                ${'$'}orig = [10, 20, 30];
                ${'$'}copy = ${'$'}orig;
                ${'$'}copy[1] = 99;

                ${'$'}nested = [];
                ${'$'}nested[]['title'] = 'first';
                ${'$'}nested[]['title'] = 'second';

                [${'$'}a, , ${'$'}c] = ${'$'}orig;
                list(${'$'}k1, ${'$'}k2) = ['alpha', 'beta'];
                ${'$'}unpacked = [1, ...[2, 3], 4];

                ${'$'}assoc = ['x' => 10, 'y' => 20];
                ${'$'}flipped = array_flip(${'$'}assoc);
                ${'$'}merged = array_merge(['a' => 1], ['a' => 2, 'b' => 3]);
                ${'$'}comb = array_combine(['p', 'q'], [7, 8]);
                ${'$'}uniq = array_unique([3, 1, 2, 2]);
                sort(${'$'}uniq);

                ${'$'}caps = ['read' => true, 'write' => true];
                ${'$'}allOk = array_all(['read', 'write'], fn(${'$'}cap) => !empty(${'$'}caps[${'$'}cap]));
                ${'$'}mapped = array_map(fn(${'$'}v) => ${'$'}v * 2, [1, 2, 3]);
                ${'$'}filtered = array_values(array_filter([1, 2, 3, 4], fn(${'$'}v) => ${'$'}v % 2 === 0));
                ${'$'}sum = array_reduce([1, 2, 3, 4], fn(${'$'}acc, ${'$'}v) => ${'$'}acc + ${'$'}v, 0);

                ${'$'}filled = array_fill(5, 2, 'z');
                ${'$'}popped = array_pop(${'$'}assoc);

                echo implode('|', [
                    ${'$'}orig[1] . ':' . ${'$'}copy[1],
                    ${'$'}nested[0]['title'] . ',' . ${'$'}nested[1]['title'],
                    "${'$'}a,${'$'}c,${'$'}k1,${'$'}k2",
                    implode(',', ${'$'}unpacked),
                    ${'$'}flipped[10] . ':' . ${'$'}merged['a'] . ':' . ${'$'}comb['q'],
                    implode(',', ${'$'}uniq),
                    ${'$'}allOk ? 'all' : 'no',
                    implode(',', ${'$'}mapped),
                    implode(',', ${'$'}filtered),
                    ${'$'}sum,
                    ${'$'}filled[5] . ',' . ${'$'}filled[6],
                    ${'$'}popped . ':' . count(${'$'}assoc),
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "20:99|first,second|10,30,alpha,beta|1,2,3,4|x:2:8|1,2,3|all|2,4,6|2,4|10|z,z|20:1"
            )
        }

        it("evaluates heredoc, nowdoc, interpolation, sprintf, and string stdlib functions") {
            val php = """
                <?php
                ${'$'}lang = 'PHP';
                ${'$'}arr = ['k' => 'V'];
                ${'$'}interp = "Hello ${'$'}lang ${'$'}{arr['k']}";
                ${'$'}here = <<<EOT
                H:${'$'}lang
                EOT;
                ${'$'}now = <<<'EOT'
                N:${'$'}lang
                EOT;
                ${'$'}fmt = sprintf('%s-%04d-%.1f', 'id', 7, 2.5);
                ${'$'}subRep = substr_replace('en_US.mo', '.l10n.php', -3);
                ${'$'}esc = htmlspecialchars("<a href='x'>T</a>");
                ${'$'}slashes = addslashes("o'reilly") . '|' . stripslashes("o\\'reilly");
                ${'$'}hex = bin2hex('AB') . '|' . hex2bin('4142');
                ${'$'}pad = str_pad('7', 3, '0', STR_PAD_LEFT);
                ${'$'}rep = str_ireplace('WORLD', 'KPHP', 'hello world');
                ${'$'}parts = implode('-', explode(',', trim('  a,b,c  ')));

                echo implode(';', [
                    ${'$'}interp,
                    ${'$'}here,
                    ${'$'}now,
                    ${'$'}fmt,
                    ${'$'}subRep,
                    ${'$'}esc,
                    ${'$'}slashes,
                    ${'$'}hex,
                    ${'$'}pad,
                    ${'$'}rep,
                    ${'$'}parts,
                    strlen('hello') . ':' . strpos('hello', 'e') . ':' . strripos('HELLO', 'O'),
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "Hello PHP V;H:PHP;N:\$lang;id-0007-2.5;en_US.l10n.php;&lt;a href=&#039;x&#039;&gt;T&lt;/a&gt;;o\\'reilly|o'reilly;4142|AB;007;hello KPHP;a-b-c;5:1:4"
            )
        }
    }

    describe("OOP, Traits, Readonly/Asymmetric Visibility, Enums, LSB, and Magic Methods across all tiers") {
        it("evaluates classes, interfaces, traits insteadof/as, readonly, asymmetric visibility, and enums") {
            val php = """
                <?php
                enum Color {
                    case Red;
                    case Green;
                }
                enum Role: string {
                    case Admin = 'admin';
                    case Viewer = 'viewer';
                    public function badge(): string {
                        return '[' . ${'$'}this->value . ']';
                    }
                }
                interface Renderable {
                    public function render(): string;
                }
                trait AlphaTrait {
                    public function pick(): string { return 'alpha'; }
                }
                trait BetaTrait {
                    public function pick(): string { return 'beta'; }
                }
                readonly class Account {
                    public function __construct(
                        public string ${'$'}id,
                        public Role ${'$'}role
                    ) {}
                }
                class Profile implements Renderable {
                    use AlphaTrait, BetaTrait {
                        BetaTrait::pick insteadof AlphaTrait;
                        AlphaTrait::pick as alphaPick;
                    }
                    public private(set) string ${'$'}label;
                    public function __construct(string ${'$'}label) {
                        ${'$'}this->label = ${'$'}label;
                    }
                    public function render(): string {
                        return ${'$'}this->label . ':' . ${'$'}this->pick() . ':' . ${'$'}this->alphaPick();
                    }
                }

                ${'$'}acc = new Account('u1', Role::from('admin'));
                ${'$'}prof = new Profile('kphp');
                ${'$'}rcAcc = new ReflectionClass('Account');
                ${'$'}anon = new class('anon-v') {
                    public function __construct(public string ${'$'}v) {}
                };
                ${'$'}tryMissing = Role::tryFrom('missing');

                echo implode('|', [
                    ${'$'}acc->id . ':' . ${'$'}acc->role->badge(),
                    ${'$'}rcAcc->isReadOnly() ? 'ro' : 'rw',
                    ${'$'}prof->render(),
                    ${'$'}anon->v,
                    Color::Red->name . ':' . count(Role::cases()),
                    ${'$'}tryMissing === null ? 'null' : 'hit',
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "u1:[admin]|ro|kphp:beta:alpha|anon-v|Red:2|null"
            )
        }

        it("evaluates static variables, late static binding (static::), and magic methods") {
            val php = """
                <?php
                class BaseFactory {
                    const KIND = 'base';
                    public static function make(): static {
                        return new static();
                    }
                    public static function who(): string {
                        return static::class . ':' . static::KIND;
                    }
                }
                class ChildFactory extends BaseFactory {
                    const KIND = 'child';
                }

                function nextSeq(): int {
                    static ${'$'}n = 10;
                    ${'$'}n += 5;
                    return ${'$'}n;
                }

                class MagicBag {
                    private array ${'$'}data = [];
                    public function __set(string ${'$'}k, mixed ${'$'}v): void { ${'$'}this->data[${'$'}k] = ${'$'}v; }
                    public function __get(string ${'$'}k): mixed { return ${'$'}this->data[${'$'}k] ?? 'none'; }
                    public function __isset(string ${'$'}k): bool { return isset(${'$'}this->data[${'$'}k]); }
                    public function __unset(string ${'$'}k): void { unset(${'$'}this->data[${'$'}k]); }
                    public function __call(string ${'$'}name, array ${'$'}args): string {
                        return 'dyn:' . ${'$'}name . '(' . implode(',', ${'$'}args) . ')';
                    }
                    public static function __callStatic(string ${'$'}name, array ${'$'}args): string {
                        return 'static:' . ${'$'}name . '(' . implode(',', ${'$'}args) . ')';
                    }
                    public function __toString(): string {
                        return 'Bag(' . count(${'$'}this->data) . ')';
                    }
                    public function __clone(): void {
                        ${'$'}this->data['cloned'] = true;
                    }
                }

                ${'$'}inst = ChildFactory::make();
                ${'$'}bag = new MagicBag();
                ${'$'}bag->color = 'blue';
                ${'$'}bag->temp = 'drop';
                ${'$'}hadTemp = isset(${'$'}bag->temp) ? 'Y' : 'N';
                unset(${'$'}bag->temp);
                ${'$'}hasAfterUnset = isset(${'$'}bag->temp) ? 'Y' : 'N';
                ${'$'}cloned = clone ${'$'}bag;

                echo implode('|', [
                    ${'$'}inst instanceof ChildFactory ? 'LSB' : 'BASE',
                    ChildFactory::who(),
                    nextSeq() . ',' . nextSeq(),
                    ${'$'}bag->color,
                    ${'$'}hadTemp . ':' . ${'$'}hasAfterUnset,
                    ${'$'}bag->ping('a', 'b'),
                    MagicBag::pong(1, 2),
                    (string) ${'$'}bag,
                    ${'$'}cloned->cloned ? 'cloned' : 'plain',
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "LSB|ChildFactory:child|15,20|blue|Y:N|dyn:ping(a,b)|static:pong(1,2)|Bag(1)|cloned"
            )
        }
    }
}
