package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

@JestSuite
val phpRuntimeStdlibE2ESuite: JestSuiteNode = jestSuite("PhpRuntimeStdlibE2ESuite") {
    describe("Include/Require Virtual FS, Superglobals, and Output Buffering across all tiers") {
        it("resolves include/require/once via virtual PhpFileLoader and returns included values") {
            val files = mapOf(
                "/vfs/app/main.php" to """
                    <?php
                    ${'$'}cfg = require __DIR__ . '/config.php';
                    include_once __DIR__ . '/counter.php';
                    include_once __DIR__ . '/counter.php';
                    require __DIR__ . '/lib.php';
                    echo ${'$'}cfg['env'] . '|' . ${'$'}counterHits . '|' . vfsGreet('KPHP');
                """.trimIndent(),
                "/vfs/app/config.php" to """
                    <?php
                    return ['env' => 'staging'];
                """.trimIndent(),
                "/vfs/app/counter.php" to """
                    <?php
                    if (!isset(${'$'}counterHits)) { ${'$'}counterHits = 0; }
                    ${'$'}counterHits++;
                """.trimIndent(),
                "/vfs/app/lib.php" to """
                    <?php
                    function vfsGreet(string ${'$'}who): string {
                        return "hello:${'$'}who";
                    }
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)
            val results = KphpE2ETestSupport.runFileAcrossTiers(
                entryFilePath = "/vfs/app/main.php",
                fileLoader = loader
            )
            KphpE2ETestSupport.expectAllTiersOutput(results, "staging|1|hello:KPHP")
        }

        it("reads \$_GET, \$_POST, \$_COOKIE, \$_SERVER, \$_ENV, \$GLOBALS, and nested ob_* buffers") {
            val php = """
                <?php
                ob_start();
                echo 'outer-';
                ob_start();
                echo 'inner';
                ${'$'}lvl = ob_get_level();
                ${'$'}inBuf = ob_get_clean();
                ${'$'}outBuf = ob_get_clean();

                echo implode('|', [
                    ${'$'}_GET['q'] ?? '',
                    ${'$'}_POST['user'] ?? '',
                    ${'$'}_COOKIE['sid'] ?? '',
                    ${'$'}_SERVER['REQUEST_METHOD'] ?? '',
                    ${'$'}_ENV['APP_MODE'] ?? '',
                    ${'$'}GLOBALS['_GET']['q'] ?? '',
                    ${'$'}lvl . ':' . ${'$'}outBuf . ${'$'}inBuf,
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(
                source = php,
                superglobalsFactory = {
                    Superglobals(
                        env = mapOf("APP_MODE" to "ci"),
                        server = mapOf("REQUEST_METHOD" to com.nexustools.kphp.runtime.PhpValue.PhpString.fromString("POST")),
                        get = mapOf("q" to PhpValue.PhpString.fromString("search")),
                        post = mapOf("user" to PhpValue.PhpString.fromString("ada")),
                        cookie = mapOf("sid" to "cookie-99")
                    )
                }
            )
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "search|ada|cookie-99|POST|ci|search|2:outer-inner"
            )
        }
    }

    describe("DateTime, Math, Filesystem, Streams, Networking, and Exec across all tiers") {
        it("executes DateTime/DateTimeImmutable, Math, Networking, and response headers") {
            val php = """
                <?php
                date_default_timezone_set('UTC');
                ${'$'}ts = gmmktime(12, 30, 0, 6, 15, 2025);
                ${'$'}fmt = gmdate('Y-m-d H:i:s', ${'$'}ts);
                ${'$'}dt = new DateTimeImmutable('2025-06-15 12:30:00', new DateTimeZone('UTC'));
                ${'$'}dt2 = ${'$'}dt->modify('+2 days');
                ${'$'}leap = checkdate(2, 29, 2024) ? 'L' : 'N';

                ${'$'}mathOut = implode(',', [
                    round(2.5, 0, PHP_ROUND_HALF_UP),
                    round(2.5, 0, PHP_ROUND_HALF_EVEN),
                    intdiv(17, 5),
                    fmod(7.5, 2.0),
                    base_convert('ff', 16, 10),
                    random_int(7, 7),
                    abs(-12),
                ]);

                ${'$'}url = parse_url('https://u:p@example.com:8443/v1/items?a=1#frag');
                ${'$'}qs = http_build_query(['a' => '1', 'b' => 'hello world']);
                ${'$'}ip = long2ip(ip2long('192.168.10.42'));

                http_response_code(202);
                header('X-Kphp-Suite: ok');
                setcookie('prefs', 'dark');

                echo implode('|', [
                    ${'$'}fmt,
                    ${'$'}dt2->format('Y-m-d'),
                    ${'$'}leap,
                    ${'$'}mathOut,
                    ${'$'}url['scheme'] . ':' . ${'$'}url['host'] . ':' . ${'$'}url['port'],
                    ${'$'}qs,
                    ${'$'}ip,
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(
                source = php,
                hasServerResponseHandler = true
            )
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "2025-06-15 12:30:00|2025-06-17|L|3,2,3,1.5,255,7,12|https:example.com:8443|a=1&b=hello+world|192.168.10.42"
            )
            for (r in results) {
                expect(r.statusCode).toBe(202)
                expect(r.headers.any { it.name.equals("X-Kphp-Suite", true) && it.value == "ok" }).toBe(true)
                expect(r.headers.any { it.name.equals("Set-Cookie", true) && it.value.startsWith("prefs=dark") }).toBe(true)
            }
        }

        it("executes real Filesystem, Streams (php://memory + file), and Exec across all tiers") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_e2e_fs_"))
            try {
                val php = """
                    <?php
                    file_put_contents('alpha.txt', 'hello');
                    file_put_contents('alpha.txt', ' world', FILE_APPEND);
                    if (!is_dir('sub')) {
                        mkdir('sub');
                    }
                    file_put_contents('sub/note.log', "row1\nrow2");

                    ${'$'}content = file_get_contents('alpha.txt');
                    ${'$'}size = filesize('alpha.txt');
                    copy('alpha.txt', 'alpha_copy.txt');
                    rename('alpha_copy.txt', 'alpha_moved.txt');
                    ${'$'}movedExists = file_exists('alpha_moved.txt') && is_file('alpha_moved.txt');
                    unlink('alpha_moved.txt');
                    ${'$'}globbed = glob('*.txt');

                    ${'$'}mem = fopen('php://memory', 'r+');
                    fwrite(${'$'}mem, 'stream-data');
                    rewind(${'$'}mem);
                    ${'$'}head = fread(${'$'}mem, 6);
                    fseek(${'$'}mem, 7);
                    ${'$'}tail = stream_get_contents(${'$'}mem);
                    fclose(${'$'}mem);

                    ${'$'}fs = fopen('sub/note.log', 'r');
                    ${'$'}l1 = trim(fgets(${'$'}fs));
                    ${'$'}l2 = trim(fgets(${'$'}fs));
                    ${'$'}eof = feof(${'$'}fs);
                    fclose(${'$'}fs);

                    ${'$'}execOut = [];
                    ${'$'}execCode = -1;
                    exec('echo kphp-exec-ok', ${'$'}execOut, ${'$'}execCode);
                    ${'$'}shellOut = trim(shell_exec('echo shell-ok'));
                    ${'$'}escaped = escapeshellarg('safe');

                    echo implode('|', [
                        ${'$'}content,
                        ${'$'}size,
                        ${'$'}movedExists ? 'moved' : 'no',
                        implode(',', ${'$'}globbed),
                        ${'$'}head . '+' . ${'$'}tail,
                        ${'$'}l1 . '/' . ${'$'}l2 . ':' . (${'$'}eof ? 'EOF' : 'OPEN'),
                        trim(${'$'}execOut[0] ?? '') . ':' . ${'$'}execCode,
                        ${'$'}shellOut,
                        strlen(${'$'}escaped) > 4 ? 'esc' : 'bad',
                    ]);
                """.trimIndent()
                val results = KphpE2ETestSupport.runPhpAcrossTiers(
                    source = php,
                    cwd = tempDir
                )
                KphpE2ETestSupport.expectAllTiersOutput(
                    results,
                    "hello world|11|moved|alpha.txt|stream+data|row1/row2:EOF|kphp-exec-ok:0|shell-ok|esc"
                )
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}
