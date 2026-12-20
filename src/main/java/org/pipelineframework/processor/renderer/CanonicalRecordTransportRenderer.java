package org.pipelineframework.processor.renderer;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.TypeName;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import org.pipelineframework.config.template.PipelineFieldNullability;
import org.pipelineframework.config.template.PipelineFieldPresence;
import org.pipelineframework.config.template.PipelineTemplateJavaScalarTypes;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.config.template.PipelineTemplateTypeReference;
import org.pipelineframework.config.template.PipelineIdlStateResolver;
import org.pipelineframework.processor.ir.TypeMapping;
import org.pipelineframework.proto.PipelineJavaProtoFieldNames;
import org.pipelineframework.proto.PipelineJavaProtoScalarExpressions;

/** Emits typed REST and protobuf adapters for normalized v3 record bindings. */
final class CanonicalRecordTransportRenderer {
    private final GenerationContext context;
    private final CanonicalTransportBindingResolver resolver;
    private final PipelineTemplateTypeModel typeModel;
    private final String basePackage;
    private final PipelineTemplateJavaScalarTypes scalarTypes = new PipelineTemplateJavaScalarTypes();
    private final Set<Path> emitted = new HashSet<>();

    CanonicalRecordTransportRenderer(GenerationContext context, CanonicalTransportBindingResolver resolver) {
        this.context = context;
        this.resolver = resolver;
        this.typeModel = resolver.typeModel().orElseThrow();
        this.basePackage = resolver.basePackage().orElseThrow();
    }

    void ensureRest(CanonicalTransportTypeBinding binding) throws IOException {
        ensureDto(recordDefinition(binding));
        ensureRestMapper(binding);
    }

    void ensureGrpc(CanonicalTransportTypeBinding binding) throws IOException {
        if (recordDefinition(binding).fields().stream().anyMatch(this::nullable)) {
            throw new IllegalStateException("Generated gRPC record mapping for nullable fields is not supported: "
                + binding.canonicalName() + ". Canonical domain protobuf adapters retain nullable-field support.");
        }
        ensureGrpcMapper(binding);
    }

    private void ensureDto(PipelineTemplateTypeDefinition.RecordType record) throws IOException {
        ClassName dtoType = ClassName.get(basePackage + ".dto", record.name() + "Dto");
        Path output = sourcePath(dtoType);
        if (!emitted.add(output)) {
            return;
        }
        for (PipelineTemplateTypeDefinition.Field field : record.fields()) {
            Optional<PipelineTemplateTypeDefinition.RecordType> nested = namedRecord(field.type());
            if (nested.isPresent()) {
                ensureDto(nested.orElseThrow());
            }
        }
        String components = record.fields().stream()
            .map(field -> dtoAnnotations(field) + dtoJavaType(field) + " " + field.name())
            .reduce((left, right) -> left + ", " + right)
            .orElse("");
        StringBuilder source = new StringBuilder(header(dtoType.packageName()))
            .append("public record ").append(dtoType.simpleName()).append('(').append(components).append(") {\n")
            .append("    public ").append(dtoType.simpleName()).append(" {\n");
        record.fields().stream().filter(PipelineTemplateTypeDefinition.Field::repeated).forEach(field -> source
            .append("        ").append(field.name()).append(" = java.util.List.copyOf(")
            .append(field.name()).append(" == null ? java.util.List.of() : ")
            .append(field.name()).append(");\n"));
        record.fields().stream().filter(this::optionalNonNull).forEach(field -> source
            .append("        ").append(field.name()).append(" = ").append(field.name())
            .append(" == null ? java.util.Optional.empty() : ").append(field.name()).append(";\n"));
        record.fields().stream().filter(field -> resolveFieldType(field.type()) instanceof PipelineTemplateTypeReference.MapType)
            .forEach(field -> source.append("        ").append(field.name()).append(" = java.util.Map.copyOf(")
                .append(field.name()).append(");\n"));
        record.fields().stream().filter(field -> !field.repeated() && !optionalNonNull(field)).forEach(field -> {
            source.append("        java.util.Objects.requireNonNull(").append(field.name())
                .append(", \"").append(field.name()).append(" must not be null\");\n");
            if (nullable(field) && field.presence() == PipelineFieldPresence.REQUIRED) {
                source.append("        if (").append(field.name())
                    .append(".isAbsent()) { throw new IllegalArgumentException(\"")
                    .append(field.name()).append(" must be present\"); }\n");
            }
        });
        source.append("    }\n}\n");
        writeIfChanged(output, source.toString());
    }

