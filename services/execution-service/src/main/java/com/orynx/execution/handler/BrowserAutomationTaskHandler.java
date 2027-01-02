package com.orynx.execution.handler;

import com.orynx.execution.runtime.RuntimeResolver;
import com.orynx.execution.runtime.RuntimeType;
import org.springframework.stereotype.Component;

@Component
public class BrowserAutomationTaskHandler extends AbstractRuntimeTaskHandler {

    public BrowserAutomationTaskHandler(RuntimeResolver runtimeResolver) {
        super(runtimeResolver);
    }

    @Override
    public String getTaskType() {
        return "BROWSER_AUTOMATION";
    }

    @Override
    protected RuntimeType runtimeType() {
        return RuntimeType.BROWSER;
    }
}
