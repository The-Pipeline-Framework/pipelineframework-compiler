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
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler;
import org.pipelineframework.config.expression.InlineAwaitProjectorContract;
import org.pipelineframework.config.expression.InlineStepContract;
import org.pipelineframework.config.parallel.ParallelForkJoinContract;
import org.pipelineframework.config.pipeline.PipelineYamlConfig;
import org.pipelineframework.config.pipeline.PipelineYamlConfigLoader;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateConfigLoader;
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
import org.pipelineframework.processor.parser.StepDefinitionParser;
import org.pipelineframework.processor.renderer.GenerationContext;
import org.pipelineframework.processor.renderer.InlineAwaitProjectorRenderer;
import org.pipelineframework.processor.renderer.ParallelJoinStepRenderer;
import org.pipelineframework.processor.renderer.PureExpressionStepRenderer;

import static org.junit.jupiter.api.Assertions.*;

class TplSlices2And3CompilerTest {

    @TempDir
    Path tempDir;

    @Test
    void rendersPureExpressionStepsAndInlineAwaitProjector() throws Exception {
        String tpl = """
            module com.example.orders
            app "Orders" via local on compute

            record OrderIn {
              orderId: string,
              total: decimal,
              qty: int64,
              note?: string
            }
            record OrderCalc {
              orderId: string,
              unitPrice: decimal,
              noteLabel: string
            }
            record PendingReview { orderId: string }
            record ReviewAnswer { approved: bool, reviewer?: string }
            record Approved { orderId: string, reviewer: string }
            record Rejected { orderId: string, reason: string }
            union ReviewDecision = approved(Approved) | rejected(Rejected)

            pipeline main: OrderIn -> ReviewDecision {
              .guard(it.total > 0.00 && it.qty > 0, reject = {
                code: "BAD_ORDER",
                reason: concat("invalid order ", it.orderId)
              }) as "Validate order"
              .project -> OrderCalc {
                orderId = it.orderId,
                unitPrice = round(it.total / it.qty, 2, HALF_UP),
                noteLabel = it.note ?? "none"
              } as "Calculate unit price"
              .map(RequestReviewService) -> ReviewDecision as "Review order"
                .await(
                  immediate = PendingReview,
                  timeout = 1h,
                  via = interactionApi,
                  correlation = interactionId,
                  completion = ReviewAnswer |> (pending, answer) => when {
                    answer.approved => approved {
                      orderId = pending.orderId,
                      reviewer = answer.reviewer ?? "system"
                    }
                    otherwise => rejected {
                      orderId = pending.orderId,
                      reason = "declined"
                    }
                  }
                )
            }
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

            record FeatureReq { repo: string, featureKey: string }
            record SpecInfo { title: string }
            record BranchInfo { branch: string }
            record Brief { title: string, branch: string }

            pipeline main: FeatureReq -> Brief {
              .par {
                spec = .project -> SpecInfo { title = concat("Spec: ", it.featureKey) },
                branch = .project -> BranchInfo { branch = concat("feat/", it.featureKey) }
              } as "Fetch context"
              .project -> Brief {
                title = it.spec.title,
                branch = it.branch.branch
              } as "Assemble brief"
            }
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

        // OB-8: Anonymous synthetic join crossing into another module must fail!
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
        assertTrue(crossEx.getMessage().contains("Anonymous .par join record"), crossEx.getMessage());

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

            record OrderReq { orderId: string, amount: decimal }
            record SpecOut { title: string }
            record ScoreOut { score: int32 }
            record Summary { orderId: string, title: string, score: int32 }

            pipeline main: OrderReq -> Summary {
              .guard(it.amount > 0.00, reject = {
                code: "NON_POSITIVE",
                reason: "amount must be positive"
              }) as "Check positive"
              .par {
                spec = .query(github.readSpec@1) -> SpecOut,
                score = .map(scoreOrder) -> ScoreOut as "Score order"
              } as "Fetch in parallel"
              .project -> Summary {
                orderId = it.spec.title,
                title = it.spec.title,
                score = it.score.score
              } as "Project summary"
            }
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
            // Foreign function & polyglot.connector query inside .par arms MUST be exposed on the foreign host!
            assertTrue(hostFile.contains("/tpf/functions/score-order"), "Foreign arm function missing for " + target);
            assertTrue(hostFile.contains("/tpf/connector/query/readSpec"), "Polyglot connector query arm missing for " + target);
        }
    }
}