    private void ensureRestMapper(CanonicalTransportTypeBinding binding) throws IOException {
        Path output = sourcePath(binding.restMapperType());
        if (!emitted.add(output)) {
            return;
        }
        BoundRecord record = bindRecord(binding);
        Map<String, CanonicalTransportTypeBinding> nested = nestedBindings(record);
        for (CanonicalTransportTypeBinding value : nested.values()) {
            ensureRest(value);
        }
        StringBuilder source = new StringBuilder(header(binding.restMapperType().packageName()))
            .append("public final class ").append(binding.restMapperType().simpleName())
            .append(" implements org.pipelineframework.mapper.Mapper<")
            .append(binding.javaType().canonicalName()).append(", ")
            .append(binding.restDtoType().canonicalName()).append("> {\n");
        appendNestedFields(source, nested);
        source.append("    @Override\n    public ").append(binding.javaType().canonicalName())
            .append(" fromExternal(").append(binding.restDtoType().canonicalName()).append(" external) {\n")
            .append("        return new ").append(binding.javaType().canonicalName()).append('(')
            .append(joinExpressions(record, field -> fromRest(field, nested))).append(");\n    }\n\n")
            .append("    @Override\n    public ").append(binding.restDtoType().canonicalName())
            .append(" toExternal(").append(binding.javaType().canonicalName()).append(" domain) {\n")
            .append("        return new ").append(binding.restDtoType().canonicalName()).append('(')
            .append(joinExpressions(record, field -> toRest(field, nested))).append(");\n    }\n}\n");
        writeIfChanged(output, source.toString());
    }

    private void ensureGrpcMapper(CanonicalTransportTypeBinding binding) throws IOException {
        Path output = sourcePath(binding.grpcMapperType());
        if (!emitted.add(output)) {
            return;
        }
        BoundRecord record = bindRecord(binding);
        Map<String, CanonicalTransportTypeBinding> nested = nestedBindings(record);
        for (CanonicalTransportTypeBinding value : nested.values()) {
            ensureGrpc(value);
        }
        StringBuilder source = new StringBuilder(header(binding.grpcMapperType().packageName()))
            .append("public final class ").append(binding.grpcMapperType().simpleName()).append(" {\n");
        source.append("    public ").append(binding.grpcMapperType().simpleName()).append("() {\n    }\n\n")
            .append("    public static ").append(binding.javaType().canonicalName()).append(" fromProto(")
            .append(binding.grpcType().canonicalName()).append(" value) {\n")
            .append("        return new ").append(binding.javaType().canonicalName()).append('(')
            .append(joinExpressions(record, field -> fromGrpc(field, nested))).append(");\n    }\n\n")
            .append("    public static ").append(binding.grpcType().canonicalName()).append(" toProto(")
            .append(binding.javaType().canonicalName()).append(" domain) {\n")
            .append("        var builder = ").append(binding.grpcType().canonicalName()).append(".newBuilder();\n");
        for (BoundField field : record.fields()) {
            boolean optional = optionalNonNullNonMap(field.definition());
            if (optional) {
                source.append("        if (!domain.").append(field.definition().name())
                    .append("().isAbsent()) {\n");
            }
            source.append(optional ? "            builder." : "        builder.")
                .append(grpcSetter(field)).append('(')
                .append(toGrpc(field, nested)).append(");\n");
            if (optional) {
                source.append("        }\n");
            }
        }
        source.append("        return builder.build();\n    }\n\n")
            .append("    public ").append(binding.javaType().canonicalName()).append(" fromGrpc(")
            .append(binding.grpcType().canonicalName()).append(" value) {\n")
            .append("        return fromProto(value);\n    }\n\n")
            .append("    public ").append(binding.grpcType().canonicalName()).append(" toGrpc(")
            .append(binding.javaType().canonicalName()).append(" domain) {\n")
            .append("        return toProto(domain);\n    }\n");
        if (usesPayloadReference(recordDefinition(binding))) {
            source.append("\n    private static ").append(basePackage).append(".grpc.PipelineTypes.PayloadReference ")
                .append("toProtoPayloadReference(org.pipelineframework.repository.PayloadReference value) {\n")
                .append("        try {\n")
                .append("            return ").append(basePackage).append(".grpc.PipelineTypes.PayloadReference.parseFrom(\n")
                .append("                org.pipelineframework.proto.PayloadReferenceProtobufCodec.encode(value));\n")
                .append("        } catch (com.google.protobuf.InvalidProtocolBufferException e) {\n")
                .append("            throw new IllegalArgumentException(\"Failed to encode payload_ref\", e);\n")
                .append("        }\n    }\n");
        }
        source.append("}\n");
        writeIfChanged(output, source.toString());
    }

