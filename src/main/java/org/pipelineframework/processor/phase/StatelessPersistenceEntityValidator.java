package org.pipelineframework.processor.phase;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;

import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateDialect;
import org.pipelineframework.config.template.RepresentationMapping;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.AspectPosition;
import org.pipelineframework.processor.ir.AspectScope;
import org.pipelineframework.processor.ir.PipelineAspectModel;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.TypeMapping;

/**
 * Validates at compile time that persistence entities targeted by
 * {@code StatelessReactivePersistenceProvider} do not rely on JPA relationship collections,
 * relationship cascades, or lazy association proxies that {@code Mutiny.StatelessSession} cannot manage.
 */
final class StatelessPersistenceEntityValidator {

    static final String STATELESS_PROVIDER_FQCN =
        "org.pipelineframework.plugin.persistence.provider.StatelessReactivePersistenceProvider";
    static final String STATELESS_PROVIDER_SIMPLE = "StatelessReactivePersistenceProvider";
    private static final String PERSISTENCE_SERVICE_FQCN =
        "org.pipelineframework.plugin.persistence.PersistenceService";

    private static final String JPA_ENTITY = "jakarta.persistence.Entity";
    private static final String JPA_ENTITY_LISTENERS = "jakarta.persistence.EntityListeners";
    private static final Set<String> UNSUPPORTED_COLLECTION_ASSOCIATIONS = Set.of(
        "jakarta.persistence.OneToMany",
        "jakarta.persistence.ManyToMany",
        "jakarta.persistence.ElementCollection");
    private static final Set<String> SINGLE_VALUED_ASSOCIATIONS = Set.of(
        "jakarta.persistence.OneToOne",
        "jakarta.persistence.ManyToOne");
    private static final Set<String> UNSUPPORTED_POST_CALLBACKS = Set.of(
        "jakarta.persistence.PostPersist",
        "jakarta.persistence.PostUpdate");

