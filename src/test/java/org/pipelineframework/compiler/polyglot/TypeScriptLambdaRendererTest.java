package org.pipelineframework.compiler.polyglot;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.orchestrator.TransitionWorkerSignature;
import org.pipelineframework.orchestrator.release.PipelineReadQueriesDescriptor;

class TypeScriptLambdaRendererTest {

    private static final String WORKER_SECRET = "tpf-lambda-secret-0123456789abcdef";
    private static final String QUERY_SECRET = "q".repeat(40);

    private static final String PIPELINE_YAML = """
        version: 3
        appName: OrderLedger
        basePackage: com.example.order
        transport: LOCAL
        platform: COMPUTE
        types:
          OrderRequest:
            fields:
              - name: orderSeq
                type: int64
              - name: total
                type: decimal
          OrderItem:
            fields:
              - name: lineSeq
                type: int64
              - name: price
                type: decimal
          OrderSummary:
            fields:
              - name: count
                type: int32
              - name: total
                type: decimal
          Receipt:
            fields:
              - name: receiptId
                type: string
              - name: settledAmount
                type: decimal
        connectors:
          ledger-host:
            provider: polyglot.connector
            version: 1
            config:
              receiptReferenceKind: ledger.tx
              reconciliationSupported: true
        steps:
          - name: Validate Order
            cardinality: ONE_TO_ONE
            input: OrderRequest
            output: OrderRequest
          - name: Split Items
            cardinality: ONE_TO_MANY
            input: OrderRequest
            output: OrderItem
          - name: Reduce Items
            cardinality: MANY_TO_ONE
            input: OrderItem
            output: OrderSummary
          - name: Settle Order
            kind: command
            using: ledger-host
            operation: ledger.settle
            input: OrderSummary
            output: Receipt
        """;

    private static final String READ_QUERIES_SOURCE = """
        {
          "queries": [
            {
              "queryId": "list-orders",
              "methods": ["POST", "GET"],
              "summary": "List orders",
              "description": "Returns matching order summaries",
              "inputType": "OrderSummary",
              "outputType": "OrderSummary"
            },
            {
              "queryId": "find-order",
              "methods": ["POST"],
              "inputType": "OrderRequest",
              "outputType": "Receipt"
            }
          ]
        }
        """;

