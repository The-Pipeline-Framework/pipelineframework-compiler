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
 * Compile-time validator for ORM-free SQL snapshot persistence targets (ADR-0100).
 *
 * <p>Replaces {@code StatelessPersistenceEntityValidator}: inspects every persisted type targeted
 * by {@code PersistenceService} aspects and fails the build early when a type lacks a primary key,
 * declares invalid or duplicate SQL column identifiers, or contains unsupported column types without
 * an explicit {@code @SnapshotColumn(codec = ...)}.</p>
 */
final class SnapshotSqlValidator {

    private final SnapshotSqlModelResolver modelResolver = new SnapshotSqlModelResolver();

    void validate(PipelineCompilationContext ctx) {
        if (ctx == null || ctx.getProcessingEnv() == null) {
            return;
        }
        // Only validate persisted snapshot types in modules that host persistence adapters
        // (dedicated plugin hosts or LOCAL monoliths). Client-only orchestrator modules emit
        // remote stubs and may compile minimal domain stubs without persistence-plugin on classpath.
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
            SnapshotSqlModelResolver.ResolutionResult result = modelResolver.resolve(typeElement);
            for (String error : result.errors()) {
                ctx.getCompilerDiagnostics().error(error);
            }
        }
    }
}
