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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler;
import org.pipelineframework.config.expression.InlineAwaitProjectorContract;
import org.pipelineframework.config.expression.InlineStepContract;
import org.pipelineframework.config.parallel.ParallelForkJoinContract;
import org.pipelineframework.config.pipeline.PipelineYamlConfig;
import org.pipelineframework.config.pipeline.PipelineYamlConfigLoader;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateConfigLoader;
import org.pipelineframework.config.template.PipelineTemplateRemoteTarget;
import org.pipelineframework.config.template.PipelineTemplateStepExecution;
import org.pipelineframework.connector.ConnectorBindingName;
import org.pipelineframework.connector.ConnectorOperationCallbackDescriptor;
import org.pipelineframework.connector.ConnectorOperationIdentity;
import org.pipelineframework.connector.ConnectorOperationKind;
import org.pipelineframework.connector.ConnectorOperationTypeContract;
import org.pipelineframework.connector.ConnectorProviderId;
import org.pipelineframework.processor.composition.PipelineReference;
import org.pipelineframework.processor.ir.ConnectorOperationSelection;
import org.pipelineframework.processor.ir.DeferredCompletionSelection;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.PipelineTransport;
import org.pipelineframework.processor.ir.StepDefinition;
import org.pipelineframework.processor.ir.StepKind;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.ir.TypeMapping;
import org.pipelineframework.processor.mapping.ParallelJoinPlacementValidator;
import org.pipelineframework.processor.mapping.PipelineRuntimeMapping;
import org.pipelineframework.processor.mapping.PipelineRuntimeMappingResolution;
import org.pipelineframework.processor.parser.ParsedPipelineDefinitionCatalog;
import org.pipelineframework.processor.parser.StepDefinitionParser;
import org.pipelineframework.processor.phase.ModelExtractionPhase;
import org.pipelineframework.processor.phase.PipelineRuntimeMappingPhase;
import org.pipelineframework.processor.phase.PipelineTargetResolutionPhase;
import org.pipelineframework.processor.renderer.CommandClientStepRenderer;
import org.pipelineframework.processor.renderer.GenerationContext;
import org.pipelineframework.processor.renderer.InlineAwaitProjectorRenderer;
import org.pipelineframework.processor.renderer.ParallelJoinStepRenderer;
import org.pipelineframework.processor.renderer.PureExpressionStepRenderer;
import org.pipelineframework.processor.util.ClientStepClassNames;
import org.pipelineframework.processor.util.PipelineContractMetadataGenerator;

import static org.junit.jupiter.api.Assertions.*;

class TplSlices2And3CompilerTest {

    @TempDir
    Path tempDir;

    @Test
    void rendersPureExpressionStepsAndInlineAwaitProjector() throws Exception {
        String tpl = """
            module com.example.orders
            app "Orders" via local on compute

            record OrderIn
              orderId: string
              total: decimal
              qty: int64
              note?: string
            record OrderCalc
              orderId: string
              unitPrice: decimal
              noteLabel: string
            record PendingReview
              orderId: string
            record ReviewAnswer
              approved: bool
              reviewer?: string
            record Approved
              orderId: string
              reviewer: string
            record Rejected
              orderId: string
              reason: string
            union ReviewDecision
              approved: Approved
              rejected: Rejected

            pipeline of ReviewDecision: main
              guard OrderIn (
                when = input.total > 0.00 && input.qty > 0,
                code = "BAD_ORDER",
                reason = concat("invalid order ", input.orderId)
              ) as "Validate order"
              calculate OrderIn as "Calculate unit price": OrderCalc (
                orderId = input.orderId,
                unitPrice = round(input.total / input.qty, 2, HALF_UP),
                noteLabel = input.note ?? "none"
              )
              request OrderCalc using RequestReviewService as "Review order"
                await PendingReview (
                  timeout = 1h,
                  transport = interactionApi,
                  correlation = interactionId,
                  completion = ReviewAnswer using when (
                    answer.approved: approved (
                      orderId = pending.orderId,
                      reviewer = answer.reviewer ?? "system"
                    ),
                    otherwise: rejected (
                      orderId = pending.orderId,
                      reason = "declined"
                    )
                  )
                )
            """;

        Path tplPath = tempDir.resolve("pipeline.tpl");
        Files.writeString(tplPath, tpl);

        PipelineTemplateConfig template = new PipelineTemplateConfigLoader().load(tplPath);
        PipelineYamlConfig yaml = new PipelineYamlConfigLoader().load(tplPath);
        List<StepDefinition> stepDefs = new StepDefinitionParser().parseStepDefinitions(tplPath);

        assertEquals(3, stepDefs.size());
        assertEquals(StepKind.EXPRESSION, stepDefs.get(0).kind());
        assertEquals(StepKind.EXPRESSION, stepDefs.get(1).kind());
        assertTrue(stepDefs.get(2).deferredCompletion().orElseThrow()
            .completion().orElseThrow().inlineProjector().isPresent());

        Path outDir = tempDir.resolve("gen");
        GenerationContext ctx = new GenerationContext(
            null, null, null, outDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null,
            PipelineTransport.LOCAL, "com.example.orders", null, true, Optional.of(template.typeModel()));

        // Render guard step
        InlineStepContract guardContract = yaml.steps().get(0).inlineExpression().orElseThrow();
        PipelineStepModel guardModel = new PipelineStepModel.Builder()
            .serviceName("ValidateOrder")
            .generatedName("ValidateOrder")
            .servicePackage("com.example.orders")
            .serviceClassName(ClassName.get("com.example.orders.pipeline", "ValidateOrderExpressionStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.orders.domain", "OrderIn"), "OrderIn"))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.orders.domain", "OrderIn"), "OrderIn"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .inlineExpression(Optional.of(guardContract))
            .build();
        new PureExpressionStepRenderer().render(guardModel, ctx);
        String guardJava = Files.readString(outDir.resolve("com/example/orders/pipeline/ValidateOrderExpressionStep.java"));
        assertTrue(guardJava.contains("NonRetryableException"), guardJava);
        assertTrue(guardJava.contains("ArithmeticException"), guardJava);
        assertTrue(guardJava.contains("BAD_ORDER"), guardJava);
        assertTrue(guardJava.contains("shouldRetry"), guardJava);

