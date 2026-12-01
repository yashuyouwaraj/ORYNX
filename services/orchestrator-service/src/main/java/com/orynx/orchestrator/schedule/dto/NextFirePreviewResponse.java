package com.orynx.orchestrator.schedule.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class NextFirePreviewResponse {
    private Long scheduleId;
    private String cronExpression;
    private String timezone;
    private boolean enabled;
    private boolean paused;
    private Long nextFireAt;
    private List<Long> upcomingFireTimes;
}
