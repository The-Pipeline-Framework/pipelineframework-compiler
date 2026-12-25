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

package org.pipelineframework.processor.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.pipelineframework.orchestrator.release.PipelineReadQueriesDescriptor;
import org.pipelineframework.orchestrator.release.PipelineReadQueryDescriptor;
import org.pipelineframework.processor.PipelineCompilationContext;

/**
 * Validates {@code @ReadQuery}-annotated JAX-RS methods and emits
 * {@code META-INF/pipeline/read-queries.json} at compile time.
 */
public final class ReadQueryDescriptorGenerator {

    /**
     * Outcome of a read-query descriptor generation attempt in a JSR-269 round.
     */
    public enum Outcome {
        /** No {@code @ReadQuery} elements were discovered; nothing written. */
        NO_QUERIES,
        /** All {@code @ReadQuery} methods validated and descriptor written. */
        WRITTEN,
        /** At least one referenced type was still {@code TypeKind.ERROR}; deferred to a later round. */
        DEFERRED,
        /** Validation failed and diagnostics were reported; descriptor not written. */
        FAILED
    }

    private static final String READ_QUERY_ANNOTATION = "org.pipelineframework.annotation.ReadQuery";
    private static final String JAXRS_PATH = "jakarta.ws.rs.Path";
    private static final String JAXRS_HTTP_METHOD = "jakarta.ws.rs.HttpMethod";
    private static final String JAXRS_QUERY_PARAM = "jakarta.ws.rs.QueryParam";

    private static final Map<String, String> DIRECT_HTTP_METHOD_ANNOTATIONS = Map.of(
        "jakarta.ws.rs.GET", "GET",
        "jakarta.ws.rs.POST", "POST",
        "jakarta.ws.rs.PUT", "PUT",
        "jakarta.ws.rs.PATCH", "PATCH",
        "jakarta.ws.rs.DELETE", "DELETE",
        "jakarta.ws.rs.HEAD", "HEAD",
        "jakarta.ws.rs.OPTIONS", "OPTIONS");

    private static final Set<String> FORBIDDEN_PARAM_ANNOTATIONS = Set.of(
        "jakarta.ws.rs.PathParam",
        "jakarta.ws.rs.FormParam",
        "jakarta.ws.rs.CookieParam",
        "jakarta.ws.rs.MatrixParam",
        "jakarta.ws.rs.BeanParam");

    private static final Set<String> IGNORED_PARAM_ANNOTATIONS = Set.of(
        "jakarta.ws.rs.core.Context",
        "jakarta.ws.rs.HeaderParam");

    private static final Gson CANONICAL_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY_GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private final ProcessingEnvironment processingEnv;

    /**
     * Creates a read-query descriptor generator bound to the given processing environment.
     *
     * @param processingEnv active JSR-269 processing environment
     */
    public ReadQueryDescriptorGenerator(ProcessingEnvironment processingEnv) {
        this.processingEnv = Objects.requireNonNull(processingEnv, "processingEnv");
    }

