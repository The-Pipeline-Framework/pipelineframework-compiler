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

package org.pipelineframework.processor.mapping;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.pipelineframework.config.parallel.ParallelArmContract;
import org.pipelineframework.config.parallel.ParallelForkJoinContract;
import org.pipelineframework.processor.ir.PipelineStepModel;

/**
 * Enforces ADR-0098 OB-8 placement invariants for structured {@code parallel}/{@code join} steps:
 *
 * <ol>
 *   <li>All arms of a {@code parallel} step must execute inside the same single-engine module/segment
 *       as the enclosing {@code parallel} step (no splitting arms across remote coordinator hops).</li>
 *   <li>A compiler-synthesized local join record ({@code syntheticJoin == true}) must never
 *       cross a remote module/segment boundary; cross-segment joins require an explicit declared
 *       {@code record} named by {@code join <TargetRecord>}.</li>
 * </ol>
 */
public final class ParallelJoinPlacementValidator {

    private ParallelJoinPlacementValidator() {
    }

    /**
     * Validates placement constraints for all parallel fork-join steps in {@code models}.
     *
     * @param models ordered pipeline step models
     * @param mapping authored runtime placement mapping
     * @param resolution resolved step-to-module assignments
     * @throws IllegalStateException when any OB-8 placement invariant is violated
     */
    public static void validate(
        List<PipelineStepModel> models,
        PipelineRuntimeMapping mapping,
        PipelineRuntimeMappingResolution resolution
    ) {
        if (models == null || models.isEmpty() || mapping == null || resolution == null) {
            return;
        }
        Map<PipelineStepModel, String> assignments = resolution.moduleAssignments();
        Map<String, String> explicitSteps = mapping.steps();

        for (int i = 0; i < models.size(); i++) {
            PipelineStepModel model = models.get(i);
            if (model.parallelContract().isEmpty()) {
                continue;
            }
            ParallelForkJoinContract contract = model.parallelContract().orElseThrow();
            String parentModule = assignments.getOrDefault(model, explicitSteps.get(contract.stepName()));

            // 1. Verify no arm step is explicitly placed in a different module/segment than the .par step.
            for (ParallelArmContract arm : contract.arms()) {
                for (Map<String, Object> armStep : arm.steps()) {
                    String armStepName = Objects.toString(armStep.get("name"), "");
                    String armModule = explicitSteps.get(armStepName);
                    if (armModule == null && armStep.get("service") instanceof String svc) {
                        armModule = explicitSteps.get(svc);
                    }
                    if (armModule != null && parentModule != null && !armModule.equals(parentModule)) {
                        throw new IllegalStateException(
                            "Parallel fork-join step '" + contract.stepName()
                                + "' cannot split arm '" + arm.armName() + "' (step '" + armStepName
                                + "') across remote modules/segments ('" + parentModule + "' vs '" + armModule
                                + "'); all parallel arms must execute within a single engine segment");
                    }
                }
            }

            // 2. Verify anonymous synthetic join records do not cross into a different module/segment,
            // including when carried unchanged through intermediate passthrough steps such as .guard or .tap.
            if (contract.syntheticJoin()) {
                for (int j = i + 1; j < models.size(); j++) {
                    PipelineStepModel candidate = models.get(j);
                    if (!consumesSyntheticJoin(model, contract, candidate)) {
                        continue;
                    }
                    String candidateModule = assignments.getOrDefault(
                        candidate, explicitSteps.get(candidate.serviceName()));
                    if (candidate.remoteExecution() != null
                        || (parentModule != null && candidateModule != null && !parentModule.equals(candidateModule))) {
                        throw new IllegalStateException(
                            "Synthetic parallel join record '" + contract.joinTypeName()
                                + "' from step '" + contract.stepName()
                                + "' cannot cross a remote module/segment boundary into step '"
                                + candidate.serviceName() + "' ('" + parentModule
                                + "' -> '" + candidateModule
                                + "'); declare an explicit 'record' for 'join <TargetRecord>' or project it locally first");
                    }
                }
            }
        }
    }

    private static boolean consumesSyntheticJoin(
        PipelineStepModel parModel,
        ParallelForkJoinContract contract,
        PipelineStepModel candidate
    ) {
        if (!Objects.equals(parModel.definition(), candidate.definition())) {
            return false;
        }
        String syntheticType = contract.joinTypeName();
        if (candidate.inputMapping().canonicalTypeName().map(syntheticType::equals).orElse(false)) {
            return true;
        }
        if (parModel.outboundDomainType() != null
            && parModel.outboundDomainType().equals(candidate.inboundDomainType())) {
            return true;
        }
        if (candidate.inlineExpression().map(expr -> syntheticType.equals(expr.inputTypeName())).orElse(false)) {
            return true;
        }
        return candidate.parallelContract().map(par -> syntheticType.equals(par.inputTypeName())).orElse(false);
    }
}
