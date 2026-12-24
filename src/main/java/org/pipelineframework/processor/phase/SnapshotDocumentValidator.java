/*
 * Copyright (c) 2023-2026 Mariano Barcia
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

package org.pipelineframework.processor.phase;

import java.util.List;
import java.util.Set;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;

import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.PipelineAspectModel;

/**
 * Compile-time validator for zero-reflection document snapshot persistence targets (ADR-0104).
 *
 * <p>Inspects every persisted type targeted by {@code PersistenceService} aspects when the
 * document/MongoDB persistence backend is active and fails the build early when a type lacks a
 * deterministic primary key, uses invalid document field/collection names, contains cyclic
 * references, or declares unsupported field types without an explicit
 * {@code @SnapshotField(codec = ...)}.</p>
 */
final class SnapshotDocumentValidator {

    private final SnapshotDocumentModelResolver modelResolver = new SnapshotDocumentModelResolver();

    void validate(PipelineCompilationContext ctx) {
        if (ctx == null || ctx.getProcessingEnv() == null) {
            return;
        }
        if (!ctx.isPluginHost() && !ctx.isTransportModeLocal()) {
            return;
        }
        List<PipelineAspectModel> persistenceAspects = SnapshotTargetResolver.findPersistenceAspects(ctx.getAspectModels());
        if (persistenceAspects.isEmpty()) {
            return;
        }
        Elements elements = ctx.getProcessingEnv().getElementUtils();
        if (elements == null) {
            return;
        }
        Set<String> candidateTypes = SnapshotTargetResolver.resolveCandidateTypes(ctx, persistenceAspects);
        for (String fqcn : candidateTypes) {
            TypeElement typeElement = elements.getTypeElement(fqcn);
            if (typeElement == null || typeElement.getKind() == null) {
                continue;
            }
            SnapshotDocumentModelResolver.ResolutionResult result = modelResolver.resolve(typeElement);
            for (String error : result.errors()) {
                ctx.getCompilerDiagnostics().error(error);
            }
        }
    }
}
