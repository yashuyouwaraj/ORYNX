package com.orynx.realtime.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TaskExecutionEvent {

    private Long workflowId;
    private Long executionId;
    private Long taskId;
    private String taskName;
    private String status;
    private Long generation;
    private String eventId;
    private Long timestamp;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private Long userId;
}