    private BoundRecord bindRecord(CanonicalTransportTypeBinding binding) {
        if (!context.compilerServices().available()) {
            throw new IllegalStateException("Normalized transport mapping requires an annotation processing environment");
        }
        TypeElement element = context.compilerServices().elements().getTypeElement(binding.javaType().canonicalName());
        if (element == null || element.getKind() != ElementKind.RECORD) {
            throw new IllegalStateException("Normalized v3 record '" + binding.canonicalName()
                + "' requires Java record representation " + binding.javaType());
        }
        Map<String, RecordComponentElement> components = new LinkedHashMap<>();
        element.getRecordComponents().forEach(component -> components.put(component.getSimpleName().toString(), component));
        List<BoundField> fields = new ArrayList<>();
        for (PipelineTemplateTypeDefinition.Field field : recordDefinition(binding).fields()) {
            RecordComponentElement component = components.get(field.name());
            if (component == null) {
                throw new IllegalStateException("Java record " + binding.javaType() + " is missing canonical field '"
                    + binding.canonicalName() + "." + field.name() + "'");
            }
            fields.add(new BoundField(field, component.asType()));
        }
        return new BoundRecord(binding, List.copyOf(fields));
    }

    private PipelineTemplateTypeDefinition.RecordType recordDefinition(CanonicalTransportTypeBinding binding) {
        if (binding.definition() instanceof PipelineTemplateTypeDefinition.RecordType record) {
            return record;
        }
        throw new IllegalArgumentException("Expected canonical record binding: " + binding.canonicalName());
    }

    private Map<String, CanonicalTransportTypeBinding> nestedBindings(BoundRecord record) {
        Map<String, CanonicalTransportTypeBinding> nested = new LinkedHashMap<>();
        for (BoundField field : record.fields()) {
            Optional<PipelineTemplateTypeDefinition.RecordType> recordDef = namedRecord(field.definition().type());
            if (recordDef.isEmpty()) {
                continue;
            }
            TypeMirror nestedMirror = unwrapContainerMirror(field);
            ClassName nestedJavaType = className(nestedMirror);
            String nestedName = recordDef.orElseThrow().name();
            CanonicalTransportTypeBinding nestedBinding = resolver.resolve(TypeMapping.canonical(nestedJavaType, nestedName))
                .orElseThrow(() -> new IllegalStateException("Cannot resolve nested canonical record '" + nestedName + "'"));
            nested.put(field.definition().name(), nestedBinding);
        }
        return Map.copyOf(nested);
    }

    private void appendNestedFields(StringBuilder source, Map<String, CanonicalTransportTypeBinding> nested) {
        nested.forEach((field, binding) -> source.append("    private final ")
            .append(binding.restMapperType().canonicalName()).append(' ')
            .append(field).append("Mapper = new ")
            .append(binding.restMapperType().canonicalName()).append("();\n"));
        if (!nested.isEmpty()) {
            source.append('\n');
        }
    }

