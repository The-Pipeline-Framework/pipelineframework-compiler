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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;

/**
 * Resolves and validates the compile-time SQL snapshot model for a persisted TPF record or
 * immutable value class (ADR-0100), with zero ORM/JPA dependency.
 */
final class SnapshotSqlModelResolver {

    static final String SNAPSHOT_TABLE_ANNOTATION = "org.pipelineframework.persistence.annotation.SnapshotTable";
    static final String SNAPSHOT_COLUMN_ANNOTATION = "org.pipelineframework.persistence.annotation.SnapshotColumn";
    static final String SNAPSHOT_ID_ANNOTATION = "org.pipelineframework.persistence.annotation.SnapshotId";
    private static final String COLUMN_CODEC_INTERFACE = "org.pipelineframework.persistence.sql.ColumnCodec";
    private static final Pattern VALID_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_IDENTIFIER_BYTES = 63;

    enum BindingKind {
        DIRECT,
        CURRENCY,
        PATH,
        ENUM,
        INSTANT,
        CUSTOM_CODEC
    }

    record ResolvedColumn(
        String propertyName,
        String accessorExpression,
        String columnName,
        String sqlTypeName,
        boolean primaryKey,
        boolean nullable,
        boolean primitive,
        int length,
        BindingKind bindingKind,
        Optional<String> codecClassName
    ) {
    }

    record ResolvedTable(
        TypeElement targetType,
        String tableName,
        List<ResolvedColumn> columns
    ) {
    }

    record ResolutionResult(Optional<ResolvedTable> table, List<String> errors) {
        boolean isValid() {
            return table.isPresent() && errors.isEmpty();
        }
    }

    ResolutionResult resolve(TypeElement targetType) {
        if (targetType == null || targetType.getKind() == null) {
            return new ResolutionResult(Optional.empty(), List.of());
        }
        ElementKind kind = targetType.getKind();
        if (kind != ElementKind.RECORD && kind != ElementKind.CLASS) {
            return new ResolutionResult(
                Optional.empty(),
                List.of("Persisted snapshot type '" + targetType.getQualifiedName()
                    + "' must be a Java record or concrete class (found " + kind + ")."));
        }

        List<String> errors = new ArrayList<>();
        String simpleName = targetType.getSimpleName().toString();
        String tableName = resolveTableName(targetType, simpleName);
        if (!VALID_IDENTIFIER.matcher(tableName).matches()) {
            errors.add("Invalid @SnapshotTable name '" + tableName + "' on '" + targetType.getQualifiedName()
                + "': expected SQL identifier [A-Za-z_][A-Za-z0-9_]*.");
        } else if (tableName.getBytes(StandardCharsets.UTF_8).length > MAX_IDENTIFIER_BYTES) {
            errors.add("Invalid @SnapshotTable name '" + tableName + "' on '" + targetType.getQualifiedName()
                + "': SQL identifier exceeds PostgreSQL's " + MAX_IDENTIFIER_BYTES + "-byte limit.");
        }

        List<CandidateProperty> properties = kind == ElementKind.RECORD
            ? collectRecordProperties(targetType)
            : collectClassProperties(targetType, errors);

        if (properties.isEmpty()) {
            errors.add("Persisted snapshot type '" + targetType.getQualifiedName()
                + "' has no readable record components or getter-backed properties.");
            return new ResolutionResult(Optional.empty(), List.copyOf(errors));
        }

        boolean hasExplicitId = properties.stream().anyMatch(CandidateProperty::explicitId);
        List<ResolvedColumn> resolvedColumns = new ArrayList<>(properties.size());
        Set<String> seenColumns = new HashSet<>();
        boolean hasPrimaryKey = false;

        for (CandidateProperty prop : properties) {
            boolean isPk = hasExplicitId
                ? prop.explicitId()
                : "id".equals(prop.propertyName());
            if (isPk) {
                hasPrimaryKey = true;
            }
            String colName = prop.columnNameOverride().isBlank()
                ? toSnakeCase(prop.propertyName())
                : prop.columnNameOverride().trim();
            if (!VALID_IDENTIFIER.matcher(colName).matches()) {
                errors.add("Invalid @SnapshotColumn name '" + colName + "' on '"
                    + targetType.getQualifiedName() + "." + prop.propertyName()
                    + "': expected SQL identifier [A-Za-z_][A-Za-z0-9_]*.");
                continue;
            }
            if (colName.getBytes(StandardCharsets.UTF_8).length > MAX_IDENTIFIER_BYTES) {
                errors.add("Invalid @SnapshotColumn name '" + colName + "' on '"
                    + targetType.getQualifiedName() + "." + prop.propertyName()
                    + "': SQL identifier exceeds PostgreSQL's " + MAX_IDENTIFIER_BYTES + "-byte limit.");
                continue;
            }
            if (!seenColumns.add(colName.toLowerCase(Locale.ROOT))) {
                errors.add("Duplicate SQL column name '" + colName + "' on '" + targetType.getQualifiedName() + "'.");
                continue;
            }
            if (prop.length() < 0) {
                errors.add("Invalid @SnapshotColumn(length = " + prop.length() + ") on '"
                    + targetType.getQualifiedName() + "." + prop.propertyName() + "': length must be >= 0.");
                continue;
            }

            Optional<TypeResolution> typeRes = resolveType(prop, targetType, errors);
            if (typeRes.isEmpty()) {
                continue;
            }
            TypeResolution tr = typeRes.get();
            boolean primitive = prop.type().getKind().isPrimitive();
            boolean nullable = !isPk && !primitive && prop.nullable();
            resolvedColumns.add(new ResolvedColumn(
                prop.propertyName(),
                prop.accessorExpression(),
                colName,
                tr.sqlTypeName(),
                isPk,
                nullable,
                primitive,
                prop.length(),
                tr.bindingKind(),
                tr.codecClassName()));
        }

        if (!hasPrimaryKey) {
            errors.add("Persisted snapshot type '" + targetType.getQualifiedName()
                + "' must declare a primary key: add a component/property named 'id' or annotate key component(s) with @SnapshotId.");
        }

        if (!errors.isEmpty() || resolvedColumns.isEmpty()) {
            return new ResolutionResult(Optional.empty(), List.copyOf(errors));
        }

        return new ResolutionResult(
            Optional.of(new ResolvedTable(targetType, tableName, List.copyOf(resolvedColumns))),
            List.of());
    }

