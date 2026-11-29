package com.devrelay.engine.dto;

import com.devrelay.engine.domain.Attempt;
import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionEvent;
import com.devrelay.engine.domain.StepRun;
import java.util.List;

public record ExecutionDetail(Execution execution, List<StepDetail> steps, List<ExecutionEvent> events) {

    public record StepDetail(StepRun stepRun, List<Attempt> attempts) {
    }
}