    private String fromRest(BoundField field, Map<String, CanonicalTransportTypeBinding> nested) {
        String value = "external." + field.definition().name() + "()";
        Optional<PipelineTemplateTypeDefinition.WrapperType> wrapper = namedWrapper(field.definition().type());
        if (wrapper.isPresent()) {
            String wrapperType = className(unwrapContainerMirror(field)).canonicalName();
            if (nullable(field.definition())) {
                return value + ".isAbsent() ? org.pipelineframework.type.CanonicalFieldValue.absent() : "
                    + value + ".isNull() ? org.pipelineframework.type.CanonicalFieldValue.nullValue() : "
                    + "org.pipelineframework.type.CanonicalFieldValue.of(new " + wrapperType + "("
                    + value + ".asOptional().orElseThrow()))";
            }
            if (optionalNonNull(field.definition())) {
                return value + ".map(" + wrapperType + "::new)"
                    + ".map(org.pipelineframework.type.CanonicalFieldValue::of)"
                    + ".orElseGet(org.pipelineframework.type.CanonicalFieldValue::absent)";
            }
            return field.definition().repeated()
                ? value + ".stream().map(" + wrapperType + "::new).toList()"
                : "new " + wrapperType + "(" + value + ")";
        }
        if (nullable(field.definition())) {
            return mapNullableValue(field, value, nested, "fromExternal");
        }
        if (optionalNonNull(field.definition())) {
            if (nested.containsKey(field.definition().name())) {
                return value + ".map(" + field.definition().name() + "Mapper::fromExternal)"
                    + ".map(org.pipelineframework.type.CanonicalFieldValue::of)"
                    + ".orElseGet(org.pipelineframework.type.CanonicalFieldValue::absent)";
            }
            return value + ".map(org.pipelineframework.type.CanonicalFieldValue::of)"
                + ".orElseGet(org.pipelineframework.type.CanonicalFieldValue::absent)";
        }
        return mapValue(field, value, nested, "fromExternal");
    }

    private String toRest(BoundField field, Map<String, CanonicalTransportTypeBinding> nested) {
        String value = "domain." + field.definition().name() + "()";
        Optional<PipelineTemplateTypeDefinition.WrapperType> wrapper = namedWrapper(field.definition().type());
        if (wrapper.isPresent()) {
            String wrapperType = className(unwrapContainerMirror(field)).canonicalName();
            if (nullable(field.definition())) {
                return value + ".isAbsent() ? org.pipelineframework.type.CanonicalFieldValue.absent() : "
                    + value + ".isNull() ? org.pipelineframework.type.CanonicalFieldValue.nullValue() : "
                    + "org.pipelineframework.type.CanonicalFieldValue.of("
                    + value + ".asOptional().orElseThrow().value())";
            }
            if (optionalNonNull(field.definition())) {
                return value + ".asOptional().map(" + wrapperType + "::value)";
            }
            return field.definition().repeated()
                ? value + ".stream().map(" + wrapperType + "::value).toList()"
                : value + ".value()";
        }
        if (nullable(field.definition())) {
            return mapNullableValue(field, value, nested, "toExternal");
        }
        if (optionalNonNull(field.definition())) {
            if (nested.containsKey(field.definition().name())) {
                return value + ".asOptional().map(" + field.definition().name() + "Mapper::toExternal)";
            }
            return value + ".asOptional()";
        }
        return mapValue(field, value, nested, "toExternal");
    }

