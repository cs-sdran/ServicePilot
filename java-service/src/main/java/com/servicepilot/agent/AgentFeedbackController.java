package com.servicepilot.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.web.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("mysql & agent-http & agent-feedback")
class AgentFeedbackController {
    static final String FEEDBACK = AgentTaskController.TASK + "/feedback";
    private final AgentFeedbackService feedback;

    AgentFeedbackController(AgentFeedbackService feedback) {
        this.feedback = feedback;
    }

    @PutMapping(FEEDBACK)
    ResponseEntity<AgentFeedbackMapper.Feedback> feedback(@PathVariable String taskId, @RequestBody ObjectNode body,
                                                         @AuthenticationPrincipal Jwt customer) {
        AgentWorkflowService.exactFields(body, "rating", "category");
        var rating = body.path("rating");
        if (!rating.isIntegralNumber() || !rating.canConvertToInt()) {
            throw new IllegalArgumentException("Invalid feedback rating");
        }
        var result = feedback.submit(customer, taskId, rating.intValue(), AgentWorkflowService.text(body, "category", 24));
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.feedback());
    }

    @ExceptionHandler(AgentTaskService.Rejected.class)
    ResponseEntity<ApiError> rejected(AgentTaskService.Rejected error, HttpServletRequest request) {
        return ResponseEntity.status(error.status).body(ApiError.from(request, error.code, error.getMessage(), false));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiError> invalid(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.from(request, "VALIDATION_FAILED", "反馈格式有误", false));
    }
}
