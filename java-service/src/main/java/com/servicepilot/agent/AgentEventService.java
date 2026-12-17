package com.servicepilot.agent;

import java.security.MessageDigest;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.order.OrderQueryService;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & agent-http")
class AgentEventService {
    private final AgentTaskMapper tasks;
    private final OrderQueryService orders;
    private final AgentWorkflowMapper records;
    private final AgentWorkflowService workflow;
    private final RefundMapper refunds;
    private final boolean refundsEnabled;

    AgentEventService(AgentTaskMapper tasks, OrderQueryService orders, AgentWorkflowMapper records,
                      AgentWorkflowService workflow, RefundMapper refunds, Environment environment) {
        this.tasks = tasks;
        this.orders = orders;
        this.records = records;
        this.workflow = workflow;
        this.refunds = refunds;
        this.refundsEnabled = environment.acceptsProfiles(Profiles.of("refund-http"));
    }

    @Transactional
    public Disposition receive(AgentEvent event) {
        var task = tasks.lockTask(event.taskId());
        AgentEvent.require(task != null && task.traceId().equals(event.traceId()) && tasks.dispatched(task.id()) > 0);
        if (event.sequence() <= task.lastEventSeq()) {
            var previous = tasks.findEvent(task.id(), event.sequence());
            AgentEvent.require(previous != null && previous.id().equals(event.id())
                    && MessageDigest.isEqual(previous.bodyDigest(), event.digest()));
            return Disposition.DUPLICATE;
        }
        if (event.sequence() != task.lastEventSeq() + 1) {
            return Disposition.RETRY;
        }

        var projection = project(event, task);
        tasks.insertEvent(event);
        tasks.projectEvent(task.id(), event.sequence(), projection.status(), projection.intent(), projection.result(), event.errorCode(),
                projection.waitId(), projection.waitKind(), projection.waitRef());
        if (event.type().equals("BAD_CASE_RECORDED")) {
            var data = event.data();
            records.saveConflict(data.path("caseId").asText(), event.id(), data.path("inputSummary").toString(),
                    data.path("expectedSummary").toString(), data.path("actualSummary").toString());
            tasks.markReview(task.id());
        } else if (event.type().equals("REVIEW_REQUIRED")) {
            tasks.markReview(task.id());
            tasks.retireUnsentApproval(task.id());
        }
        return Disposition.APPLIED;
    }

    @Transactional
    public void exhaustDispatch(AgentTaskMapper.Command command, int attempt) {
        var task = tasks.lockTask(command.taskId());
        if (task != null && tasks.markPublishFailed(command.id(), attempt, "DEAD", 0) == 1) {
            if (tasks.markDeliveryUnconfirmed(task.id(), command.dispatchKey()) == 1) {
                tasks.retireUnsentApproval(task.id());
            }
        }
    }

