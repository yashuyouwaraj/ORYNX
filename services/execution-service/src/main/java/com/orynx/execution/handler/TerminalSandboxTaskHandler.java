package com.orynx.execution.handler;

import com.orynx.execution.runtime.RuntimeResolver;
import com.orynx.execution.runtime.RuntimeType;
import org.springframework.stereotype.Component;

@Component
public class TerminalSandboxTaskHandler extends AbstractRuntimeTaskHandler {

    public TerminalSandboxTaskHandler(RuntimeResolver runtimeResolver) {
        super(runtimeResolver);
    }

    @Override
    public String getTaskType() {
        return "TERMINAL_SANDBOX";
    }

    @Override
    protected RuntimeType runtimeType() {
        return RuntimeType.TERMINAL;
    }
}
