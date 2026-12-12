package org.pipelineframework.proto;

import java.util.Set;

/** Java accessor names used by protoc for protobuf fields. */
public final class PipelineJavaProtoFieldNames {
    // Matches protoc's Java accessor collisions with inherited message methods.
    private static final Set<String> FORBIDDEN_SUFFIXES = Set.of(
        "AllFields", "CachedSize", "Class", "DefaultInstanceForType", "DescriptorForType",
        "InitializationErrorString", "ParserForType", "SerializedSize", "UnknownFields");

    private PipelineJavaProtoFieldNames() {
    }

    public static String accessorSuffix(String protoName) {
        StringBuilder suffix = new StringBuilder(protoName.length());
        boolean capitalize = true;
        for (int index = 0; index < protoName.length(); index++) {
            char character = protoName.charAt(index);
            if (character == '_') {
                capitalize = true;
                continue;
            }
            suffix.append(capitalize ? Character.toUpperCase(character) : character);
            capitalize = Character.isDigit(character);
        }
        String name = suffix.toString();
        return FORBIDDEN_SUFFIXES.contains(name) ? name + "_" : name;
    }
}
