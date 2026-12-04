package org.pipelineframework.processor.util;

import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.PipelineTransport;

/** Resolves the generated runtime step class selected by the compiler for a step model. */
public final class ClientStepClassNames {

    private ClientStepClassNames() {
    }

    public static String className(PipelineStepModel model, PipelineTransport transportMode) {
        PipelineTransport effective = transportMode == null ? PipelineTransport.GRPC : transportMode;
        if (model.enabledTargets().contains(GenerationTarget.EXPRESSION_STEP)) {
            return model.servicePackage() + ".pipeline."
                + ResourceNameUtils.normalizeBaseName(model.generatedName())
                + "ExpressionStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.PARALLEL_JOIN_STEP)) {
            return model.servicePackage() + ".pipeline."
                + ResourceNameUtils.normalizeBaseName(model.generatedName())
                + "ParallelJoinStep";
        }
        return model.servicePackage() + ".pipeline."
            + stripTrailingService(model.generatedName())
            + suffix(model, effective.clientStepSuffix());
    }

    /** Runtime class for the operation before its optional completion decorator. */
    public static String operationClassName(PipelineStepModel model, PipelineTransport transport) {
        PipelineTransport effective = transport == null ? PipelineTransport.GRPC : transport;
        String suffix = model.enabledTargets().contains(GenerationTarget.COMMAND_CLIENT_STEP) ? "CommandClientStep"
            : model.enabledTargets().contains(GenerationTarget.QUERY_CLIENT_STEP) ? "QueryClientStep"
            : resolvedTransportSuffix(model, effective.clientStepSuffix());
        return model.servicePackage() + ".pipeline." + stripTrailingService(model.generatedName()) + suffix;
    }

    public static String suffix(PipelineStepModel model, String defaultSuffix) {
        if (model.enabledTargets().contains(GenerationTarget.DEFERRED_COMPLETION_STEP)) {
            return "DeferredCompletionStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.COMMAND_CLIENT_STEP)) {
            return "CommandClientStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.QUERY_CLIENT_STEP)) {
            return "QueryClientStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.DYNAMIC_OPERATION_CLIENT_STEP)) {
            return "DynamicOperationClientStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.EXPRESSION_STEP)) {
            return "ExpressionStep";
        }
        if (model.enabledTargets().contains(GenerationTarget.PARALLEL_JOIN_STEP)) {
            return "ParallelJoinStep";
        }
        return resolvedTransportSuffix(model, defaultSuffix);
    }

    private static String resolvedTransportSuffix(PipelineStepModel model, String defaultSuffix) {
        if (model.enabledTargets().contains(GenerationTarget.LOCAL_CLIENT_STEP)
            && !model.enabledTargets().contains(GenerationTarget.REST_CLIENT_STEP)
            && !model.enabledTargets().contains(GenerationTarget.CLIENT_STEP)) {
            return "LocalClientStep";
        }
        return defaultSuffix;
    }

    public static String stripTrailingService(String generatedName) {
        if (generatedName == null) {
            return "";
        }
        return generatedName.endsWith("Service")
            ? generatedName.substring(0, generatedName.length() - "Service".length())
            : generatedName;
    }
}
