package com.orynx.execution.handler;

import com.orynx.execution.runtime.RuntimeResolver;
import com.orynx.execution.runtime.RuntimeType;
import org.springframework.stereotype.Component;

@Component
public class PythonRuntimeTaskHandler extends AbstractRuntimeTaskHandler {

    public PythonRuntimeTaskHandler(RuntimeResolver runtimeResolver) {
        super(runtimeResolver);
    }

    @Override
    public String getTaskType() {
        return "PYTHON_RUNTIME";
    }

    @Override
    protected RuntimeType runtimeType() {
        return RuntimeType.PYTHON;
    }
}