    void validate(PipelineCompilationContext ctx) {
        if (ctx == null || ctx.getProcessingEnv() == null) {
            return;
        }
        List<PipelineAspectModel> persistenceAspects = findPersistenceAspects(ctx.getAspectModels());
        if (persistenceAspects.isEmpty()) {
            return;
        }
        String globalProvider = ctx.getCompilerOptions() == null
            ? null
            : ctx.getCompilerOptions().asMap().get("persistence.provider.class");

        Elements elements = ctx.getProcessingEnv().getElementUtils();
        Set<String> candidateEntityTypes = resolveCandidateEntityTypes(
            ctx, persistenceAspects, globalProvider);
        if (candidateEntityTypes.isEmpty()) {
            return;
        }

        for (String entityClassName : candidateEntityTypes) {
            TypeElement entityType = elements.getTypeElement(entityClassName);
            if (entityType == null || !hasAnnotation(entityType, JPA_ENTITY)) {
                continue;
            }
            validateEntityHierarchy(ctx, entityType);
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

    private String aspectProviderClass(PipelineAspectModel aspect) {
        if (aspect == null || aspect.config() == null) {
            return "";
        }
        Object raw = aspect.config().get("providerClass");
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    static boolean isStatelessProvider(String configured) {
        if (configured == null || configured.isBlank()) {
            return false;
        }
        String trimmed = configured.trim();
        return STATELESS_PROVIDER_FQCN.equals(trimmed) || STATELESS_PROVIDER_SIMPLE.equals(trimmed);
    }

    static boolean isStatelessActive(String configured) {
        return configured == null || configured.isBlank() || isStatelessProvider(configured);
    }

    private Set<String> resolveCandidateEntityTypes(
        PipelineCompilationContext ctx,
        List<PipelineAspectModel> persistenceAspects,
        String globalProvider
    ) {
        Set<String> candidates = new LinkedHashSet<>();
        PipelineTemplateConfig template = ctx.getPipelineTemplateConfig();
        List<PipelineStepModel> steps = ctx.getStepModels() == null ? List.of() : ctx.getStepModels();

        for (PipelineAspectModel aspect : persistenceAspects) {
            String aspectProvider = aspectProviderClass(aspect);
            String effectiveProvider = aspectProvider.isBlank() ? globalProvider : aspectProvider;
            if (!isStatelessActive(effectiveProvider)) {
                continue;
            }
            collectAspectCandidates(aspect, steps, template, candidates);
        }
        return candidates;
    }

    private void collectAspectCandidates(
        PipelineAspectModel aspect,
        List<PipelineStepModel> steps,
        PipelineTemplateConfig template,
        Set<String> candidates
    ) {
        if (aspect.targetTypes() != null && !aspect.targetTypes().isEmpty()) {
            for (String targetType : aspect.targetTypes()) {
                resolveTemplateOrQualifiedType(targetType, template).ifPresent(candidates::add);
            }
            return;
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

    private Optional<String> resolvePersistenceRepresentation(
        String domainFqcn,
        PipelineTemplateConfig template
    ) {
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
        for (String target : targetSteps) {
            if (target.equals(serviceName) || (target + "Service").equals(serviceName)) {
                return true;
            }
        }
        return false;
    }

    private void validateEntityHierarchy(PipelineCompilationContext ctx, TypeElement rootEntity) {
        TypeElement current = rootEntity;
        Set<String> visited = new LinkedHashSet<>();
        while (current != null && visited.add(current.getQualifiedName().toString())) {
            if ("java.lang.Object".contentEquals(current.getQualifiedName())) {
                break;
            }
            if (hasAnnotation(current, JPA_ENTITY_LISTENERS)) {
                ctx.getCompilerDiagnostics().error(
                    "Entity '" + rootEntity.getQualifiedName() + "' (via '" + current.getQualifiedName()
                        + "') declares @EntityListeners, which is incompatible with the default "
                        + STATELESS_PROVIDER_SIMPLE + " (Mutiny.StatelessSession does not execute external "
                        + "JPA entity listeners). Move the logic into @PrePersist/@PreUpdate or opt in to "
                        + "managed JPA with -Apersistence.provider.class=org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider.");
            }
            for (Element enclosed : current.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.FIELD && enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }
                validateMember(ctx, rootEntity, enclosed);
            }
            TypeMirror superclass = current.getSuperclass();
            if (superclass == null || superclass.getKind() != TypeKind.DECLARED) {
                break;
            }
            Element superElement = ((DeclaredType) superclass).asElement();
            current = superElement instanceof TypeElement superType ? superType : null;
        }
    }

    private void validateMember(PipelineCompilationContext ctx, TypeElement rootEntity, Element member) {
        String entityName = rootEntity.getQualifiedName().toString();
        String memberName = member.getSimpleName().toString();
        for (AnnotationMirror mirror : member.getAnnotationMirrors()) {
            String annotationName = annotationQualifiedName(mirror);
            if (UNSUPPORTED_COLLECTION_ASSOCIATIONS.contains(annotationName)) {
                ctx.getCompilerDiagnostics().error(
                    "Entity '" + entityName + "' member '" + memberName + "' declares @"
                        + simpleName(annotationName) + ", which is incompatible with the default "
                        + STATELESS_PROVIDER_SIMPLE + " (Mutiny.StatelessSession does not manage "
                        + "collection associations or JPA cascades). Map to a flat snapshot entity "
                        + "or opt in to managed JPA with -Apersistence.provider.class=org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider.");
                continue;
            }
            if (UNSUPPORTED_POST_CALLBACKS.contains(annotationName)) {
                ctx.getCompilerDiagnostics().error(
                    "Entity '" + entityName + "' member '" + memberName + "' declares @"
                        + simpleName(annotationName) + ", which is incompatible with the default "
                        + STATELESS_PROVIDER_SIMPLE + " (Mutiny.StatelessSession does not invoke post-commit "
                        + "JPA entity callbacks). Remove the callback or opt in to managed JPA with "
                        + "-Apersistence.provider.class=org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider.");
                continue;
            }
            if (SINGLE_VALUED_ASSOCIATIONS.contains(annotationName)) {
                if (hasNonEmptyCascade(mirror)) {
                    ctx.getCompilerDiagnostics().error(
                        "Entity '" + entityName + "' member '" + memberName + "' declares @"
                            + simpleName(annotationName) + "(cascade=...), which is incompatible with the default "
                            + STATELESS_PROVIDER_SIMPLE + " (Mutiny.StatelessSession does not execute "
                            + "JPA cascades). Map to a flat snapshot entity or opt in to managed JPA with "
                            + "-Apersistence.provider.class=org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider.");
                }
                if (hasLazyFetch(mirror)) {
                    ctx.getCompilerDiagnostics().error(
                        "Entity '" + entityName + "' member '" + memberName + "' declares @"
                            + simpleName(annotationName) + "(fetch=LAZY), which is incompatible with the default "
                            + STATELESS_PROVIDER_SIMPLE + " (Mutiny.StatelessSession has no first-level "
                            + "persistence context for lazy proxies). Map to a flat snapshot entity or "
                            + "opt in to managed JPA with -Apersistence.provider.class=org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider.");
                }
            }
        }
    }

    private boolean hasAnnotation(TypeElement element, String annotationFqcn) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (annotationFqcn.equals(annotationQualifiedName(mirror))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasNonEmptyCascade(AnnotationMirror mirror) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (!"cascade".contentEquals(entry.getKey().getSimpleName())) {
                continue;
            }
            Object value = entry.getValue().getValue();
            if (value instanceof List<?> list) {
                return !list.isEmpty();
            }
            return value != null;
        }
        return false;
    }

    private boolean hasLazyFetch(AnnotationMirror mirror) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (!"fetch".contentEquals(entry.getKey().getSimpleName())) {
                continue;
            }
            Object value = entry.getValue().getValue();
            if (value instanceof VariableElement enumConstant) {
                return "LAZY".contentEquals(enumConstant.getSimpleName());
            }
            return value != null && "LAZY".equals(value.toString());
        }
        return false;
    }

    private String annotationQualifiedName(AnnotationMirror mirror) {
        Element element = mirror.getAnnotationType().asElement();
        if (element instanceof TypeElement typeElement) {
            return typeElement.getQualifiedName().toString();
        }
        return "";
    }

    private String simpleName(String fqcn) {
        int lastDot = fqcn.lastIndexOf('.');
        return lastDot >= 0 ? fqcn.substring(lastDot + 1) : fqcn;
    }
}