    @Test
    void generatesIsolatedLambdaAdaptersAndValidSchemaV1ReadQueries(@TempDir Path temp) throws Exception {
        Path yaml = temp.resolve("pipeline.yaml");
        Files.writeString(yaml, PIPELINE_YAML);
        Path rqSource = temp.resolve(TypeScriptReadQueryEmitter.DEFAULT_SOURCE_FILE);
        Files.writeString(rqSource, READ_QUERIES_SOURCE);

        Path out = temp.resolve("out");
        PolyglotCompiler.CompileResult result = PolyglotCompiler.compile(PolyglotCompiler.Target.TYPESCRIPT, yaml, out);

        assertTrue(Files.isRegularFile(out.resolve("lambda-runtime.ts")));
        assertTrue(Files.isRegularFile(out.resolve("lambda.ts")));
        assertTrue(Files.isRegularFile(out.resolve("bindings-hydrator.ts")));
        assertTrue(Files.isRegularFile(out.resolve("connector-lambda.ts")));
        assertTrue(Files.isRegularFile(out.resolve("read-query-middleware.ts")));
        assertTrue(Files.isRegularFile(out.resolve("read-lambda.ts")));
        assertTrue(Files.isRegularFile(out.resolve(PolyglotCompiler.READ_QUERIES_RELATIVE_PATH)));
        assertNotNull(result.contractVersion());

        // Pure business-function lambda.ts MUST NEVER import bindings-hydrator, connector-lambda, or read-query-middleware.
        String pureLambda = Files.readString(out.resolve("lambda.ts"));
        assertFalse(pureLambda.contains("bindings-hydrator"));
        assertFalse(pureLambda.contains("connector-lambda"));
        assertFalse(pureLambda.contains("read-query-middleware"));
        assertFalse(pureLambda.contains("node:http"));

        // Validate emitted META-INF/pipeline/read-queries.json matches schema v1 invariants.
        JsonObject rq = JsonParser.parseString(
            Files.readString(out.resolve(PolyglotCompiler.READ_QUERIES_RELATIVE_PATH))).getAsJsonObject();
        assertEquals(PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION, rq.get("schemaVersion").getAsInt());
        assertEquals("sha256:" + rq.get("descriptorHash").getAsString(), rq.get("descriptorVersion").getAsString());
        assertEquals(2, rq.getAsJsonArray("queries").size());
        // Sorted ascending by queryId.
        assertEquals("find-order", rq.getAsJsonArray("queries").get(0).getAsJsonObject().get("queryId").getAsString());
        assertEquals("list-orders", rq.getAsJsonArray("queries").get(1).getAsJsonObject().get("queryId").getAsString());
        assertEquals(
            List.of("GET", "POST"),
            rq.getAsJsonArray("queries").get(1).getAsJsonObject().getAsJsonArray("methods")
                .asList().stream().map(e -> e.getAsString()).toList());

        // Execute real Node 22+ tests directly against the generated TypeScript files.
        long nowSec = Instant.now().getEpochSecond();
        String nowIso = Instant.ofEpochSecond(nowSec).toString();
        String queryBody = "{\"count\":2,\"total\":\"19.99\"}";
        String querySig = signV1Query(QUERY_SECRET, "POST", "/app/queries/list-orders", "list-orders", "plat-1", Long.toString(nowSec), queryBody);
        String unaryBody = "{\"stepId\":\"validate-order\",\"stepIndex\":0,\"inputTypeId\":\"OrderRequest\",\"outputTypeId\":\"OrderRequest\",\"payload\":{\"orderSeq\":9007199254740993,\"total\":19.9900},\"context\":{}}";
        String unarySig = TransitionWorkerSignature.sign(
            WORKER_SECRET, "POST", "/tpf/functions/validate-order", nowIso, "nonce-1", unaryBody.getBytes(StandardCharsets.UTF_8));
        String splitBody = "{\"stepId\":\"split-items\",\"stepIndex\":1,\"inputTypeId\":\"OrderRequest\",\"outputTypeId\":\"OrderItem\",\"payload\":{\"orderSeq\":9007199254740993,\"total\":10.00},\"context\":{}}";
        String splitSig = TransitionWorkerSignature.sign(
            WORKER_SECRET, "POST", "/tpf/functions/split-items/stream", nowIso, "nonce-2", splitBody.getBytes(StandardCharsets.UTF_8));
        String reduceBody = "{\"event\":\"item\",\"payload\":{\"lineSeq\":100,\"price\":1.25}}\n{\"event\":\"complete\"}\n";
        String reduceSig = TransitionWorkerSignature.sign(
            WORKER_SECRET, "POST", "/tpf/functions/reduce-items/reduce", nowIso, "nonce-3",
            "STREAMING-NDJSON-V1".getBytes(StandardCharsets.UTF_8));
        String truncatedBody = "{\"event\":\"item\",\"payload\":{\"lineSeq\":100,\"price\":1.25}}\n";

        String manifestJson = "[{\"bindingId\":\"b1\",\"bindingMode\":\"SSM_SECRET_REF\",\"slotName\":\"db\",\"category\":\"postgres\",\"tier\":\"MANAGED\",\"principalRole\":\"app_query_ro\",\"credentialVersion\":1,\"ssmParameterArn\":\"arn:aws:ssm:us-east-2:123456789012:parameter/tpf/deps/s/e/db/app_query_ro/v1\",\"ssmParameterVersion\":\"1\"},{\"bindingId\":\"b2\",\"bindingMode\":\"IAM_GRANT\",\"slotName\":\"kv\",\"category\":\"dynamodb\",\"tier\":\"MANAGED\",\"principalRole\":\"app_rw\",\"credentialVersion\":1,\"iamPolicyArn\":\"arn:aws:iam::123456789012:policy/tpf/deps/s/e/kv/app_rw\"}]";
        String manifestDigest = "sha256:" + HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(manifestJson.getBytes(StandardCharsets.UTF_8)));

