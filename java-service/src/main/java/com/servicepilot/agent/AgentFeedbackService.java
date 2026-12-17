package com.servicepilot.agent;

import java.math.BigInteger;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & agent-http & agent-feedback")
class AgentFeedbackService {
    private static final Set<String> CATEGORIES = Set.of("INTENT", "EVIDENCE", "TOOL", "BUSINESS", "OTHER");
    private static final Set<String> FINAL_STATES = Set.of("SUCCEEDED", "FAILED", "NEEDS_REVIEW");
    private final AgentTaskMapper tasks;
    private final AgentFeedbackMapper feedback;

    AgentFeedbackService(AgentTaskMapper tasks, AgentFeedbackMapper feedback) {
        this.tasks = tasks;
        this.feedback = feedback;
    }

    @Transactional
    public Receipt submit(Jwt customer, String taskId, int rating, String category) {
        if (rating < 1 || rating > 5 || !CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("Invalid feedback");
        }
        String taskKey = AgentTaskService.uuid(taskId);
        var actor = AgentTaskService.actor(customer);
        var owner = new BigInteger(customer.getSubject());
        if (tasks.lockCustomerActor(actor, owner) == null) {
            throw AgentTaskService.forbidden();
        }
        var task = tasks.lockTask(taskKey);
        if (task == null || !task.customerId().equals(owner)) {
            throw AgentTaskService.notFound();
        }
        var prior = feedback.find(taskKey, actor);
        if (prior != null) {
            if (prior.rating() != rating || !prior.category().equals(category)) {
                throw new AgentTaskService.Rejected(409, "FEEDBACK_ALREADY_SUBMITTED", "本任务已提交反馈");
            }
            return new Receipt(prior, false);
        }
        if (!FINAL_STATES.contains(task.status())) {
            throw new AgentTaskService.Rejected(409, "FEEDBACK_TASK_NOT_FINISHED", "请在任务结束后提交反馈");
        }
        String id = UUID.randomUUID().toString();
        feedback.insert(id, taskKey, actor, rating, category);
        String caseId = null;
        if (rating <= 2) {
            caseId = UUID.randomUUID().toString();
            feedback.insertCase(caseId, id, "FEEDBACK_" + category, taskKey, task.status(), rating);
            tasks.markReview(taskKey);
        }
        return new Receipt(new AgentFeedbackMapper.Feedback(id, rating, category, caseId), true);
    }

    record Receipt(AgentFeedbackMapper.Feedback feedback, boolean created) {}
}
