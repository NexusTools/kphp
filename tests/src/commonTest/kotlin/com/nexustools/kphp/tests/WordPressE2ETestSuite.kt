package com.nexustools.kphp.tests

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.mysql.MysqlWireCodec
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

@JestSuite
val wordPressE2ETestSuite: JestSuiteNode = jestSuite("WordPressE2ETestSuite") {
    describe("Unmodified 8-Step WordPress Multi-File E2E Workflow (Zero Fastpaths)") {
        fun buildWordPressSiteFiles(mysqlPort: Int, sessionDir: String): Map<String, String> {
            val escapedSessionDir = sessionDir.replace("\\", "\\\\")
            return mapOf(
                "/wp/wp-includes/plugin.php" to """
                    <?php
                    if (!defined('ABSPATH')) {
                        exit(0);
                    }
                    ${'$'}wp_filter = [];
                    ${'$'}wp_actions = [];

                    function add_filter(string ${'$'}hook_name, callable ${'$'}callback, int ${'$'}priority = 10, int ${'$'}accepted_args = 1): bool {
                        global ${'$'}wp_filter;
                        if (!isset(${'$'}wp_filter[${'$'}hook_name])) {
                            ${'$'}wp_filter[${'$'}hook_name] = [];
                        }
                        if (!isset(${'$'}wp_filter[${'$'}hook_name][${'$'}priority])) {
                            ${'$'}wp_filter[${'$'}hook_name][${'$'}priority] = [];
                        }
                        ${'$'}wp_filter[${'$'}hook_name][${'$'}priority][] = [
                            'function' => ${'$'}callback,
                            'accepted_args' => ${'$'}accepted_args,
                        ];
                        return true;
                    }

                    function apply_filters(string ${'$'}hook_name, mixed ${'$'}value, mixed ...${'$'}args): mixed {
                        global ${'$'}wp_filter;
                        if (!isset(${'$'}wp_filter[${'$'}hook_name])) {
                            return ${'$'}value;
                        }
                        ${'$'}priorities = array_keys(${'$'}wp_filter[${'$'}hook_name]);
                        sort(${'$'}priorities);
                        foreach (${'$'}priorities as ${'$'}prio) {
                            foreach (${'$'}wp_filter[${'$'}hook_name][${'$'}prio] as ${'$'}entry) {
                                ${'$'}allArgs = array_merge([${'$'}value], ${'$'}args);
                                ${'$'}slice = array_slice(${'$'}allArgs, 0, ${'$'}entry['accepted_args']);
                                ${'$'}value = call_user_func_array(${'$'}entry['function'], ${'$'}slice);
                            }
                        }
                        return ${'$'}value;
                    }

                    function add_action(string ${'$'}hook_name, callable ${'$'}callback, int ${'$'}priority = 10, int ${'$'}accepted_args = 1): bool {
                        return add_filter(${'$'}hook_name, ${'$'}callback, ${'$'}priority, ${'$'}accepted_args);
                    }

                    function do_action(string ${'$'}hook_name, mixed ...${'$'}arg): void {
                        global ${'$'}wp_filter, ${'$'}wp_actions;
                        if (!isset(${'$'}wp_actions[${'$'}hook_name])) {
                            ${'$'}wp_actions[${'$'}hook_name] = 0;
                        }
                        ${'$'}wp_actions[${'$'}hook_name]++;
                        if (!isset(${'$'}wp_filter[${'$'}hook_name])) {
                            return;
                        }
                        ${'$'}priorities = array_keys(${'$'}wp_filter[${'$'}hook_name]);
                        sort(${'$'}priorities);
                        foreach (${'$'}priorities as ${'$'}prio) {
                            foreach (${'$'}wp_filter[${'$'}hook_name][${'$'}prio] as ${'$'}entry) {
                                ${'$'}slice = array_slice(${'$'}arg, 0, ${'$'}entry['accepted_args']);
                                call_user_func_array(${'$'}entry['function'], ${'$'}slice);
                            }
                        }
                    }
                """.trimIndent(),

                "/wp/wp-includes/formatting.php" to """
                    <?php
                    function esc_html(string ${'$'}text): string {
                        return htmlspecialchars(${'$'}text, ENT_QUOTES, 'UTF-8');
                    }

                    function esc_attr(string ${'$'}text): string {
                        return htmlspecialchars(${'$'}text, ENT_QUOTES, 'UTF-8');
                    }

                    function sanitize_title(string ${'$'}title): string {
                        ${'$'}slug = strtolower(trim(${'$'}title));
                        return preg_replace('/[^a-z0-9-]+/', '-', ${'$'}slug);
                    }

                    function wp_create_nonce(string ${'$'}action = '-1'): string {
                        return substr(hash_hmac('sha256', ${'$'}action . '|uid:1', NONCE_SALT), 0, 12);
                    }

                    function wp_verify_nonce(string ${'$'}nonce, string ${'$'}action = '-1'): bool {
                        return hash_equals(wp_create_nonce(${'$'}action), ${'$'}nonce);
                    }

                    function do_shortcode(string ${'$'}content): string {
                        return preg_replace_callback(
                            '/\[badge\s+label="([^"]+)"(?:\s+color="([^"]+)")?\]/',
                            function (array ${'$'}m): string {
                                ${'$'}label = esc_html(${'$'}m[1]);
                                ${'$'}color = esc_attr(${'$'}m[2] ?? 'blue');
                                return '<span class="wp-badge badge-' . ${'$'}color . '">' . ${'$'}label . '</span>';
                            },
                            ${'$'}content
                        );
                    }
                """.trimIndent(),

                "/wp/wp-includes/wpdb.php" to """
                    <?php
                    class wpdb {
                        public string ${'$'}prefix = 'wp_';
                        public int ${'$'}insert_id = 0;
                        public int ${'$'}num_rows = 0;
                        private PDO ${'$'}pdo;
                        private mixed ${'$'}mysqli;

                        public function __construct(string ${'$'}host, int ${'$'}port, string ${'$'}user, string ${'$'}pass, string ${'$'}db) {
                            ${'$'}dsn = "mysql:host=${'$'}host;port=${'$'}port;dbname=${'$'}db";
                            ${'$'}this->pdo = new PDO(${'$'}dsn, ${'$'}user, ${'$'}pass);
                            ${'$'}this->mysqli = mysqli_connect(${'$'}host, ${'$'}user, ${'$'}pass, ${'$'}db, ${'$'}port);
                        }

                        public function prepare(string ${'$'}query, mixed ...${'$'}args): array {
                            return ['sql' => str_replace(['%d', '%s'], ['?', '?'], ${'$'}query), 'params' => ${'$'}args];
                        }

                        public function get_results(string|array ${'$'}query): array {
                            if (is_array(${'$'}query)) {
                                ${'$'}stmt = ${'$'}this->pdo->prepare(${'$'}query['sql']);
                                ${'$'}stmt->execute(${'$'}query['params']);
                                ${'$'}rows = ${'$'}stmt->fetchAll(PDO::FETCH_ASSOC);
                                ${'$'}this->num_rows = count(${'$'}rows);
                                return ${'$'}rows;
                            }
                            ${'$'}stmt = ${'$'}this->pdo->query(${'$'}query);
                            ${'$'}rows = ${'$'}stmt->fetchAll(PDO::FETCH_ASSOC);
                            ${'$'}this->num_rows = count(${'$'}rows);
                            return ${'$'}rows;
                        }

                        public function query_scalar_insert(string ${'$'}sql): int {
                            mysqli_query(${'$'}this->mysqli, ${'$'}sql);
                            ${'$'}this->insert_id = (int) mysqli_insert_id(${'$'}this->mysqli);
                            return ${'$'}this->insert_id;
                        }

                        public function close(): void {
                            mysqli_close(${'$'}this->mysqli);
                        }
                    }
                """.trimIndent(),

                "/wp/wp-includes/rest-api.php" to """
                    <?php
                    function wp_rest_dispatch(string ${'$'}route, wpdb ${'$'}wpdb): void {
                        if (${'$'}route === '/wp-json/wp/v2/posts') {
                            ${'$'}rows = ${'$'}wpdb->get_results(${'$'}wpdb->prepare("SELECT id, title FROM wp_posts WHERE id > %d", 0));
                            ${'$'}payload = apply_filters('rest_prepare_posts', [
                                'status' => 'ok',
                                'count' => count(${'$'}rows),
                                'posts' => ${'$'}rows,
                            ]);
                            http_response_code(200);
                            header('Content-Type: application/json; charset=UTF-8');
                            echo json_encode(${'$'}payload, JSON_UNESCAPED_SLASHES);
                            return;
                        }
                        http_response_code(404);
                        header('Content-Type: application/json; charset=UTF-8');
                        echo json_encode(['code' => 'rest_no_route', 'message' => 'No route found']);
                    }
                """.trimIndent(),

                "/wp/wp-includes/theme.php" to """
                    <?php
                    function wp_render_theme_page(string ${'$'}title, array ${'$'}posts): string {
                        ob_start();
                        echo "<!DOCTYPE html><html><head><title>" . esc_html(${'$'}title) . "</title>";
                        ob_start();
                        do_action('wp_head');
                        ${'$'}headHook = ob_get_clean();
                        echo ${'$'}headHook;
                        echo "</head><body><main>";
                        foreach (${'$'}posts as ${'$'}post) {
                            ${'$'}filteredTitle = apply_filters('the_title', ${'$'}post['title']);
                            ${'$'}body = do_shortcode('[badge label="' . ${'$'}filteredTitle . '" color="green"]');
                            echo '<article><h1>' . esc_html(${'$'}filteredTitle) . '</h1>' . ${'$'}body . '</article>';
                        }
                        echo "</main><footer>";
                        do_action('wp_footer');
                        echo "</footer></body></html>";
                        return ob_get_clean();
                    }
                """.trimIndent(),

                "/wp/wp-content/plugins/stacktrace-plugin/stacktrace-plugin.php" to """
                    <?php
                    if (!defined('ABSPATH')) {
                        exit(0);
                    }
                    function stacktrace_plugin_layer_2(): void {
                        ${'$'}trace = debug_backtrace(DEBUG_BACKTRACE_IGNORE_ARGS);
                        echo '<!-- TRACE:' . (${'$'}trace[0]['function'] ?? '') . '<-' . (${'$'}trace[1]['function'] ?? '') . ' -->';
                    }
                    function stacktrace_plugin_layer_1(): void {
                        stacktrace_plugin_layer_2();
                    }
                    add_action('wp_head', 'stacktrace_plugin_layer_1', 5);
                    add_filter('the_title', fn(string ${'$'}t): string => 'WP:' . ${'$'}t, 10);
                """.trimIndent(),

                "/wp/wp-config.php" to """
                    <?php
                    if (!defined('ABSPATH')) {
                        define('ABSPATH', __DIR__ . '/');
                    }
                    define('DB_HOST', '127.0.0.1');
                    define('DB_PORT', $mysqlPort);
                    define('DB_NAME', 'wp_kphp_e2e');
                    define('DB_USER', 'wp_user');
                    define('DB_PASS', 'wp_pass');
                    define('NONCE_SALT', 'kphp-wordpress-nonce-salt-v1');
                    define('WP_ADMIN_PASS_HASH', '${'$'}2a${'$'}05${'$'}CCCCCCCCCCCCCCCCCCCCC.E5YPO9kmyuRGyh0XouQYb4YMJKvyOeW');
                    require_once ABSPATH . 'wp-settings.php';
                """.trimIndent(),

                "/wp/wp-settings.php" to """
                    <?php
                    if (!defined('ABSPATH')) {
                        exit(0);
                    }
                    require_once ABSPATH . 'wp-includes/plugin.php';
                    require_once ABSPATH . 'wp-includes/formatting.php';
                    require_once ABSPATH . 'wp-includes/wpdb.php';
                    require_once ABSPATH . 'wp-includes/rest-api.php';
                    require_once ABSPATH . 'wp-includes/theme.php';
                    require_once ABSPATH . 'wp-content/plugins/stacktrace-plugin/stacktrace-plugin.php';

                    ${'$'}wpdb = new wpdb(DB_HOST, DB_PORT, DB_USER, DB_PASS, DB_NAME);
                    do_action('init');
                """.trimIndent(),

                "/wp/wp-load.php" to """
                    <?php
                    if (!defined('ABSPATH')) {
                        define('ABSPATH', __DIR__ . '/');
                    }
                    require_once ABSPATH . 'wp-config.php';
                """.trimIndent(),

                "/wp/wp-login.php" to """
                    <?php
                    require_once __DIR__ . '/wp-load.php';
                    session_save_path('$escapedSessionDir');
                    session_start();
                    ${'$'}user = ${'$'}_POST['log'] ?? '';
                    ${'$'}pass = ${'$'}_POST['pwd'] ?? '';
                    ${'$'}nonce = ${'$'}_POST['_wpnonce'] ?? '';
                    if (${'$'}user === 'admin' && hash_equals(crypt(${'$'}pass, WP_ADMIN_PASS_HASH), WP_ADMIN_PASS_HASH) && wp_verify_nonce(${'$'}nonce, 'wp_login')) {
                        ${'$'}_SESSION['wp_logged_in'] = ${'$'}user;
                        setcookie('wordpress_logged_in_kphp', ${'$'}user . '|' . wp_create_nonce('session_' . ${'$'}user));
                        http_response_code(302);
                        header('Location: /wp-admin/');
                        echo 'LOGIN_OK:' . session_id();
                    } else {
                        http_response_code(403);
                        echo 'LOGIN_DENIED';
                    }
                    session_write_close();
                    ${'$'}wpdb->close();
                """.trimIndent(),

                "/wp/index.php" to """
                    <?php
                    require_once __DIR__ . '/wp-load.php';
                    require_once __DIR__ . '/wp-includes/plugin.php';

                    ${'$'}rawUri = ${'$'}_SERVER['REQUEST_URI'] ?? '/';
                    ${'$'}path = parse_url(${'$'}rawUri, PHP_URL_PATH) ?: '/';

                    if (strpos(${'$'}path, '/wp-json/') === 0) {
                        wp_rest_dispatch(${'$'}path, ${'$'}wpdb);
                    } elseif (${'$'}path === '/' || ${'$'}path === '/posts/hello-world') {
                        ${'$'}posts = ${'$'}wpdb->get_results(${'$'}wpdb->prepare("SELECT id, title FROM wp_posts WHERE id > %d", 0));
                        ${'$'}insertedId = ${'$'}wpdb->query_scalar_insert("INSERT INTO wp_options (name) VALUES ('visit')");
                        http_response_code(200);
                        header('Content-Type: text/html; charset=UTF-8');
                        echo wp_render_theme_page('KPHP Blog', ${'$'}posts) . '<!-- INSERT_ID:' . ${'$'}insertedId . ' -->';
                    } else {
                        http_response_code(404);
                        echo '404 Not Found: ' . esc_html(${'$'}path);
                    }
                    ${'$'}wpdb->close();
                """.trimIndent()
            )
        }

        it("executes all 8 unmodified WordPress steps across JVM Bytecode, Native JIT, and Interpreter tiers") {
            val sessionDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_wp_sess_"))
            val preparedQueries = mutableListOf<String>()
            val (mysqlServer, mysqlPort) = KphpE2ETestSupport.startLoopbackMysqlServer(
                onQuery = { sql, socket, nextSeq ->
                    val upper = sql.trim().uppercase()
                    when {
                        upper.startsWith("INSERT") -> {
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(KphpE2ETestSupport.buildMysqlOkPacket(1L, 88L), nextSeq).first))
                        }
                        upper.startsWith("SELECT") -> {
                            KphpE2ETestSupport.sendMysqlTwoColRows(
                                socket = socket,
                                startSeq = nextSeq,
                                table = "wp_posts",
                                col1Name = "id",
                                col2Name = "title",
                                rows = listOf(1 to "Hello World", 2 to "Nexus KPHP"),
                                binaryMode = false
                            )
                        }
                        else -> {
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(KphpE2ETestSupport.buildMysqlOkPacket(0L, 0L), nextSeq).first))
                        }
                    }
                },
                onPrepare = { sql, socket, nextSeq ->
                    preparedQueries.add(sql)
                    KphpE2ETestSupport.sendMysqlPrepareOk(
                        socket = socket,
                        startSeq = nextSeq,
                        stmtId = 1,
                        table = "wp_posts",
                        paramCount = 1,
                        colNames = listOf("id", "title")
                    )
                },
                onStmtExecute = { socket, nextSeq ->
                    KphpE2ETestSupport.sendMysqlTwoColRows(
                        socket = socket,
                        startSeq = nextSeq,
                        table = "wp_posts",
                        col1Name = "id",
                        col2Name = "title",
                        rows = listOf(1 to "Hello World", 2 to "Nexus KPHP"),
                        binaryMode = true
                    )
                }
            )
            try {
                KphpE2ETestSupport.ensureBundledExtensionsRegistered()
                val files = buildWordPressSiteFiles(mysqlPort, sessionDir)
                val loader = PhpFileLoader.inMemory(files)

                // Step 1: Standalone library/include files & guard-exit wp-settings.php dismiss as PhpSharedNoopUnit
                val noopCheckCompiler = KphpCompiler(PhpEngine())
                for (libPath in listOf(
                    "/wp/wp-includes/plugin.php",
                    "/wp/wp-includes/formatting.php",
                    "/wp/wp-includes/wpdb.php",
                    "/wp/wp-includes/rest-api.php",
                    "/wp/wp-includes/theme.php",
                    "/wp/wp-settings.php",
                    "/wp/wp-content/plugins/stacktrace-plugin/stacktrace-plugin.php"
                )) {
                    val compiledNoop = noopCheckCompiler.compileFile(libPath, fileLoader = loader)
                    expect(compiledNoop.isNoop).toBe(true)
                    val noopCtx = noopCheckCompiler.engine.createContext()
                    compiledNoop.execute(noopCtx)
                    expect(noopCtx.outputText).toBe("")
                    compiledNoop.close()
                }

                // Steps 2-8 across ALL supported tiers (JVM_BYTECODE / NATIVE_JIT / INTERPRETER)
                for (tier in KphpCompiler.supportedTiers()) {
                    // Step 2, 3, 4, 7, 8: Front-controller HTML page + hooks + shortcode + DB + Stage 2 report
                    val engine = PhpEngine()
                    val compiler = KphpCompiler(
                        engine = engine,
                        options = KphpCompilerOptions(
                            tier = tier,
                            allowInterpreterFallback = false,
                            optimizeStage2 = true,
                            fileLoader = loader
                        )
                    )
                    compiler.loadBundledExtensions()

                    val compiledHome = compiler.compileFile("/wp/index.php", fileLoader = loader)
                    try {
                        expect(compiledHome.tier).toBe(tier)
                        expect(compiledHome.isNoop).toBe(false)
                        val report = compiledHome.optimizationReport!!
                        expect(report.isClosedWorld).toBe(true)
                        expect(report.elidedOnceIncludes.any { it.endsWith("/wp-includes/plugin.php") }).toBe(true)
                        expect(report.loadedFiles.contains("/wp/wp-config.php")).toBe(true)
                        expect(report.loadedFiles.contains("/wp/wp-settings.php")).toBe(true)

                        val homeCtx = engine.createContext(
                            superglobals = Superglobals(server = mapOf("REQUEST_METHOD" to PhpValue.PhpString.fromString("GET"), "REQUEST_URI" to PhpValue.PhpString.fromString("/posts/hello-world"))),
                            hasServerResponseHandler = true
                        )
                        try {
                            compiledHome.execute(homeCtx)
                            expect(homeCtx.response.statusCode).toBe(200)
                            expect(homeCtx.outputText).toContain("<title>KPHP Blog</title>")
                            expect(homeCtx.outputText).toContain("<!-- TRACE:stacktrace_plugin_layer_2<-stacktrace_plugin_layer_1 -->")
                            expect(homeCtx.outputText).toContain("<span class=\"wp-badge badge-green\">WP:Hello World</span>")
                            expect(homeCtx.outputText).toContain("<h1>WP:Nexus KPHP</h1>")
                            expect(homeCtx.outputText).toContain("<!-- INSERT_ID:88 -->")
                        } finally {
                            homeCtx.destroy()
                        }

                        // Step 6: REST JSON endpoint (/wp-json/wp/v2/posts)
                        val restCtx = engine.createContext(
                            superglobals = Superglobals(server = mapOf("REQUEST_METHOD" to PhpValue.PhpString.fromString("GET"), "REQUEST_URI" to PhpValue.PhpString.fromString("/wp-json/wp/v2/posts"))),
                            hasServerResponseHandler = true
                        )
                        try {
                            compiledHome.execute(restCtx)
                            expect(restCtx.response.statusCode).toBe(200)
                            expect(restCtx.response.getHeader("Content-Type") ?: "").toContain("application/json")
                            expect(restCtx.outputText).toContain("\"status\":\"ok\"")
                            expect(restCtx.outputText).toContain("\"count\":2")
                            expect(restCtx.outputText).toContain("\"title\":\"Hello World\"")
                        } finally {
                            restCtx.destroy()
                        }

                        // Step 3b: Unknown route returns 404
                        val notFoundCtx = engine.createContext(
                            superglobals = Superglobals(server = mapOf("REQUEST_METHOD" to PhpValue.PhpString.fromString("GET"), "REQUEST_URI" to PhpValue.PhpString.fromString("/missing-slug"))),
                            hasServerResponseHandler = true
                        )
                        try {
                            compiledHome.execute(notFoundCtx)
                            expect(notFoundCtx.response.statusCode).toBe(404)
                            expect(notFoundCtx.outputText).toContain("404 Not Found: /missing-slug")
                        } finally {
                            notFoundCtx.destroy()
                        }
                    } finally {
                        compiledHome.close()
                    }

                    // Step 5: wp-login.php authentication + nonce + session + Set-Cookie + 302 Location
                    val compiledLogin = compiler.compileFile("/wp/wp-login.php", fileLoader = loader)
                    try {
                        expect(compiledLogin.tier).toBe(tier)
                        val nonceCtx = engine.createContext(hasServerResponseHandler = true)
                        val validNonce = try {
                            compiledLogin.execute(nonceCtx)
                            // First call without credentials yields 403, proving auth gate works
                            expect(nonceCtx.response.statusCode).toBe(403)
                            expect(nonceCtx.outputText).toBe("LOGIN_DENIED")
                            nonceCtx.callFunction("wp_create_nonce", listOf(com.nexustools.kphp.runtime.PhpLiteralCell(PhpValue.PhpString.fromString("wp_login")))).toPhpString()
                        } finally {
                            nonceCtx.destroy()
                        }

                        val authCtx = engine.createContext(
                            superglobals = Superglobals(
                                server = mapOf("REQUEST_METHOD" to PhpValue.PhpString.fromString("POST"), "REQUEST_URI" to PhpValue.PhpString.fromString("/wp-login.php")),
                                post = mapOf(
                                    "log" to PhpValue.PhpString.fromString("admin"),
                                    "pwd" to PhpValue.PhpString.fromString("U*U"),
                                    "_wpnonce" to PhpValue.PhpString.fromString(validNonce)
                                )
                            ),
                            hasServerResponseHandler = true
                        )
                        try {
                            compiledLogin.execute(authCtx)
                            expect(authCtx.response.statusCode).toBe(302)
                            expect(authCtx.response.getHeader("Location")).toBe("/wp-admin/")
                            expect(authCtx.response.getHeadersList().any { it.startsWith("Set-Cookie: wordpress_logged_in_kphp=admin") }).toBe(true)
                            expect(authCtx.outputText).toContain("LOGIN_OK:")
                        } finally {
                            authCtx.destroy()
                        }
                    } finally {
                        compiledLogin.close()
                        compiler.registrar.shutdownAll()
                    }
                }
                expect(preparedQueries.any { it.contains("SELECT id, title FROM wp_posts WHERE id > ?") }).toBe(true)
            } finally {
                KphpE2ETestSupport.awaitLoopPromise(mysqlServer.close(), 5_000L)
                KNodeFs.rmSync(sessionDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}