        Path runner = out.resolve("verify.mjs");
        Files.writeString(runner, """
            import assert from 'node:assert/strict';
            import { createFunctionLambdaHandler, assertPureFunctionEnvironment } from './lambda.ts';
            import { resolveMaxLogBytes, withBoundedLogs, DEFAULT_MAX_LOG_BYTES_PER_INVOKE } from './lambda-runtime.ts';
            import { hydrateRuntimeBindings } from './bindings-hydrator.ts';
            import { verifyQueryRequest } from './read-query-middleware.ts';
            import { createReadQueryLambdaHandler } from './read-lambda.ts';
            import { createConnectorLambdaHandler } from './connector-lambda.ts';

            // 1. Pure function environment forbids app secrets and dependency bindings.
            assert.throws(() => assertPureFunctionEnvironment({ TPF_DEPENDENCY_BINDINGS_JSON: '[]' }));
            assert.throws(() => assertPureFunctionEnvironment({ TPF_AWS_DURABLE_APP_SECRETS_PARAMETER_ARN: 'arn:aws:ssm:x' }));

            // 2. Lambda Function URL dispatch: ONE_TO_ONE, ONE_TO_MANY, MANY_TO_ONE, HMAC fail-closed.
            const fnHandler = createFunctionLambdaHandler({
              validateOrder: async (input) => {
                assert.equal(input.orderSeq, 9007199254740993n);
                assert.equal(input.total, '19.9900');
                return { orderSeq: input.orderSeq + 1n, total: '20.0000' };
              },
              async *splitItems(input) {
                yield { lineSeq: input.orderSeq, price: '5.00' };
                yield { lineSeq: input.orderSeq + 1n, price: '5.00' };
              },
              reduceItems: async (inputs) => {
                let count = 0;
                for await (const _item of inputs) count += 1;
                return { count, total: '1.25' };
              },
            }, {
              sharedSecret: %s,
              nowMs: () => %d * 1000,
              env: {},
            });

            // Bad HMAC -> 401
            const bad = await fnHandler({
              rawPath: '/tpf/functions/validate-order',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-worker-timestamp': %s, 'x-tpf-worker-nonce': 'n', 'x-tpf-worker-signature': 'deadbeef' },
              body: %s,
            });
            assert.equal(bad.statusCode, 401);

            // Unary exact int64 & decimal round-trip
            const ok = await fnHandler({
              rawPath: '/tpf/functions/validate-order',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-worker-timestamp': %s, 'x-tpf-worker-nonce': 'nonce-1', 'x-tpf-worker-signature': %s },
              body: %s,
            });
            assert.equal(ok.statusCode, 200);
            assert.match(ok.body, /"orderSeq":9007199254740994/);
            assert.match(ok.body, /"total":20\\.0000/);

            // ONE_TO_MANY NDJSON + complete sentinel
            const split = await fnHandler({
              rawPath: '/tpf/functions/split-items/stream',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-worker-timestamp': %s, 'x-tpf-worker-nonce': 'nonce-2', 'x-tpf-worker-signature': %s },
              body: %s,
            });
            assert.equal(split.statusCode, 200);
            assert.equal(split.headers['content-type'], 'application/x-ndjson');
            assert.ok(split.body.trim().endsWith('{"event":"complete"}'));

            // MANY_TO_ONE with complete sentinel succeeds; truncated stream fails closed
            const red = await fnHandler({
              rawPath: '/tpf/functions/reduce-items/reduce',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-worker-timestamp': %s, 'x-tpf-worker-nonce': 'nonce-3', 'x-tpf-worker-signature': %s },
              body: %s,
            });
            assert.equal(red.statusCode, 200);
            assert.equal(JSON.parse(red.body).payload.count, 1);

            const trunc = await fnHandler({
              rawPath: '/tpf/functions/reduce-items/reduce',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-worker-timestamp': %s, 'x-tpf-worker-nonce': 'nonce-3', 'x-tpf-worker-signature': %s },
              body: %s,
            });
            assert.equal(JSON.parse(trunc.body).status, 'ERROR');
            assert.equal(JSON.parse(trunc.body).code, 'TRUNCATED_STREAM');

            // 3. Log cap clamps to <= 64 KB/invoke and truncates stdout cleanly.
            assert.equal(resolveMaxLogBytes(undefined), DEFAULT_MAX_LOG_BYTES_PER_INVOKE);
            assert.equal(resolveMaxLogBytes('999999'), DEFAULT_MAX_LOG_BYTES_PER_INVOKE);
            assert.equal(resolveMaxLogBytes('512'), 512);
            const origWrite = process.stdout.write;
            let captured = '';
            process.stdout.write = (chunk) => { captured += chunk.toString(); return true; };
            try {
              await withBoundedLogs(64, async () => {
                process.stdout.write('A'.repeat(200));
                process.stdout.write('B'.repeat(200));
              });
            } finally {
              process.stdout.write = origWrite;
            }
            assert.ok(captured.startsWith('A'.repeat(64)));
            assert.ok(captured.includes('[tpf] log output truncated at 64 bytes'));
            assert.equal(captured.includes('B'), false);

            // 4. bindings-hydrator: S3 digest verified, SSM exact version enforced, read-only rejects worker/app-secrets.
            const fakeSsm = async (nameWithVer, withDecryption) => {
              assert.equal(withDecryption, true);
              const [arn, ver] = [nameWithVer.slice(0, nameWithVer.lastIndexOf(':')), nameWithVer.slice(nameWithVer.lastIndexOf(':') + 1)];
              return { Parameter: { ARN: arn, Type: 'SecureString', Version: Number(ver), Value: '{"user":"ro_user"}' } };
            };
            const hydrated = await hydrateRuntimeBindings({
              mode: 'read-only',
              env: {
                TPF_DEPENDENCY_BINDINGS_S3_URI: 's3://tpf-bucket/deps/manifest.json',
                TPF_DEPENDENCY_BINDINGS_S3_VERSION_ID: 'ver-1',
                TPF_DEPENDENCY_BINDINGS_DIGEST: %s,
              },
              ssmFetcher: fakeSsm,
              s3Fetcher: async () => Buffer.from(%s, 'utf8'),
            });
            assert.equal(hydrated.dependencies.length, 2);
            assert.equal(hydrated.dependencySecrets.db.user, 'ro_user');
            assert.equal(hydrated.dependencySecrets.kv, undefined);
            await assert.rejects(() => hydrateRuntimeBindings({
              mode: 'read-only',
              env: { TPF_AWS_DURABLE_WORKER_PARAMETER_ARN: 'arn:aws:ssm:us-east-2:123456789012:parameter/tpf/worker' },
            }));
            await assert.rejects(() => hydrateRuntimeBindings({
              mode: 'connector',
              env: {
                TPF_DEPENDENCY_BINDINGS_JSON: %s,
                TPF_DEPENDENCY_BINDINGS_DIGEST: 'sha256:' + '0'.repeat(64),
              },
            }));

            // 5. v1-query HMAC matches Java ReadQueryRequestSignatureVerifier byte-for-byte.
            const qOk = verifyQueryRequest(
              %s, 'POST', '/app/queries/list-orders',
              { 'x-tpf-platform-id': 'plat-1', 'x-tpf-timestamp': %s, 'x-tpf-query-id': 'list-orders', 'x-tpf-query-signature': %s },
              Buffer.from(%s, 'utf8'), %d, 300);
            assert.equal(qOk.ok, true);
            assert.equal(verifyQueryRequest(%s, 'POST', '/pipeline/worker/transitions/execute', {}, Buffer.alloc(0), %d, 300).statusCode, 404);
            assert.equal(verifyQueryRequest(%s, 'POST', '/app/queries/list-orders', {}, Buffer.alloc(16385), %d, 300).statusCode, 413);

            const readHandler = createReadQueryLambdaHandler({
              'list-orders': async () => ({ count: 2, total: '19.99' }),
              'find-order': async () => ({ big: 'x'.repeat(270_000) }),
            }, { signingKey: %s, nowEpochSeconds: () => %d, env: {} });
            const rOk = await readHandler({
              rawPath: '/app/queries/list-orders',
              requestContext: { http: { method: 'POST' } },
              headers: { 'x-tpf-platform-id': 'plat-1', 'x-tpf-timestamp': %s, 'x-tpf-query-id': 'list-orders', 'x-tpf-query-signature': %s },
              body: %s,
            });
            assert.equal(rOk.statusCode, 200);
            assert.equal(rOk.headers['cache-control'], 'no-store');
            assert.equal(typeof createConnectorLambdaHandler, 'function');
            console.log('ALL_NODE_LAMBDA_CHECKS_PASSED');
            """.formatted(
            jsStr(WORKER_SECRET), nowSec,
            jsStr(nowIso), jsStr(unaryBody),
            jsStr(nowIso), jsStr(unarySig), jsStr(unaryBody),
            jsStr(nowIso), jsStr(splitSig), jsStr(splitBody),
            jsStr(nowIso), jsStr(reduceSig), jsStr(reduceBody),
            jsStr(nowIso), jsStr(reduceSig), jsStr(truncatedBody),
            jsStr(manifestDigest), jsStr(manifestJson),
            jsStr(manifestJson),
            jsStr(QUERY_SECRET), jsStr(Long.toString(nowSec)), jsStr(querySig), jsStr(queryBody), nowSec,
            jsStr(QUERY_SECRET), nowSec,
            jsStr(QUERY_SECRET), nowSec,
            jsStr(QUERY_SECRET), nowSec,
            jsStr(nowIso), // placeholder replaced below
            jsStr(querySig), jsStr(queryBody))
            .replace(jsStr(nowIso) + ", 'x-tpf-query-id'", jsStr(Long.toString(nowSec)) + ", 'x-tpf-query-id'"));