    private Projection project(AgentEvent event, AgentTaskMapper.Task task) {
        var data = event.data();
        return switch (event.type()) {
            case "STARTED" -> {
                AgentEvent.require("QUEUED".equals(task.status()) && data.isEmpty());
                yield new Projection("RUNNING", null);
            }
            case "INTENT_IDENTIFIED" -> {
                String intent = AgentEvent.text(data, "intent");
                AgentEvent.require("RUNNING".equals(task.status()) && task.intent() == null && data.size() == 1
                        && Set.of("WARRANTY", "REPAIR", "REFUND", "UNKNOWN").contains(intent));
                yield new Projection("RUNNING", null, intent, null, null, null);
            }
            case "WAITING_CUSTOMER" -> waiting(task, data);
            case "WAITING_APPROVAL" -> {
                AgentEvent.require(refundsEnabled && "RUNNING".equals(task.status()) && "REFUND".equals(task.intent()) && data.size() == 3);
                var application = refunds.byTask(task.id());
                AgentEvent.require(application != null && application.waitId().equals(AgentEvent.text(data, "waitId"))
                        && application.id().toString().equals(AgentEvent.text(data, "applicationId"))
                        && application.applicationNo().equals(AgentEvent.text(data, "applicationNo")));
                yield new Projection("WAITING_APPROVAL", null, null, application.waitId(),
                        "REFUND_APPROVAL", application.id().toString());
            }
            case "RESUMED" -> {
                String waitId = AgentEvent.text(data, "waitId");
                AgentEvent.require(data.size() == 1 && waitId.equals(task.waitId()) && tasks.resumeDispatched(task.id(), waitId) > 0);
                if ("WAITING_APPROVAL".equals(task.status())) {
                    AgentEvent.require(refundsEnabled && refunds.approval(AgentWorkflowService.id(task.waitRef())) != null);
                } else {
                    AgentEvent.require("WAITING_CUSTOMER".equals(task.status()) && records.hasInput(task.id(), waitId) == 1);
                }
                yield new Projection("RUNNING", null);
            }
            case "BAD_CASE_RECORDED" -> {
                AgentEvent.require("RUNNING".equals(task.status()) && "WARRANTY".equals(task.intent())
                        && data.size() == 6 && "POLICY_CONFLICT".equals(AgentEvent.text(data, "category"))
                        && data.path("reviewRequired").isBoolean() && data.path("reviewRequired").asBoolean());
                AgentTaskService.uuid(AgentEvent.text(data, "caseId"));
                var input = data.path("inputSummary");
                var expected = data.path("expectedSummary");
                var actual = data.path("actualSummary");
                AgentEvent.require(input.size() == 5 && input.path("version").isIntegralNumber()
                        && expected.size() == 1 && expected.path("termMonths").isIntegralNumber()
                        && actual.size() == 1 && actual.path("termMonths").isIntegralNumber()
                        && !expected.path("termMonths").equals(actual.path("termMonths")));
                var assessment = workflow.savedAssessment(task.id(), AgentEvent.text(input, "orderNo"),
                        AgentEvent.text(input, "orderItemId"));
                var rule = assessment.path("rule");
                AgentEvent.require(rule.isObject() && assessment.path("evaluatedOn").equals(input.path("evaluatedOn"))
                        && rule.path("sourceRef").equals(input.path("sourceRef"))
                        && rule.path("version").asLong() == input.path("version").asLong()
                        && rule.path("termMonths").asInt() == expected.path("termMonths").asInt());
                yield new Projection("RUNNING", null);
            }
            case "COMPLETED" -> {
                AgentEvent.require("RUNNING".equals(task.status()));
                checkCompletion(data, task);
                yield new Projection("SUCCEEDED", customerResult(data));
            }
            case "REVIEW_REQUIRED" -> {
                String reason = AgentEvent.text(data, "reasonCode");
                AgentEvent.require(data.size() == 2 && reason.equals(event.errorCode()));
                if ("WRITE_OUTCOME_UNCONFIRMED".equals(reason)) {
                    AgentEvent.require("RUNNING".equals(task.status()) && task.intent() != null
                            && Set.of("REPAIR", "REFUND").contains(task.intent()) && data.path("waitId").isNull());
                } else {
                    AgentEvent.require("RESUME_UNCONFIRMED".equals(reason)
                            && Set.of("WAITING_CUSTOMER", "WAITING_APPROVAL").contains(task.status())
                            && AgentEvent.text(data, "waitId").equals(task.waitId())
                            && tasks.resumeDispatched(task.id(), task.waitId()) > 0);
                }
                ObjectNode result = data.deepCopy();
                result.remove("waitId");
                result.put("message", "服务暂未确认完整处理结果，需核查。请保留任务编号和 Trace ID。");
                yield new Projection("NEEDS_REVIEW", result.toString());
            }
            case "FAILED" -> {
                AgentEvent.require(Set.of("QUEUED", "RUNNING").contains(task.status()) && data.size() == 2
                        && AgentEvent.text(data, "reasonCode").equals(event.errorCode())
                        && Set.of("订单查询未完成", "售后任务未完成").contains(AgentEvent.text(data, "message")));
                var failed = (ObjectNode) data.deepCopy();
                if ("REFUND".equals(task.intent())) {
                    String message = switch (event.errorCode()) {
                        case "REFUND_POLICY_CONFIG_ERROR" -> "退款政策配置异常，申请未创建";
                        case "REFUND_INELIGIBLE" -> "当前订单项不符合退款规则";
                        case "REFUND_ELIGIBILITY_UNDETERMINED" -> "当前订单项缺少签收信息，暂时无法判断退款资格";
                        case "REFUND_ALREADY_EXISTS" -> "该订单项已有退款申请";
                        case "REFUND_ALREADY_APPROVED" -> "该订单项的退款申请已经批准";
                        default -> "退款任务暂时无法完成";
                    };
                    failed.put("message", message);
                }
                yield new Projection("FAILED", failed.toString());
            }
            default -> throw new IllegalArgumentException("Unsupported event type");
        };
    }

