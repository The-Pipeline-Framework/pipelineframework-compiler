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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Resolves and validates the compile-time document snapshot model for a persisted TPF record or
 * immutable value class (ADR-0104), with native support for nested records, collections, string-keyed
 * maps, {@link Optional}, {@code PayloadReference}, sealed unions, and custom {@code DocumentCodec}.
 */
final class SnapshotDocumentModelResolver {

    static final String SNAPSHOT_COLLECTION_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotCollection";
    static final String SNAPSHOT_FIELD_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotField";
    static final String SNAPSHOT_TABLE_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotTable";
    static final String SNAPSHOT_COLUMN_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotColumn";
    static final String SNAPSHOT_ID_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotId";
    static final String SNAPSHOT_TTL_ANNOTATION =
        "org.pipelineframework.persistence.annotation.SnapshotTtl";
    private static final String DOCUMENT_CODEC_INTERFACE =
        "org.pipelineframework.persistence.document.DocumentCodec";
    private static final String PAYLOAD_REFERENCE_FQCN =
        "org.pipelineframework.repository.PayloadReference";

    private static final Pattern VALID_COLLECTION_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final Pattern VALID_FIELD_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");

    enum ScalarKind {
        STRING,
        BOOLEAN,
        INT,
        LONG,
        DOUBLE,
        DECIMAL,
        INSTANT,
        LOCAL_DATE,
        LOCAL_DATE_TIME,
        OFFSET_DATE_TIME,
        UUID,
        BYTES,
        CURRENCY,
        PATH,
        ENUM,
        PAYLOAD_REFERENCE
    }

    sealed interface ValueShape permits ScalarShape, CustomCodecShape, OptionalShape,
        CollectionShape, MapShape, NestedObjectShape, SealedUnionShape {
    }

    record ScalarShape(ScalarKind kind, boolean primitive, boolean widenToInt, boolean widenToDouble)
        implements ValueShape {
        boolean isSupportedIdScalar() {
            return kind != ScalarKind.BYTES && kind != ScalarKind.PAYLOAD_REFERENCE;
        }
    }

    record CustomCodecShape(String codecClassName) implements ValueShape {
    }

    record OptionalShape(ValueShape elementShape) implements ValueShape {
    }

    record CollectionShape(ValueShape elementShape) implements ValueShape {
    }

    record MapShape(ValueShape valueShape) implements ValueShape {
    }

    record NestedObjectShape(TypeElement typeElement, List<ResolvedField> fields) implements ValueShape {
    }

    record UnionVariant(TypeElement typeElement, String discriminator, List<ResolvedField> fields) {
    }

    record SealedUnionShape(TypeElement interfaceElement, List<UnionVariant> variants) implements ValueShape {
    }

    record ResolvedField(
        String propertyName,
        String accessorExpression,
        String fieldName,
        boolean idField,
        boolean ttlField,
        boolean nullable,
        boolean primitive,
        TypeMirror rawType,
        ValueShape shape
    ) {
    }

    record ResolvedDocument(
        TypeElement targetType,
        String collectionName,
        List<ResolvedField> idFields,
        List<ResolvedField> allFields,
        Optional<String> ttlField
    ) {
        boolean compositeId() {
            return idFields.size() > 1;
        }
    }

    record ResolutionResult(Optional<ResolvedDocument> document, List<String> errors) {
        boolean isValid() {
            return document.isPresent() && errors.isEmpty();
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
                List.of("Persisted document snapshot type '" + targetType.getQualifiedName()
                    + "' must be a Java record or concrete class (found " + kind + ")."));
        }

        if (!targetType.getTypeParameters().isEmpty()) {
            return new ResolutionResult(
                Optional.empty(),
                List.of("Generic persisted document snapshot type '" + targetType.getQualifiedName()
                    + "' is not supported; use a concrete non-generic record or class."));
        }
        List<String> errors = new ArrayList<>();
        String simpleName = targetType.getSimpleName().toString();
        String collectionName = resolveCollectionName(targetType, simpleName);
        if (!VALID_COLLECTION_NAME.matcher(collectionName).matches() || collectionName.startsWith("system.")) {
            errors.add("Invalid @SnapshotCollection name '" + collectionName + "' on '"
                + targetType.getQualifiedName()
                + "': expected [A-Za-z_][A-Za-z0-9_.-]* and must not start with 'system.'.");
        }

        List<CandidateProperty> properties = collectProperties(targetType, errors);
        if (properties.isEmpty()) {
            errors.add("Persisted document snapshot type '" + targetType.getQualifiedName()
                + "' has no readable record components or getter-backed properties.");
            return new ResolutionResult(Optional.empty(), List.copyOf(errors));
        }

        boolean hasExplicitId = properties.stream().anyMatch(CandidateProperty::explicitId);
        long selectedIdCount = properties.stream()
            .filter(prop -> hasExplicitId
                ? prop.explicitId()
                : ("id".equals(prop.propertyName()) || "_id".equals(prop.propertyName())))
            .count();
        boolean isCompositeKey = selectedIdCount > 1;
        Set<String> activePath = new LinkedHashSet<>();
        activePath.add(targetType.getQualifiedName().toString());

        List<ResolvedField> allFields = new ArrayList<>(properties.size());
        List<ResolvedField> idFields = new ArrayList<>();
        Set<String> seenFields = new HashSet<>();
        Optional<String> ttlField = Optional.empty();