    private String fromGrpc(BoundField field, Map<String, CanonicalTransportTypeBinding> nested) {
        PipelineTemplateTypeReference resolvedType = resolveFieldType(field.definition().type());
        String suffix = grpcAccessorSuffix(field);
        if (resolvedType instanceof PipelineTemplateTypeReference.MapType) {
            return "value.get" + suffix + "Map()";
        }
        String value = "value.get" + suffix + (field.definition().repeated() ? "List()" : "()");
        Optional<PipelineTemplateTypeDefinition.WrapperType> wrapper = namedWrapper(resolvedType);
        if (optionalNonNullNonMap(field.definition())) {
            String mapped;
            if (resolvedType instanceof PipelineTemplateTypeReference.Scalar scalar) {
                mapped = fromProtoScalar(scalar.name(), value);
            } else if (wrapper.isPresent()) {
                mapped = fromProtoWrapper(field, wrapper.orElseThrow(), value);
            } else {
                mapped = mapGrpcValue(field, value, nested, "fromProto");
            }
            return "value.has" + suffix
                + "() ? org.pipelineframework.type.CanonicalFieldValue.of(" + mapped
                + ") : org.pipelineframework.type.CanonicalFieldValue.absent()";
        }
        if (resolvedType instanceof PipelineTemplateTypeReference.Scalar scalar) {
            String converted = fromProtoScalar(scalar.name(), "item");
            return field.definition().repeated() && !"item".equals(converted)
                ? value + ".stream().map(item -> " + converted + ").toList()"
                : fromProtoScalar(scalar.name(), value);
        }
        if (wrapper.isPresent()) {
            PipelineTemplateTypeDefinition.WrapperType wrapperDef = wrapper.orElseThrow();
            return field.definition().repeated()
                ? value + ".stream().map(item -> " + fromProtoWrapper(field, wrapperDef, "item") + ").toList()"
                : fromProtoWrapper(field, wrapperDef, value);
        }
        return mapGrpcValue(field, value, nested, "fromProto");
    }

    private String toGrpc(BoundField field, Map<String, CanonicalTransportTypeBinding> nested) {
        PipelineTemplateTypeReference resolvedType = resolveFieldType(field.definition().type());
        String value = "domain." + field.definition().name() + "()";
        if (optionalNonNullNonMap(field.definition())) {
            value += ".asOptional().orElseThrow()";
        }
        if (resolvedType instanceof PipelineTemplateTypeReference.Scalar scalar) {
            String converted = toProtoScalar(scalar.name(), "item");
            return field.definition().repeated() && !"item".equals(converted)
                ? value + ".stream().map(item -> " + converted + ").toList()"
                : toProtoScalar(scalar.name(), value);
        }
        Optional<PipelineTemplateTypeDefinition.WrapperType> wrapper = namedWrapper(resolvedType);
        if (wrapper.isPresent()) {
            PipelineTemplateTypeDefinition.WrapperType wrapperDef = wrapper.orElseThrow();
            return field.definition().repeated()
                ? value + ".stream().map(item -> " + toProtoWrapper(wrapperDef, "item") + ").toList()"
                : toProtoWrapper(wrapperDef, value);
        }
        return mapGrpcValue(field, value, nested, "toProto");
    }

    private String fromProtoWrapper(
        BoundField field,
        PipelineTemplateTypeDefinition.WrapperType wrapper,
        String protoExpr
    ) {
        String wrapperJava = className(unwrapContainerMirror(field)).canonicalName();
        return "new " + wrapperJava + "(" + protoExpr + ".hasValue() ? "
            + fromProtoScalar(wrapper.wraps().name(), protoExpr + ".getValue()") + " : null)";
    }

    private String toProtoWrapper(
        PipelineTemplateTypeDefinition.WrapperType wrapper,
        String domainExpr
    ) {
        return basePackage + ".grpc.PipelineTypes." + wrapper.name() + ".newBuilder().setValue("
            + toProtoScalar(wrapper.wraps().name(), domainExpr + ".value()") + ").build()";
    }

    private String mapNullableValue(BoundField field, String value,
            Map<String, CanonicalTransportTypeBinding> nested, String method) {
        if (!nested.containsKey(field.definition().name())) return value;
        return value + ".isAbsent() ? org.pipelineframework.type.CanonicalFieldValue.absent() : "
            + value + ".isNull() ? org.pipelineframework.type.CanonicalFieldValue.nullValue() : "
            + "org.pipelineframework.type.CanonicalFieldValue.of("
            + field.definition().name() + "Mapper." + method + "("
            + value + ".asOptional().orElseThrow()))";
    }

    private String mapValue(
        BoundField field,
        String value,
        Map<String, CanonicalTransportTypeBinding> nested,
        String method
    ) {
        if (!nested.containsKey(field.definition().name())) {
            return field.definition().repeated() ? "java.util.List.copyOf(" + value + ")" : value;
        }
        String mapper = field.definition().name() + "Mapper";
        return field.definition().repeated()
            ? value + ".stream().map(" + mapper + "::" + method + ").toList()"
            : mapper + "." + method + "(" + value + ")";
    }