        // Fix timestamp passed to readHandler (uses epoch seconds).
        String fixedRunner = Files.readString(runner)
            .replace("'x-tpf-platform-id': 'plat-1', 'x-tpf-timestamp': " + jsStr(nowIso) + ", 'x-tpf-query-id'",
                "'x-tpf-platform-id': 'plat-1', 'x-tpf-timestamp': " + jsStr(Long.toString(nowSec)) + ", 'x-tpf-query-id'");
        Files.writeString(runner, fixedRunner);

        ProcessBuilder pb = new ProcessBuilder("node", runner.toString());
        pb.directory(out.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        assertEquals(0, exit, "Node 22 Lambda check failed:\n" + output);
        assertTrue(output.contains("ALL_NODE_LAMBDA_CHECKS_PASSED"), output);
    }

    @Test
    void rejectsInvalidReadQueriesSpec() {
        var template = new org.pipelineframework.config.template.PipelineTemplateConfigLoader().load(
            writeTempYaml(PIPELINE_YAML));
        assertThrows(IllegalArgumentException.class,
            () -> TypeScriptReadQueryEmitter.emitFromJson(
                "{\"queries\":[{\"queryId\":\"BAD_ID\",\"methods\":[\"POST\"],\"inputType\":\"OrderSummary\",\"outputType\":\"OrderSummary\"}]}",
                template.typeModel()));
        assertThrows(IllegalArgumentException.class,
            () -> TypeScriptReadQueryEmitter.emitFromJson(
                "{\"queries\":[{\"queryId\":\"delete-order\",\"methods\":[\"DELETE\"],\"inputType\":\"OrderSummary\",\"outputType\":\"OrderSummary\"}]}",
                template.typeModel()));
        assertThrows(IllegalArgumentException.class,
            () -> TypeScriptReadQueryEmitter.emitFromJson(
                "{\"queries\":[{\"queryId\":\"missing-type\",\"methods\":[\"POST\"],\"inputType\":\"Nope\",\"outputType\":\"OrderSummary\"}]}",
                template.typeModel()));
    }

    private static Path writeTempYaml(String content) {
        try {
            Path p = Files.createTempFile("tpf-ts-rq-", ".yaml");
            Files.writeString(p, content);
            p.toFile().deleteOnExit();
            return p;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String signV1Query(
        String secret, String method, String path, String queryId, String platformId, String timestamp, String body
    ) throws Exception {
        String bodyHash = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        String canonical = "v1-query\n" + method + "\n" + path + "\n" + queryId + "\n"
            + platformId + "\n" + timestamp + "\n" + bodyHash;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "v1=" + HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    private static String jsStr(String value) {
        return "'" + value
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "\\r") + "'";
    }
}
