package com.orynx.orchestrator.hitl;

import com.orynx.orchestrator.hitl.dto.CreateHumanWaitRequest;
import com.orynx.orchestrator.hitl.dto.HumanWaitResponse;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/human-waits")
@RequiredArgsConstructor
public class HumanWaitController {

    private final HumanWaitService humanWaitService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public HumanWaitResponse createWait(@Valid @RequestBody CreateHumanWaitRequest request) {
        return humanWaitService.createWait(request);
    }

    @GetMapping
    public Page<HumanWaitResponse> listWaits(
            @RequestParam(value = "status", required = false) HumanWaitStatus status,
            @RequestParam(value = "executionId", required = false) Long executionId,
            Pageable pageable
    ) {
        return humanWaitService.listWaits(status, executionId, pageable);
    }

    @GetMapping("/{waitId}")
    public HumanWaitResponse getWait(@PathVariable Long waitId) {
        return humanWaitService.getWait(waitId);
    }

    @PostMapping("/{waitId}/respond")
    public HumanWaitResponse respondToWait(
            @PathVariable Long waitId,
            @Valid @RequestBody RespondHumanWaitRequest request
    ) {
        return humanWaitService.respondToWait(waitId, request);
    }

    @PostMapping("/{waitId}/cancel")
    public HumanWaitResponse cancelWait(@PathVariable Long waitId) {
        return humanWaitService.cancelWait(waitId);
    }

    @PostMapping("/{waitId}/retry-resume")
    public HumanWaitResponse retryResume(@PathVariable Long waitId) {
        return humanWaitService.retryResumeDispatch(waitId);
    }
}