    private String mapGrpcValue(
        BoundField field,
        String value,
        Map<String, CanonicalTransportTypeBinding> nested,
        String method
    ) {
        CanonicalTransportTypeBinding binding = nested.get(field.definition().name());
        if (binding == null) {
            return field.definition().repeated() ? "java.util.List.copyOf(" + value + ")" : value;
        }
        String mapper = binding.grpcMapperType().canonicalName();
        return field.definition().repeated()
            ? value + ".stream().map(" + mapper + "::" + method + ").toList()"
            : mapper + "." + method + "(" + value + ")";
    }

    private String dtoAnnotations(PipelineTemplateTypeDefinition.Field field) {
        String module = "org.pipelineframework.config.pipeline.CanonicalFieldJsonModule.";
        if (optionalNonNull(field)) {
            return "@tools.jackson.databind.annotation.JsonDeserialize(using=" + module
                + "NonNullOptionalDeserializer.class) "
                + "@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_ABSENT) ";
        }
        if (nullable(field)) {
            return "@tools.jackson.databind.annotation.JsonDeserialize(using=" + module + "FieldDeserializer.class) "
                + "@tools.jackson.databind.annotation.JsonSerialize(using=" + module + "FieldSerializer.class) "
                + "@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) ";
        }
        return "";
    }

    private boolean nullable(PipelineTemplateTypeDefinition.Field field) {
        return !field.repeated() && field.nullability() == PipelineFieldNullability.NULLABLE;
    }

    private String dtoJavaType(PipelineTemplateTypeDefinition.Field field) {
        PipelineTemplateTypeReference resolvedType = resolveFieldType(field.type());
        if (resolvedType instanceof PipelineTemplateTypeReference.MapType map) {
            return "java.util.Map<" + scalarTypes.typeName(map.keyType().name()) + ", "
                + scalarTypes.typeName(map.valueType().name()) + ">";
        }
        String type;
        if (resolvedType instanceof PipelineTemplateTypeReference.Scalar scalar) {
            type = scalarTypes.typeName(scalar.name());
        } else {
            Optional<PipelineTemplateTypeDefinition.WrapperType> wrapper = namedWrapper(resolvedType);
            if (wrapper.isPresent()) {
                type = scalarTypes.typeName(wrapper.orElseThrow().wraps().name());
            } else {
                type = basePackage + ".dto." + resolvedType.name() + "Dto";
            }
        }
        if (nullable(field)) {
            return "org.pipelineframework.type.CanonicalFieldValue<" + type + ">";
        }
        if (optionalNonNull(field)) {
            return "java.util.Optional<" + type + ">";
        }
        return field.repeated() ? "java.util.List<" + type + ">" : type;
    }

    private boolean optionalNonNullNonMap(PipelineTemplateTypeDefinition.Field field) {
        return optionalNonNull(field)
            && !(resolveFieldType(field.type()) instanceof PipelineTemplateTypeReference.MapType);
    }

    private boolean optionalNonNull(PipelineTemplateTypeDefinition.Field field) {
        return !field.repeated()
            && field.presence() == org.pipelineframework.config.template.PipelineFieldPresence.OPTIONAL
            && field.nullability() == org.pipelineframework.config.template.PipelineFieldNullability.NON_NULL;
    }

    private PipelineTemplateTypeReference resolveFieldType(PipelineTemplateTypeReference reference) {
        return typeModel.resolveAliases(reference);
    }

    private Optional<PipelineTemplateTypeDefinition.RecordType> namedRecord(PipelineTemplateTypeReference reference) {
        PipelineTemplateTypeReference resolved = resolveFieldType(reference);
        if (!(resolved instanceof PipelineTemplateTypeReference.Named
            || resolved instanceof PipelineTemplateTypeReference.Contributed)) {
            return Optional.empty();
        }
        return typeModel.definition(resolved.name())
            .filter(PipelineTemplateTypeDefinition.RecordType.class::isInstance)
            .map(PipelineTemplateTypeDefinition.RecordType.class::cast);
    }