    static String toSnakeCase(String camelCase) {
        if (camelCase == null || camelCase.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(camelCase.length() + 6);
        for (int i = 0; i < camelCase.length(); i++) {
            char c = camelCase.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) {
                    char prev = camelCase.charAt(i - 1);
                    boolean nextLower = (i + 1 < camelCase.length()) && Character.isLowerCase(camelCase.charAt(i + 1));
                    if (Character.isLowerCase(prev) || Character.isDigit(prev) || (Character.isUpperCase(prev) && nextLower)) {
                        out.append('_');
                    }
                }
                out.append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private record CandidateProperty(
        String propertyName,
        String accessorExpression,
        TypeMirror type,
        boolean explicitId,
        String columnNameOverride,
        boolean nullable,
        int length,
        boolean json,
        Optional<String> codecClassName,
        Optional<TypeElement> codecType
    ) {
    }

    private record TypeResolution(
        String sqlTypeName,
        BindingKind bindingKind,
        Optional<String> codecClassName
    ) {
    }

    private List<CandidateProperty> collectRecordProperties(TypeElement recordType) {
        List<CandidateProperty> result = new ArrayList<>();
        List<? extends RecordComponentElement> components = recordType.getRecordComponents();
        if (components == null) {
            return List.of();
        }
        for (RecordComponentElement component : components) {
            String name = component.getSimpleName().toString();
            ColumnMeta meta = readColumnMeta(component, component.getAccessor());
            result.add(new CandidateProperty(
                name,
                name + "()",
                component.asType(),
                meta.explicitId(),
                meta.columnName(),
                meta.nullable(),
                meta.length(),
                meta.json(),
                meta.codecClassName(),
                meta.codecType()));
        }
        return result;
    }

    private List<CandidateProperty> collectClassProperties(TypeElement classType, List<String> errors) {
        List<TypeElement> hierarchy = new ArrayList<>();
        TypeElement current = classType;
        while (current != null && !"java.lang.Object".equals(current.getQualifiedName().toString())) {
            hierarchy.add(0, current);
            TypeMirror superMirror = current.getSuperclass();
            if (superMirror != null && superMirror.getKind() == TypeKind.DECLARED
                && ((DeclaredType) superMirror).asElement() instanceof TypeElement superEl) {
                current = superEl;
            } else {
                current = null;
            }
        }

        Map<String, ExecutableElement> getters = new LinkedHashMap<>();
        Map<String, ExecutableElement> unsafeAnnotatedIdMethods = new LinkedHashMap<>();
        for (TypeElement level : hierarchy) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }
                ExecutableElement method = (ExecutableElement) enclosed;
                boolean usableGetter = method.getModifiers().contains(Modifier.PUBLIC)
                    && !method.getModifiers().contains(Modifier.STATIC)
                    && method.getParameters().isEmpty()
                    && method.getReturnType().getKind() != TypeKind.VOID
                    && !throwsCheckedException(method);
                if (!usableGetter) {
                    if (hasAnnotation(method, SNAPSHOT_ID_ANNOTATION)) {
                        unsafeAnnotatedIdMethods.put(method.getSimpleName().toString(), method);
                    }
                    continue;
                }
                getters.put(method.getSimpleName().toString(), method);
            }
        }