        for (CandidateProperty prop : properties) {
            boolean isId = hasExplicitId
                ? prop.explicitId()
                : ("id".equals(prop.propertyName()) || "_id".equals(prop.propertyName()));
            boolean isTtl = prop.explicitTtl();
            if (!prop.annotationConflictError().isBlank()) {
                errors.add(prop.annotationConflictError() + " on '" + targetType.getQualifiedName()
                    + "." + prop.propertyName() + "'.");
                continue;
            }
            String fieldName = prop.fieldNameOverride().isBlank()
                ? prop.propertyName()
                : prop.fieldNameOverride().trim();
            if (!VALID_FIELD_NAME.matcher(fieldName).matches()) {
                errors.add("Invalid document field name '" + fieldName + "' on '"
                    + targetType.getQualifiedName() + "." + prop.propertyName()
                    + "': expected [A-Za-z_][A-Za-z0-9_-]* (must not start with '$' or contain '.').");
                continue;
            }
            if (isId && isCompositeKey && "_id".equals(fieldName)) {
                errors.add("Composite primary-key component '" + prop.propertyName() + "' on '"
                    + targetType.getQualifiedName() + "' cannot map to reserved field name '_id'.");
                continue;
            }
            if (!isId && "_id".equals(fieldName)) {
                errors.add("Non-ID property '" + prop.propertyName() + "' on '"
                    + targetType.getQualifiedName() + "' cannot map to reserved field name '_id'.");
                continue;
            }
            if (!seenFields.add(fieldName)) {
                errors.add("Duplicate document field name '" + fieldName + "' on '"
                    + targetType.getQualifiedName() + "'.");
                continue;
            }
            if (isTtl && isId) {
                errors.add("@SnapshotTtl cannot be combined with primary-key field '"
                    + prop.propertyName() + "' on '" + targetType.getQualifiedName() + "'.");
                continue;
            }
            if (isTtl && prop.codecClassName().isPresent()) {
                errors.add("@SnapshotTtl on '" + targetType.getQualifiedName() + "." + prop.propertyName()
                    + "' cannot be combined with a custom DocumentCodec; use Instant, OffsetDateTime, "
                    + "long, Long, or Optional of those types.");
                continue;
            }

            Optional<ValueShape> shapeOpt = resolveValueShape(
                prop.type(), prop.codecClassName(), prop.codecType(),
                targetType.getQualifiedName() + "." + prop.propertyName(), activePath, errors);
            if (shapeOpt.isEmpty()) {
                continue;
            }
            ValueShape shape = shapeOpt.get();
            if (isId && !isValidIdShape(shape)) {
                errors.add("Unsupported primary-key type '" + prop.type() + "' on '"
                    + targetType.getQualifiedName() + "." + prop.propertyName()
                    + "': document _id components must be scalar values or a custom DocumentCodec.");
                continue;
            }
            if (isTtl) {
                if (!isValidTtlShape(shape)) {
                    errors.add("Unsupported @SnapshotTtl type '" + prop.type() + "' on '"
                        + targetType.getQualifiedName() + "." + prop.propertyName()
                        + "': supported types are Instant, OffsetDateTime, long, Long, "
                        + "Optional<Instant>, Optional<OffsetDateTime>, and Optional<Long>.");
                    continue;
                }
                if (ttlField.isPresent()) {
                    errors.add("Persisted document snapshot type '" + targetType.getQualifiedName()
                        + "' declares multiple @SnapshotTtl fields ('" + ttlField.get()
                        + "' and '" + fieldName + "'); at most one @SnapshotTtl field is supported.");
                    continue;
                }
                ttlField = Optional.of(fieldName);
            }
            boolean primitive = prop.type().getKind().isPrimitive();
            boolean nullable = !isId && !primitive;
            ResolvedField resolved = new ResolvedField(
                prop.propertyName(),
                prop.accessorExpression(),
                fieldName,
                isId,
                isTtl,
                nullable,
                primitive,
                prop.type(),
                shape);
            allFields.add(resolved);
            if (isId) {
                idFields.add(resolved);
            }
        }

        if (idFields.isEmpty()) {
            errors.add("Persisted document snapshot type '" + targetType.getQualifiedName()
                + "' must declare a primary key: add a component/property named 'id' or annotate key component(s) with @SnapshotId.");
        }

        if (!errors.isEmpty() || allFields.isEmpty()) {
            return new ResolutionResult(Optional.empty(), List.copyOf(errors));
        }

