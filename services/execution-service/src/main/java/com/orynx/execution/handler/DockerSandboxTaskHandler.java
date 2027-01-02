package com.orynx.execution.handler;

import com.orynx.execution.runtime.RuntimeResolver;
import com.orynx.execution.runtime.RuntimeType;
import org.springframework.stereotype.Component;

@Component
public class DockerSandboxTaskHandler extends AbstractRuntimeTaskHandler {

    public DockerSandboxTaskHandler(RuntimeResolver runtimeResolver) {
        super(runtimeResolver);
    }

    @Override
    public String getTaskType() {
        return "DOCKER_SANDBOX";
    }

    @Override
    protected RuntimeType runtimeType() {
        return RuntimeType.DOCKER;
    }
}
