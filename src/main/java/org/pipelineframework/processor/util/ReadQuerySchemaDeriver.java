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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * Pure JSR-269 Java-to-JSON-Schema Draft 2020-12 deriver for {@code @ReadQuery} input and output types.
 */
final class ReadQuerySchemaDeriver {

    private static final String JSON_PROPERTY = "com.fasterxml.jackson.annotation.JsonProperty";
    private static final String JSON_IGNORE = "com.fasterxml.jackson.annotation.JsonIgnore";
    private static final String JAXRS_RESPONSE = "jakarta.ws.rs.core.Response";
    private static final String JAXRS_DEFAULT_VALUE = "jakarta.ws.rs.DefaultValue";
    private static final int MAX_DERIVATION_DEPTH = 32;

    private static final Set<String> NON_NULL_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.NotNull",
        "jakarta.validation.constraints.NotBlank",
        "jakarta.validation.constraints.NotEmpty",
        "javax.validation.constraints.NotNull",
        "javax.validation.constraints.NotBlank",
        "javax.validation.constraints.NotEmpty",
        "org.jspecify.annotations.NonNull",
        "javax.annotation.Nonnull",
        "jakarta.annotation.Nonnull",
        "lombok.NonNull",
        "org.jetbrains.annotations.NotNull");

    private static final Set<String> NOT_BLANK_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.NotBlank",
        "javax.validation.constraints.NotBlank");

    private static final Set<String> NOT_EMPTY_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.NotEmpty",
        "javax.validation.constraints.NotEmpty");

    private static final Set<String> SIZE_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.Size",
        "javax.validation.constraints.Size");

    private static final Set<String> MIN_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.Min",
        "javax.validation.constraints.Min");

    private static final Set<String> MAX_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.Max",
        "javax.validation.constraints.Max");

    private static final Set<String> PATTERN_ANNOTATIONS = Set.of(
        "jakarta.validation.constraints.Pattern",
        "javax.validation.constraints.Pattern");

    private static final Set<String> UNWRAPPABLE_RETURN_WRAPPERS = Set.of(
        "io.smallrye.mutiny.Uni",
        "java.util.concurrent.CompletionStage",
        "java.util.concurrent.CompletableFuture",
        "org.jboss.resteasy.reactive.RestResponse");

    private final Types types;
    private final Elements elements;

    ReadQuerySchemaDeriver(Types types, Elements elements) {
        this.types = Objects.requireNonNull(types, "types");
        this.elements = Objects.requireNonNull(elements, "elements");
    }

    /**
     * Canonical empty object schema used when a read query accepts no input parameters.
     */
    static Map<String, Object> emptyObjectSchema() {
        Map<String, Object> schema = new TreeMap<>();
        schema.put("additionalProperties", false);
        schema.put("properties", Map.of());
        schema.put("type", "object");
        return Collections.unmodifiableMap(schema);
    }

    /**
     * Unwraps reactive / HTTP response wrappers on a method return type.
     */
    TypeMirror unwrapReturnType(TypeMirror returnType, ErrorCollector errors, String contextLabel) {
        TypeMirror current = returnType;
        Set<String> seen = new LinkedHashSet<>();
        while (current != null && current.getKind() == TypeKind.DECLARED) {
            DeclaredType declared = (DeclaredType) current;
            Element element = declared.asElement();
            if (!(element instanceof TypeElement typeElement)) {
                break;
            }
            String fqn = typeElement.getQualifiedName().toString();
            if (!UNWRAPPABLE_RETURN_WRAPPERS.contains(fqn)) {
                break;
            }
            if (!seen.add(fqn + ":" + current)) {
                break;
            }
            List<? extends TypeMirror> typeArgs = declared.getTypeArguments();
            if (typeArgs.size() != 1) {
                errors.addHard(contextLabel + ": raw or invalid wrapper return type '" + fqn
                    + "' must declare a single concrete type argument");
                return null;
            }
            current = typeArgs.getFirst();
        }
        return current;
    }

    /**
     * Derives a root JSON Schema for the supplied Java type.
     */
    Map<String, Object> deriveRootSchema(
        TypeMirror type,
        boolean requireObject,
        ErrorCollector errors,
        String contextLabel
    ) {
        if (type != null && type.getKind() == TypeKind.ERROR) {
            errors.addUnresolved(contextLabel + ": unresolvable error type '" + describeType(type) + "'");
            return null;
        }
        DerivationState state = new DerivationState(errors, contextLabel, requireObject);
        if (requireObject && !isConcreteObjectType(type)) {
            errors.addHard(contextLabel + ": expected a concrete object/record type but found '" + describeType(type) + "'");
            return null;
        }
        Map<String, Object> root = deriveType(type, state);
        if (root == null) {
            return null;
        }
        if (!state.hoistedDefs.isEmpty()) {
            Map<String, Object> withDefs = new TreeMap<>(root);
            withDefs.put("$defs", canonicalCopyMap(state.hoistedDefs));
            return canonicalCopyMap(withDefs);
        }
        return canonicalCopyMap(root);
    }

    /**
     * Derives an object JSON Schema from {@code @QueryParam} parameters.
     */
    Map<String, Object> deriveQueryParamsSchema(
        List<QueryParamBinding> queryParams,
        ErrorCollector errors,
        String contextLabel
    ) {
        if (queryParams.isEmpty()) {
            return emptyObjectSchema();
        }
        Map<String, Object> properties = new TreeMap<>();
        Set<String> required = new TreeSet<>();
        DerivationState state = new DerivationState(errors, contextLabel, true);

        for (QueryParamBinding binding : queryParams) {
            VariableElement param = binding.parameter();
            String paramName = binding.queryParamName();
            String paramContext = contextLabel + " (@QueryParam \"" + paramName + "\")";
            List<AnnotationMirror> annotations = collectAnnotations(param, param.asType());
            boolean hasDefaultValue = hasAnnotation(annotations, JAXRS_DEFAULT_VALUE);
            boolean hasNonNull = hasAnyAnnotation(annotations, NON_NULL_ANNOTATIONS);

            TypeMirror rawType = param.asType();
            if (rawType.getKind() == TypeKind.ERROR) {
                errors.addUnresolved(paramContext + ": unresolvable error type '" + describeType(rawType) + "'");
                continue;
            }
            boolean isOptionalWrapper = isOptionalType(rawType);
            boolean isPrimitive = rawType.getKind().isPrimitive();

            TypeMirror effectiveType = rawType;
            if (isOptionalWrapper) {
                effectiveType = unwrapOptional(rawType, errors, paramContext);
                if (effectiveType == null) {
                    continue;
                }
            }

            Map<String, Object> propSchema = deriveQueryParamValueSchema(effectiveType, state, paramContext);
            if (propSchema == null) {
                continue;
            }
            propSchema = new TreeMap<>(propSchema);
            applyValidationConstraints(propSchema, annotations);

            boolean isRequired = !hasDefaultValue && !isOptionalWrapper && (isPrimitive || hasNonNull);
            boolean isNullable = isOptionalWrapper || (!isPrimitive && !hasNonNull);
            if (isNullable) {
                propSchema = makeNullable(propSchema);
            }
            if (isRequired) {
                required.add(paramName);
            }
            properties.put(paramName, canonicalCopyMap(propSchema));
        }

        Map<String, Object> schema = new TreeMap<>();
        schema.put("additionalProperties", false);
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", new ArrayList<>(required));
        }
        schema.put("type", "object");
        return canonicalCopyMap(schema);
    }

    /**
     * Validates that a derived schema for an explicit GET {@code input} override is an object
     * containing only scalar or array-of-scalar properties.
     */
    boolean validateGetInputSchema(Map<String, Object> schema, ErrorCollector errors, String contextLabel) {
        if (schema == null) {
            return false;
        }
        if (schema.containsKey("$defs") || schema.containsKey("$ref")) {
            errors.addHard(contextLabel + ": GET input schema must be a flat object with scalar or array-of-scalar properties only");
            return false;
        }
        if (!"object".equals(schema.get("type"))) {
            errors.addHard(contextLabel + ": GET input schema must be an object");
            return false;
        }
        Object propsObj = schema.get("properties");
        if (!(propsObj instanceof Map<?, ?> props)) {
            errors.addHard(contextLabel + ": GET input schema must declare object properties");
            return false;
        }
        boolean valid = true;
        for (Map.Entry<?, ?> entry : props.entrySet()) {
            String propName = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> propSchema) || !isScalarOrScalarArraySchema(propSchema)) {
                errors.addHard(contextLabel + ": GET input property '" + propName
                    + "' must be a scalar or array of scalars");
                valid = false;
            }
        }
        return valid;
    }

    private boolean isScalarOrScalarArraySchema(Map<?, ?> propSchema) {
        if (propSchema.containsKey("$ref") || propSchema.containsKey("anyOf")) {
            return false;
        }
        String baseType = baseJsonType(propSchema.get("type"));
        if (baseType == null) {
            return false;
        }
        if (isJsonScalarType(baseType)) {
            return true;
        }
        if ("array".equals(baseType)) {
            Object itemsObj = propSchema.get("items");
            if (!(itemsObj instanceof Map<?, ?> itemsMap)) {
                return false;
            }
            if (itemsMap.containsKey("$ref") || itemsMap.containsKey("anyOf")) {
                return false;
            }
            String itemBaseType = baseJsonType(itemsMap.get("type"));
            return itemBaseType != null && isJsonScalarType(itemBaseType);
        }
        return false;
    }

    private static boolean isJsonScalarType(String type) {
        return "string".equals(type) || "integer".equals(type) || "number".equals(type) || "boolean".equals(type);
    }

    private static String baseJsonType(Object typeValue) {
        if (typeValue instanceof String s) {
            return s;
        }
        if (typeValue instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof String s) {
            return s;
        }
        return null;
    }

    private Map<String, Object> deriveQueryParamValueSchema(
        TypeMirror type,
        DerivationState state,
        String paramContext
    ) {
        if (type != null && type.getKind() == TypeKind.ERROR) {
            state.errors.addUnresolved(paramContext + ": unresolvable error type '" + describeType(type) + "'");
            return null;
        }
        Map<String, Object> scalar = tryDeriveScalar(type);
        if (scalar != null) {
            return scalar;
        }
        if (type != null && type.getKind() == TypeKind.DECLARED) {
            DeclaredType declared = (DeclaredType) type;
            if (isAssignableToErased(declared, "java.util.List") || isAssignableToErased(declared, "java.util.Set")) {
                boolean isSet = isAssignableToErased(declared, "java.util.Set");
                TypeMirror elementType = resolveCollectionElementType(declared, state.errors, paramContext);
                if (elementType == null) {
                    return null;
                }
                Map<String, Object> itemSchema = tryDeriveScalar(elementType);
                if (itemSchema == null) {
                    state.errors.addHard(paramContext + ": GET @QueryParam collection element type '"
                        + describeType(elementType) + "' must be a supported scalar");
                    return null;
                }
                Map<String, Object> arraySchema = new TreeMap<>();
                arraySchema.put("items", itemSchema);
                arraySchema.put("type", "array");
                if (isSet) {
                    arraySchema.put("uniqueItems", true);
                }
                return arraySchema;
            }
        }
        state.errors.addHard(paramContext + ": unsupported GET @QueryParam type '" + describeType(type)
            + "'; expected a supported scalar, Optional<Scalar>, List<Scalar>, or Set<Scalar>");
        return null;
    }

    private Map<String, Object> deriveType(TypeMirror type, DerivationState state) {
        if (type == null || type.getKind() == TypeKind.NONE || type.getKind() == TypeKind.NULL) {
            state.errors.addHard(state.contextLabel + ": missing or unresolved type");
            return null;
        }
        if (type.getKind() == TypeKind.ERROR) {
            state.errors.addUnresolved(state.contextLabel + ": unresolvable error type '" + describeType(type) + "'");
            return null;
        }
        if (type.getKind() == TypeKind.VOID) {
            state.errors.addHard(state.contextLabel + ": void type is not supported in read query schemas");
            return null;
        }
        if (type.getKind() == TypeKind.WILDCARD) {
            state.errors.addHard(state.contextLabel + ": wildcard type '" + describeType(type)
                + "' is not supported in read query schemas");
            return null;
        }
        if (type.getKind() == TypeKind.TYPEVAR) {
            state.errors.addHard(state.contextLabel + ": unresolvable type variable '" + describeType(type)
                + "' is not supported in read query schemas");
            return null;
        }

        // byte[] is base64 string; other arrays are JSON arrays.
        if (type.getKind() == TypeKind.ARRAY) {
            ArrayType arrayType = (ArrayType) type;
            TypeMirror component = arrayType.getComponentType();
            if (component.getKind() == TypeKind.BYTE) {
                Map<String, Object> bytesSchema = new TreeMap<>();
                bytesSchema.put("contentEncoding", "base64");
                bytesSchema.put("type", "string");
                return bytesSchema;
            }
            Map<String, Object> itemSchema = deriveType(component, state);
            if (itemSchema == null) {
                return null;
            }
            Map<String, Object> arraySchema = new TreeMap<>();
            arraySchema.put("items", itemSchema);
            arraySchema.put("type", "array");
            return arraySchema;
        }

        Map<String, Object> scalar = tryDeriveScalar(type);
        if (scalar != null) {
            return scalar;
        }

        if (type.getKind() != TypeKind.DECLARED) {
            state.errors.addHard(state.contextLabel + ": unsupported type '" + describeType(type) + "'");
            return null;
        }

        DeclaredType declared = (DeclaredType) type;
        Element element = declared.asElement();
        if (!(element instanceof TypeElement typeElement)) {
            state.errors.addHard(state.contextLabel + ": unsupported declared type '" + describeType(type) + "'");
            return null;
        }
        String fqn = typeElement.getQualifiedName().toString();

        if ("java.lang.Void".equals(fqn)
            || "java.lang.Object".equals(fqn)
            || JAXRS_RESPONSE.equals(fqn)) {
            state.errors.addHard(state.contextLabel + ": untyped or unsupported type '" + fqn
                + "' is not allowed in read query schemas");
            return null;
        }

        if (isOptionalType(declared)) {
            TypeMirror inner = unwrapOptional(declared, state.errors, state.contextLabel);
            if (inner == null) {
                return null;
            }
            Map<String, Object> innerSchema = deriveType(inner, state);
            return innerSchema == null ? null : makeNullable(innerSchema);
        }

        if (isAssignableToErased(declared, "java.util.Collection")) {
            boolean isSet = isAssignableToErased(declared, "java.util.Set");
            TypeMirror itemType = resolveCollectionElementType(declared, state.errors, state.contextLabel);
            if (itemType == null) {
                return null;
            }
            Map<String, Object> itemSchema = deriveType(itemType, state);
            if (itemSchema == null) {
                return null;
            }
            Map<String, Object> arraySchema = new TreeMap<>();
            arraySchema.put("items", itemSchema);
            arraySchema.put("type", "array");
            if (isSet) {
                arraySchema.put("uniqueItems", true);
            }
            return arraySchema;
        }

        if (isAssignableToErased(declared, "java.util.Map")) {
            TypeMirror[] keyValue = resolveMapTypeArguments(declared, state.errors, state.contextLabel);
            if (keyValue == null) {
                return null;
            }
            TypeMirror keyType = keyValue[0];
            TypeMirror valueType = keyValue[1];
            if (!isQualifiedName(keyType, "java.lang.String")) {
                state.errors.addHard(state.contextLabel + ": Map key type must be java.lang.String, found '"
                    + describeType(keyType) + "'");
                return null;
            }
            Map<String, Object> valueSchema = deriveType(valueType, state);
            if (valueSchema == null) {
                return null;
            }
            Map<String, Object> mapSchema = new TreeMap<>();
            mapSchema.put("additionalProperties", valueSchema);
            mapSchema.put("type", "object");
            return mapSchema;
        }

        if (typeElement.getKind() != ElementKind.RECORD && typeElement.getKind() != ElementKind.CLASS) {
            state.errors.addHard(state.contextLabel + ": unsupported type kind " + typeElement.getKind()
                + " for '" + fqn + "'");
            return null;
        }
        if (typeElement.getModifiers().contains(Modifier.ABSTRACT)) {
            state.errors.addHard(state.contextLabel + ": abstract class '" + fqn
                + "' is not supported in read query schemas");
            return null;
        }
        if (!typeElement.getTypeParameters().isEmpty() && declared.getTypeArguments().isEmpty()) {
            state.errors.addHard(state.contextLabel + ": raw generic type '" + fqn
                + "' is not supported in read query schemas");
            return null;
        }
        for (TypeMirror typeArg : declared.getTypeArguments()) {
            if (typeArg.getKind() == TypeKind.ERROR) {
                state.errors.addUnresolved(state.contextLabel + ": unresolvable generic type argument '"
                    + describeType(typeArg) + "' on '" + fqn + "'");
                return null;
            }
            if (typeArg.getKind() == TypeKind.WILDCARD || typeArg.getKind() == TypeKind.TYPEVAR) {
                state.errors.addHard(state.contextLabel + ": generic type argument '" + describeType(typeArg)
                    + "' on '" + fqn + "' must be a concrete type");
                return null;
            }
        }

        return deriveStructuredObject(declared, typeElement, state);
    }

    private Map<String, Object> deriveStructuredObject(
        DeclaredType declared,
        TypeElement typeElement,
        DerivationState state
    ) {
        String typeKey = canonicalTypeKey(declared);
        String defName = state.defNameFor(typeKey, typeElement);

        if (state.hoistedDefs.containsKey(defName)) {
            return refSchema(defName);
        }
        if (state.activeTypes.contains(typeKey)) {
            state.recursiveKeys.add(typeKey);
            return refSchema(defName);
        }
        if (state.depth >= MAX_DERIVATION_DEPTH) {
            state.errors.addHard(state.contextLabel + ": type '" + typeKey
                + "' exceeds maximum schema nesting depth (" + MAX_DERIVATION_DEPTH
                + "); expanding recursive generic types are not supported");
            return null;
        }

        state.activeTypes.add(typeKey);
        state.depth++;
        Map<String, Object> properties = new TreeMap<>();
        Set<String> required = new TreeSet<>();
        try {
            List<PropertySpec> specs = extractProperties(declared, typeElement, state.errors, state.contextLabel);
            for (PropertySpec spec : specs) {
                if (isJsonIgnored(spec.annotations())) {
                    continue;
                }
                String access = resolveJsonPropertyAccess(spec.annotations());
                if ((state.input && "READ_ONLY".equals(access))
                    || (!state.input && "WRITE_ONLY".equals(access))) {
                    continue;
                }
                String jsonName = resolveJsonPropertyName(spec.annotations(), spec.defaultName());
                boolean jsonRequired = isJsonPropertyRequired(spec.annotations());
                boolean hasNonNull = hasAnyAnnotation(spec.annotations(), NON_NULL_ANNOTATIONS);

                TypeMirror propType = spec.type();
                boolean isOptionalWrapper = isOptionalType(propType);
                boolean isPrimitive = propType.getKind().isPrimitive();

                TypeMirror effectiveType = propType;
                if (isOptionalWrapper) {
                    effectiveType = unwrapOptional(propType, state.errors, state.contextLabel + "." + jsonName);
                    if (effectiveType == null) {
                        continue;
                    }
                }

                Map<String, Object> propSchema = deriveType(effectiveType, state);
                if (propSchema == null) {
                    continue;
                }
                propSchema = new TreeMap<>(propSchema);
                applyValidationConstraints(propSchema, spec.annotations());

                boolean isRequired = !isOptionalWrapper && (isPrimitive || hasNonNull || jsonRequired);
                boolean isNullable = isOptionalWrapper || (!isPrimitive && !hasNonNull && !jsonRequired);
                if (isNullable) {
                    propSchema = makeNullable(propSchema);
                }
                if (isRequired) {
                    required.add(jsonName);
                }
                properties.put(jsonName, canonicalCopyMap(propSchema));
            }
        } finally {
            state.depth--;
            state.activeTypes.remove(typeKey);
        }

        Map<String, Object> objSchema = new TreeMap<>();
        objSchema.put("additionalProperties", false);
        objSchema.put("properties", properties);
        if (!required.isEmpty()) {
            objSchema.put("required", new ArrayList<>(required));
        }
        objSchema.put("type", "object");

        if (state.recursiveKeys.contains(typeKey)) {
            state.hoistedDefs.put(defName, canonicalCopyMap(objSchema));
            return refSchema(defName);
        }
        return objSchema;
    }

    private List<PropertySpec> extractProperties(
        DeclaredType declared,
        TypeElement typeElement,
        ErrorCollector errors,
        String contextLabel
    ) {
        if (typeElement.getKind() == ElementKind.RECORD) {
            Map<String, VariableElement> backingFields = new LinkedHashMap<>();
            for (Element enclosed : typeElement.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.FIELD
                    && !enclosed.getModifiers().contains(Modifier.STATIC)
                    && enclosed instanceof VariableElement field) {
                    backingFields.put(field.getSimpleName().toString(), field);
                }
            }
            List<PropertySpec> specs = new ArrayList<>();
            for (RecordComponentElement component : typeElement.getRecordComponents()) {
                String name = component.getSimpleName().toString();
                ExecutableElement accessor = component.getAccessor();
                TypeMirror resolvedType = resolveMemberType(declared, accessor, component.asType());
                List<AnnotationMirror> merged = new ArrayList<>();
                merged.addAll(collectAnnotations(component, component.asType()));
                VariableElement backing = backingFields.get(name);
                if (backing != null) {
                    merged.addAll(collectAnnotations(backing, backing.asType()));
                }
                if (accessor != null) {
                    merged.addAll(collectAnnotations(accessor, accessor.getReturnType()));
                }
                specs.add(new PropertySpec(name, resolvedType, merged));
            }
            return specs;
        }

        // Concrete POJO: walk superclass chain (superclass first so subclass overrides naturally).
        List<TypeElement> hierarchy = new ArrayList<>();
        TypeElement cursor = typeElement;
        while (cursor != null && !"java.lang.Object".equals(cursor.getQualifiedName().toString())) {
            hierarchy.add(cursor);
            TypeMirror superType = cursor.getSuperclass();
            if (superType != null && superType.getKind() == TypeKind.ERROR) {
                errors.addUnresolved(contextLabel + ": unresolvable superclass '" + describeType(superType)
                    + "' on '" + cursor.getQualifiedName() + "'");
                break;
            }
            if (superType instanceof DeclaredType superDeclared
                && superDeclared.asElement() instanceof TypeElement superElement) {
                cursor = superElement;
            } else {
                break;
            }
        }
        Collections.reverse(hierarchy);

        Map<String, ExecutableElement> getters = new LinkedHashMap<>();
        for (TypeElement level : hierarchy) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.METHOD
                    && enclosed instanceof ExecutableElement method
                    && method.getModifiers().contains(Modifier.PUBLIC)
                    && !method.getModifiers().contains(Modifier.STATIC)
                    && method.getParameters().isEmpty()
                    && method.getReturnType().getKind() != TypeKind.VOID) {
                    String propName = getterPropertyName(method);
                    if (propName != null && !"class".equals(propName)) {
                        getters.put(propName, method);
                    }
                }
            }
        }

        Map<String, PropertySpec> byName = new LinkedHashMap<>();
        for (TypeElement level : hierarchy) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.FIELD
                    && enclosed instanceof VariableElement field
                    && !field.getModifiers().contains(Modifier.STATIC)
                    && !field.getModifiers().contains(Modifier.TRANSIENT)) {
                    String name = field.getSimpleName().toString();
                    TypeMirror resolvedType = resolveFieldType(declared, field);
                    List<AnnotationMirror> annotations = new ArrayList<>(collectAnnotations(field, field.asType()));
                    ExecutableElement getter = getters.remove(name);
                    boolean isVisible = field.getModifiers().contains(Modifier.PUBLIC)
                        || getter != null
                        || hasAnnotation(annotations, JSON_PROPERTY);
                    if (!isVisible) {
                        continue;
                    }
                    if (getter != null) {
                        annotations.addAll(collectAnnotations(getter, getter.getReturnType()));
                    }
                    byName.put(name, new PropertySpec(name, resolvedType, annotations));
                }
            }
        }

        // Remaining getter-only properties.
        for (Map.Entry<String, ExecutableElement> entry : getters.entrySet()) {
            ExecutableElement getter = entry.getValue();
            TypeMirror resolvedType = resolveMemberType(declared, getter, getter.getReturnType());
            byName.put(entry.getKey(),
                new PropertySpec(entry.getKey(), resolvedType, collectAnnotations(getter, getter.getReturnType())));
        }

        return new ArrayList<>(byName.values());
    }

    private TypeMirror resolveMemberType(DeclaredType owner, ExecutableElement accessor, TypeMirror fallback) {
        if (accessor != null) {
            try {
                TypeMirror memberType = types.asMemberOf(owner, accessor);
                if (memberType instanceof ExecutableType execType) {
                    return execType.getReturnType();
                }
            } catch (IllegalArgumentException ignored) {
                // Fall back to declared type.
            }
        }
        return fallback;
    }

    private TypeMirror resolveFieldType(DeclaredType owner, VariableElement field) {
        try {
            return types.asMemberOf(owner, field);
        } catch (IllegalArgumentException ignored) {
            return field.asType();
        }
    }

    private static String getterPropertyName(ExecutableElement method) {
        String name = method.getSimpleName().toString();
        if (name.startsWith("get") && name.length() > 3 && Character.isUpperCase(name.charAt(3))) {
            return Character.toLowerCase(name.charAt(3)) + name.substring(4);
        }
        if (name.startsWith("is") && name.length() > 2 && Character.isUpperCase(name.charAt(2))
            && (method.getReturnType().getKind() == TypeKind.BOOLEAN
                || isQualifiedName(method.getReturnType(), "java.lang.Boolean"))) {
            return Character.toLowerCase(name.charAt(2)) + name.substring(3);
        }
        return null;
    }

    private Map<String, Object> tryDeriveScalar(TypeMirror type) {
        if (type == null) {
            return null;
        }
        switch (type.getKind()) {
            case BOOLEAN -> {
                return scalarSchema("boolean", null);
            }
            case BYTE, SHORT, INT -> {
                return scalarSchema("integer", "int32");
            }
            case LONG -> {
                return scalarSchema("integer", "int64");
            }
            case FLOAT -> {
                return scalarSchema("number", "float");
            }
            case DOUBLE -> {
                return scalarSchema("number", "double");
            }
            case CHAR -> {
                return scalarSchema("string", null);
            }
            case ARRAY -> {
                ArrayType arrayType = (ArrayType) type;
                if (arrayType.getComponentType().getKind() == TypeKind.BYTE) {
                    Map<String, Object> schema = new TreeMap<>();
                    schema.put("contentEncoding", "base64");
                    schema.put("type", "string");
                    return schema;
                }
                return null;
            }
            case DECLARED -> {
                DeclaredType declared = (DeclaredType) type;
                if (!(declared.asElement() instanceof TypeElement typeElement)) {
                    return null;
                }
                if (typeElement.getKind() == ElementKind.ENUM) {
                    List<String> constants = new ArrayList<>();
                    for (Element enclosed : typeElement.getEnclosedElements()) {
                        if (enclosed.getKind() == ElementKind.ENUM_CONSTANT) {
                            constants.add(enclosed.getSimpleName().toString());
                        }
                    }
                    Map<String, Object> schema = new TreeMap<>();
                    schema.put("enum", constants);
                    schema.put("type", "string");
                    return schema;
                }
                String fqn = typeElement.getQualifiedName().toString();
                return switch (fqn) {
                    case "java.lang.Boolean" -> scalarSchema("boolean", null);
                    case "java.lang.Byte", "java.lang.Short", "java.lang.Integer" -> scalarSchema("integer", "int32");
                    case "java.lang.Long" -> scalarSchema("integer", "int64");
                    case "java.lang.Float" -> scalarSchema("number", "float");
                    case "java.lang.Double" -> scalarSchema("number", "double");
                    case "java.lang.Character", "java.lang.String", "java.lang.CharSequence", "java.util.Currency" ->
                        scalarSchema("string", null);
                    case "java.util.UUID" -> scalarSchema("string", "uuid");
                    case "java.time.Instant",
                         "java.time.OffsetDateTime",
                         "java.time.ZonedDateTime",
                         "java.time.LocalDateTime" -> scalarSchema("string", "date-time");
                    case "java.time.LocalDate" -> scalarSchema("string", "date");
                    case "java.time.LocalTime", "java.time.OffsetTime" -> scalarSchema("string", "time");
                    case "java.time.Duration", "java.time.Period" -> scalarSchema("string", "duration");
                    case "java.net.URI", "java.net.URL" -> scalarSchema("string", "uri");
                    case "java.math.BigInteger" -> scalarSchema("integer", null);
                    case "java.math.BigDecimal" -> scalarSchema("number", null);
                    default -> null;
                };
            }
            default -> {
                return null;
            }
        }
    }

    private static Map<String, Object> scalarSchema(String type, String format) {
        Map<String, Object> schema = new TreeMap<>();
        if (format != null) {
            schema.put("format", format);
        }
        schema.put("type", type);
        return schema;
    }

    private boolean isConcreteObjectType(TypeMirror type) {
        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return false;
        }
        DeclaredType declared = (DeclaredType) type;
        if (!(declared.asElement() instanceof TypeElement typeElement)) {
            return false;
        }
        if (typeElement.getKind() != ElementKind.RECORD && typeElement.getKind() != ElementKind.CLASS) {
            return false;
        }
        if (typeElement.getModifiers().contains(Modifier.ABSTRACT)) {
            return false;
        }
        String fqn = typeElement.getQualifiedName().toString();
        if ("java.lang.Object".equals(fqn)
            || "java.lang.Void".equals(fqn)
            || JAXRS_RESPONSE.equals(fqn)
            || isOptionalType(declared)
            || tryDeriveScalar(declared) != null
            || isAssignableToErased(declared, "java.util.Collection")
            || isAssignableToErased(declared, "java.util.Map")) {
            return false;
        }
        return true;
    }

    private boolean isOptionalType(TypeMirror type) {
        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return false;
        }
        DeclaredType declared = (DeclaredType) type;
        if (!(declared.asElement() instanceof TypeElement te)) {
            return false;
        }
        String fqn = te.getQualifiedName().toString();
        return "java.util.Optional".equals(fqn)
            || "java.util.OptionalInt".equals(fqn)
            || "java.util.OptionalLong".equals(fqn)
            || "java.util.OptionalDouble".equals(fqn);
    }

    private TypeMirror unwrapOptional(TypeMirror optionalType, ErrorCollector errors, String contextLabel) {
        DeclaredType declared = (DeclaredType) optionalType;
        TypeElement te = (TypeElement) declared.asElement();
        String fqn = te.getQualifiedName().toString();
        return switch (fqn) {
            case "java.util.OptionalInt" -> types.getPrimitiveType(TypeKind.INT);
            case "java.util.OptionalLong" -> types.getPrimitiveType(TypeKind.LONG);
            case "java.util.OptionalDouble" -> types.getPrimitiveType(TypeKind.DOUBLE);
            case "java.util.Optional" -> {
                List<? extends TypeMirror> args = declared.getTypeArguments();
                if (args.size() != 1) {
                    errors.addHard(contextLabel + ": raw Optional type is not supported");
                    yield null;
                }
                TypeMirror inner = args.getFirst();
                if (inner.getKind() == TypeKind.ERROR) {
                    errors.addUnresolved(contextLabel + ": unresolvable Optional type argument '"
                        + describeType(inner) + "'");
                    yield null;
                }
                if (inner.getKind() == TypeKind.WILDCARD || inner.getKind() == TypeKind.TYPEVAR) {
                    errors.addHard(contextLabel + ": Optional type argument '" + describeType(inner)
                        + "' must be a concrete type");
                    yield null;
                }
                yield inner;
            }
            default -> null;
        };
    }

    private TypeMirror resolveCollectionElementType(DeclaredType declared, ErrorCollector errors, String contextLabel) {
        DeclaredType collectionView = findSupertype(declared, "java.util.Collection");
        if (collectionView == null || collectionView.getTypeArguments().size() != 1) {
            errors.addHard(contextLabel + ": raw collection type '" + describeType(declared) + "' is not supported");
            return null;
        }
        TypeMirror item = collectionView.getTypeArguments().getFirst();
        if (item.getKind() == TypeKind.ERROR) {
            errors.addUnresolved(contextLabel + ": unresolvable collection element type '" + describeType(item) + "'");
            return null;
        }
        if (item.getKind() == TypeKind.WILDCARD || item.getKind() == TypeKind.TYPEVAR) {
            errors.addHard(contextLabel + ": collection element type '" + describeType(item)
                + "' must be a concrete type");
            return null;
        }
        return item;
    }

    private TypeMirror[] resolveMapTypeArguments(DeclaredType declared, ErrorCollector errors, String contextLabel) {
        DeclaredType mapView = findSupertype(declared, "java.util.Map");
        if (mapView == null || mapView.getTypeArguments().size() != 2) {
            errors.addHard(contextLabel + ": raw Map type '" + describeType(declared) + "' is not supported");
            return null;
        }
        TypeMirror key = mapView.getTypeArguments().get(0);
        TypeMirror value = mapView.getTypeArguments().get(1);
        if (key.getKind() == TypeKind.ERROR || value.getKind() == TypeKind.ERROR) {
            errors.addUnresolved(contextLabel + ": unresolvable Map type arguments '" + describeType(declared) + "'");
            return null;
        }
        if (key.getKind() == TypeKind.WILDCARD || key.getKind() == TypeKind.TYPEVAR
            || value.getKind() == TypeKind.WILDCARD || value.getKind() == TypeKind.TYPEVAR) {
            errors.addHard(contextLabel + ": Map type arguments '" + describeType(declared)
                + "' must be concrete types");
            return null;
        }
        return new TypeMirror[] {key, value};
    }

    private boolean isAssignableToErased(DeclaredType type, String targetFqn) {
        TypeElement target = elements.getTypeElement(targetFqn);
        if (target == null) {
            return false;
        }
        return types.isAssignable(types.erasure(type), types.erasure(target.asType()));
    }

    private DeclaredType findSupertype(DeclaredType type, String targetFqn) {
        if (isQualifiedName(type, targetFqn)) {
            return type;
        }
        for (TypeMirror superType : types.directSupertypes(type)) {
            if (superType instanceof DeclaredType superDeclared) {
                DeclaredType match = findSupertype(superDeclared, targetFqn);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    private static boolean isQualifiedName(TypeMirror type, String fqn) {
        return type instanceof DeclaredType declared
            && declared.asElement() instanceof TypeElement te
            && fqn.equals(te.getQualifiedName().toString());
    }

    private static Map<String, Object> refSchema(String defName) {
        Map<String, Object> ref = new TreeMap<>();
        ref.put("$ref", "#/$defs/" + defName);
        return ref;
    }

    private static Map<String, Object> makeNullable(Map<String, Object> schema) {
        if (schema.containsKey("$ref")) {
            Map<String, Object> nullableRef = new TreeMap<>();
            Map<String, Object> nullSchema = new TreeMap<>();
            nullSchema.put("type", "null");
            nullableRef.put("anyOf", List.of(canonicalCopyMap(schema), nullSchema));
            return nullableRef;
        }
        Map<String, Object> copy = new TreeMap<>(schema);
        Object existingType = copy.get("type");
        if (existingType instanceof String typeStr) {
            copy.put("type", List.of(typeStr, "null"));
        } else if (existingType instanceof List<?> list && !list.contains("null")) {
            List<Object> expanded = new ArrayList<>(list);
            expanded.add("null");
            copy.put("type", Collections.unmodifiableList(expanded));
        }
        if (copy.get("enum") instanceof List<?> enumValues && !enumValues.contains(null)) {
            List<Object> expandedEnum = new ArrayList<>(enumValues.size() + 1);
            expandedEnum.addAll(enumValues);
            expandedEnum.add(null);
            copy.put("enum", Collections.unmodifiableList(expandedEnum));
        }
        return copy;
    }

    private static void applyValidationConstraints(
        Map<String, Object> schema,
        List<AnnotationMirror> annotations
    ) {
        String baseType = baseJsonType(schema.get("type"));
        if (baseType == null) {
            return;
        }
        for (AnnotationMirror mirror : annotations) {
            String fqn = annotationFqn(mirror);
            if (NOT_BLANK_ANNOTATIONS.contains(fqn)) {
                if ("string".equals(baseType)) {
                    mergeMinInt(schema, "minLength", 1);
                }
            } else if (NOT_EMPTY_ANNOTATIONS.contains(fqn)) {
                if ("string".equals(baseType)) {
                    mergeMinInt(schema, "minLength", 1);
                } else if ("array".equals(baseType)) {
                    mergeMinInt(schema, "minItems", 1);
                }
            } else if (SIZE_ANNOTATIONS.contains(fqn)) {
                int min = getIntAttribute(mirror, "min", 0);
                int max = getIntAttribute(mirror, "max", Integer.MAX_VALUE);
                if ("string".equals(baseType)) {
                    if (min > 0) {
                        mergeMinInt(schema, "minLength", min);
                    }
                    if (max < Integer.MAX_VALUE) {
                        schema.put("maxLength", max);
                    }
                } else if ("array".equals(baseType)) {
                    if (min > 0) {
                        mergeMinInt(schema, "minItems", min);
                    }
                    if (max < Integer.MAX_VALUE) {
                        schema.put("maxItems", max);
                    }
                }
            } else if (MIN_ANNOTATIONS.contains(fqn)) {
                if ("integer".equals(baseType) || "number".equals(baseType)) {
                    Long minVal = getLongAttribute(mirror, "value");
                    if (minVal != null) {
                        schema.put("minimum", minVal);
                    }
                }
            } else if (MAX_ANNOTATIONS.contains(fqn)) {
                if ("integer".equals(baseType) || "number".equals(baseType)) {
                    Long maxVal = getLongAttribute(mirror, "value");
                    if (maxVal != null) {
                        schema.put("maximum", maxVal);
                    }
                }
            } else if (PATTERN_ANNOTATIONS.contains(fqn)) {
                if ("string".equals(baseType)) {
                    String regexp = getStringAttribute(mirror, "regexp");
                    if (regexp != null && !regexp.isEmpty()) {
                        schema.put("pattern", regexp);
                    }
                }
            }
        }
    }

    private static void mergeMinInt(Map<String, Object> schema, String key, int value) {
        Object existing = schema.get(key);
        if (existing instanceof Integer existingInt) {
            schema.put(key, Math.max(existingInt, value));
        } else {
            schema.put(key, value);
        }
    }

    private static List<AnnotationMirror> collectAnnotations(Element element, TypeMirror type) {
        List<AnnotationMirror> result = new ArrayList<>();
        if (element != null) {
            result.addAll(element.getAnnotationMirrors());
        }
        if (type != null) {
            result.addAll(type.getAnnotationMirrors());
        }
        return result;
    }

    private static boolean hasAnnotation(List<AnnotationMirror> annotations, String fqn) {
        for (AnnotationMirror mirror : annotations) {
            if (fqn.equals(annotationFqn(mirror))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyAnnotation(List<AnnotationMirror> annotations, Set<String> fqns) {
        for (AnnotationMirror mirror : annotations) {
            if (fqns.contains(annotationFqn(mirror))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJsonIgnored(List<AnnotationMirror> annotations) {
        for (AnnotationMirror mirror : annotations) {
            if (JSON_IGNORE.equals(annotationFqn(mirror))) {
                if (getBooleanAttribute(mirror, "value", true)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String resolveJsonPropertyName(List<AnnotationMirror> annotations, String defaultName) {
        for (AnnotationMirror mirror : annotations) {
            if (JSON_PROPERTY.equals(annotationFqn(mirror))) {
                String value = getStringAttribute(mirror, "value");
                if (value != null && !value.isEmpty()) {
                    return value;
                }
            }
        }
        return defaultName;
    }

    private static boolean isJsonPropertyRequired(List<AnnotationMirror> annotations) {
        for (AnnotationMirror mirror : annotations) {
            if (JSON_PROPERTY.equals(annotationFqn(mirror))) {
                if (getBooleanAttribute(mirror, "required", false)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String resolveJsonPropertyAccess(List<AnnotationMirror> annotations) {
        for (AnnotationMirror mirror : annotations) {
            if (JSON_PROPERTY.equals(annotationFqn(mirror))) {
                AnnotationValue value = findAttribute(mirror, "access");
                if (value != null && value.getValue() instanceof VariableElement enumConst) {
                    return enumConst.getSimpleName().toString();
                }
            }
        }
        return "AUTO";
    }

    static String annotationFqn(AnnotationMirror mirror) {
        if (mirror == null || mirror.getAnnotationType() == null) {
            return "";
        }
        Element element = mirror.getAnnotationType().asElement();
        if (element instanceof TypeElement te) {
            return te.getQualifiedName().toString();
        }
        return mirror.getAnnotationType().toString();
    }

    static String getStringAttribute(AnnotationMirror mirror, String name) {
        AnnotationValue value = findAttribute(mirror, name);
        if (value != null && value.getValue() instanceof String s) {
            return s;
        }
        return null;
    }

    static TypeMirror getTypeAttribute(AnnotationMirror mirror, String name) {
        AnnotationValue value = findAttribute(mirror, name);
        if (value != null && value.getValue() instanceof TypeMirror tm) {
            return tm;
        }
        return null;
    }

    private static boolean getBooleanAttribute(AnnotationMirror mirror, String name, boolean defaultValue) {
        AnnotationValue value = findAttribute(mirror, name);
        if (value != null && value.getValue() instanceof Boolean b) {
            return b;
        }
        return defaultValue;
    }

    private static int getIntAttribute(AnnotationMirror mirror, String name, int defaultValue) {
        AnnotationValue value = findAttribute(mirror, name);
        if (value != null && value.getValue() instanceof Number n) {
            return n.intValue();
        }
        return defaultValue;
    }

    private static Long getLongAttribute(AnnotationMirror mirror, String name) {
        AnnotationValue value = findAttribute(mirror, name);
        if (value != null && value.getValue() instanceof Number n) {
            return n.longValue();
        }
        return null;
    }

    private static AnnotationValue findAttribute(AnnotationMirror mirror, String name) {
        if (mirror == null) {
            return null;
        }
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (name.equals(entry.getKey().getSimpleName().toString())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String canonicalTypeKey(DeclaredType declared) {
        TypeElement te = (TypeElement) declared.asElement();
        StringBuilder sb = new StringBuilder(te.getQualifiedName().toString());
        List<? extends TypeMirror> args = declared.getTypeArguments();
        if (!args.isEmpty()) {
            sb.append('<');
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(describeType(args.get(i)));
            }
            sb.append('>');
        }
        return sb.toString();
    }

    static String describeType(TypeMirror type) {
        if (type == null) {
            return "null";
        }
        return switch (type.getKind()) {
            case DECLARED -> {
                DeclaredType dt = (DeclaredType) type;
                String base = dt.asElement() instanceof TypeElement te
                    ? te.getQualifiedName().toString()
                    : dt.asElement().getSimpleName().toString();
                if (dt.getTypeArguments().isEmpty()) {
                    yield base;
                }
                StringBuilder sb = new StringBuilder(base).append('<');
                for (int i = 0; i < dt.getTypeArguments().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(describeType(dt.getTypeArguments().get(i)));
                }
                yield sb.append('>').toString();
            }
            case ARRAY -> describeType(((ArrayType) type).getComponentType()) + "[]";
            default -> type.toString();
        };
    }

    private static Map<String, Object> canonicalCopyMap(Map<String, ?> source) {
        Map<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<String, ?> entry : source.entrySet()) {
            sorted.put(entry.getKey(), canonicalCopyValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(sorted);
    }

    private static Object canonicalCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            map.forEach((k, v) -> normalized.put(String.valueOf(k), v));
            return canonicalCopyMap(normalized);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(canonicalCopyValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    record QueryParamBinding(String queryParamName, VariableElement parameter) {
    }

    private record PropertySpec(String defaultName, TypeMirror type, List<AnnotationMirror> annotations) {
    }

    static final class ErrorCollector {
        private final List<String> hardErrors = new ArrayList<>();
        private final List<String> unresolvedErrors = new ArrayList<>();

        void addHard(String message) {
            hardErrors.add(message);
        }

        void addUnresolved(String message) {
            unresolvedErrors.add(message);
        }

        int totalCount() {
            return hardErrors.size() + unresolvedErrors.size();
        }

        boolean hasUnresolvedErrors() {
            return !unresolvedErrors.isEmpty();
        }

        boolean hasAnyErrors() {
            return !hardErrors.isEmpty() || !unresolvedErrors.isEmpty();
        }

        List<String> allErrors() {
            List<String> combined = new ArrayList<>(hardErrors.size() + unresolvedErrors.size());
            combined.addAll(hardErrors);
            combined.addAll(unresolvedErrors);
            return combined;
        }
    }

    private static final class DerivationState {
        final ErrorCollector errors;
        final String contextLabel;
        final boolean input;
        final Set<String> activeTypes = new LinkedHashSet<>();
        final Set<String> recursiveKeys = new LinkedHashSet<>();
        final Map<String, Map<String, Object>> hoistedDefs = new TreeMap<>();
        final Map<String, String> keyToDefName = new LinkedHashMap<>();
        final Map<String, String> defNameToKey = new LinkedHashMap<>();
        int depth;

        DerivationState(ErrorCollector errors, String contextLabel, boolean input) {
            this.errors = errors;
            this.contextLabel = contextLabel;
            this.input = input;
        }

        String defNameFor(String typeKey, TypeElement typeElement) {
            String existing = keyToDefName.get(typeKey);
            if (existing != null) {
                return existing;
            }
            String candidate = typeElement.getSimpleName().toString();
            if (typeKey.contains("<")) {
                candidate = sanitizeDefName(typeKey);
            } else if (defNameToKey.containsKey(candidate) && !defNameToKey.get(candidate).equals(typeKey)) {
                candidate = sanitizeDefName(typeKey);
            }
            keyToDefName.put(typeKey, candidate);
            defNameToKey.put(candidate, typeKey);
            return candidate;
        }

        private static String sanitizeDefName(String typeKey) {
            return typeKey.replaceAll("[^A-Za-z0-9_]", "_");
        }
    }
}