    private void checkCompletion(JsonNode data, AgentTaskMapper.Task task) {
        AgentEvent.require(data.size() == 4 && data.path("flags").isArray() && data.path("refs").isObject());
        var refs = data.path("refs");
        String message = AgentEvent.text(data, "message");
        switch (AgentEvent.text(data, "outcome")) {
            case "WARRANTY_RESULT" -> {
                checkWarranty(task, data.path("flags"), refs, message);
                return;
            }
            case "TICKET_CREATED" -> {
                AgentEvent.require("REPAIR".equals(task.intent()) && data.path("flags").isEmpty()
                        && refs.size() == 1 && "维修工单已创建".equals(message)
                        && records.ownsTicket(task.id(), AgentEvent.text(refs, "ticketNo")) == 1);
                return;
            }
            case "REFUND_DECIDED" -> {
                AgentEvent.require(refundsEnabled && "REFUND".equals(task.intent()) && data.path("flags").isEmpty()
                        && refs.size() == 2 && "已核对退款审批结果".equals(message));
                var application = refunds.byTask(task.id());
                AgentEvent.require(application != null && application.applicationNo().equals(AgentEvent.text(refs, "applicationNo")));
                var approval = refunds.approval(application.id());
                AgentEvent.require(approval != null && application.status().equals(approval.decision())
                        && application.status().equals(AgentEvent.text(refs, "refundStatus")));
                return;
            }
            case "NO_ACTION" -> AgentEvent.require(data.path("flags").isEmpty());
            default -> throw new IllegalArgumentException("Unsupported completion outcome");
        }
        String reason = AgentEvent.text(refs, "reasonCode");
        switch (reason) {
            case "ORDER_LOOKUP_COMPLETED" -> {
                String orderNo = AgentEvent.text(refs, "orderNo");
                AgentEvent.require(refs.size() == 2 && message.equals("已查询订单")
                        && !orderNo.isBlank() && orderNo.length() <= 32
                        && orders.findForCustomer(orderNo, task.customerId()).isPresent());
            }
            case "ORDER_NUMBER_REQUIRED" -> AgentEvent.require(refs.size() == 1 && message.equals("请提供一个明确的订单号"));
            case "RESOURCE_NOT_FOUND" -> AgentEvent.require(refs.size() == 1 && message.equals("订单不可访问"));
            case "REPAIR_DECLINED" -> AgentEvent.require(refs.size() == 1 && message.equals("客户已拒绝维修草稿"));
            case "NO_REGISTERED_DEVICE" -> AgentEvent.require(refs.size() == 1 && message.equals("当前订单项没有可验证的设备，请联系售后"));
            case "REFUND_DEFERRED" -> AgentEvent.require(refs.size() == 1 && message.equals("退款申请流程尚未开放"));
            case "INTENT_UNCLEAR" -> AgentEvent.require(refs.size() == 1 && message.equals("请说明要查询保修还是申请维修"));
            default -> throw new IllegalArgumentException("Unsupported M4 completion reason");
        }
    }

    private void checkWarranty(AgentTaskMapper.Task task, JsonNode flags, JsonNode refs, String message) {
        AgentEvent.require("WARRANTY".equals(task.intent()) && "已查询保修状态".equals(message) && refs.size() == 8
                && refs.path("policyRefs").isArray() && refs.path("policyRefs").size() <= 1);
        var assessment = workflow.savedAssessment(task.id(), AgentEvent.text(refs, "orderNo"), AgentEvent.text(refs, "orderItemId"));
        AgentEvent.require(assessment.path("status").equals(refs.path("warrantyStatus")));
        for (String field : Set.of("evaluatedOn", "signedOn", "expiresOn", "reasonCode")) {
            AgentEvent.require(Objects.equals(assessment.path(field), refs.path(field)));
        }
        var flagValues = new java.util.HashSet<String>();
        flags.forEach(flag -> AgentEvent.require(flag.isTextual() && flagValues.add(flag.textValue())));
        var policyRefs = refs.path("policyRefs");
        if (policyRefs.isEmpty()) {
            AgentEvent.require(flagValues.equals(Set.of("EVIDENCE_INSUFFICIENT")) ||
                    (task.reviewRequired() && flagValues.equals(Set.of("POLICY_CONFLICT", "REVIEW_REQUIRED"))));
        } else {
            var citation = policyRefs.get(0);
            var rule = assessment.path("rule");
            AgentEvent.require(flags.isEmpty() && rule.isObject() && citation.size() == 2
                    && rule.path("sourceRef").equals(citation.path("sourceRef"))
                    && citation.path("version").isIntegralNumber() && citation.path("version").asLong() == rule.path("version").asLong());
        }
    }

