package org.pipelineframework.processor.phase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilerDiagnostics;
import org.pipelineframework.processor.PipelineCompilerOptions;
import org.pipelineframework.processor.ir.AspectPosition;
import org.pipelineframework.processor.ir.AspectScope;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.PipelineAspectModel;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.ir.TypeMapping;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StatelessPersistenceEntityValidatorTest {

    @TempDir
    Path tempDir;

    @Test
    void acceptsFlatSnapshotEntityUnderStatelessProvider() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "FlatPayment",
            """
            package com.example.entity;
            import jakarta.persistence.Entity;
            @Entity
            public class FlatPayment {
                private String id;
                private String recipient;
            }
            """,
            StatelessPersistenceEntityValidator.STATELESS_PROVIDER_FQCN);

        assertTrue(errors.isEmpty(), () -> "Expected no errors for flat snapshot entity, got: " + errors);
    }

    @Test
    void rejectsOneToManyAssociationUnderStatelessProvider() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "OrderWithItems",
            """
            package com.example.entity;
            import java.util.List;
            import jakarta.persistence.Entity;
            import jakarta.persistence.OneToMany;
            @Entity
            public class OrderWithItems {
                @OneToMany
                private List<String> items;
            }
            """,
            StatelessPersistenceEntityValidator.STATELESS_PROVIDER_FQCN);

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(e -> e.contains("@OneToMany") && e.contains("items")));
    }

    @Test
    void rejectsManyToOneCascadeAndLazyFetchUnderStatelessProvider() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "OrderWithCustomer",
            """
            package com.example.entity;
            import jakarta.persistence.CascadeType;
            import jakarta.persistence.Entity;
            import jakarta.persistence.FetchType;
            import jakarta.persistence.ManyToOne;
            import jakarta.persistence.OneToOne;
            @Entity
            public class OrderWithCustomer {
                @ManyToOne(cascade = CascadeType.PERSIST)
                private Object customer;
                @OneToOne(fetch = FetchType.LAZY)
                private Object billing;
            }
            """,
            StatelessPersistenceEntityValidator.STATELESS_PROVIDER_SIMPLE);

        assertTrue(errors.stream().anyMatch(e -> e.contains("@ManyToOne(cascade=...)") && e.contains("customer")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("@OneToOne(fetch=LAZY)") && e.contains("billing")));
    }

    @Test
    void ignoresJpaAssociationsWhenManagedProviderIsSelected() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "ManagedOrder",
            """
            package com.example.entity;
            import java.util.List;
            import jakarta.persistence.Entity;
            import jakarta.persistence.OneToMany;
            @Entity
            public class ManagedOrder {
                @OneToMany
                private List<String> items;
            }
            """,
            "org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider");

        assertTrue(errors.isEmpty(), () -> "Managed provider should allow @OneToMany, got: " + errors);
    }

    @Test
    void validatesByDefaultWhenProviderClassIsUnsetAndRejectsEntityListenersAndPostCallbacks() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "DefaultStatelessViolations",
            """
            package com.example.entity;
            import java.util.List;
            import jakarta.persistence.Entity;
            import jakarta.persistence.EntityListeners;
            import jakarta.persistence.OneToMany;
            import jakarta.persistence.PostPersist;
            import jakarta.persistence.PostUpdate;
            import jakarta.persistence.PrePersist;
            import jakarta.persistence.PreUpdate;
            @Entity
            @EntityListeners(Object.class)
            public class DefaultStatelessViolations {
                @OneToMany
                private List<String> items;
                @PrePersist
                protected void prePersist() {}
                @PreUpdate
                protected void preUpdate() {}
                @PostPersist
                protected void postPersist() {}
                @PostUpdate
                protected void postUpdate() {}
            }
            """,
            "");

        assertTrue(errors.stream().anyMatch(e -> e.contains("@EntityListeners")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("@OneToMany")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("@PostPersist")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("@PostUpdate")));
        assertFalse(errors.stream().anyMatch(e -> e.contains("@PrePersist") && e.contains("declares @PrePersist")),
            () -> "@PrePersist should be allowed under stateless provider, got: " + errors);
        assertFalse(errors.stream().anyMatch(e -> e.contains("@PreUpdate") && e.contains("declares @PreUpdate")),
            () -> "@PreUpdate should be allowed under stateless provider, got: " + errors);
    }

    @Test
    void acceptsPrePersistAndPreUpdateUnderDefaultStatelessProvider() throws Exception {
        List<String> errors = runValidatorOnEntity(
            "ValidPrePersistEntity",
            """
            package com.example.entity;
            import jakarta.persistence.Entity;
            import jakarta.persistence.PrePersist;
            import jakarta.persistence.PreUpdate;
            @Entity
            public class ValidPrePersistEntity {
                private String id;
                @PrePersist
                protected void computeId() {}
                @PreUpdate
                protected void validateUpdate() {}
            }
            """,
            null);

        assertTrue(errors.isEmpty(), () -> "Expected @PrePersist/@PreUpdate entity to pass, got: " + errors);
    }

    @Test
    void honoursExcludeSuperclassListenersWhileStillCheckingOwnListenersAndSuperclassFields() throws Exception {
        List<String> excludedCleanErrors = runValidatorOnSources(
            "ChildExcludingSuperListeners",
            Map.of(
                "BaseListened",
                """
                package com.example.entity;
                import jakarta.persistence.EntityListeners;
                @EntityListeners(Object.class)
                public class BaseListened {
                    protected String id;
                }
                """,
                "ChildExcludingSuperListeners",
                """
                package com.example.entity;
                import jakarta.persistence.Entity;
                import jakarta.persistence.ExcludeSuperclassListeners;
                @Entity
                @ExcludeSuperclassListeners
                public class ChildExcludingSuperListeners extends BaseListened {
                    private String payload;
                }
                """),
            null,
            null);
        assertTrue(excludedCleanErrors.isEmpty(),
            () -> "@ExcludeSuperclassListeners should suppress superclass @EntityListeners error, got: " + excludedCleanErrors);

        List<String> ownListenerAndSuperFieldErrors = runValidatorOnSources(
            "ChildWithOwnListener",
            Map.of(
                "BaseListenedWithCollection",
                """
                package com.example.entity;
                import java.util.List;
                import jakarta.persistence.EntityListeners;
                import jakarta.persistence.OneToMany;
                @EntityListeners(Object.class)
                public class BaseListenedWithCollection {
                    @OneToMany
                    protected List<String> items;
                }
                """,
                "ChildWithOwnListener",
                """
                package com.example.entity;
                import jakarta.persistence.Entity;
                import jakarta.persistence.EntityListeners;
                import jakarta.persistence.ExcludeSuperclassListeners;
                @Entity
                @ExcludeSuperclassListeners
                @EntityListeners(Object.class)
                public class ChildWithOwnListener extends BaseListenedWithCollection {
                }
                """),
            null,
            null);
        assertTrue(ownListenerAndSuperFieldErrors.stream().anyMatch(e -> e.contains("@EntityListeners") && e.contains("ChildWithOwnListener")));
        assertTrue(ownListenerAndSuperFieldErrors.stream().anyMatch(e -> e.contains("@OneToMany") && e.contains("items")));
        assertFalse(ownListenerAndSuperFieldErrors.stream().anyMatch(e -> e.contains("BaseListenedWithCollection")),
            () -> "Superclass @EntityListeners must stay excluded, got: " + ownListenerAndSuperFieldErrors);
    }

    @Test
    void validatesEmbeddedAttributesRecursivelyWithCycleProtectionAndAcceptsScalarEmbeddables() throws Exception {
        List<String> nestedCollectionErrors = runValidatorOnSources(
            "PaymentWithEmbeddedCollection",
            Map.of(
                "DetailsWithCollection",
                """
                package com.example.entity;
                import java.util.List;
                import jakarta.persistence.ElementCollection;
                import jakarta.persistence.Embeddable;
                @Embeddable
                public class DetailsWithCollection {
                    @ElementCollection
                    private List<String> references;
                }
                """,
                "PaymentWithEmbeddedCollection",
                """
                package com.example.entity;
                import jakarta.persistence.Embedded;
                import jakarta.persistence.Entity;
                @Entity
                public class PaymentWithEmbeddedCollection {
                    @Embedded
                    private DetailsWithCollection details;
                }
                """),
            null,
            null);
        assertTrue(nestedCollectionErrors.stream().anyMatch(
            e -> e.contains("@ElementCollection") && e.contains("details.references")),
            () -> "Expected nested @ElementCollection inside @Embedded to fail, got: " + nestedCollectionErrors);

        List<String> scalarAndCyclicErrors = runValidatorOnSources(
            "PaymentWithScalarEmbeddable",
            Map.of(
                "ScalarDetails",
                """
                package com.example.entity;
                import jakarta.persistence.Embeddable;
                @Embeddable
                public class ScalarDetails {
                    private String currency;
                    private ScalarDetails cyclicSelf;
                }
                """,
                "PaymentWithScalarEmbeddable",
                """
                package com.example.entity;
                import jakarta.persistence.Embedded;
                import jakarta.persistence.Entity;
                @Entity
                public class PaymentWithScalarEmbeddable {
                    @Embedded
                    private ScalarDetails details;
                }
                """),
            null,
            null);
        assertTrue(scalarAndCyclicErrors.isEmpty(),
            () -> "Scalar embeddable with cycle protection should pass cleanly, got: " + scalarAndCyclicErrors);
    }

    @Test
    void instructsAspectProviderOverrideWhenAspectExplicitlySelectsStateless() throws Exception {
        List<String> errors = runValidatorOnSources(
            "AspectExplicitOrder",
            Map.of(
                "AspectExplicitOrder",
                """
                package com.example.entity;
                import java.util.List;
                import jakarta.persistence.Entity;
                import jakarta.persistence.OneToMany;
                @Entity
                public class AspectExplicitOrder {
                    @OneToMany
                    private List<String> lines;
                }
                """),
            "org.pipelineframework.plugin.persistence.provider.ReactivePanachePersistenceProvider",
            StatelessPersistenceEntityValidator.STATELESS_PROVIDER_FQCN);
        assertTrue(errors.stream().anyMatch(
            e -> e.contains("@OneToMany") && e.contains("aspect's providerClass")),
            () -> "Explicit aspect providerClass must mention changing aspect's providerClass, got: " + errors);
    }

    @Test
    void ignoresUnobservedV3PersistenceRepresentationUnderGlobalStatelessProvider() throws Exception {
        Path jpaDir = tempDir.resolve("jakarta/persistence");
        Path entityDir = tempDir.resolve("com/example/entity");
        Files.createDirectories(jpaDir);
        Files.createDirectories(entityDir);

        Files.writeString(jpaDir.resolve("Entity.java"),
            "package jakarta.persistence; public @interface Entity {}");
        Files.writeString(jpaDir.resolve("CascadeType.java"),
            "package jakarta.persistence; public enum CascadeType { ALL, PERSIST, MERGE, REMOVE, REFRESH, DETACH }");
        Files.writeString(jpaDir.resolve("FetchType.java"),
            "package jakarta.persistence; public enum FetchType { LAZY, EAGER }");
        Files.writeString(jpaDir.resolve("OneToMany.java"),
            "package jakarta.persistence; public @interface OneToMany { CascadeType[] cascade() default {}; FetchType fetch() default FetchType.LAZY; }");
        Files.writeString(entityDir.resolve("ObservedFlatPayment.java"), """
            package com.example.entity;
            import jakarta.persistence.Entity;
            @Entity
            public class ObservedFlatPayment {
                private String id;
            }
            """);
        Files.writeString(entityDir.resolve("UnusedCustomer.java"), """
            package com.example.entity;
            import java.util.List;
            import jakarta.persistence.Entity;
            import jakarta.persistence.OneToMany;
            @Entity
            public class UnusedCustomer {
                @OneToMany
                private List<String> orders;
            }
            """);

        List<String> capturedErrors = new ArrayList<>();
        AbstractProcessor processor = new AbstractProcessor() {
            private boolean ran;

            @Override
            public Set<String> getSupportedAnnotationTypes() {
                return Set.of("*");
            }

            @Override
            public SourceVersion getSupportedSourceVersion() {
                return SourceVersion.RELEASE_21;
            }

            @Override
            public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                if (ran || roundEnv.processingOver()) {
                    return false;
                }
                ran = true;
                PipelineCompilationContext ctx = mock(PipelineCompilationContext.class);
                PipelineCompilerDiagnostics diagnostics = mock(PipelineCompilerDiagnostics.class);
                org.mockito.Mockito.doAnswer(invocation -> {
                    capturedErrors.add(invocation.getArgument(0));
                    return null;
                }).when(diagnostics).error(org.mockito.ArgumentMatchers.anyString());

                org.pipelineframework.config.template.PipelineTemplateConfig template =
                    mock(org.pipelineframework.config.template.PipelineTemplateConfig.class);
                org.pipelineframework.config.template.PipelineTemplateTypeModel typeModel =
                    mock(org.pipelineframework.config.template.PipelineTemplateTypeModel.class);
                org.pipelineframework.config.template.RepresentationMapping paymentRep =
                    mock(org.pipelineframework.config.template.RepresentationMapping.class);
                org.pipelineframework.config.template.RepresentationMapping customerRep =
                    mock(org.pipelineframework.config.template.RepresentationMapping.class);
                when(paymentRep.representationType()).thenReturn(java.util.Optional.of("com.example.entity.ObservedFlatPayment"));
                when(customerRep.representationType()).thenReturn(java.util.Optional.of("com.example.entity.UnusedCustomer"));
                when(template.dialect()).thenReturn(org.pipelineframework.config.template.PipelineTemplateDialect.V3);
                when(template.typeModel()).thenReturn(typeModel);
                when(typeModel.representationMapping("Payment", "persistence")).thenReturn(java.util.Optional.of(paymentRep));
                when(typeModel.representationMapping("Customer", "persistence")).thenReturn(java.util.Optional.of(customerRep));

                when(ctx.getProcessingEnv()).thenReturn(processingEnv);
                when(ctx.getCompilerDiagnostics()).thenReturn(diagnostics);
                when(ctx.getPipelineTemplateConfig()).thenReturn(template);
                when(ctx.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(
                    Map.of("persistence.provider.class", StatelessPersistenceEntityValidator.STATELESS_PROVIDER_FQCN)));

                PipelineAspectModel persistenceAspect = new PipelineAspectModel(
                    "persistence",
                    AspectScope.STEPS,
                    AspectPosition.AFTER_STEP,
                    0,
                    Map.of(
                        "pluginImplementationClass", "org.pipelineframework.plugin.persistence.PersistenceService",
                        "targetSteps", List.of("ProcessPayment")));
                when(ctx.getAspectModels()).thenReturn(List.of(persistenceAspect));

                ClassName paymentDomain = ClassName.get("com.example.domain", "Payment");
                PipelineStepModel step = new PipelineStepModel.Builder()
                    .serviceName("ProcessPaymentService")
                    .servicePackage("com.example.service")
                    .serviceClassName(ClassName.get("com.example.service", "ProcessPaymentService"))
                    .streamingShape(StreamingShape.UNARY_UNARY)
                    .executionMode(ExecutionMode.DEFAULT)
                    .inputMapping(new TypeMapping(paymentDomain, null, false))
                    .outputMapping(new TypeMapping(paymentDomain, null, false))
                    .enabledTargets(Set.of())
                    .build();
                when(ctx.getStepModels()).thenReturn(List.of(step));

                new StatelessPersistenceEntityValidator().validate(ctx);
                return false;
            }
        };

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path outDir = Files.createDirectories(tempDir.resolve("out-unobserved"));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var walk = Files.walk(tempDir)) {
            List<Path> sources = walk.filter(p -> p.toString().endsWith(".java")).toList();
            var task = compiler.getTask(null, manager, diagnostics,
                List.of("-d", outDir.toString()), null, manager.getJavaFileObjectsFromPaths(sources));
            task.setProcessors(List.of(processor));
            assertTrue(task.call(), () -> "Test fixture compilation failed: " + diagnostics.getDiagnostics());
        }

        assertTrue(capturedErrors.isEmpty(),
            () -> "Unobserved V3 Customer persistence mapping should not be validated, got: " + capturedErrors);
    }

    private List<String> runValidatorOnEntity(
        String entitySimpleName,
        String entitySource,
        String providerClassOption
    ) throws Exception {
        return runValidatorOnSources(entitySimpleName, Map.of(entitySimpleName, entitySource), providerClassOption, null);
    }

    @Test
    void validatesStepScopedPersistenceTargetsUsingNormalizedTokens() throws Exception {
        String source = """
            package com.example.entity;
            import jakarta.persistence.Entity;
            import jakarta.persistence.OneToMany;
            import java.util.List;
            @Entity
            public class OrderWithLines {
                @OneToMany
                public List<String> lines;
            }
            """;
        for (String target : List.of("Process_Payment", "Process Payment", "Payment")) {
            List<String> errors = runValidatorOnSources(
                "OrderWithLines",
                Map.of("OrderWithLines", source),
                null,
                null,
                List.of(target));
            assertTrue(
                errors.stream().anyMatch(msg -> msg.contains("@OneToMany")),
                () -> "Expected @OneToMany diagnostic for targetSteps=[" + target + "], got: " + errors);
        }
    }

    private List<String> runValidatorOnSources(
        String rootEntitySimpleName,
        Map<String, String> entitySources,
        String providerClassOption,
        String aspectProviderClass
    ) throws Exception {
        return runValidatorOnSources(rootEntitySimpleName, entitySources, providerClassOption, aspectProviderClass, null);
    }

    private List<String> runValidatorOnSources(
        String rootEntitySimpleName,
        Map<String, String> entitySources,
        String providerClassOption,
        String aspectProviderClass,
        List<String> targetSteps
    ) throws Exception {
        Path caseDir = Files.createTempDirectory(tempDir, "case-" + rootEntitySimpleName + "-");
        Path jpaDir = caseDir.resolve("jakarta/persistence");
        Path entityDir = caseDir.resolve("com/example/entity");
        Files.createDirectories(jpaDir);
        Files.createDirectories(entityDir);

        Files.writeString(jpaDir.resolve("Entity.java"),
            "package jakarta.persistence; public @interface Entity {}");
        Files.writeString(jpaDir.resolve("Embeddable.java"),
            "package jakarta.persistence; public @interface Embeddable {}");
        Files.writeString(jpaDir.resolve("Embedded.java"),
            "package jakarta.persistence; public @interface Embedded {}");
        Files.writeString(jpaDir.resolve("EmbeddedId.java"),
            "package jakarta.persistence; public @interface EmbeddedId {}");
        Files.writeString(jpaDir.resolve("Transient.java"),
            "package jakarta.persistence; public @interface Transient {}");
        Files.writeString(jpaDir.resolve("CascadeType.java"),
            "package jakarta.persistence; public enum CascadeType { ALL, PERSIST, MERGE, REMOVE, REFRESH, DETACH }");
        Files.writeString(jpaDir.resolve("FetchType.java"),
            "package jakarta.persistence; public enum FetchType { LAZY, EAGER }");
        Files.writeString(jpaDir.resolve("OneToMany.java"),
            "package jakarta.persistence; public @interface OneToMany { CascadeType[] cascade() default {}; FetchType fetch() default FetchType.LAZY; }");
        Files.writeString(jpaDir.resolve("ManyToMany.java"),
            "package jakarta.persistence; public @interface ManyToMany { CascadeType[] cascade() default {}; FetchType fetch() default FetchType.LAZY; }");
        Files.writeString(jpaDir.resolve("ElementCollection.java"),
            "package jakarta.persistence; public @interface ElementCollection { FetchType fetch() default FetchType.LAZY; }");
        Files.writeString(jpaDir.resolve("ManyToOne.java"),
            "package jakarta.persistence; public @interface ManyToOne { CascadeType[] cascade() default {}; FetchType fetch() default FetchType.EAGER; }");
        Files.writeString(jpaDir.resolve("OneToOne.java"),
            "package jakarta.persistence; public @interface OneToOne { CascadeType[] cascade() default {}; FetchType fetch() default FetchType.EAGER; }");
        Files.writeString(jpaDir.resolve("EntityListeners.java"),
            "package jakarta.persistence; public @interface EntityListeners { Class<?>[] value(); }");
        Files.writeString(jpaDir.resolve("ExcludeSuperclassListeners.java"),
            "package jakarta.persistence; public @interface ExcludeSuperclassListeners {}");
        Files.writeString(jpaDir.resolve("PrePersist.java"),
            "package jakarta.persistence; public @interface PrePersist {}");
        Files.writeString(jpaDir.resolve("PreUpdate.java"),
            "package jakarta.persistence; public @interface PreUpdate {}");
        Files.writeString(jpaDir.resolve("PostPersist.java"),
            "package jakarta.persistence; public @interface PostPersist {}");
        Files.writeString(jpaDir.resolve("PostUpdate.java"),
            "package jakarta.persistence; public @interface PostUpdate {}");
        for (Map.Entry<String, String> entry : entitySources.entrySet()) {
            Files.writeString(entityDir.resolve(entry.getKey() + ".java"), entry.getValue());
        }

        List<String> capturedErrors = new ArrayList<>();
        CaptureProcessor processor = new CaptureProcessor(
            rootEntitySimpleName, providerClassOption, aspectProviderClass, targetSteps, capturedErrors);

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path outDir = Files.createDirectories(caseDir.resolve("out"));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var walk = Files.walk(caseDir)) {
            List<Path> sources = walk.filter(p -> p.toString().endsWith(".java")).toList();
            var task = compiler.getTask(null, manager, diagnostics,
                List.of("-d", outDir.toString()), null, manager.getJavaFileObjectsFromPaths(sources));
            task.setProcessors(List.of(processor));
            assertTrue(task.call(), () -> "Test fixture compilation failed: " + diagnostics.getDiagnostics());
        }
        return capturedErrors;
    }

    @SupportedAnnotationTypes("*")
    @SupportedSourceVersion(SourceVersion.RELEASE_21)
    private static final class CaptureProcessor extends AbstractProcessor {
        private final String entitySimpleName;
        private final String providerClassOption;
        private final String aspectProviderClass;
        private final List<String> targetSteps;
        private final List<String> errors;
        private boolean ran;

        private CaptureProcessor(
            String entitySimpleName,
            String providerClassOption,
            String aspectProviderClass,
            List<String> targetSteps,
            List<String> errors
        ) {
            this.entitySimpleName = entitySimpleName;
            this.providerClassOption = providerClassOption;
            this.aspectProviderClass = aspectProviderClass;
            this.targetSteps = targetSteps;
            this.errors = errors;
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            if (ran || roundEnv.processingOver()) {
                return false;
            }
            ran = true;
            PipelineCompilationContext ctx = mock(PipelineCompilationContext.class);
            PipelineCompilerDiagnostics diagnostics = mock(PipelineCompilerDiagnostics.class);
            org.mockito.Mockito.doAnswer(invocation -> {
                errors.add(invocation.getArgument(0));
                return null;
            }).when(diagnostics).error(org.mockito.ArgumentMatchers.anyString());

            when(ctx.getProcessingEnv()).thenReturn(processingEnv);
            when(ctx.getCompilerDiagnostics()).thenReturn(diagnostics);
            when(ctx.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(
                providerClassOption == null
                    ? Map.of()
                    : Map.of("persistence.provider.class", providerClassOption)));

            Map<String, Object> aspectConfig = new java.util.LinkedHashMap<>();
            aspectConfig.put("pluginImplementationClass", "org.pipelineframework.plugin.persistence.PersistenceService");
            if (aspectProviderClass != null) {
                aspectConfig.put("providerClass", aspectProviderClass);
            }
            if (targetSteps != null) {
                aspectConfig.put("targetSteps", targetSteps);
            }
            PipelineAspectModel persistenceAspect = new PipelineAspectModel(
                "persistence",
                targetSteps == null ? AspectScope.GLOBAL : AspectScope.STEPS,
                AspectPosition.AFTER_STEP,
                0,
                aspectConfig);
            when(ctx.getAspectModels()).thenReturn(List.of(persistenceAspect));

            ClassName entityType = ClassName.get("com.example.entity", entitySimpleName);
            PipelineStepModel step = new PipelineStepModel.Builder()
                .serviceName("ProcessPaymentService")
                .servicePackage("com.example.service")
                .serviceClassName(ClassName.get("com.example.service", "ProcessPaymentService"))
                .streamingShape(StreamingShape.UNARY_UNARY)
                .executionMode(ExecutionMode.DEFAULT)
                .inputMapping(new TypeMapping(entityType, null, false))
                .outputMapping(new TypeMapping(entityType, null, false))
                .enabledTargets(Set.of())
                .build();
            when(ctx.getStepModels()).thenReturn(List.of(step));

            new StatelessPersistenceEntityValidator().validate(ctx);
            return false;
        }
    }
}
