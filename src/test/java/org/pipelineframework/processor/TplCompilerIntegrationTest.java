/*
 * Copyright (c) 2026 Mariano Barcia
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.pipelineframework.processor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler;
import org.pipelineframework.config.template.PipelineTemplateConfigLoader;
import org.pipelineframework.processor.block.BlockDefinitionImporter;
import org.pipelineframework.processor.block.ImportedPipelineSources;
import org.pipelineframework.proto.PipelineContractGenerator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiler integration and golden equivalence tests for The Pipeline Language ({@code .tpl})
 * covering OB-1 (wire/IDL continuity), OB-9 (Polyglot TS/Python/PHP parity), and packaged
 * {@code .tpl} Block imports (ADR-0096).
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TplCompilerIntegrationTest {

    private static final String FULL_V3_YAML = """
        version: 3
        appName: InvoiceEngine
        basePackage: com.example.invoice
        transport: LOCAL
        platform: COMPUTE
        types:
          CurrencyCode:
            wraps: string
            allowedValues: [USD, EUR]
          MoneyAmount:
            alias: decimal
          ApprovedTag:
            fields:
              - name: code
                type: string
          RejectedTag:
            fields:
              - name: reason
                type: string
          DecisionOutcome:
            variants:
              approved: ApprovedTag
              rejected: RejectedTag
          InvoiceBatch:
            fields:
              - name: batchSeq
                type: int64
              - name: grossAmount
                type: decimal
              - name: currency
                type: CurrencyCode
              - name: memo
                type: string
                presence: optional
              - name: overrideNote
                type: string
                nullability: nullable
              - name: tags
                repeated: string
              - name: feeAmount
                type: MoneyAmount
              - name: decision
                type: DecisionOutcome
          InvoiceLine:
            fields:
              - name: lineSeq
                type: int64
              - name: amount
                type: decimal
          EnrichedLine:
            fields:
              - name: lineSeq
                type: int64
              - name: amount
                type: decimal
              - name: rateSource
                type: string
          BatchSummary:
            fields:
              - name: totalSeq
                type: int64
              - name: totalAmount
                type: decimal
              - name: lineCount
                type: int32
          PaymentReceipt:
            fields:
              - name: receiptId
                type: string
              - name: settledAmount
                type: decimal
        connectors:
          fx-api:
            provider: http.client
            version: 1
          ledger-host:
            provider: polyglot.connector
            version: 1
            config:
              receiptReferenceKind: ledger.tx
              reconciliationSupported: true
        steps:
          - name: Validate Batch
            cardinality: ONE_TO_ONE
            input: InvoiceBatch
            output: InvoiceBatch
          - name: Split Lines
            cardinality: ONE_TO_MANY
            input: InvoiceBatch
            output: InvoiceLine
          - name: Lookup Rate
            kind: query
            using: ledger-host
            operation: ledger.rate
            input: InvoiceLine
            output: EnrichedLine
          - name: Fetch Tax
            kind: query
            using: fx-api
            operation: http.get
            input: EnrichedLine
            output: EnrichedLine
          - name: Sum Lines
            cardinality: MANY_TO_ONE
            input: EnrichedLine
            output: BatchSummary
          - name: Post Settlement
            kind: command
            using: ledger-host
            operation: ledger.settle
            input: BatchSummary
            output: PaymentReceipt
        """;

    private static final String FULL_V3_TPL = """
        module com.example.invoice
        app "InvoiceEngine" via local on compute

        wrap CurrencyCode = string (allowedValues = ["USD", "EUR"])
        alias MoneyAmount = decimal

        record ApprovedTag
          code: string
        record RejectedTag
          reason: string
        union DecisionOutcome
          approved: ApprovedTag
          rejected: RejectedTag

        record InvoiceBatch
          batchSeq:     int64
          grossAmount:  decimal
          currency:     CurrencyCode
          memo?:        string
          overrideNote: string?
          tags:         list<string>
          feeAmount:    MoneyAmount
          decision:     DecisionOutcome
        record InvoiceLine
          lineSeq: int64
          amount:  decimal
        record EnrichedLine
          lineSeq:    int64
          amount:     decimal
          rateSource: string
        record BatchSummary
          totalSeq:    int64
          totalAmount: decimal
          lineCount:   int32
        record PaymentReceipt
          receiptId:     string
          settledAmount: decimal

        connector fx-api = http.client@1
        connector ledger-host = polyglot.connector@1 (
          receiptReferenceKind    = "ledger.tx",
          reconciliationSupported = true
        )

        pipeline of PaymentReceipt: main
          validate InvoiceBatch using validateBatch
          split InvoiceBatch using splitLines
          query InvoiceLine* using ledger-host.ledger.rate@1
            as "Lookup Rate"
          query EnrichedLine* using fx-api.http.get@1
            as "Fetch Tax"
          sum EnrichedLine* using sumLines
          command BatchSummary using ledger-host.ledger.settle@1
            as "Post Settlement"
        """;

    @Test
    void polyglotCompilerEmitsByteIdenticalContractManifestAndStubsAcrossTsPythonPhp(@TempDir Path temp) throws Exception {
        Path yamlPath = temp.resolve("yaml/pipeline.yaml");
        Path tplPath = temp.resolve("tpl/pipeline.tpl");
        Files.createDirectories(yamlPath.getParent());
        Files.createDirectories(tplPath.getParent());
        Files.writeString(yamlPath, FULL_V3_YAML);
        Files.writeString(tplPath, FULL_V3_TPL);

        for (PolyglotCompiler.Target target : PolyglotCompiler.Target.values()) {
            Path yamlOut = temp.resolve("out-yaml-" + target.id());
            Path tplOut = temp.resolve("out-tpl-" + target.id());

            PolyglotCompiler.CompileResult yamlRes = PolyglotCompiler.compile(target, yamlPath, yamlOut);
            PolyglotCompiler.CompileResult tplRes = PolyglotCompiler.compile(target, tplPath, tplOut);

            assertEquals(yamlRes.pipelineId(), tplRes.pipelineId(), "pipelineId mismatch for " + target);
            assertEquals(yamlRes.contractVersion(), tplRes.contractVersion(), "contractVersion mismatch for " + target);
            assertEquals(yamlRes.catalogFingerprint(), tplRes.catalogFingerprint(), "catalogFingerprint mismatch for " + target);

            assertEquals(
                Files.readString(yamlOut.resolve(PolyglotCompiler.CONTRACT_RELATIVE_PATH)),
                Files.readString(tplOut.resolve(PolyglotCompiler.CONTRACT_RELATIVE_PATH)),
                "pipeline-contract.json must be byte-identical between YAML and TPL for " + target);
            assertEquals(
                Files.readString(yamlOut.resolve(PolyglotCompiler.MANIFEST_RELATIVE_PATH)),
                Files.readString(tplOut.resolve(PolyglotCompiler.MANIFEST_RELATIVE_PATH)),
                "polyglot-manifest.json must be byte-identical between YAML and TPL for " + target);

            for (Path generated : yamlRes.generatedFiles()) {
                Path rel = yamlOut.relativize(generated);
                assertEquals(
                    Files.readString(yamlOut.resolve(rel)),
                    Files.readString(tplOut.resolve(rel)),
                    "Generated polyglot file '" + rel + "' must be byte-identical for " + target);
            }
        }
    }

    @Test
    void pipelineContractGeneratorReusesCommittedIdlLockfileAcrossYamlToTplMigration(@TempDir Path temp) throws Exception {
        for (String basename : List.of("pipeline", "orders")) {
            Path caseDir = temp.resolve(basename);
            Path moduleDir = caseDir.resolve("module");
            Path configDir = moduleDir.resolve("config");
            Files.createDirectories(configDir);

            Path yamlConfig = configDir.resolve(basename + ".yaml");
            Files.writeString(yamlConfig, FULL_V3_YAML);

            Path yamlProtoOut = caseDir.resolve("proto-yaml");
            Path yamlJavaOut = caseDir.resolve("java-yaml");
            String prevBootstrap = System.setProperty("pipeline.idl.bootstrap", "true");
            try {
                new org.pipelineframework.proto.PipelineProtoGenerator().generate(moduleDir, yamlConfig, yamlProtoOut);
            } finally {
                if (prevBootstrap == null) {
                    System.clearProperty("pipeline.idl.bootstrap");
                } else {
                    System.setProperty("pipeline.idl.bootstrap", prevBootstrap);
                }
            }
            Path committedIdl = configDir.resolve(basename + ".idl.json");
            assertTrue(Files.isRegularFile(committedIdl), "Expected bootstrapped " + basename + ".idl.json");
            String originalIdlBytes = Files.readString(committedIdl);
            new org.pipelineframework.proto.PipelineJavaDomainGenerator()
                .generate(moduleDir, java.util.Optional.of(yamlConfig), java.util.Optional.of(yamlJavaOut));

            Files.delete(yamlConfig);
            Path tplConfig = configDir.resolve(basename + ".tpl");
            Files.writeString(tplConfig, FULL_V3_TPL);

            Path tplProtoOut = caseDir.resolve("proto-tpl");
            Path tplJavaOut = caseDir.resolve("java-tpl");
            new org.pipelineframework.proto.PipelineProtoGenerator().generate(moduleDir, tplConfig, tplProtoOut);
            new org.pipelineframework.proto.PipelineJavaDomainGenerator()
                .generate(moduleDir, java.util.Optional.of(tplConfig), java.util.Optional.of(tplJavaOut));

            assertEquals(originalIdlBytes, Files.readString(committedIdl),
                "IDL lockfile must remain unchanged for basename '" + basename + "'");
            assertEquals(
                Files.readString(yamlProtoOut.resolve("pipeline-types.proto")),
                Files.readString(tplProtoOut.resolve("pipeline-types.proto")),
                "Generated pipeline-types.proto must be byte-identical after migrating " + basename + ".yaml -> " + basename + ".tpl");
            assertEquals(
                Files.readString(yamlJavaOut.resolve("com/example/invoice/domain/InvoiceBatch.java")),
                Files.readString(tplJavaOut.resolve("com/example/invoice/domain/InvoiceBatch.java")),
                "Generated Java domain record must be byte-identical after migrating " + basename + ".yaml -> " + basename + ".tpl");

            if ("pipeline".equals(basename)) {
                Path combinedOut = caseDir.resolve("combined-proto");
                PipelineContractGenerator.generate(moduleDir, null, combinedOut);
                assertTrue(Files.isRegularFile(combinedOut.resolve("pipeline-types.proto")));
            }
        }
    }

    @Test
    void blockDefinitionImporterLinksPackagedTplBlockIntoTplApplication(@TempDir Path temp) throws Exception {
        Path blockRoot = temp.resolve("block-pkg");
        Path metaInf = blockRoot.resolve("META-INF/pipeline");
        Files.createDirectories(metaInf);

        String blockTpl = """
            record RawText
              content: string
            record CleanText
              normalized: string

            pipeline of CleanText: normalize-text
              normalize RawText using com.example.blocks.NormalizeTextService
                as "Normalize Text"
            """;
        Files.writeString(metaInf.resolve("normalize.tpl"), blockTpl);
        Files.writeString(metaInf.resolve("blocks.json"), """
            {
              "schemaVersion": 1,
              "namespace": "com.example.blocks",
              "artifact": {
                "groupId": "com.example",
                "artifactId": "text-blocks",
                "version": "1.0.0"
              },
              "definitions": [
                {
                  "name": "normalize-text",
                  "resource": "META-INF/pipeline/normalize.tpl"
                }
              ]
            }
            """);

        Path appTpl = temp.resolve("app/pipeline.tpl");
        Files.createDirectories(appTpl.getParent());
        Files.writeString(appTpl, """
            module com.example.app
            app "TextApp" via local on compute

            use block com.example.blocks/normalize-text as norm

            record FinalDoc
              summary: string

            pipeline of FinalDoc: main
              pipeline RawText using norm
                as "Run Normalize Block"
              summarize CleanText using com.example.app.SummarizeService
                as "Summarize"
            """);

        BlockDefinitionImporter importer = new BlockDefinitionImporter(
            Thread.currentThread().getContextClassLoader(),
            List.of(metaInf.resolve("blocks.json").toUri().toURL()));

        try (ImportedPipelineSources imported = importer.importInto(appTpl)) {
            assertEquals(1, imported.definitions().size());
            assertEquals("com.example.blocks/normalize-text", imported.definitions().get(0).qualifiedId());

            var loaded = new PipelineTemplateConfigLoader().load(imported.configPath());
            assertTrue(loaded.typeModel().definitions().containsKey("RawText"));
            assertTrue(loaded.typeModel().definitions().containsKey("CleanText"));
            assertEquals(java.util.Optional.of("com.example.blocks/normalize-text"),
                loaded.steps().get(0).pipelineReference());
        }
    }
}