        Map<String, CandidateProperty> ordered = new LinkedHashMap<>();
        for (TypeElement level : hierarchy) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.FIELD) {
                    continue;
                }
                VariableElement field = (VariableElement) enclosed;
                Set<Modifier> mods = field.getModifiers();
                if (mods.contains(Modifier.STATIC) || mods.contains(Modifier.TRANSIENT)) {
                    if (hasAnnotation(field, SNAPSHOT_ID_ANNOTATION)) {
                        errors.add("Persisted snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotId on static or transient field '" + field.getSimpleName()
                            + "', which cannot be persisted.");
                    }
                    continue;
                }
                String name = field.getSimpleName().toString();
                ExecutableElement getter = findGetter(name, field.asType(), getters);
                String accessor;
                if (getter != null) {
                    accessor = getter.getSimpleName().toString() + "()";
                } else if (mods.contains(Modifier.PUBLIC)) {
                    accessor = name;
                } else {
                    if (hasAnnotation(field, SNAPSHOT_ID_ANNOTATION)
                        || hasUnsafeAnnotatedIdGetter(name, unsafeAnnotatedIdMethods)
                        || hasIncompatibleAnnotatedIdGetter(name, field.asType(), getters)) {
                        errors.add("Persisted snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotId on '" + name
                            + "', which has no safe public accessor (provide a public no-arg getter with matching "
                            + "return type that does not throw checked exceptions, or make the field public).");
                    }
                    continue;
                }
                ColumnMeta meta = readColumnMeta(field, getter);
                ordered.put(name, new CandidateProperty(
                    name,
                    accessor,
                    field.asType(),
                    meta.explicitId(),
                    meta.columnName(),
                    meta.nullable(),
                    meta.length(),
                    meta.json(),
                    meta.codecClassName(),
                    meta.codecType()));
            }
        }
        return List.copyOf(ordered.values());
    }

    private static boolean hasUnsafeAnnotatedIdGetter(
        String fieldName,
        Map<String, ExecutableElement> unsafeAnnotatedIdMethods
    ) {
        if (unsafeAnnotatedIdMethods.isEmpty()) {
            return false;
        }
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        return unsafeAnnotatedIdMethods.containsKey("get" + cap)
            || unsafeAnnotatedIdMethods.containsKey("is" + cap)
            || unsafeAnnotatedIdMethods.containsKey(fieldName);
    }

    private static boolean hasIncompatibleAnnotatedIdGetter(
        String fieldName,
        TypeMirror fieldType,
        Map<String, ExecutableElement> getters
    ) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        for (String candidate : List.of("get" + cap, "is" + cap, fieldName)) {
            ExecutableElement method = getters.get(candidate);
            if (method != null
                && !isCompatibleReturnType(method.getReturnType(), fieldType)
                && hasAnnotation(method, SNAPSHOT_ID_ANNOTATION)) {
                return true;
            }
        }
        return false;
    }

    private static ExecutableElement findGetter(
        String fieldName,
        TypeMirror fieldType,
        Map<String, ExecutableElement> getters
    ) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        ExecutableElement exact = getters.get("get" + cap);
        if (exact != null && isCompatibleReturnType(exact.getReturnType(), fieldType)) {
            return exact;
        }
        if (fieldType.getKind() == TypeKind.BOOLEAN
            || "java.lang.Boolean".equals(declaredQualifiedName(fieldType))) {
            ExecutableElement isGetter = getters.get("is" + cap);
            if (isGetter != null && isCompatibleReturnType(isGetter.getReturnType(), fieldType)) {
                return isGetter;
            }
        }
        ExecutableElement direct = getters.get(fieldName);
        return (direct != null && isCompatibleReturnType(direct.getReturnType(), fieldType)) ? direct : null;
    }

    private static boolean throwsCheckedException(ExecutableElement method) {
        for (TypeMirror thrown : method.getThrownTypes()) {
            if (!isUncheckedThrowable(thrown)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUncheckedThrowable(TypeMirror type) {
        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return false;
        }
        TypeElement current = ((DeclaredType) type).asElement() instanceof TypeElement te ? te : null;
        while (current != null) {
            String fqcn = current.getQualifiedName().toString();
            if ("java.lang.RuntimeException".equals(fqcn) || "java.lang.Error".equals(fqcn)) {
                return true;
            }
            TypeMirror superMirror = current.getSuperclass();
            if (superMirror != null && superMirror.getKind() == TypeKind.DECLARED
                && ((DeclaredType) superMirror).asElement() instanceof TypeElement superEl) {
                current = superEl;
            } else {
                current = null;
            }
        }
        return false;
    }

    private static boolean isCompatibleReturnType(TypeMirror returnType, TypeMirror fieldType) {
        if (returnType == null || fieldType == null) {
            return false;
        }
        if (returnType.getKind() != fieldType.getKind()) {
            return false;
        }
        if (returnType.getKind().isPrimitive()) {
            return true;
        }
        if (returnType.getKind() == TypeKind.ARRAY && fieldType.getKind() == TypeKind.ARRAY) {
            return isCompatibleReturnType(
                ((ArrayType) returnType).getComponentType(),
                ((ArrayType) fieldType).getComponentType());
        }
        if (returnType.getKind() == TypeKind.DECLARED && fieldType.getKind() == TypeKind.DECLARED) {
            String returnFqcn = declaredQualifiedName(returnType);
            String fieldFqcn = declaredQualifiedName(fieldType);
            return returnFqcn != null && returnFqcn.equals(fieldFqcn);
        }
        return returnType.toString().equals(fieldType.toString());
    }

    private Optional<TypeResolution> resolveType(
        CandidateProperty prop,
        TypeElement owner,
        List<String> errors
    ) {
        if (prop.codecClassName().isPresent()) {
            Optional<String> codecSqlType = resolveCodecSqlType(
                prop.codecClassName().get(),
                prop.codecType().orElse(null),
                prop.json(),
                owner,
                prop.propertyName(),
                errors);
            return codecSqlType.map(
                sqlType -> new TypeResolution(sqlType, BindingKind.CUSTOM_CODEC, prop.codecClassName()));
        }

        TypeMirror type = prop.type();
        if (type == null) {
            return Optional.empty();
        }
        TypeKind kind = type.getKind();
        switch (kind) {
            case BOOLEAN:
                return Optional.of(new TypeResolution("BOOLEAN", BindingKind.DIRECT, Optional.empty()));
            case BYTE:
            case SHORT:
                return Optional.of(new TypeResolution("SMALLINT", BindingKind.DIRECT, Optional.empty()));
            case INT:
                return Optional.of(new TypeResolution("INTEGER", BindingKind.DIRECT, Optional.empty()));
            case LONG:
                return Optional.of(new TypeResolution("BIGINT", BindingKind.DIRECT, Optional.empty()));
            case FLOAT:
            case DOUBLE:
                return Optional.of(new TypeResolution("DOUBLE", BindingKind.DIRECT, Optional.empty()));
            case ARRAY:
                ArrayType arrayType = (ArrayType) type;
                if (arrayType.getComponentType().getKind() == TypeKind.BYTE) {
                    return Optional.of(new TypeResolution("BYTEA", BindingKind.DIRECT, Optional.empty()));
                }
                break;
            case DECLARED:
                DeclaredType declared = (DeclaredType) type;
                if (declared.asElement() instanceof TypeElement el) {
                    if (el.getKind() == ElementKind.ENUM) {
                        return Optional.of(new TypeResolution("VARCHAR", BindingKind.ENUM, Optional.empty()));
                    }
                    String fqcn = el.getQualifiedName().toString();
                    switch (fqcn) {
                        case "java.util.UUID":
                            return Optional.of(new TypeResolution("UUID", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.String":
                            return Optional.of(new TypeResolution(
                                prop.json() ? "JSONB" : "VARCHAR", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.Boolean":
                            return Optional.of(new TypeResolution("BOOLEAN", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.Byte":
                        case "java.lang.Short":
                            return Optional.of(new TypeResolution("SMALLINT", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.Integer":
                            return Optional.of(new TypeResolution("INTEGER", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.Long":
                            return Optional.of(new TypeResolution("BIGINT", BindingKind.DIRECT, Optional.empty()));
                        case "java.lang.Float":
                        case "java.lang.Double":
                            return Optional.of(new TypeResolution("DOUBLE", BindingKind.DIRECT, Optional.empty()));
                        case "java.math.BigDecimal":
                            return Optional.of(new TypeResolution("DECIMAL", BindingKind.DIRECT, Optional.empty()));
                        case "java.time.Instant":
                            return Optional.of(new TypeResolution("TIMESTAMP_TZ", BindingKind.INSTANT, Optional.empty()));
                        case "java.time.OffsetDateTime":
                            return Optional.of(new TypeResolution("TIMESTAMP_TZ", BindingKind.DIRECT, Optional.empty()));
                        case "java.time.LocalDateTime":
                            return Optional.of(new TypeResolution("TIMESTAMP", BindingKind.DIRECT, Optional.empty()));
                        case "java.time.LocalDate":
                            return Optional.of(new TypeResolution("DATE", BindingKind.DIRECT, Optional.empty()));
                        case "java.util.Currency":
                            return Optional.of(new TypeResolution("VARCHAR", BindingKind.CURRENCY, Optional.empty()));
                        case "java.nio.file.Path":
                            return Optional.of(new TypeResolution("VARCHAR", BindingKind.PATH, Optional.empty()));
                        default:
                            break;
                    }
                }
                break;
            default:
                break;
        }

        errors.add("Unsupported persisted snapshot column type '" + type + "' on '"
            + owner.getQualifiedName() + "." + prop.propertyName()
            + "'. Register an explicit @SnapshotColumn(codec = YourColumnCodec.class) implementing "
            + COLUMN_CODEC_INTERFACE + " or flatten the snapshot type to supported scalar columns.");
        return Optional.empty();
    }

    private String resolveTableName(TypeElement targetType, String simpleName) {
        AnnotationMirror tableAnn = findAnnotation(targetType, SNAPSHOT_TABLE_ANNOTATION);
        if (tableAnn != null) {
            String value = readStringMember(tableAnn, "value");
            if (!value.isBlank()) {
                return value.trim();
            }
        }
        return toSnakeCase(simpleName);
    }

    private Optional<String> resolveCodecSqlType(
        String codecFqcn,
        TypeElement codecElement,
        boolean json,
        TypeElement owner,
        String propertyName,
        List<String> errors
    ) {
        if (codecElement == null) {
            return Optional.of(json ? "JSONB" : "VARCHAR");
        }
        Optional<TypeMirror> wireTypeOpt = findColumnCodecWireType(codecElement, new HashSet<>());
        if (wireTypeOpt.isEmpty()) {
            errors.add("Invalid @SnapshotColumn(codec = " + codecFqcn + ") on '"
                + owner.getQualifiedName() + "." + propertyName
                + "': codec must implement " + COLUMN_CODEC_INTERFACE + "<T, S> with concrete wire type S.");
            return Optional.empty();
        }
        TypeMirror wireType = wireTypeOpt.get();
        Optional<String> mapped = mapCodecWireTypeToSqlType(wireType, json);
        if (mapped.isEmpty()) {
            errors.add("Unsupported ColumnCodec wire type '" + wireType + "' in '" + codecFqcn + "' on '"
                + owner.getQualifiedName() + "." + propertyName
                + "': encoded wire type S must map to a supported SQL column type"
                + (json ? " (String when json = true)" : "") + ".");
            return Optional.empty();
        }
        return mapped;
    }

    private static Optional<TypeMirror> findColumnCodecWireType(TypeElement element, Set<String> visited) {
        return findColumnCodecWireType(element, Map.of(), visited);
    }

    private static Optional<TypeMirror> findColumnCodecWireType(
        TypeElement element,
        Map<String, TypeMirror> typeSubstitutions,
        Set<String> visited
    ) {
        if (element == null || !visited.add(element.getQualifiedName().toString())) {
            return Optional.empty();
        }
        for (TypeMirror iface : element.getInterfaces()) {
            if (iface.getKind() == TypeKind.DECLARED) {
                DeclaredType declared = (DeclaredType) iface;
                if (declared.asElement() instanceof TypeElement ifaceEl) {
                    if (COLUMN_CODEC_INTERFACE.equals(ifaceEl.getQualifiedName().toString())) {
                        List<? extends TypeMirror> args = declared.getTypeArguments();
                        if (args != null && args.size() == 2) {
                            return Optional.of(substituteTypeMirror(args.get(1), typeSubstitutions));
                        }
                        return Optional.empty();
                    }
                    Map<String, TypeMirror> nextSubstitutions = buildSubstitutions(ifaceEl, declared, typeSubstitutions);
                    Optional<TypeMirror> nested = findColumnCodecWireType(ifaceEl, nextSubstitutions, visited);
                    if (nested.isPresent()) {
                        return nested;
                    }
                }
            }
        }
        TypeMirror superMirror = element.getSuperclass();
        if (superMirror != null && superMirror.getKind() == TypeKind.DECLARED
            && ((DeclaredType) superMirror).asElement() instanceof TypeElement superEl
            && !"java.lang.Object".equals(superEl.getQualifiedName().toString())) {
            Map<String, TypeMirror> nextSubstitutions =
                buildSubstitutions(superEl, (DeclaredType) superMirror, typeSubstitutions);
            return findColumnCodecWireType(superEl, nextSubstitutions, visited);
        }
        return Optional.empty();
    }

    private static Map<String, TypeMirror> buildSubstitutions(
        TypeElement targetElement,
        DeclaredType targetDeclared,
        Map<String, TypeMirror> currentSubstitutions
    ) {
        List<? extends TypeParameterElement> params = targetElement.getTypeParameters();
        List<? extends TypeMirror> args = targetDeclared.getTypeArguments();
        if (params == null || args == null || params.isEmpty() || params.size() != args.size()) {
            return Map.of();
        }
        Map<String, TypeMirror> next = new LinkedHashMap<>();
        for (int i = 0; i < params.size(); i++) {
            String paramName = params.get(i).getSimpleName().toString();
            next.put(paramName, substituteTypeMirror(args.get(i), currentSubstitutions));
        }
        return next;
    }

    private static TypeMirror substituteTypeMirror(TypeMirror mirror, Map<String, TypeMirror> substitutions) {
        if (mirror == null || substitutions.isEmpty()) {
            return mirror;
        }
        if (mirror.getKind() == TypeKind.TYPEVAR && mirror instanceof TypeVariable typeVar) {
            String name = typeVar.asElement().getSimpleName().toString();
            return substitutions.getOrDefault(name, mirror);
        }
        return mirror;
    }

    private static Optional<String> mapCodecWireTypeToSqlType(TypeMirror wireType, boolean json) {
        if (wireType == null) {
            return Optional.empty();
        }
        if (wireType.getKind() == TypeKind.ARRAY) {
            ArrayType arrayType = (ArrayType) wireType;
            if (!json && arrayType.getComponentType().getKind() == TypeKind.BYTE) {
                return Optional.of("BYTEA");
            }
            return Optional.empty();
        }
        if (wireType.getKind() != TypeKind.DECLARED) {
            return Optional.empty();
        }
        String fqcn = declaredQualifiedName(wireType);
        if (json) {
            return "java.lang.String".equals(fqcn) ? Optional.of("JSONB") : Optional.empty();
        }
        return switch (fqcn) {
            case "java.util.UUID" -> Optional.of("UUID");
            case "java.lang.String" -> Optional.of("VARCHAR");
            case "java.lang.Boolean" -> Optional.of("BOOLEAN");
            case "java.lang.Byte", "java.lang.Short" -> Optional.of("SMALLINT");
            case "java.lang.Integer" -> Optional.of("INTEGER");
            case "java.lang.Long" -> Optional.of("BIGINT");
            case "java.lang.Float", "java.lang.Double" -> Optional.of("DOUBLE");
            case "java.math.BigDecimal" -> Optional.of("DECIMAL");
            case "java.time.Instant", "java.time.OffsetDateTime" -> Optional.of("TIMESTAMP_TZ");
            case "java.time.LocalDateTime" -> Optional.of("TIMESTAMP");
            case "java.time.LocalDate" -> Optional.of("DATE");
            default -> Optional.empty();
        };
    }

    private record ColumnMeta(
        boolean explicitId,
        String columnName,
        boolean nullable,
        int length,
        boolean json,
        Optional<String> codecClassName,
        Optional<TypeElement> codecType
    ) {
    }

    private ColumnMeta readColumnMeta(Element primary, Element secondary) {
        boolean explicitId = hasAnnotation(primary, SNAPSHOT_ID_ANNOTATION)
            || (secondary != null && hasAnnotation(secondary, SNAPSHOT_ID_ANNOTATION));
        AnnotationMirror colAnn = findAnnotation(primary, SNAPSHOT_COLUMN_ANNOTATION);
        if (colAnn == null && secondary != null) {
            colAnn = findAnnotation(secondary, SNAPSHOT_COLUMN_ANNOTATION);
        }
        if (colAnn == null) {
            return new ColumnMeta(explicitId, "", true, 0, false, Optional.empty(), Optional.empty());
        }
        String name = readStringMember(colAnn, "value");
        boolean nullable = readBooleanMember(colAnn, "nullable", true);
        int length = readIntMember(colAnn, "length", 0);
        boolean json = readBooleanMember(colAnn, "json", false);
        Optional<TypeElement> codecType = readClassTypeElement(colAnn, "codec")
            .filter(el -> {
                String fqcn = el.getQualifiedName().toString();
                return !"java.lang.Void".equals(fqcn) && !"void".equals(fqcn);
            });
        Optional<String> codec = codecType.map(el -> el.getQualifiedName().toString());
        return new ColumnMeta(explicitId, name, nullable, length, json, codec, codecType);
    }

    private static boolean hasAnnotation(Element element, String annotationFqcn) {
        return findAnnotation(element, annotationFqcn) != null;
    }

    private static AnnotationMirror findAnnotation(Element element, String annotationFqcn) {
        if (element == null || element.getAnnotationMirrors() == null) {
            return null;
        }
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType() != null
                && mirror.getAnnotationType().asElement() instanceof TypeElement annType
                && annotationFqcn.equals(annType.getQualifiedName().toString())) {
                return mirror;
            }
        }
        return null;
    }

    private static String readStringMember(AnnotationMirror mirror, String memberName) {
        Object val = readMemberValue(mirror, memberName);
        return val instanceof String s ? s : "";
    }

    private static boolean readBooleanMember(AnnotationMirror mirror, String memberName, boolean fallback) {
        Object val = readMemberValue(mirror, memberName);
        return val instanceof Boolean b ? b : fallback;
    }

    private static int readIntMember(AnnotationMirror mirror, String memberName, int fallback) {
        Object val = readMemberValue(mirror, memberName);
        return val instanceof Integer i ? i : fallback;
    }

    private static Optional<TypeElement> readClassTypeElement(AnnotationMirror mirror, String memberName) {
        Object val = readMemberValue(mirror, memberName);
        if (val instanceof TypeMirror tm && tm.getKind() == TypeKind.DECLARED
            && ((DeclaredType) tm).asElement() instanceof TypeElement el) {
            return Optional.of(el);
        }
        return Optional.empty();
    }

    private static Object readMemberValue(AnnotationMirror mirror, String memberName) {
        if (mirror == null || mirror.getElementValues() == null) {
            return null;
        }
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (memberName.equals(entry.getKey().getSimpleName().toString())) {
                return entry.getValue().getValue();
            }
        }
        return null;
    }

    private static String declaredQualifiedName(TypeMirror mirror) {
        if (mirror != null && mirror.getKind() == TypeKind.DECLARED
            && ((DeclaredType) mirror).asElement() instanceof TypeElement el) {
            return el.getQualifiedName().toString();
        }
        return "";
    }
}
