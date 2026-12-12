package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.extensions.gd.GdZlibCodec

@JestSuite
val phpCoreExtensionsE2ESuite: JestSuiteNode = jestSuite("PhpCoreExtensionsE2ESuite") {
    describe("JSON, Hash/BCrypt, OpenSSL, and Zlib compiled PHP E2E across all tiers") {
        it("executes json_encode, json_decode, json_validate, and JsonSerializable") {
            val php = """
                <?php
                class ApiPayload implements JsonSerializable {
                    public function jsonSerialize(): array {
                        return ['kind' => 'custom', 'ok' => true];
                    }
                }
                ${'$'}data = ['url' => 'https://example.com/a', 'num' => '42', 'cafe' => 'café'];
                ${'$'}flags = JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_NUMERIC_CHECK;
                ${'$'}enc = json_encode(${'$'}data, ${'$'}flags);
                ${'$'}dec = json_decode(${'$'}enc, true);
                ${'$'}obj = json_decode('{"x":10}', false);
                ${'$'}valid = json_validate(${'$'}enc) && !json_validate('{bad,}');
                ${'$'}custom = json_encode(new ApiPayload());

                echo implode('|', [
                    ${'$'}dec['url'],
                    is_int(${'$'}dec['num']) ? ${'$'}dec['num'] : 'str',
                    ${'$'}dec['cafe'],
                    ${'$'}obj->x,
                    ${'$'}valid ? 'valid' : 'bad',
                    ${'$'}custom,
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "https://example.com/a|42|café|10|valid|{\"kind\":\"custom\",\"ok\":true}"
            )
        }

        it("executes md5, sha1, crc32, hash_hmac, hash_pbkdf2, hash_init/copy, and password_hash/verify") {
            val php = """
                <?php
                ${'$'}md5 = md5('abc');
                ${'$'}sha = hash('sha256', 'abc');
                ${'$'}hmac = hash_hmac('sha256', 'The quick brown fox jumps over the lazy dog', 'key');
                ${'$'}pbkdf2 = hash_pbkdf2('sha256', 'password', 'salt', 1, 64);

                ${'$'}h = hash_init('sha256');
                hash_update(${'$'}h, 'ab');
                ${'$'}hc = hash_copy(${'$'}h);
                hash_update(${'$'}h, 'c');
                ${'$'}hf1 = hash_final(${'$'}h);
                ${'$'}hf2 = hash_final(${'$'}hc);

                ${'$'}pwHash = password_hash('secret-pass', PASSWORD_BCRYPT, ['cost' => 5]);
                ${'$'}pwOk = password_verify('secret-pass', ${'$'}pwHash) && !password_verify('wrong', ${'$'}pwHash);
                ${'$'}cryptVec = crypt('U*U', '${'$'}2a${'$'}05${'$'}CCCCCCCCCCCCCCCCCCCCC.');

                echo implode('|', [
                    ${'$'}md5,
                    substr(${'$'}sha, 0, 12),
                    substr(${'$'}hmac, 0, 12),
                    substr(${'$'}pbkdf2, 0, 12),
                    ${'$'}hf1 === ${'$'}sha ? 'match' : 'diff',
                    substr(${'$'}hf2, 0, 8),
                    ${'$'}pwOk ? 'pw-ok' : 'pw-fail',
                    ${'$'}cryptVec,
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "900150983cd24fb0d6963f7d28e17f72|ba7816bf8f01|f7bc83f43053|120fb6cffcf8|match|fb8e20fc|pw-ok|\$2a\$05\$CCCCCCCCCCCCCCCCCCCCC.E5YPO9kmyuRGyh0XouQYb4YMJKvyOeW"
            )
        }

        it("executes OpenSSL AES-256-CBC/GCM, RSA sign/verify, and GdZlibCodec deflate/inflate") {
            val php = """
                <?php
                ${'$'}strong = false;
                ${'$'}key = openssl_random_pseudo_bytes(32, ${'$'}strong);
                ${'$'}iv = openssl_random_pseudo_bytes(openssl_cipher_iv_length('aes-256-cbc'));
                ${'$'}enc = openssl_encrypt('hello-openssl', 'aes-256-cbc', ${'$'}key, 0, ${'$'}iv);
                ${'$'}dec = openssl_decrypt(${'$'}enc, 'aes-256-cbc', ${'$'}key, 0, ${'$'}iv);

                ${'$'}ivGcm = openssl_random_pseudo_bytes(openssl_cipher_iv_length('aes-256-gcm'));
                ${'$'}tag = '';
                ${'$'}gcmEnc = openssl_encrypt('gcm-secret', 'aes-256-gcm', ${'$'}key, OPENSSL_RAW_DATA, ${'$'}ivGcm, ${'$'}tag, 'aad-v1');
                ${'$'}gcmDec = openssl_decrypt(${'$'}gcmEnc, 'aes-256-gcm', ${'$'}key, OPENSSL_RAW_DATA, ${'$'}ivGcm, ${'$'}tag, 'aad-v1');

                ${'$'}pkey = openssl_pkey_new(['private_key_type' => OPENSSL_KEYTYPE_RSA, 'private_key_bits' => 1024]);
                ${'$'}pem = '';
                openssl_pkey_export(${'$'}pkey, ${'$'}pem);
                ${'$'}details = openssl_pkey_get_details(${'$'}pkey);
                ${'$'}sig = '';
                openssl_sign('signed-msg', ${'$'}sig, ${'$'}pkey, OPENSSL_ALGO_SHA256);
                ${'$'}verified = openssl_verify('signed-msg', ${'$'}sig, ${'$'}details['key'], OPENSSL_ALGO_SHA256);

                echo implode('|', [
                    ${'$'}strong ? 'strong' : 'weak',
                    ${'$'}dec,
                    ${'$'}gcmDec,
                    strlen(${'$'}tag),
                    strpos(${'$'}pem, 'BEGIN PRIVATE KEY') !== false ? 'pem' : 'no',
                    ${'$'}verified,
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "strong|hello-openssl|gcm-secret|16|pem|1"
            )

            // Verify real RFC 1950/1951 zlib deflate/inflate roundtrip used by GD PNG IDAT
            val raw = "KPHP-ZLIB-PAYLOAD-".repeat(12).encodeToByteArray()
            val compressed = GdZlibCodec.deflateZlib(raw)
            expect(compressed.size < raw.size).toBe(true)
            val restored = GdZlibCodec.inflateZlib(compressed)
            expect(restored.decodeToString()).toBe(raw.decodeToString())
        }
    }

    describe("Mbstring, PCRE, XML/DOM/SAX, GD Image Codecs, and SPL across all tiers") {
        it("executes mbstring UTF-8 operations and PCRE regex matching/callbacks") {
            val php = """
                <?php
                ${'$'}mb = 'héllo 世界!';
                ${'$'}m = [];
                preg_match('#(?P<word>\w+)\s+\1#i', 'Hello hello world', ${'$'}m);
                ${'$'}lb = [];
                preg_match('~(?<=id:\s{1,3})(\d++)(?!px)~', 'id:  12px id:  456;', ${'$'}lb);
                ${'$'}cb = preg_replace_callback('/\b(\w+)/', fn(${'$'}cap) => strtoupper(${'$'}cap[1]), 'hello world');
                ${'$'}split = preg_split('/([,\s]+)/', 'a, b  c', -1, PREG_SPLIT_NO_EMPTY | PREG_SPLIT_DELIM_CAPTURE);

                echo implode('|', [
                    mb_strlen(${'$'}mb),
                    mb_substr(${'$'}mb, 6, 2),
                    mb_strtoupper('café'),
                    mb_check_encoding('héllo', 'UTF-8') ? 'utf8' : 'bad',
                    mb_strcut('aéb', 0, 2),
                    ${'$'}m['word'],
                    ${'$'}lb[1],
                    ${'$'}cb,
                    implode(';', ${'$'}split),
                    preg_quote('a/b+c?', '/'),
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "9|世界|CAFÉ|utf8|a|Hello|456|HELLO WORLD|a;, ;b;  ;c|a\\/b\\+c\\?"
            )
        }

        it("executes SimpleXMLElement, DOMDocument/DOMXPath, SAX xml_parse, and libxml errors") {
            val php = """
                <?php
                ${'$'}xml = '<?xml version="1.0"?><catalog xmlns:bk="urn:books"><bk:book id="2"><bk:title>PHP Internals</bk:title></bk:book></catalog>';
                ${'$'}sxe = simplexml_load_string(${'$'}xml);
                ${'$'}sxe->registerXPathNamespace('b', 'urn:books');
                ${'$'}titles = ${'$'}sxe->xpath('//b:book[@id="2"]/b:title');
                ${'$'}note = ${'$'}sxe->addChild('note', 'ok & ready');
                ${'$'}note->addAttribute('status', 'pass');

                ${'$'}dom = new DOMDocument();
                ${'$'}dom->loadHTML('<html><body><div id="hero" class="box"><span>Hello</span><b>World</b></div></body></html>');
                ${'$'}hero = ${'$'}dom->getElementById('hero');
                ${'$'}xpath = new DOMXPath(${'$'}dom);
                ${'$'}bolds = ${'$'}xpath->query('//div[@id="hero"]/b');
                ${'$'}p = ${'$'}dom->createElement('p', 'Added');
                ${'$'}hero->appendChild(${'$'}p);

                ${'$'}events = [];
                ${'$'}parser = xml_parser_create();
                xml_set_element_handler(
                    ${'$'}parser,
                    function (${'$'}p, ${'$'}tag) use (&${'$'}events) { ${'$'}events[] = '+' . ${'$'}tag; },
                    function (${'$'}p, ${'$'}tag) use (&${'$'}events) { ${'$'}events[] = '-' . ${'$'}tag; }
                );
                xml_parse(${'$'}parser, '<root><item/></root>', true);

                libxml_use_internal_errors(true);
                libxml_clear_errors();
                ${'$'}bad = new DOMDocument();
                ${'$'}badOk = ${'$'}bad->loadXML('<root><broken></wrong></root>');
                ${'$'}errCount = count(libxml_get_errors());

                echo implode('|', [
                    (string) ${'$'}titles[0],
                    strpos(${'$'}sxe->asXML(), 'status="pass"') !== false ? 'attr' : 'no',
                    ${'$'}hero->getAttribute('class'),
                    ${'$'}bolds->item(0)->tagName,
                    strpos(${'$'}dom->saveHTML(), '<p>Added</p>') !== false ? 'dom-add' : 'no',
                    implode(',', ${'$'}events),
                    (!${'$'}badOk && ${'$'}errCount > 0) ? 'libxml-err' : 'no',
                ]);
            """.trimIndent()
            val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "PHP Internals|attr|box|b|dom-add|+ROOT,+ITEM,-ITEM,-ROOT|libxml-err"
            )
        }

        it("executes GD drawing, PNG/BMP/GIF/JPEG codecs, and SPL data structures & iterators") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_e2e_gd_spl_"))
            try {
                val php = """
                    <?php
                    ${'$'}img = imagecreatetruecolor(16, 16);
                    ${'$'}green = imagecolorallocate(${'$'}img, 20, 200, 40);
                    ${'$'}yellow = imagecolorallocate(${'$'}img, 240, 220, 10);
                    imagefilledrectangle(${'$'}img, 0, 0, 15, 15, ${'$'}green);
                    imagefilledrectangle(${'$'}img, 4, 4, 11, 11, ${'$'}yellow);
                    imagepng(${'$'}img, 'pic.png');
                    imagebmp(${'$'}img, 'pic.bmp');
                    imagegif(${'$'}img, 'pic.gif');
                    imagejpeg(${'$'}img, 'pic.jpg', 90);
                    ${'$'}pngInfo = getimagesize('pic.png');
                    ${'$'}jpgInfo = getimagesize('pic.jpg');
                    ${'$'}decoded = imagecreatefromstring(file_get_contents('pic.png'));
                    ${'$'}px = imagecolorsforindex(${'$'}decoded, imagecolorat(${'$'}decoded, 6, 6));
                    ${'$'}cropped = imagecrop(${'$'}decoded, ['x' => 4, 'y' => 4, 'width' => 8, 'height' => 8]);
                    imagedestroy(${'$'}img);

                    ${'$'}stack = new SplStack();
                    ${'$'}stack->push('a');
                    ${'$'}stack->push('b');
                    ${'$'}heap = new SplMinHeap();
                    ${'$'}heap->insert(30);
                    ${'$'}heap->insert(10);
                    ${'$'}heap->insert(20);
                    ${'$'}pq = new SplPriorityQueue();
                    ${'$'}pq->insert('low', 1);
                    ${'$'}pq->insert('high', 10);
                    ${'$'}rii = new RecursiveIteratorIterator(new RecursiveArrayIterator(['a' => 1, 'b' => [2, 3]]));
                    ${'$'}leaves = iterator_to_array(${'$'}rii, false);

                    echo implode('|', [
                        ${'$'}pngInfo[0] . 'x' . ${'$'}pngInfo[1] . ':' . ${'$'}pngInfo[2],
                        ${'$'}jpgInfo[2],
                        ${'$'}px['red'] . ',' . ${'$'}px['green'],
                        imagesx(${'$'}cropped) . 'x' . imagesy(${'$'}cropped),
                        implode(',', iterator_to_array(${'$'}stack, false)),
                        ${'$'}heap->extract() . ',' . ${'$'}heap->extract(),
                        ${'$'}pq->extract(),
                        implode(',', ${'$'}leaves),
                    ]);
                """.trimIndent()
                val results = KphpE2ETestSupport.runPhpAcrossTiers(source = php, cwd = tempDir)
                KphpE2ETestSupport.expectAllTiersOutput(
                    results,
                    "16x16:3|2|240,220|8x8|b,a|10,20|high|1,2,3"
                )
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}