    /**
     * Validates all discovered {@code @ReadQuery} methods and writes
     * {@code META-INF/pipeline/read-queries.json} when at least one query is declared and valid.
     * When any referenced type is still {@code TypeKind.ERROR} and {@code ctx.isAllowDeferredReadQueries()}
     * is {@code true}, diagnostics and file emission are deferred to a later JSR-269 round.
     *
     * @param ctx pipeline compilation context
     * @return generation outcome for the current round
     * @throws IOException when writing the output resource fails
     */
    public Outcome writeReadQueries(PipelineCompilationContext ctx) throws IOException {
        if (ctx == null || ctx.getSourceInventory() == null) {
            return Outcome.NO_QUERIES;
        }
        Set<? extends Element> rawElements = ctx.getSourceInventory().readQueryElements();
        if (rawElements.isEmpty()) {
            return Outcome.NO_QUERIES;
        }

        List<Element> sortedElements = new ArrayList<>(rawElements);
        sortedElements.sort(Comparator.comparing(ReadQueryDescriptorGenerator::elementSortKey));

        ReadQuerySchemaDeriver deriver = new ReadQuerySchemaDeriver(
            processingEnv.getTypeUtils(), processingEnv.getElementUtils());
        ReadQuerySchemaDeriver.ErrorCollector errors = new ReadQuerySchemaDeriver.ErrorCollector();
        Map<String, Map<String, ValidatedMethod>> byQueryAndMethod = new TreeMap<>();

        for (Element element : sortedElements) {
            Optional<ValidatedMethod> validated = validateElement(element, deriver, errors);
            if (validated.isEmpty()) {
                continue;
            }
            ValidatedMethod entry = validated.orElseThrow();
            Map<String, ValidatedMethod> methodsForQuery = byQueryAndMethod.computeIfAbsent(
                entry.queryId(), ignored -> new TreeMap<>());
            ValidatedMethod duplicate = methodsForQuery.putIfAbsent(entry.httpMethod(), entry);
            if (duplicate != null) {
                errors.addHard("@ReadQuery '" + entry.queryId() + "' declares duplicate HTTP method "
                    + entry.httpMethod() + " on " + duplicate.methodLabel() + " and " + entry.methodLabel());
            }
        }

        if (errors.hasUnresolvedErrors() && ctx.isAllowDeferredReadQueries()) {
            Set<String> owners = new LinkedHashSet<>();
            for (Element element : sortedElements) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    owners.add(owner.getQualifiedName().toString());
                }
            }
            ctx.setDeferredReadQueryOwners(owners);
            return Outcome.DEFERRED;
        }

        List<PipelineReadQueryDescriptor> descriptors = new ArrayList<>();
        for (Map.Entry<String, Map<String, ValidatedMethod>> entry : byQueryAndMethod.entrySet()) {
            String queryId = entry.getKey();
            Map<String, ValidatedMethod> methodEntries = entry.getValue();
            if (methodEntries.size() == 1) {
                ValidatedMethod single = methodEntries.values().iterator().next();
                descriptors.add(new PipelineReadQueryDescriptor(
                    queryId,
                    PipelineReadQueriesDescriptor.expectedPath(queryId),
                    List.of(single.httpMethod()),
                    single.summary(),
                    single.description(),
                    single.inputSchema(),
                    single.outputSchema()));
            } else {
                ValidatedMethod getEntry = methodEntries.get("GET");
                ValidatedMethod postEntry = methodEntries.get("POST");
                if (getEntry == null || postEntry == null) {
                    errors.addHard("@ReadQuery '" + queryId + "' has unexpected HTTP methods: " + methodEntries.keySet());
                    continue;
                }
                if (!getEntry.inputSchema().equals(postEntry.inputSchema())) {
                    errors.addHard("@ReadQuery '" + queryId + "' has conflicting inputSchema between GET ("
                        + getEntry.methodLabel() + ") and POST (" + postEntry.methodLabel() + ")");
                    continue;
                }
                if (!getEntry.outputSchema().equals(postEntry.outputSchema())) {
                    errors.addHard("@ReadQuery '" + queryId + "' has conflicting outputSchema between GET ("
                        + getEntry.methodLabel() + ") and POST (" + postEntry.methodLabel() + ")");
                    continue;
                }
                String mergedSummary = mergeTextField(
                    queryId, "summary", getEntry.summary(), postEntry.summary(), errors);
                String mergedDescription = mergeTextField(
                    queryId, "description", getEntry.description(), postEntry.description(), errors);
                if (mergedSummary == null || mergedDescription == null) {
                    continue;
                }
                descriptors.add(new PipelineReadQueryDescriptor(
                    queryId,
                    PipelineReadQueriesDescriptor.expectedPath(queryId),
                    List.of("GET", "POST"),
                    mergedSummary,
                    mergedDescription,
                    getEntry.inputSchema(),
                    getEntry.outputSchema()));
            }
        }

        if (errors.hasAnyErrors()) {
            for (String error : errors.allErrors()) {
                ctx.getCompilerDiagnostics().error(error);
            }
            return Outcome.FAILED;
        }

        descriptors.sort(Comparator.comparing(PipelineReadQueryDescriptor::queryId));
        List<Map<String, Object>> queryMaps = descriptors.stream()
            .map(ReadQueryDescriptorGenerator::toCanonicalQueryMap)
            .toList();

        Map<String, Object> hashPayload = new LinkedHashMap<>();
        hashPayload.put("schemaVersion", PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION);
        hashPayload.put("queries", queryMaps);

        String descriptorHash = sha256Hex(CANONICAL_GSON.toJson(hashPayload));
        String descriptorVersion = "sha256:" + descriptorHash;

        // Self-validate against the canonical contract record before emitting.
        new PipelineReadQueriesDescriptor(
            PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION,
            descriptorVersion,
            descriptorHash,
            descriptors);

        Map<String, Object> outputPayload = new LinkedHashMap<>();
        outputPayload.put("schemaVersion", PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION);
        outputPayload.put("descriptorVersion", descriptorVersion);
        outputPayload.put("descriptorHash", descriptorHash);
        outputPayload.put("queries", queryMaps);

        FileObject resourceFile = processingEnv.getFiler().createResource(
            StandardLocation.CLASS_OUTPUT, "", PipelineReadQueriesDescriptor.RESOURCE_PATH);
        preserveClassOutputRoot(ctx, resourceFile);
        try (var writer = resourceFile.openWriter()) {
            writer.write(PRETTY_GSON.toJson(outputPayload));
        }
        return Outcome.WRITTEN;
    }

    private Optional<ValidatedMethod> validateElement(
        Element element,
        ReadQuerySchemaDeriver deriver,
        ReadQuerySchemaDeriver.ErrorCollector errors
    ) {
        if (element.getKind() != ElementKind.METHOD || !(element instanceof ExecutableElement method)) {
            errors.addHard("@ReadQuery may only annotate methods: " + element);
            return Optional.empty();
        }
        String methodLabel = describeMethod(method);
        int errorCountBefore = errors.totalCount();

        if (method.getModifiers().contains(Modifier.PRIVATE)) {
            errors.addHard(methodLabel + ": @ReadQuery method must not be private");
        }
        if (method.getModifiers().contains(Modifier.STATIC)) {
            errors.addHard(methodLabel + ": @ReadQuery method must not be static");
        }
        if (method.getModifiers().contains(Modifier.ABSTRACT)) {
            errors.addHard(methodLabel + ": @ReadQuery method must not be abstract");
        }

        Element enclosing = method.getEnclosingElement();
        TypeElement enclosingType = null;
        if (!(enclosing instanceof TypeElement te)) {
            errors.addHard(methodLabel + ": @ReadQuery method must be enclosed in a concrete class");
        } else {
            enclosingType = te;
            if (te.getKind() != ElementKind.CLASS) {
                errors.addHard(methodLabel + ": @ReadQuery enclosing type '" + te.getQualifiedName()
                    + "' must be a concrete class, found " + te.getKind());
            }
            if (te.getModifiers().contains(Modifier.ABSTRACT)) {
                errors.addHard(methodLabel + ": @ReadQuery enclosing class '" + te.getQualifiedName()
                    + "' must not be abstract");
            }
            if (te.getModifiers().contains(Modifier.PRIVATE)) {
                errors.addHard(methodLabel + ": @ReadQuery enclosing class '" + te.getQualifiedName()
                    + "' must not be private");
            }
        }

        AnnotationMirror readQueryMirror = findAnnotation(method, READ_QUERY_ANNOTATION);
        if (readQueryMirror == null) {
            errors.addHard(methodLabel + ": missing @ReadQuery annotation");
            return Optional.empty();
        }

        String queryId = ReadQuerySchemaDeriver.getStringAttribute(readQueryMirror, "value");
        String summary = Objects.requireNonNullElse(
            ReadQuerySchemaDeriver.getStringAttribute(readQueryMirror, "summary"), "");
        String description = Objects.requireNonNullElse(
            ReadQuerySchemaDeriver.getStringAttribute(readQueryMirror, "description"), "");
        TypeMirror inputOverride = resolveOverrideType(
            ReadQuerySchemaDeriver.getTypeAttribute(readQueryMirror, "input"));
        TypeMirror outputOverride = resolveOverrideType(
            ReadQuerySchemaDeriver.getTypeAttribute(readQueryMirror, "output"));

        boolean validQueryId = PipelineReadQueriesDescriptor.isValidQueryId(queryId);
        if (!validQueryId) {
            errors.addHard(methodLabel + ": invalid @ReadQuery id '" + queryId + "'; must match "
                + PipelineReadQueriesDescriptor.QUERY_ID_PATTERN);
        }

        String httpMethod = resolveHttpMethod(method, errors, methodLabel);
        validatePath(enclosingType, method, validQueryId ? queryId : null, errors, methodLabel);

        List<ReadQuerySchemaDeriver.QueryParamBinding> queryParams = new ArrayList<>();
        Set<String> seenQueryParams = new LinkedHashSet<>();
        List<VariableElement> bodyParams = new ArrayList<>();
        for (VariableElement param : method.getParameters()) {
            boolean forbidden = false;
            boolean ignored = false;
            String queryParamName = null;
            for (AnnotationMirror mirror : param.getAnnotationMirrors()) {
                String fqn = ReadQuerySchemaDeriver.annotationFqn(mirror);
                if (FORBIDDEN_PARAM_ANNOTATIONS.contains(fqn)) {
                    errors.addHard(methodLabel + ": parameter '" + param.getSimpleName()
                        + "' uses unsupported JAX-RS annotation @" + fqn);
                    forbidden = true;
                } else if (IGNORED_PARAM_ANNOTATIONS.contains(fqn)) {
                    ignored = true;
                } else if (JAXRS_QUERY_PARAM.equals(fqn)) {
                    queryParamName = ReadQuerySchemaDeriver.getStringAttribute(mirror, "value");
                    if (queryParamName == null || queryParamName.isBlank()) {
                        errors.addHard(methodLabel + ": parameter '" + param.getSimpleName()
                            + "' declares an empty @QueryParam name");
                        forbidden = true;
                    }
                }
            }
            if (forbidden || ignored) {
                continue;
            }
            if (queryParamName != null) {
                if (!seenQueryParams.add(queryParamName)) {
                    errors.addHard(methodLabel + ": duplicate @QueryParam '" + queryParamName + "'");
                } else {
                    queryParams.add(new ReadQuerySchemaDeriver.QueryParamBinding(queryParamName, param));
                }
            } else {
                bodyParams.add(param);
            }
        }

        Map<String, Object> inputSchema = null;
        if (httpMethod != null) {
            if ("GET".equals(httpMethod) && !bodyParams.isEmpty()) {
                errors.addHard(methodLabel + ": GET @ReadQuery method must not declare a request body parameter");
            }
            if ("POST".equals(httpMethod) && !bodyParams.isEmpty() && !queryParams.isEmpty()) {
                errors.addHard(methodLabel
                    + ": POST @ReadQuery method must not combine a request body parameter with @QueryParam parameters");
            }
            if (inputOverride != null) {
                inputSchema = deriver.deriveRootSchema(inputOverride, true, errors, methodLabel + " input");
                if (inputSchema != null && "GET".equals(httpMethod)) {
                    deriver.validateGetInputSchema(inputSchema, errors, methodLabel + " input");
                }
            } else if ("GET".equals(httpMethod)) {
                if (bodyParams.isEmpty()) {
                    inputSchema = deriver.deriveQueryParamsSchema(queryParams, errors, methodLabel + " input");
                }
            } else if ("POST".equals(httpMethod)) {
                if (bodyParams.size() > 1) {
                    errors.addHard(methodLabel + ": POST @ReadQuery method may declare at most one body parameter, found "
                        + bodyParams.size());
                } else if (bodyParams.size() == 1) {
                    inputSchema = deriver.deriveRootSchema(
                        bodyParams.getFirst().asType(), true, errors, methodLabel + " input");
                } else if (!queryParams.isEmpty()) {
                    inputSchema = deriver.deriveQueryParamsSchema(queryParams, errors, methodLabel + " input");
                } else {
                    inputSchema = ReadQuerySchemaDeriver.emptyObjectSchema();
                }
            }
        }

        Map<String, Object> outputSchema;
        if (outputOverride != null) {
            outputSchema = deriver.deriveRootSchema(outputOverride, false, errors, methodLabel + " output");
        } else {
            TypeMirror unwrappedReturn = deriver.unwrapReturnType(
                method.getReturnType(), errors, methodLabel + " output");
            outputSchema = unwrappedReturn == null
                ? null
                : deriver.deriveRootSchema(unwrappedReturn, false, errors, methodLabel + " output");
        }

        if (errors.totalCount() > errorCountBefore || !validQueryId || httpMethod == null
            || inputSchema == null || outputSchema == null) {
            return Optional.empty();
        }
        return Optional.of(new ValidatedMethod(
            queryId, httpMethod, summary, description, inputSchema, outputSchema, methodLabel));
    }

    private static String resolveHttpMethod(
        ExecutableElement method,
        ReadQuerySchemaDeriver.ErrorCollector errors,
        String methodLabel
    ) {
        Set<String> verbs = new LinkedHashSet<>();
        for (AnnotationMirror mirror : method.getAnnotationMirrors()) {
            String fqn = ReadQuerySchemaDeriver.annotationFqn(mirror);
            String direct = DIRECT_HTTP_METHOD_ANNOTATIONS.get(fqn);
            if (direct != null) {
                verbs.add(direct);
                continue;
            }
            Element annotationElement = mirror.getAnnotationType().asElement();
            if (annotationElement != null) {
                AnnotationMirror metaHttpMethod = findAnnotation(annotationElement, JAXRS_HTTP_METHOD);
                if (metaHttpMethod != null) {
                    String verb = ReadQuerySchemaDeriver.getStringAttribute(metaHttpMethod, "value");
                    verbs.add(verb == null ? fqn : verb.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        if (verbs.isEmpty()) {
            errors.addHard(methodLabel + ": @ReadQuery method must declare either @jakarta.ws.rs.GET or @jakarta.ws.rs.POST");
            return null;
        }
        if (verbs.size() > 1) {
            errors.addHard(methodLabel + ": @ReadQuery method must declare exactly one HTTP method, found " + verbs);
            return null;
        }
        String verb = verbs.iterator().next();
        if (!PipelineReadQueriesDescriptor.ALLOWED_METHODS.contains(verb)) {
            errors.addHard(methodLabel + ": @ReadQuery method must use GET or POST, found unsupported HTTP method '"
                + verb + "'");
            return null;
        }
        return verb;
    }

    private static void validatePath(
        TypeElement enclosingType,
        ExecutableElement method,
        String validQueryId,
        ReadQuerySchemaDeriver.ErrorCollector errors,
        String methodLabel
    ) {
        AnnotationMirror classPathMirror = enclosingType == null ? null : findAnnotation(enclosingType, JAXRS_PATH);
        AnnotationMirror methodPathMirror = findAnnotation(method, JAXRS_PATH);
        if (classPathMirror == null && methodPathMirror == null) {
            errors.addHard(methodLabel + ": @ReadQuery method or enclosing class must declare @jakarta.ws.rs.Path");
            return;
        }
        String classPath = classPathMirror == null ? null : ReadQuerySchemaDeriver.getStringAttribute(classPathMirror, "value");
        String methodPath = methodPathMirror == null ? null : ReadQuerySchemaDeriver.getStringAttribute(methodPathMirror, "value");
        if (containsPathTemplate(classPath) || containsPathTemplate(methodPath)) {
            errors.addHard(methodLabel + ": @ReadQuery @Path must not contain path templates '{...}'");
            return;
        }
        String normalized = normalizePath(classPath, methodPath);
        if (validQueryId != null) {
            String expected = PipelineReadQueriesDescriptor.expectedPath(validQueryId);
            if (!expected.equals(normalized)) {
                errors.addHard(methodLabel + ": @ReadQuery resolved @Path '" + normalized
                    + "' must equal '" + expected + "'");
            }
        }
    }

    private static boolean containsPathTemplate(String raw) {
        return raw != null && (raw.indexOf('{') >= 0 || raw.indexOf('}') >= 0);
    }

    private static String normalizePath(String classPath, String methodPath) {
        List<String> segments = new ArrayList<>();
        String strippedClass = stripOuterSlashes(classPath);
        if (!strippedClass.isEmpty()) {
            segments.add(strippedClass);
        }
        String strippedMethod = stripOuterSlashes(methodPath);
        if (!strippedMethod.isEmpty()) {
            segments.add(strippedMethod);
        }
        return "/" + String.join("/", segments);
    }

    private static String stripOuterSlashes(String raw) {
        if (raw == null) {
            return "";
        }
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) == '/') {
            start++;
        }
        while (end > start && raw.charAt(end - 1) == '/') {
            end--;
        }
        return raw.substring(start, end);
    }

    private static TypeMirror resolveOverrideType(TypeMirror raw) {
        if (raw == null || raw.getKind() == TypeKind.VOID) {
            return null;
        }
        if (raw instanceof DeclaredType declared
            && declared.asElement() instanceof TypeElement te
            && "java.lang.Void".equals(te.getQualifiedName().toString())) {
            return null;
        }
        return raw;
    }

    private static AnnotationMirror findAnnotation(Element element, String fqn) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (fqn.equals(ReadQuerySchemaDeriver.annotationFqn(mirror))) {
                return mirror;
            }
        }
        return null;
    }

    private static String mergeTextField(
        String queryId,
        String fieldName,
        String getText,
        String postText,
        ReadQuerySchemaDeriver.ErrorCollector errors
    ) {
        if (getText.isEmpty()) {
            return postText;
        }
        if (postText.isEmpty() || getText.equals(postText)) {
            return getText;
        }
        errors.addHard("@ReadQuery '" + queryId + "' has conflicting " + fieldName
            + " between GET ('" + getText + "') and POST ('" + postText + "')");
        return null;
    }

    private static Map<String, Object> toCanonicalQueryMap(PipelineReadQueryDescriptor query) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("queryId", query.queryId());
        map.put("path", query.path());
        map.put("methods", query.methods());
        if (!query.summary().isEmpty()) {
            map.put("summary", query.summary());
        }
        if (!query.description().isEmpty()) {
            map.put("description", query.description());
        }
        map.put("inputSchema", query.inputSchema());
        map.put("outputSchema", query.outputSchema());
        return map;
    }

    private static String describeMethod(ExecutableElement method) {
        Element enclosing = method.getEnclosingElement();
        String owner = enclosing instanceof TypeElement te
            ? te.getQualifiedName().toString()
            : String.valueOf(enclosing);
        return owner + "#" + method.getSimpleName() + "()";
    }

    private static String elementSortKey(Element element) {
        if (element instanceof ExecutableElement method) {
            StringBuilder sb = new StringBuilder(describeMethod(method));
            sb.append('(');
            for (VariableElement param : method.getParameters()) {
                sb.append(ReadQuerySchemaDeriver.describeType(param.asType())).append(',');
            }
            sb.append(')');
            return sb.toString();
        }
        return String.valueOf(element);
    }

    private static void preserveClassOutputRoot(PipelineCompilationContext context, FileObject resource) {
        if (context.getClassOutputRoot().isPresent()) {
            return;
        }
        try {
            var uri = resource.toUri();
            if (uri == null || !"file".equalsIgnoreCase(uri.getScheme())) {
                return;
            }
            var root = java.nio.file.Path.of(uri);
            for (var ignored : java.nio.file.Path.of(PipelineReadQueriesDescriptor.RESOURCE_PATH)) {
                if (root.getParent() == null) {
                    return;
                }
                root = root.getParent();
            }
            context.setClassOutputRoot(Optional.of(root));
        } catch (RuntimeException unavailable) {
            // Optional host metadata cannot change generation.
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private record ValidatedMethod(
        String queryId,
        String httpMethod,
        String summary,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> outputSchema,
        String methodLabel
    ) {
    }
}