    private String customerResult(JsonNode event) {
        var result = (ObjectNode) event.deepCopy();
        if ("WARRANTY_RESULT".equals(result.path("outcome").asText())) {
            var refs = result.path("refs");
            String message = switch (refs.path("warrantyStatus").asText()) {
                case "IN_WARRANTY" -> "按订单签收日期计算，当前在保修期内。到期日为 " + refs.path("expiresOn").asText() + "，当天仍有效。";
                case "OUT_OF_WARRANTY" -> "按订单签收日期计算，保修已于 " + refs.path("expiresOn").asText() + " 到期。";
                default -> switch (refs.path("reasonCode").asText()) {
                    case "SIGNATURE_DATE_MISSING" -> "订单项缺少签收日期，暂时无法判断保修状态。";
                    case "SIGNATURE_NOT_EFFECTIVE" -> "订单项签收日期尚未到达，暂时无法判断保修状态。";
                    default -> "订单项缺少可用的保修规则，暂时无法判断保修状态。";
                };
            };
            var flags = result.path("flags");
            if (flags.isEmpty()) {
                var citation = refs.path("policyRefs").get(0);
                message += "参考政策 " + citation.path("sourceRef").asText() + " 第 " + citation.path("version").asInt() + " 版。";
            } else if (flags.get(0).asText().equals("EVIDENCE_INSUFFICIENT")) {
                message += "证据不足，知识库暂无可验证的政策依据。";
            } else {
                message += "知识库政策与业务规则冲突，已标记人工复核。";
            }
            result.put("message", message);
        } else if ("TICKET_CREATED".equals(result.path("outcome").asText())) {
            result.withObject("/refs").put("ticketStatus", "OPEN");
        } else if ("REFUND_DECIDED".equals(result.path("outcome").asText())) {
            var status = result.path("refs").path("refundStatus").asText();
            result.put("message", status.equals("APPROVED")
                    ? "申请已获业务审批通过，未执行资金退款"
                    : "申请已被拒绝，可重新提交并接受退款资格校验");
        }
        return result.toString();
    }

    private Projection waiting(AgentTaskMapper.Task task, JsonNode wait) {
        AgentEvent.require("RUNNING".equals(task.status()) && wait.size() == 5 && wait.path("data").isObject());
        String waitId = AgentTaskService.uuid(AgentEvent.text(wait, "waitId"));
        AgentEvent.require(records.hasInput(task.id(), waitId) == 0);
        String kind = AgentEvent.text(wait, "kind");
        String prompt = AgentEvent.text(wait, "prompt");
        var data = wait.path("data");
        String ref = wait.path("ref").asText(null);
        switch (kind) {
            case "ORDER_INFO" -> {
                AgentEvent.require(wait.path("ref").isNull() && data.path("requiredFields").isArray()
                        && data.path("requiredFields").size() == 1);
                if (data.path("requiredFields").get(0).asText().equals("orderNo")) {
                    AgentEvent.require(data.size() == 1 && "请提供一个明确的订单号".equals(prompt));
                } else {
                    AgentEvent.require(data.size() == 2 && "请选择具体订单项".equals(prompt)
                            && data.path("requiredFields").get(0).asText().equals("orderItemId")
                            && orders.findForCustomer(AgentEvent.text(data, "orderNo"), task.customerId()).isPresent());
                }
            }
            case "REPAIR_DEVICE" -> {
                AgentEvent.require("REPAIR".equals(task.intent()) && wait.path("ref").isNull() && data.size() == 2
                        && "请选择本次维修的设备".equals(prompt));
                var item = workflow.orderItem(task, AgentEvent.text(data, "orderNo"), AgentEvent.text(data, "orderItemId"));
                AgentEvent.require(!item.devices().isEmpty());
            }
            case "FAULT_DETAILS" -> AgentEvent.require("REPAIR".equals(task.intent()) && wait.path("ref").isNull()
                    && data.isEmpty() && "请描述故障现象".equals(prompt));
            case "REFUND_REASON" -> {
                AgentEvent.require(refundsEnabled && "REFUND".equals(task.intent()) && wait.path("ref").isNull()
                        && data.size() == 2 && "请填写该订单项的退款理由".equals(prompt));
                workflow.orderItem(task, AgentEvent.text(data, "orderNo"), AgentEvent.text(data, "orderItemId"));
            }
            case "REPAIR_CONFIRMATION" -> {
                var draft = records.draft(AgentTaskService.uuid(ref));
                AgentEvent.require("REPAIR".equals(task.intent()) && data.isEmpty() && "请确认维修草稿".equals(prompt)
                        && draft != null && draft.taskId().equals(task.id()) && "PENDING".equals(draft.status()));
            }
            default -> throw new IllegalArgumentException("Unsupported M6 wait kind");
        }
        return new Projection("WAITING_CUSTOMER", null, null, waitId, kind, ref);
    }

    private record Projection(String status, String result, String intent, String waitId, String waitKind, String waitRef) {
        Projection(String status, String result) {
            this(status, result, null, null, null, null);
        }
    }
    enum Disposition { APPLIED, DUPLICATE, RETRY }
}
