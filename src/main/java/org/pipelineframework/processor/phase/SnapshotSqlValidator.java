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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;

import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateDialect;
import org.pipelineframework.config.template.RepresentationMapping;
import org.pipelineframework.processor.AspectExpansionProcessor;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.AspectPosition;
import org.pipelineframework.processor.ir.AspectScope;
import org.pipelineframework.processor.ir.PipelineAspectModel;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.TypeMapping;

/**
 * Compile-time validator for ORM-free SQL snapshot persistence targets (ADR-0100).
 *
 * <p>Replaces {@code StatelessPersistenceEntityValidator}: inspects every persisted type targeted
 * by {@code PersistenceService} aspects and fails the build early when a type lacks a primary key,
 * declares invalid or duplicate SQL column identifiers, or contains unsupported column types without
 * an explicit {@code @SnapshotColumn(codec = ...)}.</p>
 */
final class SnapshotSqlValidator {

    private static final String PERSISTENCE_SERVICE_FQCN =
        "org.pipelineframework.plugin.persistence.PersistenceService";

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
        List<PipelineAspectModel> persistenceAspects = findPersistenceAspects(ctx.getAspectModels());
        if (persistenceAspects.isEmpty()) {
            return;
        }
        Elements elements = ctx.getProcessingEnv().getElementUtils();
        if (elements == null) {
            return;
        }
        Set<String> candidateTypes = resolveCandidateTypes(ctx, persistenceAspects);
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

    private List<PipelineAspectModel> findPersistenceAspects(List<PipelineAspectModel> aspects) {
        if (aspects == null || aspects.isEmpty()) {
            return List.of();
        }
        return aspects.stream()
            .filter(aspect -> aspect != null && aspect.config() != null)
            .filter(aspect -> PERSISTENCE_SERVICE_FQCN.equals(
                String.valueOf(aspect.config().getOrDefault("pluginImplementationClass", "")).trim()))
            .toList();
    }

    private Set<String> resolveCandidateTypes(
        PipelineCompilationContext ctx,
        List<PipelineAspectModel> persistenceAspects
    ) {
        Set<String> candidates = new LinkedHashSet<>();
        PipelineTemplateConfig template = ctx.getPipelineTemplateConfig();
        List<PipelineStepModel> steps = ctx.getStepModels() == null ? List.of() : ctx.getStepModels();

        for (PipelineAspectModel aspect : persistenceAspects) {
            if (aspect.targetTypes() != null && !aspect.targetTypes().isEmpty()) {
                for (String targetType : aspect.targetTypes()) {
                    resolveTemplateOrQualifiedType(targetType, template).ifPresent(candidates::add);
                }
                continue;
            }
            Set<String> targetSteps = extractTargetSteps(aspect);
            for (PipelineStepModel step : steps) {
                if (step == null || step.sideEffect()) {
                    continue;
                }
                if (aspect.scope() == AspectScope.STEPS && !matchesTargetStep(targetSteps, step.serviceName())) {
                    continue;
                }
                TypeMapping mapping = aspect.position() == AspectPosition.BEFORE_STEP
                    ? step.inputMapping()
                    : step.outputMapping();
                if (mapping == null || mapping.domainType() == null) {
                    continue;
                }
                String domainTypeName = mapping.domainType().toString();
                Optional<String> mapped = resolvePersistenceRepresentation(domainTypeName, template);
                candidates.add(mapped.orElse(domainTypeName));
            }
        }
        return candidates;
    }

    private Optional<String> resolveTemplateOrQualifiedType(String typeName, PipelineTemplateConfig template) {
        if (typeName == null || typeName.isBlank()) {
            return Optional.empty();
        }
        String trimmed = typeName.trim();
        if (template != null && template.dialect() == PipelineTemplateDialect.V3 && template.typeModel() != null) {
            Optional<String> mapped = template.typeModel().representationMapping(trimmed, "persistence")
                .flatMap(RepresentationMapping::representationType)
                .filter(name -> !name.isBlank());
            if (mapped.isPresent()) {
                return mapped;
            }
            if (!trimmed.contains(".") && template.basePackage() != null && !template.basePackage().isBlank()) {
                return Optional.of(template.basePackage() + ".domain." + trimmed);
            }
        }
        return Optional.of(trimmed);
    }

    private Optional<String> resolvePersistenceRepresentation(String domainFqcn, PipelineTemplateConfig template) {
        if (template == null
            || template.dialect() != PipelineTemplateDialect.V3
            || template.typeModel() == null
            || domainFqcn == null
            || domainFqcn.isBlank()) {
            return Optional.empty();
        }
        int lastDot = domainFqcn.lastIndexOf('.');
        String simpleName = lastDot >= 0 ? domainFqcn.substring(lastDot + 1) : domainFqcn;
        return template.typeModel().representationMapping(simpleName, "persistence")
            .flatMap(RepresentationMapping::representationType)
            .filter(name -> !name.isBlank());
    }

    private Set<String> extractTargetSteps(PipelineAspectModel aspect) {
        Object configured = aspect.config() == null ? null : aspect.config().get("targetSteps");
        if (configured == null) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        if (configured instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null && !item.toString().isBlank()) {
                    result.add(item.toString().trim());
                }
            }
        } else if (!configured.toString().isBlank()) {
            result.add(configured.toString().trim());
        }
        return result;
    }

    private boolean matchesTargetStep(Set<String> targetSteps, String serviceName) {
        if (targetSteps.isEmpty() || serviceName == null) {
            return false;
        }
        String normalizedService = AspectExpansionProcessor.normalizeStepToken(serviceName);
        for (String target : targetSteps) {
            if (target.equals(serviceName) || (target + "Service").equals(serviceName)) {
                return true;
            }
            String normalizedTarget = AspectExpansionProcessor.normalizeStepToken(target);
            if (!normalizedService.isBlank() && !normalizedTarget.isBlank()
                && normalizedService.equalsIgnoreCase(normalizedTarget)) {
                return true;
            }
        }
        return false;
    }
}
