package org.pipelineframework.processor.ir;

/** A Query at a specific stage of a named arm, owned by its enclosing parallel step. */
public record ParallelQueryStage<T>(String armName, int stageIndex, T query) {}
