package org.pipelineframework.proto;

/** Java accessor names used by protoc for protobuf fields. */
public final class PipelineJavaProtoFieldNames {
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
        return suffix.toString();
    }
}
