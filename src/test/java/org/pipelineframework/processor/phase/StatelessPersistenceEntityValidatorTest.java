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
        Files.writeString(jpaDir.resolve("PrePersist.java"),
            "package jakarta.persistence; public @interface PrePersist {}");
        Files.writeString(jpaDir.resolve("PreUpdate.java"),
            "package jakarta.persistence; public @interface PreUpdate {}");
        Files.writeString(jpaDir.resolve("PostPersist.java"),
            "package jakarta.persistence; public @interface PostPersist {}");
        Files.writeString(jpaDir.resolve("PostUpdate.java"),
            "package jakarta.persistence; public @interface PostUpdate {}");
        Files.writeString(entityDir.resolve(entitySimpleName + ".java"), entitySource);

        List<String> capturedErrors = new ArrayList<>();
        CaptureProcessor processor = new CaptureProcessor(entitySimpleName, providerClassOption, capturedErrors);

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path outDir = Files.createDirectories(tempDir.resolve("out-" + entitySimpleName));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var walk = Files.walk(tempDir)) {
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
        private final List<String> errors;
        private boolean ran;

        private CaptureProcessor(String entitySimpleName, String providerClassOption, List<String> errors) {
            this.entitySimpleName = entitySimpleName;
            this.providerClassOption = providerClassOption;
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

            PipelineAspectModel persistenceAspect = new PipelineAspectModel(
                "persistence",
                AspectScope.GLOBAL,
                AspectPosition.AFTER_STEP,
                0,
                Map.of("pluginImplementationClass", "org.pipelineframework.plugin.persistence.PersistenceService"));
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