        return new ResolutionResult(
            Optional.of(new ResolvedDocument(
                targetType, collectionName, List.copyOf(idFields), List.copyOf(allFields), ttlField)),
            List.of());
    }

    private static boolean isValidIdShape(ValueShape shape) {
        if (shape instanceof ScalarShape scalar) {
            return scalar.isSupportedIdScalar();
        }
        return shape instanceof CustomCodecShape;
    }

    private static boolean isValidTtlShape(ValueShape shape) {
        ValueShape inner = shape instanceof OptionalShape opt ? opt.elementShape() : shape;
        if (inner instanceof ScalarShape scalar) {
            return scalar.kind() == ScalarKind.INSTANT
                || scalar.kind() == ScalarKind.OFFSET_DATE_TIME
                || scalar.kind() == ScalarKind.LONG;
        }
        return false;
    }

    private Optional<ValueShape> resolveValueShape(
        TypeMirror type,
        Optional<String> codecClassName,
        Optional<TypeElement> codecType,
        String pathLabel,
        Set<String> activePath,
        List<String> errors
    ) {
        if (codecClassName.isPresent()) {
            if (codecType.isPresent()) {
                TypeElement codecEl = codecType.get();
                if (codecEl.getKind() != ElementKind.CLASS
                    || codecEl.getModifiers().contains(Modifier.ABSTRACT)
                    || !codecEl.getModifiers().contains(Modifier.PUBLIC)
                    || (codecEl.getNestingKind() == javax.lang.model.element.NestingKind.MEMBER
                        && !codecEl.getModifiers().contains(Modifier.STATIC))) {
                    errors.add("Invalid @SnapshotField(codec = " + codecClassName.get() + ") on '"
                        + pathLabel + "': codec must be a concrete public top-level or static nested class implementing "
                        + DOCUMENT_CODEC_INTERFACE + "<T, S>.");
                    return Optional.empty();
                }
                if (!hasPublicNoArgConstructor(codecEl)) {
                    errors.add("Invalid @SnapshotField(codec = " + codecClassName.get() + ") on '"
                        + pathLabel + "': codec must declare a public no-argument constructor with no checked exceptions.");
                    return Optional.empty();
                }
                Optional<TypeMirror> domainTypeOpt = resolveDocumentCodecDomainType(codecEl, new HashSet<>());
                if (domainTypeOpt.isEmpty()) {
                    errors.add("Invalid @SnapshotField(codec = " + codecClassName.get() + ") on '"
                        + pathLabel + "': codec must implement " + DOCUMENT_CODEC_INTERFACE + "<T, S>.");
                    return Optional.empty();
                }
                if (type != null && !isCodecDomainCompatible(domainTypeOpt.get(), type)) {
                    errors.add("Invalid @SnapshotField(codec = " + codecClassName.get() + ") on '"
                        + pathLabel + "': codec domain type '" + domainTypeOpt.get()
                        + "' is not compatible with field type '" + type + "'.");
                    return Optional.empty();
                }
            }
            return Optional.of(new CustomCodecShape(codecClassName.get()));
        }

        if (type == null) {
            return Optional.empty();
        }

        return switch (type.getKind()) {
            case BOOLEAN -> Optional.of(new ScalarShape(ScalarKind.BOOLEAN, true, false, false));
            case BYTE, SHORT -> Optional.of(new ScalarShape(ScalarKind.INT, true, true, false));
            case INT -> Optional.of(new ScalarShape(ScalarKind.INT, true, false, false));
            case LONG -> Optional.of(new ScalarShape(ScalarKind.LONG, true, false, false));
            case FLOAT -> Optional.of(new ScalarShape(ScalarKind.DOUBLE, true, false, true));
            case DOUBLE -> Optional.of(new ScalarShape(ScalarKind.DOUBLE, true, false, false));
            case ARRAY -> {
                ArrayType arrayType = (ArrayType) type;
                if (arrayType.getComponentType().getKind() == TypeKind.BYTE) {
                    yield Optional.of(new ScalarShape(ScalarKind.BYTES, false, false, false));
                }
                errors.add("Unsupported array type '" + type + "' on '" + pathLabel
                    + "'. Use List<T> or byte[], or register @SnapshotField(codec = ...).");
                yield Optional.empty();
            }
            case DECLARED -> resolveDeclaredShape((DeclaredType) type, pathLabel, activePath, errors);
            default -> {
                errors.add("Unsupported document field type '" + type + "' on '" + pathLabel
                    + "'. Register @SnapshotField(codec = YourDocumentCodec.class).");
                yield Optional.empty();
            }
        };
    }

    private Optional<ValueShape> resolveDeclaredShape(
        DeclaredType declared,
        String pathLabel,
        Set<String> activePath,
        List<String> errors
    ) {
        if (!(declared.asElement() instanceof TypeElement el)) {
            errors.add("Unsupported document field type '" + declared + "' on '" + pathLabel + "'.");
            return Optional.empty();
        }
        if (el.getKind() == ElementKind.ENUM) {
            return Optional.of(new ScalarShape(ScalarKind.ENUM, false, false, false));
        }

        String fqcn = el.getQualifiedName().toString();
        switch (fqcn) {
            case "java.lang.String":
                return Optional.of(new ScalarShape(ScalarKind.STRING, false, false, false));
            case "java.lang.Boolean":
                return Optional.of(new ScalarShape(ScalarKind.BOOLEAN, false, false, false));
            case "java.lang.Byte":
            case "java.lang.Short":
                return Optional.of(new ScalarShape(ScalarKind.INT, false, true, false));
            case "java.lang.Integer":
                return Optional.of(new ScalarShape(ScalarKind.INT, false, false, false));
            case "java.lang.Long":
                return Optional.of(new ScalarShape(ScalarKind.LONG, false, false, false));
            case "java.lang.Float":
                return Optional.of(new ScalarShape(ScalarKind.DOUBLE, false, false, true));
            case "java.lang.Double":
                return Optional.of(new ScalarShape(ScalarKind.DOUBLE, false, false, false));
            case "java.math.BigDecimal":
                return Optional.of(new ScalarShape(ScalarKind.DECIMAL, false, false, false));
            case "java.time.Instant":
                return Optional.of(new ScalarShape(ScalarKind.INSTANT, false, false, false));
            case "java.time.LocalDate":
                return Optional.of(new ScalarShape(ScalarKind.LOCAL_DATE, false, false, false));
            case "java.time.LocalDateTime":
                return Optional.of(new ScalarShape(ScalarKind.LOCAL_DATE_TIME, false, false, false));
            case "java.time.OffsetDateTime":
                return Optional.of(new ScalarShape(ScalarKind.OFFSET_DATE_TIME, false, false, false));
            case "java.util.UUID":
                return Optional.of(new ScalarShape(ScalarKind.UUID, false, false, false));
            case "java.util.Currency":
                return Optional.of(new ScalarShape(ScalarKind.CURRENCY, false, false, false));
            case "java.nio.file.Path":
                return Optional.of(new ScalarShape(ScalarKind.PATH, false, false, false));
            case PAYLOAD_REFERENCE_FQCN:
                return Optional.of(new ScalarShape(ScalarKind.PAYLOAD_REFERENCE, false, false, false));
            case "java.util.Optional": {
                List<? extends TypeMirror> args = declared.getTypeArguments();
                if (args == null || args.size() != 1) {
                    errors.add("Raw Optional type is not supported on '" + pathLabel + "'.");
                    return Optional.empty();
                }
                return resolveValueShape(args.getFirst(), Optional.empty(), Optional.empty(), pathLabel, activePath, errors)
                    .map(OptionalShape::new);
            }
            case "java.util.List":
            case "java.util.Set":
            case "java.util.Collection":
            case "java.util.ArrayList":
            case "java.util.LinkedHashSet": {
                List<? extends TypeMirror> args = declared.getTypeArguments();
                if (args == null || args.size() != 1) {
                    errors.add("Raw collection type '" + declared + "' is not supported on '" + pathLabel + "'.");
                    return Optional.empty();
                }
                return resolveValueShape(args.getFirst(), Optional.empty(), Optional.empty(), pathLabel + "[]", activePath, errors)
                    .map(CollectionShape::new);
            }
            case "java.util.Map":
            case "java.util.LinkedHashMap":
            case "java.util.HashMap": {
                List<? extends TypeMirror> args = declared.getTypeArguments();
                if (args == null || args.size() != 2) {
                    errors.add("Raw Map type '" + declared + "' is not supported on '" + pathLabel + "'.");
                    return Optional.empty();
                }
                String keyFqcn = declaredQualifiedName(args.get(0));
                if (!"java.lang.String".equals(keyFqcn)) {
                    errors.add("Document map field on '" + pathLabel + "' must have String keys (found '" + args.get(0) + "').");
                    return Optional.empty();
                }
                return resolveValueShape(args.get(1), Optional.empty(), Optional.empty(), pathLabel + "{}", activePath, errors)
                    .map(MapShape::new);
            }
            default:
                break;
        }

        // Cycle check for nested records, value classes, and sealed unions
        if (!activePath.add(fqcn)) {
            errors.add("Cyclic document snapshot reference detected at '" + pathLabel + "' involving '" + fqcn + "'.");
            return Optional.empty();
        }
        try {
            if (el.getKind() == ElementKind.INTERFACE && el.getModifiers().contains(Modifier.SEALED)) {
                return resolveSealedUnion(el, pathLabel, activePath, errors);
            }
            if (el.getKind() == ElementKind.RECORD
                || (el.getKind() == ElementKind.CLASS && !el.getModifiers().contains(Modifier.ABSTRACT)
                    && !fqcn.startsWith("java."))) {
                if (!el.getTypeParameters().isEmpty()) {
                    errors.add("Generic nested document type '" + declared + "' on '" + pathLabel
                        + "' is not supported; use a concrete non-generic record/class or @SnapshotField(codec = ...).");
                    return Optional.empty();
                }
                List<ResolvedField> nestedFields = resolveNestedFields(el, pathLabel, activePath, errors);
                if (nestedFields.isEmpty()) {
                    errors.add("Nested document type '" + fqcn + "' on '" + pathLabel
                        + "' has no readable record components or getter-backed properties.");
                    return Optional.empty();
                }
                return Optional.of(new NestedObjectShape(el, nestedFields));
            }
        } finally {
            activePath.remove(fqcn);
        }

        errors.add("Unsupported persisted document field type '" + declared + "' on '" + pathLabel
            + "'. Register @SnapshotField(codec = YourDocumentCodec.class) implementing "
            + DOCUMENT_CODEC_INTERFACE + " or use a record, collection, String-keyed Map, or sealed union.");
        return Optional.empty();
    }

    private Optional<ValueShape> resolveSealedUnion(
        TypeElement sealedInterface,
        String pathLabel,
        Set<String> activePath,
        List<String> errors
    ) {
        List<? extends TypeMirror> permitted = sealedInterface.getPermittedSubclasses();
        if (permitted == null || permitted.isEmpty()) {
            errors.add("Sealed union '" + sealedInterface.getQualifiedName() + "' on '" + pathLabel
                + "' has no permitted subtypes.");
            return Optional.empty();
        }
        List<UnionVariant> variants = new ArrayList<>(permitted.size());
        Set<String> seenDiscriminators = new HashSet<>();
        for (TypeMirror sub : permitted) {
            if (sub.getKind() != TypeKind.DECLARED
                || !(((DeclaredType) sub).asElement() instanceof TypeElement subEl)) {
                errors.add("Sealed union variant '" + sub + "' on '" + pathLabel + "' must be a concrete record or class.");
                return Optional.empty();
            }
            if ((subEl.getKind() != ElementKind.RECORD && subEl.getKind() != ElementKind.CLASS)
                || subEl.getModifiers().contains(Modifier.ABSTRACT)
                || subEl.getModifiers().contains(Modifier.SEALED)) {
                errors.add("Sealed union variant '" + subEl.getQualifiedName() + "' on '" + pathLabel
                    + "' must be a concrete non-sealed record or class.");
                return Optional.empty();
            }
            if (!subEl.getTypeParameters().isEmpty()) {
                errors.add("Generic sealed union variant '" + subEl.getQualifiedName() + "' on '" + pathLabel
                    + "' is not supported in document snapshots.");
                return Optional.empty();
            }
            String discriminator = subEl.getSimpleName().toString();
            if (!seenDiscriminators.add(discriminator)) {
                errors.add("Duplicate sealed union discriminator '" + discriminator + "' on '" + pathLabel
                    + "': permitted subtype simple names must be unique.");
                return Optional.empty();
            }
            String subFqcn = subEl.getQualifiedName().toString();
            if (!activePath.add(subFqcn)) {
                errors.add("Cyclic sealed union reference involving '" + subFqcn + "' on '" + pathLabel + "'.");
                return Optional.empty();
            }
            try {
                List<ResolvedField> fields = resolveNestedFields(
                    subEl, pathLabel + "(" + discriminator + ")", activePath, errors, true);
                variants.add(new UnionVariant(subEl, discriminator, fields));
            } finally {
                activePath.remove(subFqcn);
            }
        }
        return Optional.of(new SealedUnionShape(sealedInterface, List.copyOf(variants)));
    }

    private List<ResolvedField> resolveNestedFields(
        TypeElement nestedType,
        String pathLabel,
        Set<String> activePath,
        List<String> errors
    ) {
        return resolveNestedFields(nestedType, pathLabel, activePath, errors, false);
    }

    private List<ResolvedField> resolveNestedFields(
        TypeElement nestedType,
        String pathLabel,
        Set<String> activePath,
        List<String> errors,
        boolean unionVariant
    ) {
        List<CandidateProperty> props = collectProperties(nestedType, errors);
        List<ResolvedField> fields = new ArrayList<>(props.size());
        Set<String> seen = new HashSet<>();
        for (CandidateProperty prop : props) {
            if (prop.explicitTtl()) {
                errors.add("@SnapshotTtl is only supported on top-level snapshot fields (found on '"
                    + pathLabel + "." + prop.propertyName() + "').");
                continue;
            }
            String fieldName = prop.fieldNameOverride().isBlank()
                ? prop.propertyName()
                : prop.fieldNameOverride().trim();
            if (!VALID_FIELD_NAME.matcher(fieldName).matches()) {
                errors.add("Invalid nested document field name '" + fieldName + "' on '"
                    + pathLabel + "." + prop.propertyName() + "'.");
                continue;
            }
            if (unionVariant && "_type".equals(fieldName)) {
                errors.add("Sealed union variant '" + nestedType.getQualifiedName() + "' on '" + pathLabel
                    + "' cannot declare reserved discriminator field '_type'.");
                continue;
            }
            if (!seen.add(fieldName)) {
                errors.add("Duplicate nested document field name '" + fieldName + "' on '"
                    + nestedType.getQualifiedName() + "'.");
                continue;
            }
            Optional<ValueShape> shapeOpt = resolveValueShape(
                prop.type(), prop.codecClassName(), prop.codecType(),
                pathLabel + "." + prop.propertyName(), activePath, errors);
            if (shapeOpt.isEmpty()) {
                continue;
            }
            boolean primitive = prop.type().getKind().isPrimitive();
            fields.add(new ResolvedField(
                prop.propertyName(),
                prop.accessorExpression(),
                fieldName,
                false,
                false,
                !primitive,
                primitive,
                prop.type(),
                shapeOpt.get()));
        }
        return List.copyOf(fields);
    }

    private record CandidateProperty(
        String propertyName,
        String accessorExpression,
        TypeMirror type,
        boolean explicitId,
        boolean explicitTtl,
        String fieldNameOverride,
        String annotationConflictError,
        Optional<String> codecClassName,
        Optional<TypeElement> codecType
    ) {
    }

    private List<CandidateProperty> collectProperties(TypeElement type, List<String> errors) {
        return type.getKind() == ElementKind.RECORD
            ? collectRecordProperties(type, errors)
            : collectClassProperties(type, errors);
    }

    private List<CandidateProperty> collectRecordProperties(TypeElement recordType, List<String> errors) {
        List<CandidateProperty> result = new ArrayList<>();
        List<? extends RecordComponentElement> components = recordType.getRecordComponents();
        if (components == null) {
            return List.of();
        }
        Set<String> componentNames = new HashSet<>();
        Set<Element> componentAccessors = new HashSet<>();
        for (RecordComponentElement component : components) {
            String name = component.getSimpleName().toString();
            componentNames.add(name);
            if (component.getAccessor() != null) {
                componentAccessors.add(component.getAccessor());
            }
            List<Element> sources = new ArrayList<>();
            sources.add(component);
            if (component.getAccessor() != null) {
                sources.add(component.getAccessor());
            }
            FieldMeta meta = readFieldMeta(sources);
            result.add(new CandidateProperty(
                name,
                name + "()",
                component.asType(),
                meta.explicitId(),
                meta.explicitTtl(),
                meta.fieldName(),
                meta.annotationConflictError(),
                meta.codecClassName(),
                meta.codecType()));
        }
        for (Element enclosed : recordType.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.METHOD
                && !componentAccessors.contains(enclosed)
                && hasAnnotation(enclosed, SNAPSHOT_TTL_ANNOTATION)) {
                errors.add("@SnapshotTtl on record '" + recordType.getQualifiedName()
                    + "' must be declared on a record component or its accessor method (found on '"
                    + enclosed.getSimpleName() + "').");
            } else if (enclosed.getKind() == ElementKind.FIELD
                && !componentNames.contains(enclosed.getSimpleName().toString())
                && hasAnnotation(enclosed, SNAPSHOT_TTL_ANNOTATION)) {
                errors.add("@SnapshotTtl on record '" + recordType.getQualifiedName()
                    + "' must be declared on a record component or its accessor method (found on field '"
                    + enclosed.getSimpleName() + "').");
            }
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
        Map<String, List<ExecutableElement>> getterChainsByName = new LinkedHashMap<>();
        Set<String> unsafeAnnotatedIdMethods = new HashSet<>();
        Set<String> unsafeAnnotatedTtlMethods = new HashSet<>();
        List<ExecutableElement> allAnnotatedTtlMethods = new ArrayList<>();
        Set<ExecutableElement> handledTtlMethods = new HashSet<>();
        for (TypeElement level : hierarchy) {
            for (Element enclosed : level.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }
                ExecutableElement method = (ExecutableElement) enclosed;
                String methodName = method.getSimpleName().toString();
                boolean hasTtl = hasAnnotation(method, SNAPSHOT_TTL_ANNOTATION);
                if (hasTtl) {
                    allAnnotatedTtlMethods.add(method);
                }
                boolean safeSignature = method.getModifiers().contains(Modifier.PUBLIC)
                    && !method.getModifiers().contains(Modifier.STATIC)
                    && method.getParameters().isEmpty()
                    && method.getReturnType().getKind() != TypeKind.VOID;
                if (!safeSignature) {
                    if (hasAnnotation(method, SNAPSHOT_ID_ANNOTATION)) {
                        unsafeAnnotatedIdMethods.add(methodName);
                    }
                    if (hasTtl) {
                        unsafeAnnotatedTtlMethods.add(methodName);
                    }
                    continue;
                }
                if (!hasCheckedExceptions(method.getThrownTypes())) {
                    getters.put(methodName, method);
                    getterChainsByName.computeIfAbsent(methodName, ignored -> new ArrayList<>()).add(method);
                    unsafeAnnotatedIdMethods.remove(methodName);
                } else {
                    if (hasAnnotation(method, SNAPSHOT_ID_ANNOTATION)) {
                        unsafeAnnotatedIdMethods.add(methodName);
                    }
                    if (hasTtl) {
                        unsafeAnnotatedTtlMethods.add(methodName);
                    }
                }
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
                        errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotId on static or transient field '" + field.getSimpleName() + "'.");
                    }
                    if (hasAnnotation(field, SNAPSHOT_TTL_ANNOTATION)) {
                        errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotTtl on static or transient field '" + field.getSimpleName() + "'.");
                    }
                    continue;
                }
                String name = field.getSimpleName().toString();
                ExecutableElement getter = findGetter(name, field.asType(), getters);
                boolean annotatedIdOnField = hasAnnotation(field, SNAPSHOT_ID_ANNOTATION);
                boolean annotatedTtlOnField = hasAnnotation(field, SNAPSHOT_TTL_ANNOTATION);
                if (getter == null && hasUnsafeAnnotatedGetter(name, unsafeAnnotatedIdMethods)) {
                    errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                        + "' declares @SnapshotId on an inaccessible, invalid, or throwing getter for '" + name + "'.");
                    continue;
                }
                if (getter == null && hasUnsafeAnnotatedGetter(name, unsafeAnnotatedTtlMethods)) {
                    errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                        + "' declares @SnapshotTtl on an inaccessible, invalid, or throwing getter for '" + name + "'.");
                    markMatchingMethodsHandled(name, allAnnotatedTtlMethods, handledTtlMethods);
                    continue;
                }
                if (getter == null && hasIncompatibleAnnotatedGetter(name, field.asType(), getters, SNAPSHOT_ID_ANNOTATION)) {
                    errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                        + "' declares @SnapshotId on a getter whose return type is incompatible with field '"
                        + name + "' (" + field.asType() + ").");
                    continue;
                }
                if (getter == null && hasIncompatibleAnnotatedGetter(name, field.asType(), getters, SNAPSHOT_TTL_ANNOTATION)) {
                    errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                        + "' declares @SnapshotTtl on a getter whose return type is incompatible with field '"
                        + name + "' (" + field.asType() + ").");
                    markMatchingMethodsHandled(name, allAnnotatedTtlMethods, handledTtlMethods);
                    continue;
                }
                String accessor;
                List<Element> metaSources = new ArrayList<>();
                metaSources.add(field);
                if (getter != null) {
                    String getterName = getter.getSimpleName().toString();
                    accessor = getterName + "()";
                    List<ExecutableElement> chain = getterChainsByName.getOrDefault(getterName, List.of(getter));
                    // Walk from subclass override down to superclass declarations so inherited
                    // @SnapshotTtl/@SnapshotId/@SnapshotField annotations survive overrides cleanly.
                    for (int i = chain.size() - 1; i >= 0; i--) {
                        ExecutableElement candidate = chain.get(i);
                        metaSources.add(candidate);
                        handledTtlMethods.add(candidate);
                    }
                } else if (mods.contains(Modifier.PUBLIC)) {
                    accessor = name;
                } else {
                    if (annotatedIdOnField) {
                        errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotId on '" + name + "' which has no safe public accessor.");
                    }
                    if (annotatedTtlOnField) {
                        errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                            + "' declares @SnapshotTtl on '" + name + "' which has no safe public accessor.");
                    }
                    continue;
                }
                FieldMeta meta = readFieldMeta(metaSources);
                ordered.put(name, new CandidateProperty(
                    name,
                    accessor,
                    field.asType(),
                    meta.explicitId(),
                    meta.explicitTtl(),
                    meta.fieldName(),
                    meta.annotationConflictError(),
                    meta.codecClassName(),
                    meta.codecType()));
            }
        }
        for (ExecutableElement method : allAnnotatedTtlMethods) {
            if (!handledTtlMethods.contains(method)) {
                errors.add("Persisted document snapshot type '" + classType.getQualifiedName()
                    + "' declares @SnapshotTtl on method '" + method.getSimpleName()
                    + "' which has no matching backing field or safe public accessor.");
            }
        }
        return List.copyOf(ordered.values());
    }

    private static void markMatchingMethodsHandled(
        String fieldName,
        List<ExecutableElement> methods,
        Set<ExecutableElement> handled
    ) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        Set<String> names = Set.of("get" + cap, "is" + cap, fieldName);
        for (ExecutableElement m : methods) {
            if (names.contains(m.getSimpleName().toString())) {
                handled.add(m);
            }
        }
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

    private static boolean hasUnsafeAnnotatedGetter(String fieldName, Set<String> unsafeMethods) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        return unsafeMethods.contains("get" + cap)
            || unsafeMethods.contains("is" + cap)
            || unsafeMethods.contains(fieldName);
    }

    private static boolean hasIncompatibleAnnotatedGetter(
        String fieldName,
        TypeMirror fieldType,
        Map<String, ExecutableElement> getters,
        String annotationFqcn
    ) {
        String cap = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        for (String candidate : List.of("get" + cap, "is" + cap, fieldName)) {
            ExecutableElement method = getters.get(candidate);
            if (method != null
                && hasAnnotation(method, annotationFqcn)
                && !isCompatibleReturnType(method.getReturnType(), fieldType)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCompatibleReturnType(TypeMirror returnType, TypeMirror fieldType) {
        if (returnType == null || fieldType == null || returnType.getKind() != fieldType.getKind()) {
            return false;
        }
        if (returnType.getKind().isPrimitive()) {
            return true;
        }
        if (returnType.getKind() == TypeKind.DECLARED && fieldType.getKind() == TypeKind.DECLARED) {
            if (!declaredQualifiedName(returnType).equals(declaredQualifiedName(fieldType))) {
                return false;
            }
            DeclaredType retDeclared = (DeclaredType) returnType;
            DeclaredType fieldDeclared = (DeclaredType) fieldType;
            List<? extends TypeMirror> retArgs = retDeclared.getTypeArguments();
            List<? extends TypeMirror> fieldArgs = fieldDeclared.getTypeArguments();
            if (retArgs.size() != fieldArgs.size()) {
                return false;
            }
            for (int i = 0; i < retArgs.size(); i++) {
                if (!isCompatibleReturnType(retArgs.get(i), fieldArgs.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return returnType.toString().equals(fieldType.toString());
    }

    private String resolveCollectionName(TypeElement targetType, String simpleName) {
        Optional<AnnotationMirror> collAnn = findAnnotation(targetType, SNAPSHOT_COLLECTION_ANNOTATION);
        if (collAnn.isPresent()) {
            String value = readStringMember(collAnn.get(), "value");
            if (!value.isBlank()) {
                return value.trim();
            }
        }
        Optional<AnnotationMirror> tableAnn = findAnnotation(targetType, SNAPSHOT_TABLE_ANNOTATION);
        if (tableAnn.isPresent()) {
            String value = readStringMember(tableAnn.get(), "value");
            if (!value.isBlank()) {
                return value.trim();
            }
        }
        return SnapshotSqlModelResolver.toSnakeCase(simpleName);
    }

    private record FieldMeta(
        boolean explicitId,
        boolean explicitTtl,
        String fieldName,
        String annotationConflictError,
        Optional<String> codecClassName,
        Optional<TypeElement> codecType
    ) {
    }

    private FieldMeta readFieldMeta(List<Element> sources) {
        boolean explicitId = false;
        boolean explicitTtl = false;
        String ttlAnnName = "";
        String fieldAnnName = "";
        String colAnnName = "";
        String conflictError = "";
        Optional<TypeElement> codecType = Optional.empty();

        for (Element source : sources) {
            if (source == null) {
                continue;
            }
            if (hasAnnotation(source, SNAPSHOT_ID_ANNOTATION)) {
                explicitId = true;
            }
            Optional<AnnotationMirror> ttlAnn = findAnnotation(source, SNAPSHOT_TTL_ANNOTATION);
            if (ttlAnn.isPresent()) {
                explicitTtl = true;
                String candidate = readStringMember(ttlAnn.get(), "value").trim();
                if (!candidate.isBlank()) {
                    if (ttlAnnName.isBlank()) {
                        ttlAnnName = candidate;
                    } else if (!ttlAnnName.equals(candidate) && conflictError.isBlank()) {
                        conflictError = "Conflicting @SnapshotTtl names ('" + ttlAnnName
                            + "' vs '" + candidate + "')";
                    }
                }
            }
            Optional<AnnotationMirror> fieldAnn = findAnnotation(source, SNAPSHOT_FIELD_ANNOTATION);
            if (fieldAnn.isPresent()) {
                String candidate = readStringMember(fieldAnn.get(), "value").trim();
                if (fieldAnnName.isBlank() && !candidate.isBlank()) {
                    fieldAnnName = candidate;
                }
                if (codecType.isEmpty()) {
                    codecType = readClassTypeElement(fieldAnn.get(), "codec")
                        .filter(el -> !"java.lang.Void".equals(el.getQualifiedName().toString())
                            && !"void".equals(el.getQualifiedName().toString()));
                }
            }
            Optional<AnnotationMirror> colAnn = findAnnotation(source, SNAPSHOT_COLUMN_ANNOTATION);
            if (colAnn.isPresent() && colAnnName.isBlank()) {
                colAnnName = readStringMember(colAnn.get(), "value").trim();
            }
        }

        if (conflictError.isBlank()
            && !fieldAnnName.isBlank()
            && !ttlAnnName.isBlank()
            && !fieldAnnName.equals(ttlAnnName)) {
            conflictError = "Conflicting document field names: @SnapshotField specifies '"
                + fieldAnnName + "' while @SnapshotTtl specifies '" + ttlAnnName + "'";
        }

        String resolvedName;
        if (!fieldAnnName.isBlank()) {
            resolvedName = fieldAnnName;
        } else if (!ttlAnnName.isBlank()) {
            resolvedName = ttlAnnName;
        } else {
            resolvedName = colAnnName;
        }
        return new FieldMeta(
            explicitId, explicitTtl, resolvedName, conflictError,
            codecType.map(el -> el.getQualifiedName().toString()), codecType);
    }

    private static boolean hasPublicNoArgConstructor(TypeElement element) {
        for (Element enclosed : element.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.CONSTRUCTOR
                && enclosed instanceof ExecutableElement ctor
                && ctor.getModifiers().contains(Modifier.PUBLIC)
                && ctor.getParameters().isEmpty()
                && !hasCheckedExceptions(ctor.getThrownTypes())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCheckedExceptions(List<? extends TypeMirror> thrownTypes) {
        if (thrownTypes == null || thrownTypes.isEmpty()) {
            return false;
        }
        for (TypeMirror thrown : thrownTypes) {
            if (!isUncheckedThrowable(thrown, new HashSet<>())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUncheckedThrowable(TypeMirror type, Set<String> visited) {
        if (type == null || type.getKind() != TypeKind.DECLARED
            || !(((DeclaredType) type).asElement() instanceof TypeElement el)) {
            return false;
        }
        String fqcn = el.getQualifiedName().toString();
        if (!visited.add(fqcn)) {
            return false;
        }
        if ("java.lang.RuntimeException".equals(fqcn) || "java.lang.Error".equals(fqcn)) {
            return true;
        }
        if ("java.lang.Throwable".equals(fqcn) || "java.lang.Exception".equals(fqcn)
            || "java.lang.Object".equals(fqcn)) {
            return false;
        }
        return isUncheckedThrowable(el.getSuperclass(), visited);
    }

    private Optional<TypeMirror> resolveDocumentCodecDomainType(TypeElement element, Set<String> visited) {
        return resolveDocumentCodecDomainType(element, Map.of(), visited);
    }

    private Optional<TypeMirror> resolveDocumentCodecDomainType(
        TypeElement element,
        Map<String, TypeMirror> substitutions,
        Set<String> visited
    ) {
        if (element == null || !visited.add(element.getQualifiedName().toString())) {
            return Optional.empty();
        }
        for (TypeMirror iface : element.getInterfaces()) {
            if (iface.getKind() == TypeKind.DECLARED
                && ((DeclaredType) iface).asElement() instanceof TypeElement ifaceEl) {
                DeclaredType ifaceDeclared = (DeclaredType) iface;
                if (DOCUMENT_CODEC_INTERFACE.equals(ifaceEl.getQualifiedName().toString())) {
                    List<? extends TypeMirror> args = ifaceDeclared.getTypeArguments();
                    if (args.isEmpty()) {
                        return Optional.empty();
                    }
                    return Optional.of(substituteType(args.getFirst(), substitutions));
                }
                Map<String, TypeMirror> nextSubs = bindTypeArguments(ifaceEl, ifaceDeclared, substitutions);
                Optional<TypeMirror> nested = resolveDocumentCodecDomainType(ifaceEl, nextSubs, visited);
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        TypeMirror superMirror = element.getSuperclass();
        if (superMirror != null && superMirror.getKind() == TypeKind.DECLARED
            && ((DeclaredType) superMirror).asElement() instanceof TypeElement superEl
            && !"java.lang.Object".equals(superEl.getQualifiedName().toString())) {
            Map<String, TypeMirror> nextSubs = bindTypeArguments(superEl, (DeclaredType) superMirror, substitutions);
            return resolveDocumentCodecDomainType(superEl, nextSubs, visited);
        }
        return Optional.empty();
    }

    private static Map<String, TypeMirror> bindTypeArguments(
        TypeElement target,
        DeclaredType usage,
        Map<String, TypeMirror> parentSubs
    ) {
        var params = target.getTypeParameters();
        var args = usage.getTypeArguments();
        if (params.isEmpty() || args.isEmpty()) {
            return Map.of();
        }
        Map<String, TypeMirror> result = new LinkedHashMap<>();
        int count = Math.min(params.size(), args.size());
        for (int i = 0; i < count; i++) {
            result.put(params.get(i).getSimpleName().toString(), substituteType(args.get(i), parentSubs));
        }
        return result;
    }

    private static TypeMirror substituteType(TypeMirror type, Map<String, TypeMirror> substitutions) {
        if (type != null && type.getKind() == TypeKind.TYPEVAR) {
            String name = type.toString();
            if (substitutions.containsKey(name)) {
                return substitutions.get(name);
            }
        }
        return type;
    }

    private static boolean isCodecDomainCompatible(TypeMirror codecDomainType, TypeMirror fieldType) {
        if (codecDomainType == null || fieldType == null) {
            return false;
        }
        if (fieldType.getKind().isPrimitive()) {
            String boxed = switch (fieldType.getKind()) {
                case BOOLEAN -> "java.lang.Boolean";
                case BYTE -> "java.lang.Byte";
                case SHORT -> "java.lang.Short";
                case INT -> "java.lang.Integer";
                case LONG -> "java.lang.Long";
                case FLOAT -> "java.lang.Float";
                case DOUBLE -> "java.lang.Double";
                case CHAR -> "java.lang.Character";
                default -> "";
            };
            return boxed.equals(declaredQualifiedName(codecDomainType));
        }
        return isCompatibleReturnType(codecDomainType, fieldType);
    }

    private static boolean hasAnnotation(Element element, String annotationFqcn) {
        return findAnnotation(element, annotationFqcn).isPresent();
    }

    private static Optional<AnnotationMirror> findAnnotation(Element element, String annotationFqcn) {
        if (element == null || element.getAnnotationMirrors() == null) {
            return Optional.empty();
        }
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (mirror.getAnnotationType() != null
                && mirror.getAnnotationType().asElement() instanceof TypeElement annType
                && annotationFqcn.equals(annType.getQualifiedName().toString())) {
                return Optional.of(mirror);
            }
        }
        return Optional.empty();
    }

    private static String readStringMember(AnnotationMirror mirror, String memberName) {
        return readMemberValue(mirror, memberName)
            .filter(String.class::isInstance)
            .map(String.class::cast)
            .orElse("");
    }

    private static Optional<TypeElement> readClassTypeElement(AnnotationMirror mirror, String memberName) {
        return readMemberValue(mirror, memberName)
            .filter(TypeMirror.class::isInstance)
            .map(TypeMirror.class::cast)
            .filter(tm -> tm.getKind() == TypeKind.DECLARED)
            .map(tm -> (DeclaredType) tm)
            .filter(dt -> dt.asElement() instanceof TypeElement)
            .map(dt -> (TypeElement) dt.asElement());
    }

    private static Optional<Object> readMemberValue(AnnotationMirror mirror, String memberName) {
        if (mirror == null || mirror.getElementValues() == null) {
            return Optional.empty();
        }
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
            if (memberName.equals(entry.getKey().getSimpleName().toString())) {
                return Optional.ofNullable(entry.getValue().getValue());
            }
        }
        return Optional.empty();
    }

    private static String declaredQualifiedName(TypeMirror mirror) {
        if (mirror != null && mirror.getKind() == TypeKind.DECLARED
            && ((DeclaredType) mirror).asElement() instanceof TypeElement el) {
            return el.getQualifiedName().toString();
        }
        return "";
    }
}
