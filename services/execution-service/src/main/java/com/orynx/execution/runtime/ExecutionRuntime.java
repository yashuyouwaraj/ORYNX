package com.orynx.execution.runtime;

public interface ExecutionRuntime {

    RuntimeDescriptor descriptor();

    boolean supports(RuntimeExecutionRequest request);

    RuntimeExecutionResult execute(RuntimeExecutionRequest request);
}