    private Optional<PipelineTemplateTypeDefinition.WrapperType> namedWrapper(PipelineTemplateTypeReference reference) {
        PipelineTemplateTypeReference resolved = resolveFieldType(reference);
        if (!(resolved instanceof PipelineTemplateTypeReference.Named
            || resolved instanceof PipelineTemplateTypeReference.Contributed)) {
            return Optional.empty();
        }
        return typeModel.definition(resolved.name())
            .filter(PipelineTemplateTypeDefinition.WrapperType.class::isInstance)
            .map(PipelineTemplateTypeDefinition.WrapperType.class::cast);
    }

    private TypeMirror unwrapContainerMirror(BoundField field) {
        return field.definition().repeated()
            ? typeArgument(field.javaType())
            : (optionalNonNull(field.definition()) || nullable(field.definition()))
                ? typeArgument(field.javaType()) : field.javaType();
    }

    private TypeMirror typeArgument(TypeMirror mirror) {
        if (!(mirror instanceof DeclaredType declared) || declared.getTypeArguments().size() != 1) {
            throw new IllegalStateException("Nested canonical field requires one type argument: " + mirror);
        }
        return declared.getTypeArguments().getFirst();
    }

    private ClassName className(TypeMirror mirror) {
        TypeName type = TypeName.get(mirror);
        if (!(type instanceof ClassName className)) {
            throw new IllegalStateException("Nested canonical record requires a named Java record type: " + mirror);
        }
        return className;
    }

    private String grpcSetter(BoundField field) {
        String suffix = grpcAccessorSuffix(field);
        if (resolveFieldType(field.definition().type()) instanceof PipelineTemplateTypeReference.MapType) {
            return "putAll" + suffix;
        }
        return (field.definition().repeated() ? "addAll" : "set") + suffix;
    }

    private String grpcAccessorSuffix(BoundField field) {
        return PipelineJavaProtoFieldNames.accessorSuffix(
            PipelineIdlStateResolver.toProtoFieldName(field.definition().name()));
    }

    private String fromProtoScalar(String scalar, String expression) {
        return PipelineJavaProtoScalarExpressions.fromProto(scalar, expression,
            value -> "org.pipelineframework.proto.PayloadReferenceProtobufCodec.decode("
                + value + ".toByteArray())");
    }

    private String toProtoScalar(String scalar, String expression) {
        return PipelineJavaProtoScalarExpressions.toProto(
            scalar, expression, value -> "toProtoPayloadReference(" + value + ")");
    }

    private String joinExpressions(BoundRecord record, java.util.function.Function<BoundField, String> renderer) {
        return record.fields().stream().map(renderer).reduce((left, right) -> left + ", " + right).orElse("");
    }

    private boolean usesPayloadReference(PipelineTemplateTypeDefinition.RecordType record) {
        return record.fields().stream().anyMatch(field -> {
            PipelineTemplateTypeReference resolved = resolveFieldType(field.type());
            if (resolved instanceof PipelineTemplateTypeReference.Scalar scalar) {
                return "payload_ref".equals(scalar.name());
            }
            return namedWrapper(resolved)
                .map(wrapper -> "payload_ref".equals(wrapper.wraps().name()))
                .orElse(false);
        });
    }

    private Path sourcePath(ClassName type) {
        return context.outputDir().resolve(type.packageName().replace('.', '/')).resolve(type.simpleName() + ".java");
    }

    private void writeIfChanged(Path output, String source) throws IOException {
        Files.createDirectories(output.getParent());
        if (Files.exists(output) && Files.readString(output).equals(source)) {
            return;
        }
        Files.writeString(output, source);
    }

    private String header(String packageName) {
        return "package " + packageName + ";\n\n";
    }

    private record BoundRecord(CanonicalTransportTypeBinding binding, List<BoundField> fields) {
    }

    private record BoundField(PipelineTemplateTypeDefinition.Field definition, TypeMirror javaType) {
    }

}