        // Render project step
        InlineStepContract projectContract = yaml.steps().get(1).inlineExpression().orElseThrow();
        PipelineStepModel projectModel = new PipelineStepModel.Builder()
            .serviceName("CalculateUnitPrice")
            .generatedName("CalculateUnitPrice")
            .servicePackage("com.example.orders")
            .serviceClassName(ClassName.get("com.example.orders.pipeline", "CalculateUnitPriceExpressionStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.orders.domain", "OrderIn"), "OrderIn"))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.orders.domain", "OrderCalc"), "OrderCalc"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .inlineExpression(Optional.of(projectContract))
            .build();
        new PureExpressionStepRenderer().render(projectModel, ctx);
        String projectJava = Files.readString(outDir.resolve("com/example/orders/pipeline/CalculateUnitPriceExpressionStep.java"));
        assertTrue(projectJava.contains(".divide("), projectJava);
        assertTrue(projectJava.contains("RoundingMode.HALF_UP"), projectJava);
        assertTrue(projectJava.contains(".asOptional().orElseGet("), projectJava);

        // Render inline await completion projector
        InlineAwaitProjectorContract projContract = yaml.steps().get(2).awaitConfig()
            .completion().orElseThrow().inlineProjector().orElseThrow();
        ClassName projClass = InlineAwaitProjectorRenderer.classNameFor("com.example.orders", "Review order");
        new InlineAwaitProjectorRenderer().render(
            projClass,
            projContract,
            ClassName.get("com.example.orders.domain", "PendingReview"),
            ClassName.get("com.example.orders.domain", "ReviewAnswer"),
            ClassName.get("com.example.orders.domain", "ReviewDecision"),
            ctx);
        String projJava = Files.readString(outDir.resolve("com/example/orders/pipeline/ReviewOrderInlineAwaitProjector.java"));
        assertTrue(projJava.contains("implements AwaitCompletionProjector<PendingReview, ReviewAnswer, ReviewDecision>"), projJava);
        assertTrue(projJava.contains("new ReviewDecision.Approved("), projJava);
        assertTrue(projJava.contains("new ReviewDecision.Rejected("), projJava);
    }

    @Test
    void rendersReactiveParallelJoinStepAndValidatesOb8Placement() throws Exception {
        String tpl = """
            module com.example.allset
            app "AllSet" via local on compute

            record FeatureReq
              repo: string
              featureKey: string
            record SpecInfo
              title: string
            record BranchInfo
              branch: string
            record Brief
              title: string
              branch: string

            pipeline of Brief: main
              parallel FeatureReq
                spec of SpecInfo: project: SpecInfo (title = concat("Spec: ", input.featureKey))
                branch of BranchInfo: project: BranchInfo (branch = concat("feat/", input.featureKey))
              join FeatureContext as "Fetch context"
              assemble FeatureContext as "Assemble brief": Brief (
                title = input.spec.title,
                branch = input.branch.branch
              )
            """;

        Path tplPath = tempDir.resolve("par.tpl");
        Files.writeString(tplPath, tpl);

        PipelineTemplateConfig template = new PipelineTemplateConfigLoader().load(tplPath);
        PipelineYamlConfig yaml = new PipelineYamlConfigLoader().load(tplPath);
        List<StepDefinition> stepDefs = new StepDefinitionParser().parseStepDefinitions(tplPath);

        assertEquals(2, stepDefs.size());
        assertEquals(StepKind.PARALLEL, stepDefs.get(0).kind());
        ParallelForkJoinContract parContract = yaml.steps().get(0).parallel().orElseThrow();
        assertTrue(parContract.syntheticJoin());

        Path outDir = tempDir.resolve("par-gen");
        GenerationContext ctx = new GenerationContext(
            null, null, null, outDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null,
            PipelineTransport.LOCAL, "com.example.allset", null, true, Optional.of(template.typeModel()));

        PipelineStepModel parModel = new PipelineStepModel.Builder()
            .serviceName("FetchContext")
            .generatedName("FetchContext")
            .servicePackage("com.example.allset")
            .serviceClassName(ClassName.get("com.example.allset.pipeline", "FetchContextParallelJoinStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.allset.domain", "FeatureReq"), "FeatureReq"))
            .outputMapping(TypeMapping.canonical(
                ClassName.get("com.example.allset.domain", parContract.joinTypeName()), parContract.joinTypeName()))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.PARALLEL_JOIN_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .parallelContract(Optional.of(parContract))
            .build();

        new ParallelJoinStepRenderer().render(parModel, ctx);
        String parJava = Files.readString(outDir.resolve("com/example/allset/pipeline/FetchContextParallelJoinStep.java"));
        assertTrue(parJava.contains("ParallelJoinSupport.combineAll("), parJava);
        assertFalse(parJava.contains(".await().indefinitely()"), "Generated parallel step must remain reactive-first");

        PipelineStepModel nextModel = new PipelineStepModel.Builder()
            .serviceName("AssembleBrief")
            .generatedName("AssembleBrief")
            .servicePackage("com.example.allset")
            .serviceClassName(ClassName.get("com.example.allset.pipeline", "AssembleBriefExpressionStep"))
            .inputMapping(TypeMapping.canonical(
                ClassName.get("com.example.allset.domain", parContract.joinTypeName()), parContract.joinTypeName()))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.allset.domain", "Brief"), "Brief"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .build();

        // OB-8: Splitting an arm across modules must fail!
        String armStepName = parContract.arms().get(0).steps().get(0).get("name").toString();
        PipelineRuntimeMapping splitArmMapping = new PipelineRuntimeMapping(
            PipelineRuntimeMapping.Layout.MODULAR,
            PipelineRuntimeMapping.Validation.STRICT,
            PipelineRuntimeMapping.Defaults.defaultValues(),
            Map.of(), Map.of(),
            Map.of("Fetch context", "mod-a", armStepName, "mod-b"),
            Map.of());
        PipelineRuntimeMappingResolution splitRes = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "mod-a", nextModel, "mod-a"), Map.of(), Map.of(), List.of(), List.of(), Set.of("mod-a", "mod-b"));
        IllegalStateException splitEx = assertThrows(IllegalStateException.class,
            () -> ParallelJoinPlacementValidator.validate(List.of(parModel, nextModel), splitArmMapping, splitRes));
        assertTrue(splitEx.getMessage().contains("cannot split arm"), splitEx.getMessage());

        // OB-8: Synthetic join crossing into another module must fail!
        PipelineRuntimeMapping crossSegMapping = new PipelineRuntimeMapping(
            PipelineRuntimeMapping.Layout.MODULAR,
            PipelineRuntimeMapping.Validation.STRICT,
            PipelineRuntimeMapping.Defaults.defaultValues(),
            Map.of(), Map.of(),
            Map.of("Fetch context", "mod-a", "Assemble brief", "mod-b"),
            Map.of());
        PipelineRuntimeMappingResolution crossRes = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "mod-a", nextModel, "mod-b"), Map.of(), Map.of(), List.of(), List.of(), Set.of("mod-a", "mod-b"));
        IllegalStateException crossEx = assertThrows(IllegalStateException.class,
            () -> ParallelJoinPlacementValidator.validate(List.of(parModel, nextModel), crossSegMapping, crossRes));
        assertTrue(crossEx.getMessage().contains("Synthetic parallel join record"), crossEx.getMessage());

        // Same-segment placement passes cleanly!
        PipelineRuntimeMapping sameSegMapping = new PipelineRuntimeMapping(
            PipelineRuntimeMapping.Layout.MONOLITH,
            PipelineRuntimeMapping.Validation.STRICT,
            PipelineRuntimeMapping.Defaults.defaultValues(),
            Map.of(), Map.of(),
            Map.of("Fetch context", "app", "Assemble brief", "app"),
            Map.of());
        PipelineRuntimeMappingResolution sameRes = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "app", nextModel, "app"), Map.of(), Map.of(), List.of(), List.of(), Set.of("app"));
        assertDoesNotThrow(() -> ParallelJoinPlacementValidator.validate(List.of(parModel, nextModel), sameSegMapping, sameRes));
    }

    @Test
    void polyglotCompilerClassifiesExpressionsAndParAsEngineAndEmitsArmStubs() throws Exception {
        String tpl = """
            module com.example.polyglot
            app "PolyglotParExpr" via rest on compute

            connector github = polyglot.connector@1

            record OrderReq
              orderId: string
              amount: decimal
            record SpecOut
              title: string
            record ScoreOut
              score: int32
            record Summary
              orderId: string
              title: string
              score: int32

            pipeline of Summary: main
              guard OrderReq (
                when = input.amount > 0.00,
                code = "NON_POSITIVE",
                reason = "amount must be positive"
              ) as "Check positive"
              parallel OrderReq
                spec of SpecOut: query using github.readSpec@1
                score of ScoreOut: score using scoreOrder as "Score order"
              join ParallelContext as "Fetch in parallel"
              assemble ParallelContext as "Project summary": Summary (
                orderId = input.spec.title,
                title = input.spec.title,
                score = input.score.score
              )
            """;

        Path tplPath = tempDir.resolve("polyglot.tpl");
        Files.writeString(tplPath, tpl);

        for (PolyglotCompiler.Target target : PolyglotCompiler.Target.values()) {
            Path outDir = tempDir.resolve("out-" + target.id());
            PolyglotCompiler.compile(target, tplPath, outDir);

            JsonObject contract = JsonParser.parseString(
                Files.readString(outDir.resolve(PolyglotCompiler.CONTRACT_RELATIVE_PATH))).getAsJsonObject();
            JsonArray cSteps = contract.getAsJsonArray("steps");
            assertEquals(3, cSteps.size());
            assertEquals("expression", cSteps.get(0).getAsJsonObject().get("kind").getAsString());
            assertTrue(cSteps.get(0).getAsJsonObject().has("inlineExpression"));
            assertEquals("parallel", cSteps.get(1).getAsJsonObject().get("kind").getAsString());
            assertTrue(cSteps.get(1).getAsJsonObject().has("parallel"));
            assertEquals("expression", cSteps.get(2).getAsJsonObject().get("kind").getAsString());

            JsonObject manifest = JsonParser.parseString(
                Files.readString(outDir.resolve(PolyglotCompiler.MANIFEST_RELATIVE_PATH))).getAsJsonObject();
            JsonArray mSteps = manifest.getAsJsonArray("steps");
            assertEquals("engine", mSteps.get(0).getAsJsonObject().get("host").getAsString());
            assertFalse(mSteps.get(0).getAsJsonObject().has("endpointPath"));
            assertEquals("engine", mSteps.get(1).getAsJsonObject().get("host").getAsString());
            assertEquals("engine", mSteps.get(2).getAsJsonObject().get("host").getAsString());

            String hostFile = switch (target) {
                case TYPESCRIPT -> Files.readString(outDir.resolve("host.ts"));
                case PYTHON -> Files.readString(outDir.resolve("host.py"));
                case PHP -> Files.readString(outDir.resolve("host.php"));
            };
            // Pure expression steps must NOT become foreign HTTP endpoints!
            assertFalse(hostFile.contains("check-positive"), "Guard step must run in-engine for " + target);
            assertFalse(hostFile.contains("project-summary"), "Project step must run in-engine for " + target);
            // Foreign function & polyglot.connector query inside parallel arms MUST be exposed on the foreign host!
            assertTrue(hostFile.contains("/tpf/functions/score-order"), "Foreign arm function missing for " + target);
            assertTrue(hostFile.contains("/tpf/connector/query/readSpec"), "Polyglot connector query arm missing for " + target);
        }
    }

    @Test
    void commandCallbackWithInlineProjectorEmitsProjectorClassAndCompilesAllGeneratedJavaWithJavac() throws Exception {
        String tpl = """
            module com.example.compiled
            app "CompiledSlices" via local on compute

            record FeatureReq
              repo: string
              featureKey: string
              score: decimal
              note?: string
            record SpecInfo
              title: string
            record BranchInfo
              branch: string
            record Brief
              title: string
              branch: string
              label: string
            record CallbackAnswer
              approved: bool
              reason?: string
            record FinalReceipt
              title: string
              status: string

            pipeline of Brief: main
              guard FeatureReq (
                when = input.score > 0.00,
                code = "BAD_SCORE",
                reason = concat("invalid ", input.featureKey)
              ) as "Validate request"
              parallel FeatureReq
                spec of SpecInfo: project: SpecInfo (title = concat("Spec: ", input.featureKey))
                branch of BranchInfo: fetch using com.example.compiled.service.FetchBranchService
              join FeatureContext as "Fetch context"
              assemble FeatureContext as "Assemble brief": Brief (
                title = input.spec.title,
                branch = input.branch.branch,
                label = "ready"
              )
            """;

        Path tplPath = tempDir.resolve("compiled.tpl");
        Files.writeString(tplPath, tpl);

        PipelineTemplateConfig template = new PipelineTemplateConfigLoader().load(tplPath);
        List<StepDefinition> stepDefs = new StepDefinitionParser().parseStepDefinitions(tplPath);
        assertEquals(3, stepDefs.size());

        // Run real ModelExtractionPhase over the parsed StepDefinitions.
        PipelineCompilationContext extractionCtx = new PipelineCompilationContext(null, null);
        extractionCtx.setPipelineTemplateConfig(template);
        extractionCtx.setStepDefinitions(stepDefs);
        extractionCtx.setParsedPipelineDefinitionCatalog(new ParsedPipelineDefinitionCatalog(stepDefs, Map.of()));
        extractionCtx.setTransportMode(PipelineTransport.LOCAL);
        new ModelExtractionPhase().execute(extractionCtx);

        List<PipelineStepModel> extracted = extractionCtx.getStepModels();
        assertEquals(3, extracted.size());
        PipelineStepModel guardModel = extracted.get(0);
        PipelineStepModel parModel = extracted.get(1);
        PipelineStepModel projectModel = extracted.get(2);
        ParallelForkJoinContract parContract = parModel.parallelContract().orElseThrow();

        Path genDir = tempDir.resolve("javac-src");
        Files.createDirectories(genDir);
        GenerationContext renderCtx = new GenerationContext(
            null, null, null, genDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null,
            PipelineTransport.LOCAL, "com.example.compiled", null, true, Optional.of(template.typeModel()));

        new PureExpressionStepRenderer().render(guardModel, renderCtx);
        new ParallelJoinStepRenderer().render(parModel, renderCtx);
        new PureExpressionStepRenderer().render(projectModel, renderCtx);

        // CR #6: Set connectorOperationSelection on commandCallbackModel so javac compiles the production
        // CommandDescriptor.nativeCommand(...) dispatch path alongside the inline projector!
        InlineAwaitProjectorContract callbackProjectorContract = InlineAwaitProjectorContract.of(
            "req",
            "ans",
            "FeatureReq",
            "CallbackAnswer",
            "FinalReceipt",
            new org.pipelineframework.config.expression.PureExpr.RecordConstruct(
                "FinalReceipt",
                Map.of(
                    "title", new org.pipelineframework.config.expression.PureExpr.FieldAccess(
                        new org.pipelineframework.config.expression.PureExpr.VarRef("req"), "featureKey"),
                    "status", new org.pipelineframework.config.expression.PureExpr.Coalesce(
                        new org.pipelineframework.config.expression.PureExpr.FieldAccess(
                            new org.pipelineframework.config.expression.PureExpr.VarRef("ans"), "reason"),
                        new org.pipelineframework.config.expression.PureExpr.StringLit("ok")))));
        ClassName callbackProjectorClass = InlineAwaitProjectorRenderer.classNameFor("com.example.compiled", "DispatchApproval");
        ConnectorOperationSelection opSelection = new ConnectorOperationSelection(
            new PipelineReference("$root"),
            "DispatchApproval",
            "DispatchApprovalService",
            ConnectorBindingName.of("approval"),
            new ConnectorOperationIdentity(ConnectorProviderId.of("demo.provider"), "dispatch", ConnectorOperationKind.COMMAND, 1),
            1,
            Map.of(),
            Optional.empty(),
            Optional.of(new ConnectorOperationSelection.CommandSelection(
                ClassName.get("com.example.compiled.domain", "StubCommandIdGenerator"),
                org.pipelineframework.command.CommandDuplicatePolicy.FAIL,
                new org.pipelineframework.connector.CommandPolicy(
                    false, false, false, Optional.empty(), Optional.empty(), false))));
        DeferredCompletionSelection.ResolvedConnectorCallback resolvedCallback =
            new DeferredCompletionSelection.ResolvedConnectorCallback(
                new ConnectorOperationCallbackDescriptor(
                    "completed",
                    new ConnectorOperationTypeContract("CallbackAnswer", Optional.empty()),
                    true),
                opSelection,
                ClassName.get("com.example.compiled.domain", "StubEndpointResolver"),
                ClassName.get("com.example.compiled.domain", "StubAuthenticator"));
        DeferredCompletionSelection callbackCompletion = new DeferredCompletionSelection(
            ClassName.get("com.example.compiled.domain", "FinalReceipt"),
            "FinalReceipt",
            Optional.of("CallbackAnswer"),
            Duration.ofMinutes(5),
            List.of(),
            "signedResumeToken",
            "",
            Map.of(),
            Optional.of(ClassName.get("com.example.compiled.domain", "CallbackAnswer")),
            Optional.of(callbackProjectorClass),
            Optional.of(resolvedCallback),
            false)
            .withInlineProjector(Optional.of(callbackProjectorContract));
        PipelineStepModel commandCallbackModel = new PipelineStepModel.Builder()
            .serviceName("DispatchApprovalService")
            .generatedName("DispatchApprovalService")
            .servicePackage("com.example.compiled")
            .serviceClassName(ClassName.get("org.pipelineframework.command", "CommandStepDescriptor"))
            .connectorOperationSelection(Optional.of(opSelection))
            .deferredCompletionSelection(Optional.of(callbackCompletion))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.compiled.domain", "FeatureReq"), "FeatureReq"))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.compiled.domain", "SpecInfo"), "SpecInfo"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.COMMAND_CLIENT_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .cacheKeyGenerator(ClassName.get("com.example.compiled.domain", "StubCommandIdGenerator"))
            .build();
        new CommandClientStepRenderer().renderWithDescriptorMetadata(commandCallbackModel, renderCtx);

        Path callbackCmdFile = genDir.resolve("com/example/compiled/pipeline/DispatchApprovalCommandClientStep.java");
        Path callbackProjFile = genDir.resolve("com/example/compiled/pipeline/DispatchApprovalInlineAwaitProjector.java");
        assertTrue(Files.exists(callbackCmdFile), "CommandClientStep must be generated");
        assertTrue(Files.readString(callbackCmdFile).contains("CommandDescriptor.nativeCommand("),
            "CommandClientStep must exercise production nativeCommand dispatch path");
        assertTrue(Files.exists(callbackProjFile), "Inline projector for callback Command step must be generated");

        // Write real domain records, arm service bean, and compile-only API stubs (without depending on runtime)
        // so javac compiles the guard, join, projection, native callback client, AND inline projector together.
        Map<String, String> supportSources = new LinkedHashMap<>();
        supportSources.put("com/example/compiled/domain/FeatureReq.java",
            "package com.example.compiled.domain;\n"
                + "import java.math.BigDecimal;\n"
                + "import org.pipelineframework.type.CanonicalFieldValue;\n"
                + "public record FeatureReq(String repo, String featureKey, BigDecimal score, CanonicalFieldValue<String> note) {}\n");
        supportSources.put("com/example/compiled/domain/SpecInfo.java",
            "package com.example.compiled.domain; public record SpecInfo(String title) {}\n");
        supportSources.put("com/example/compiled/domain/BranchInfo.java",
            "package com.example.compiled.domain; public record BranchInfo(String branch) {}\n");
        supportSources.put("com/example/compiled/domain/" + parContract.joinTypeName() + ".java",
            "package com.example.compiled.domain; public record " + parContract.joinTypeName()
                + "(SpecInfo spec, BranchInfo branch) {}\n");
        supportSources.put("com/example/compiled/domain/Brief.java",
            "package com.example.compiled.domain; public record Brief(String title, String branch, String label) {}\n");
        supportSources.put("com/example/compiled/domain/CallbackAnswer.java",
            "package com.example.compiled.domain;\n"
                + "import org.pipelineframework.type.CanonicalFieldValue;\n"
                + "public record CallbackAnswer(boolean approved, CanonicalFieldValue<String> reason) {}\n");
        supportSources.put("com/example/compiled/domain/FinalReceipt.java",
            "package com.example.compiled.domain; public record FinalReceipt(String title, String status) {}\n");
        supportSources.put("com/example/compiled/domain/StubEndpointResolver.java",
            "package com.example.compiled.domain; public class StubEndpointResolver {}\n");
        supportSources.put("com/example/compiled/domain/StubAuthenticator.java",
            "package com.example.compiled.domain; public class StubAuthenticator {}\n");
        supportSources.put("com/example/compiled/domain/StubCommandIdGenerator.java",
            "package com.example.compiled.domain; public class StubCommandIdGenerator {}\n");
        supportSources.put("com/example/compiled/service/FetchBranchService.java",
            "package com.example.compiled.service;\n"
                + "import com.example.compiled.domain.BranchInfo;\n"
                + "import com.example.compiled.domain.FeatureReq;\n"
                + "import io.smallrye.mutiny.Uni;\n"
                + "public class FetchBranchService {\n"
                + "  public Uni<BranchInfo> process(FeatureReq input) { return Uni.createFrom().item(new BranchInfo(\"feat/\" + input.featureKey())); }\n"
                + "}\n");
        supportSources.put("io/quarkus/arc/Unremovable.java",
            "package io.quarkus.arc; public @interface Unremovable {}");
        supportSources.put("io/quarkus/runtime/Startup.java",
            "package io.quarkus.runtime; public @interface Startup {}");
        supportSources.put("jakarta/annotation/PostConstruct.java",
            "package jakarta.annotation; public @interface PostConstruct {}");
        supportSources.put("jakarta/enterprise/context/Dependent.java",
            "package jakarta.enterprise.context; public @interface Dependent {}");
        supportSources.put("jakarta/inject/Inject.java",
            "package jakarta.inject; public @interface Inject {}");
        supportSources.put("org/pipelineframework/step/Configurable.java",
            "package org.pipelineframework.step; public interface Configurable { default boolean shouldRetry(Throwable failure) { return true; } }");
        supportSources.put("org/pipelineframework/step/ConfigurableStep.java",
            "package org.pipelineframework.step; public abstract class ConfigurableStep implements Configurable {}");
        supportSources.put("org/pipelineframework/step/StepOneToOne.java",
            "package org.pipelineframework.step; public interface StepOneToOne<I, O> extends Configurable { io.smallrye.mutiny.Uni<O> applyOneToOne(I in); }");
        supportSources.put("org/pipelineframework/cache/CacheKeyTarget.java",
            "package org.pipelineframework.cache; public interface CacheKeyTarget { Class<?> cacheKeyTargetType(); }");
        supportSources.put("org/pipelineframework/cache/CacheReadBypass.java",
            "package org.pipelineframework.cache; public interface CacheReadBypass {}");
        supportSources.put("org/pipelineframework/command/CommandStep.java",
            "package org.pipelineframework.command; public interface CommandStep {}");
        supportSources.put("org/pipelineframework/command/NativeCommandSelector.java",
            "package org.pipelineframework.command;\n"
                + "import java.util.Optional;\n"
                + "import org.pipelineframework.connector.*;\n"
                + "public class NativeCommandSelector {\n"
                + "  public NativeCommandSelector(Optional<ConnectorBindingName> b, ConnectorOperationIdentity o, int v, CommandPolicy p) {}\n"
                + "}\n");
        supportSources.put("org/pipelineframework/command/CommandDescriptor.java",
            "package org.pipelineframework.command;\n"
                + "import java.util.Map;\n"
                + "public class CommandDescriptor {\n"
                + "  public static CommandDescriptor nativeCommand(String id, NativeCommandSelector sel, String inT, String outT, String gen, CommandDuplicatePolicy dup, Map<String, Object> cfg) { return new CommandDescriptor(); }\n"
                + "}\n");
        supportSources.put("org/pipelineframework/command/CommandStepDescriptorFactory.java",
            "package org.pipelineframework.command; public class CommandStepDescriptorFactory { public Object descriptor(String s, Object t, String i, String o, String g) { return null; } }");
        supportSources.put("org/pipelineframework/command/CommandStepSupport.java",
            "package org.pipelineframework.command; public class CommandStepSupport { public <I, O> io.smallrye.mutiny.Uni<O> execute(Object d, Object g, I in, Object cb) { return null; } }");
        supportSources.put("org/pipelineframework/awaitable/ConnectorCallbackSelection.java",
            "package org.pipelineframework.awaitable;\n"
                + "import org.pipelineframework.connector.*;\n"
                + "public class ConnectorCallbackSelection {\n"
                + "  public ConnectorCallbackSelection(ConnectorBindingName b, ConnectorOperationIdentity o, int v, ConnectorOperationCallbackDescriptor c, String e, String a) {}\n"
                + "}\n");
        supportSources.put("org/pipelineframework/awaitable/AwaitCompletionDescriptor.java",
            "package org.pipelineframework.awaitable;\n"
                + "import java.time.Duration; import java.util.*; import java.util.function.Function;\n"
                + "public class AwaitCompletionDescriptor {\n"
                + "  public AwaitCompletionDescriptor(String s, String inT, String outT, String card, Duration t, String corr, String tt, Map<String, Object> tc, List<String> idemp, String tIn, String tOut, Function<Object, Object> inC, Function<Object, Object> outC, String pName, AwaitCompletionProjector<Object, Object, Object> proj, boolean projected, Optional<ConnectorCallbackSelection> cb) {}\n"
                + "}\n");
        supportSources.put("org/pipelineframework/awaitable/AwaitCompletionDescriptorRegistry.java",
            "package org.pipelineframework.awaitable; public class AwaitCompletionDescriptorRegistry { public AwaitCompletionDescriptor register(AwaitCompletionDescriptor d) { return d; } }");
        supportSources.put("org/pipelineframework/awaitable/CommandDeferredCompletionSupport.java",
            "package org.pipelineframework.awaitable;\n"
                + "import io.smallrye.mutiny.Uni; import java.util.function.Function;\n"
                + "public class CommandDeferredCompletionSupport { public <I, O> Uni<O> execute(AwaitCompletionDescriptor d, I in, Object r, Function<Object, Uni<?>> f) { return null; } }");
        supportSources.put("org/pipelineframework/runtime/parallel/ParallelJoinSupport.java",
            "package org.pipelineframework.runtime.parallel;\n"
                + "import io.smallrye.mutiny.Uni;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import java.util.function.Function;\n"
                + "public final class ParallelJoinSupport {\n"
                + "  public record ParallelArm<I, O>(String armName, Function<I, Uni<O>> executor) {}\n"
                + "  public static <I, O> Uni<O> combineAll(String parentStepId, I input, List<ParallelArm<I, ?>> arms, Function<Map<String, Object>, O> joiner) {\n"
                + "    return Uni.createFrom().nullItem();\n"
                + "  }\n"
                + "}\n");

        for (var entry : supportSources.entrySet()) {
            Path p = genDir.resolve(entry.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, entry.getValue());
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path classesDir = Files.createDirectories(tempDir.resolve("javac-classes"));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var walk = Files.walk(genDir)) {
            List<Path> javaFiles = walk.filter(path -> path.toString().endsWith(".java")).toList();
            Set<String> fileNames = javaFiles.stream()
                .map(path -> path.getFileName().toString())
                .collect(java.util.stream.Collectors.toSet());
            assertTrue(fileNames.contains(PureExpressionStepRenderer.classNameFor(guardModel).simpleName() + ".java"),
                "Generated guard step must be included in javac inputs: " + fileNames);
            assertTrue(fileNames.contains(ParallelJoinStepRenderer.classNameFor(parModel).simpleName() + ".java"),
                "Generated parallel join step must be included in javac inputs: " + fileNames);
            assertTrue(fileNames.contains(PureExpressionStepRenderer.classNameFor(projectModel).simpleName() + ".java"),
                "Generated projection step must be included in javac inputs: " + fileNames);
            assertTrue(fileNames.contains("DispatchApprovalCommandClientStep.java"),
                "Generated callback command client must be included in javac inputs: " + fileNames);
            assertTrue(fileNames.contains("DispatchApprovalInlineAwaitProjector.java"),
                "Generated inline await projector must be included in javac inputs: " + fileNames);
            assertTrue(javaFiles.size() >= 10, "Expected generated steps + projector + support sources");
            var units = manager.getJavaFileObjectsFromPaths(javaFiles);
            boolean ok = compiler.getTask(
                null, manager, diagnostics,
                List.of("-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", classesDir.toString()),
                null, units).call();
            assertTrue(ok, () -> "Generated TPL Slice 2/3 Java failed to compile: " + diagnostics.getDiagnostics());
        }
    }

    @Test
    void rejectsAnonymousSyntheticParJoinCrossingModuleBoundaryThroughGuard() throws Exception {
        String tpl = """
            module com.example.guardpar
            app "GuardPar" via local on compute

            record Req
              id: string
            record Left
              a: string
            record Right
              b: string
            record Out
              a: string
              b: string

            pipeline of Out: main
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = input.id)
              join BothContext as "Fetch both"
              guard BothContext (
                when = input.left.a != "",
                code = "EMPTY",
                reason = "empty left"
              ) as "Verify join"
              assemble BothContext as "Assemble out": Out (
                a = input.left.a,
                b = input.right.b
              )
            """;

        Path tplPath = tempDir.resolve("guardpar.tpl");
        Files.writeString(tplPath, tpl);
        PipelineYamlConfig yaml = new PipelineYamlConfigLoader().load(tplPath);
        ParallelForkJoinContract parContract = yaml.steps().get(0).parallel().orElseThrow();
        InlineStepContract guardContract = yaml.steps().get(1).inlineExpression().orElseThrow();
        InlineStepContract projectContract = yaml.steps().get(2).inlineExpression().orElseThrow();

        ClassName joinClass = ClassName.get("com.example.guardpar.domain", parContract.joinTypeName());
        PipelineStepModel parModel = new PipelineStepModel.Builder()
            .serviceName("FetchBoth")
            .generatedName("FetchBoth")
            .servicePackage("com.example.guardpar")
            .serviceClassName(ClassName.get("com.example.guardpar.pipeline", "FetchBothParallelJoinStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.guardpar.domain", "Req"), "Req"))
            .outputMapping(TypeMapping.canonical(joinClass, parContract.joinTypeName()))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.PARALLEL_JOIN_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .parallelContract(Optional.of(parContract))
            .build();
        PipelineStepModel guardModel = new PipelineStepModel.Builder()
            .serviceName("VerifyJoin")
            .generatedName("VerifyJoin")
            .servicePackage("com.example.guardpar")
            .serviceClassName(ClassName.get("com.example.guardpar.pipeline", "VerifyJoinExpressionStep"))
            .inputMapping(TypeMapping.canonical(joinClass, parContract.joinTypeName()))
            .outputMapping(TypeMapping.canonical(joinClass, parContract.joinTypeName()))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .inlineExpression(Optional.of(guardContract))
            .build();
        PipelineStepModel consumerModel = new PipelineStepModel.Builder()
            .serviceName("AssembleOut")
            .generatedName("AssembleOut")
            .servicePackage("com.example.guardpar")
            .serviceClassName(ClassName.get("com.example.guardpar.pipeline", "AssembleOutExpressionStep"))
            .inputMapping(TypeMapping.canonical(joinClass, parContract.joinTypeName()))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.guardpar.domain", "Out"), "Out"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .inlineExpression(Optional.of(projectContract))
            .build();

        PipelineRuntimeMapping mapping = new PipelineRuntimeMapping(
            PipelineRuntimeMapping.Layout.MODULAR,
            PipelineRuntimeMapping.Validation.STRICT,
            PipelineRuntimeMapping.Defaults.defaultValues(),
            Map.of(), Map.of(),
            Map.of("Fetch both", "mod-a", "Verify join", "mod-a", "Assemble out", "mod-b"),
            Map.of());
        PipelineRuntimeMappingResolution resolution = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "mod-a", guardModel, "mod-a", consumerModel, "mod-b"),
            Map.of(), Map.of(), List.of(), List.of(), Set.of("mod-a", "mod-b"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> ParallelJoinPlacementValidator.validate(List.of(parModel, guardModel, consumerModel), mapping, resolution));
        assertTrue(ex.getMessage().contains("Synthetic parallel join record"), ex.getMessage());
        assertTrue(ex.getMessage().contains("AssembleOut"), ex.getMessage());

        // Remote consumer after a local guard must also be rejected.
        PipelineStepModel remoteConsumer = consumerModel.toBuilder()
            .remoteExecution(new PipelineTemplateStepExecution(
                "REMOTE", "op-1", "PROTOBUF_HTTP_V1", 5000,
                new PipelineTemplateRemoteTarget("http://remote/step", null)))
            .build();
        PipelineRuntimeMappingResolution sameModRemoteRes = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "mod-a", guardModel, "mod-a", remoteConsumer, "mod-a"),
            Map.of(), Map.of(), List.of(), List.of(), Set.of("mod-a"));
        assertThrows(IllegalStateException.class,
            () -> ParallelJoinPlacementValidator.validate(List.of(parModel, guardModel, remoteConsumer), mapping, sameModRemoteRes));

        // Once projected locally to named Out in mod-a, a downstream step consuming Out in mod-b is valid!
        PipelineStepModel downstream = new PipelineStepModel.Builder()
            .serviceName("PublishOut")
            .generatedName("PublishOut")
            .servicePackage("com.example.guardpar")
            .serviceClassName(ClassName.get("com.example.guardpar.pipeline", "PublishOutExpressionStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.guardpar.domain", "Out"), "Out"))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.guardpar.domain", "Out"), "Out"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .build();
        PipelineRuntimeMappingResolution validRes = new PipelineRuntimeMappingResolution(
            Map.of(parModel, "mod-a", guardModel, "mod-a", consumerModel, "mod-a", downstream, "mod-b"),
            Map.of(), Map.of(), List.of(), List.of(), Set.of("mod-a", "mod-b"));
        assertDoesNotThrow(() -> ParallelJoinPlacementValidator.validate(
            List.of(parModel, guardModel, consumerModel, downstream), mapping, validRes));
    }

    @Test
    void conflictingParallelAndExpressionStepFormsReportErrorWithoutAbortingCatalogue() throws Exception {
        String validTpl = """
            module com.example.conflict
            app "ConflictTest" via local on compute
            record Req
              id: string
            record Left
              a: string
            record Right
              b: string
            record Out
              a: string
              b: string
            pipeline of Out: main
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = input.id)
              join LocalPair as "Conflicting step"
              assemble LocalPair as "Valid projection": Out (
                a = input.left.a,
                b = input.right.b
              )
            """;
        // Lower valid .tpl to canonical v3 YAML map, then inject an inlineExpression onto the parallel step
        // to trigger a genuine execution-form conflict (EXPRESSION + PARALLEL) during catalogue parsing.
        Path baseTpl = tempDir.resolve("base-conflict.tpl");
        Files.writeString(baseTpl, validTpl);
        @SuppressWarnings("unchecked")
        Map<String, Object> lowered = new LinkedHashMap<>(
            (Map<String, Object>) new org.pipelineframework.config.pipeline.PipelineYamlDocumentLoader().load(baseTpl));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) lowered.get("steps");
        steps.get(0).put("inlineExpression", steps.get(1).get("inlineExpression"));

        Path yamlPath = tempDir.resolve("conflict.yaml");
        Files.writeString(yamlPath, new org.yaml.snakeyaml.Yaml().dump(lowered));

        List<String> errors = new ArrayList<>();
        List<StepDefinition> defs = assertDoesNotThrow(() ->
            new StepDefinitionParser((kind, message) -> {
                if (kind == Diagnostic.Kind.ERROR) {
                    errors.add(message);
                }
            }).parseStepDefinitions(yamlPath));
        assertEquals(1, defs.size(), "Conflicting step should be skipped while preserving valid sibling steps");
        assertEquals("Valid projection", defs.get(0).name());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("conflicting execution forms")),
            "Expected step diagnostic for conflicting execution forms, got: " + errors);
    }

    @ParameterizedTest
    @EnumSource(PipelineTransport.class)
    void localPipelineDefinitionsWithSameExpressionOrParallelStepNameQualifyGeneratedClasses(
            PipelineTransport transport) throws Exception {
        String tpl = """
            module com.example.multidef
            app "MultiDef" via rest on compute

            record Req
              id: string
            record Left
              a: string
            record Right
              b: string
            record Out
              a: string
              b: string

            pipeline of Out: branchA
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = concat("a-", input.id))
              join LocalA as "Fetch context"
              assemble LocalA as "Project result": Out (
                a = input.left.a,
                b = input.right.b
              )

            pipeline of Out: branchB
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = concat("b-", input.id))
              join LocalB as "Fetch context"
              assemble LocalB as "Project result": Out (
                a = input.left.a,
                b = input.right.b
              )

            pipeline of Out: main
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = concat("m-", input.id))
              join LocalMain as "Fetch context"
              assemble LocalMain as "Project result": Out (
                a = input.left.a,
                b = input.right.b
              )
            """;

        Path tplPath = tempDir.resolve("multidef.tpl");
        Files.writeString(tplPath, tpl);

        PipelineTemplateConfig template = new PipelineTemplateConfigLoader().load(tplPath);
        ParsedPipelineDefinitionCatalog catalog = new StepDefinitionParser().parseDefinitionCatalog(tplPath);

        PipelineCompilationContext ctx = new PipelineCompilationContext(null, null);
        ctx.setPipelineTemplateConfig(template);
        ctx.setStepDefinitions(catalog.rootSteps());
        ctx.setParsedPipelineDefinitionCatalog(catalog);
        ctx.setTransportMode(transport);
        new ModelExtractionPhase().execute(ctx);
        new PipelineTargetResolutionPhase().execute(ctx);

        Map<String, String> parClassesByDef = new LinkedHashMap<>();
        Map<String, String> exprClassesByDef = new LinkedHashMap<>();
        for (PipelineStepModel m : ctx.getStepModels()) {
            if (m.parallelContract().isPresent()) {
                assertEquals(Set.of(GenerationTarget.PARALLEL_JOIN_STEP), m.enabledTargets(), m.serviceName());
                parClassesByDef.put(m.definition().logicalId(), ParallelJoinStepRenderer.classNameFor(m).canonicalName());
            }
            if (m.inlineExpression().isPresent()) {
                assertEquals(Set.of(GenerationTarget.EXPRESSION_STEP), m.enabledTargets(), m.serviceName());
                exprClassesByDef.put(m.definition().logicalId(), PureExpressionStepRenderer.classNameFor(m).canonicalName());
            }
        }

        assertEquals(Set.of("$root", "branchA", "branchB"), parClassesByDef.keySet());
        assertEquals(3, Set.copyOf(parClassesByDef.values()).size(),
            "Parallel generated classes must be unique across local definitions: " + parClassesByDef);
        assertTrue(parClassesByDef.get("$root").endsWith(".ProcessFetchContextParallelJoinStep"),
            "Root definition must own unqualified parallel join class: " + parClassesByDef);
        assertTrue(parClassesByDef.get("branchA").contains("ProcessFetchContextDef"),
            "branchA must own definition-qualified parallel join class: " + parClassesByDef);
        assertTrue(parClassesByDef.get("branchB").contains("ProcessFetchContextDef"),
            "branchB must own definition-qualified parallel join class: " + parClassesByDef);
        assertNotEquals(parClassesByDef.get("branchA"), parClassesByDef.get("branchB"));

        assertEquals(Set.of("$root", "branchA", "branchB"), exprClassesByDef.keySet());
        assertEquals(3, Set.copyOf(exprClassesByDef.values()).size(),
            "Expression generated classes must be unique across local definitions: " + exprClassesByDef);
        assertTrue(exprClassesByDef.get("$root").endsWith(".ProcessProjectResultExpressionStep"),
            "Root definition must own unqualified expression class: " + exprClassesByDef);
        assertTrue(exprClassesByDef.get("branchA").contains("ProcessProjectResultDef"),
            "branchA must own definition-qualified expression class: " + exprClassesByDef);
        assertTrue(exprClassesByDef.get("branchB").contains("ProcessProjectResultDef"),
            "branchB must own definition-qualified expression class: " + exprClassesByDef);
        assertNotEquals(exprClassesByDef.get("branchA"), exprClassesByDef.get("branchB"));

        // Inline await projector names must also qualify by definition and reject collisions.
        ClassName rootProj = InlineAwaitProjectorRenderer.classNameFor("com.example.multidef", "$root", "Review order");
        ClassName branchAProj = InlineAwaitProjectorRenderer.classNameFor("com.example.multidef", "branchA", "Review order");
        ClassName branchBProj = InlineAwaitProjectorRenderer.classNameFor("com.example.multidef", "branchB", "Review order");
        assertEquals("com.example.multidef.pipeline.ReviewOrderInlineAwaitProjector", rootProj.canonicalName());
        assertTrue(branchAProj.simpleName().startsWith("ReviewOrderDef") && branchAProj.simpleName().endsWith("InlineAwaitProjector"));
        assertTrue(branchBProj.simpleName().startsWith("ReviewOrderDef") && branchBProj.simpleName().endsWith("InlineAwaitProjector"));
        assertEquals(3, Set.of(rootProj, branchAProj, branchBProj).size());

        // Imported inline expression steps keep Block-qualified generated names while preserving authored service token
        // for branching metadata lookup.
        PipelineCompilationContext importedCtx = new PipelineCompilationContext(null, null);
        importedCtx.setPipelineTemplateConfig(template);
        importedCtx.setStepDefinitions(catalog.rootSteps());
        importedCtx.setImportedPipelineDefinitions(List.of(
            new org.pipelineframework.processor.block.ImportedPipelineDefinition(
                "branchA", "branchA", "acme", "org.acme", "acme-block", "1.0.0",
                "META-INF/pipeline/blocks/acme/branchA.tpl", "fp-1", "fp-2", List.of(), List.of())));
        importedCtx.setParsedPipelineDefinitionCatalog(catalog);
        importedCtx.setTransportMode(PipelineTransport.LOCAL);
        new ModelExtractionPhase().execute(importedCtx);
        PipelineStepModel importedExpr = importedCtx.getStepModels().stream()
            .filter(m -> "branchA".equals(m.definition().logicalId())
                && m.enabledTargets().contains(GenerationTarget.EXPRESSION_STEP))
            .findFirst().orElseThrow();
        assertEquals("ProcessProjectResultService", importedExpr.serviceName(),
            "Imported inline expression keeps authored serviceName token for branching metadata matching");
        assertTrue(importedExpr.generatedName().contains("Block"),
            "Imported inline expression keeps Block-qualified generated class name: " + importedExpr.generatedName());

        // Two expression steps inside the same definition normalizing to the same class name must fail even under REST.
        String duplicateInSameDef = """
            module com.example.dupexpr
            app "DupExpr" via rest on compute
            record Req
              id: string
            pipeline of Req: main
              project Req as "Normalize item": Req (id = input.id)
              project Req as "Normalize-item": Req (id = input.id)
            """;
        Path dupPath = tempDir.resolve("dupexpr.tpl");
        Files.writeString(dupPath, duplicateInSameDef);
        PipelineTemplateConfig dupTemplate = new PipelineTemplateConfigLoader().load(dupPath);
        ParsedPipelineDefinitionCatalog dupCatalog = new StepDefinitionParser().parseDefinitionCatalog(dupPath);
        PipelineCompilationContext dupCtx = new PipelineCompilationContext(null, null);
        dupCtx.setPipelineTemplateConfig(dupTemplate);
        dupCtx.setStepDefinitions(dupCatalog.rootSteps());
        dupCtx.setParsedPipelineDefinitionCatalog(dupCatalog);
        dupCtx.setTransportMode(PipelineTransport.REST);

        IllegalStateException dupEx = assertThrows(IllegalStateException.class,
            () -> new ModelExtractionPhase().execute(dupCtx));
        assertTrue(dupEx.getMessage().contains("share generated class"), dupEx.getMessage());
    }

    @Test
    void nonStrictRuntimeMappingWithoutPipelineModuleSkipsParallelJoinPlacementValidation() throws Exception {
        String tpl = """
            module com.example.nonstrict
            app "NonStrict" via local on compute

            record Req
              id: string
            record Left
              a: string
            record Right
              b: string
            record Out
              a: string
              b: string

            pipeline of Out: main
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = input.id)
              join BothContext as "Fetch both"
              assemble BothContext as "Assemble out": Out (
                a = input.left.a,
                b = input.right.b
              )
            """;
        Path tplPath = tempDir.resolve("nonstrict.tpl");
        Files.writeString(tplPath, tpl);
        PipelineYamlConfig yaml = new PipelineYamlConfigLoader().load(tplPath);
        ParallelForkJoinContract parContract = yaml.steps().get(0).parallel().orElseThrow();
        String armStepName = parContract.arms().get(0).steps().get(0).get("name").toString();

        PipelineStepModel parModel = new PipelineStepModel.Builder()
            .serviceName("FetchBoth")
            .generatedName("FetchBoth")
            .servicePackage("com.example.nonstrict")
            .serviceClassName(ClassName.get("com.example.nonstrict.pipeline", "FetchBothParallelJoinStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.nonstrict.domain", "Req"), "Req"))
            .outputMapping(TypeMapping.canonical(
                ClassName.get("com.example.nonstrict.domain", parContract.joinTypeName()), parContract.joinTypeName()))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.PARALLEL_JOIN_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .parallelContract(Optional.of(parContract))
            .build();
        PipelineRuntimeMapping warnSplitMapping = new PipelineRuntimeMapping(
            PipelineRuntimeMapping.Layout.MODULAR,
            PipelineRuntimeMapping.Validation.AUTO,
            PipelineRuntimeMapping.Defaults.defaultValues(),
            Map.of(), Map.of(),
            Map.of("Fetch both", "mod-a", "FetchBoth", "mod-a", armStepName, "mod-b"),
            Map.of());

        // Without pipeline.module on a non-STRICT mapping, the mapping is ignored and must not throw.
        PipelineCompilationContext ignoredCtx = new PipelineCompilationContext(null, null);
        ignoredCtx.setRuntimeMapping(warnSplitMapping);
        ignoredCtx.setStepModels(List.of(parModel));
        assertDoesNotThrow(() -> new PipelineRuntimeMappingPhase().execute(ignoredCtx));

        // With pipeline.module configured, the exact same mapping must fail OB-8 placement validation!
        PipelineCompilationContext activeCtx = new PipelineCompilationContext(null, null);
        activeCtx.setRuntimeMapping(warnSplitMapping);
        activeCtx.setModuleName("mod-a");
        activeCtx.setStepModels(List.of(parModel));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new PipelineRuntimeMappingPhase().execute(activeCtx));
        assertTrue(ex.getMessage().contains("cannot split arm"), ex.getMessage());
    }

    @Test
    void compilerStack2CodeRabbitRegressions() throws Exception {
        // CR #2: Unsupported explicit kind is rejected even when inlineExpression is present
        String typoKindYaml = """
            version: 2
            appName: "TypoKind"
            basePackage: "com.example.typo"
            transport: "LOCAL"
            steps:
              - name: "Bad kind"
                kind: "exprssion"
                cardinality: "ONE_TO_ONE"
                inputTypeName: "com.example.typo.In"
                outputTypeName: "com.example.typo.Out"
                inlineExpression:
                  kind: "PROJECT"
                  inputParam: "input"
                  inputTypeName: "In"
                  outputTypeName: "Out"
                  body:
                    node: "var"
                    name: "input"
            """;
        Path typoPath = tempDir.resolve("typo-kind.yaml");
        Files.writeString(typoPath, typoKindYaml);
        List<String> typoErrors = new ArrayList<>();
        List<StepDefinition> typoDefs = new StepDefinitionParser((k, msg) -> {
            if (k == Diagnostic.Kind.ERROR) {
                typoErrors.add(msg);
            }
        }).parseStepDefinitions(typoPath);
        assertTrue(typoDefs.isEmpty(), "Typo kind step must be rejected");
        assertTrue(typoErrors.stream().anyMatch(m -> m.contains("unsupported kind 'exprssion'")),
            "Expected unsupported kind diagnostic, got: " + typoErrors);

        // CR #3: Expression and parallel steps normalizing to same service name in REST must fail instead of silently dropping
        String exprAndParCollision = """
            module com.example.coll
            app "Coll" via rest on compute
            record Req
              id: string
            record Left
              a: string
            record Right
              b: string
            record Out
              left: Left
              right: Right
            pipeline of Out: main
              project Req as "Normalise item": Req (id = input.id)
              parallel Req
                left of Left: project: Left (a = input.id)
                right of Right: project: Right (b = input.id)
              join Out as "Normalise-item"
            """;
        Path collPath = tempDir.resolve("coll.tpl");
        Files.writeString(collPath, exprAndParCollision);
        PipelineTemplateConfig collTemplate = new PipelineTemplateConfigLoader().load(collPath);
        ParsedPipelineDefinitionCatalog collCatalog = new StepDefinitionParser().parseDefinitionCatalog(collPath);
        PipelineCompilationContext collCtx = new PipelineCompilationContext(null, null);
        collCtx.setPipelineTemplateConfig(collTemplate);
        collCtx.setStepDefinitions(collCatalog.rootSteps());
        collCtx.setParsedPipelineDefinitionCatalog(collCatalog);
        collCtx.setTransportMode(PipelineTransport.REST);
        IllegalStateException collEx = assertThrows(IllegalStateException.class,
            () -> new ModelExtractionPhase().execute(collCtx));
        assertTrue(collEx.getMessage().contains("share generated service name"), collEx.getMessage());

        // CR #4: ClientStepClassNames matches renderer normalization (strips both Service and Reactive)
        PipelineStepModel reactiveExpr = new PipelineStepModel.Builder()
            .serviceName("ProcessValidateReactiveService")
            .generatedName("ProcessValidateReactiveService")
            .servicePackage("com.example.reactive")
            .serviceClassName(ClassName.get("com.example.reactive.pipeline", "ProcessValidateExpressionStep"))
            .inputMapping(TypeMapping.canonical(ClassName.get("com.example.reactive.domain", "In"), "In"))
            .outputMapping(TypeMapping.canonical(ClassName.get("com.example.reactive.domain", "Out"), "Out"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .enabledTargets(Set.of(GenerationTarget.EXPRESSION_STEP))
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .build();
        assertEquals(
            PureExpressionStepRenderer.classNameFor(reactiveExpr).canonicalName(),
            ClientStepClassNames.className(reactiveExpr, PipelineTransport.REST));

        PipelineStepModel reactivePar = reactiveExpr.toBuilder()
            .enabledTargets(Set.of(GenerationTarget.PARALLEL_JOIN_STEP))
            .build();
        assertEquals(
            ParallelJoinStepRenderer.classNameFor(reactivePar).canonicalName(),
            ClientStepClassNames.className(reactivePar, PipelineTransport.REST));

        // CR #5: Local pipeline step sharing name with root step must NOT replace root inlineExpression in polyglot contract
        String sharedNameTpl = """
            module com.example.shared
            app "SharedNames" via rest on compute
            record In
              id: string
            record Out
              id: string
            pipeline of Out: helper
              project In as "Transform": Out (id = concat("local-", input.id))
            pipeline of Out: main
              project In as "Transform": Out (id = concat("root-", input.id))
            """;
        Path sharedPath = tempDir.resolve("shared.tpl");
        Files.writeString(sharedPath, sharedNameTpl);
        PipelineTemplateConfig sharedTemplate = new PipelineTemplateConfigLoader().load(sharedPath);
        PipelineYamlConfig sharedYaml = new PipelineYamlConfigLoader().load(sharedPath);
        String contractJson = new PipelineContractMetadataGenerator(null).renderPolyglotContract(sharedTemplate, sharedYaml);
        assertTrue(contractJson.contains("\"root-\""), "Root contract must keep root inlineExpression: " + contractJson);
        assertFalse(contractJson.contains("\"local-\""), "Local pipeline step must not overwrite root inlineExpression: " + contractJson);
    }
}
