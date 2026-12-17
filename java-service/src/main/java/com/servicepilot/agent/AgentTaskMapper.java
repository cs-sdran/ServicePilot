package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface AgentTaskMapper {
    String TASK_COLUMNS = """
            id, trace_id AS traceId, customer_id AS customerId, requested_by AS requestedBy,
            worker_subject AS workerSubject, request_text AS requestText, status,
            last_event_seq AS lastEventSeq, result_json AS resultJson, error_code AS errorCode, intent,
            current_wait_id AS waitId, wait_kind AS waitKind, wait_ref AS waitRef, review_required AS reviewRequired
            """;

    @Select("""
            SELECT u.id FROM sys_user u WHERE u.id = #{actor} AND u.customer_id = #{customer}
            AND u.role_code = 'CUSTOMER' AND u.status = 'ACTIVE' FOR UPDATE
            """)
    BigInteger lockCustomerActor(BigInteger actor, BigInteger customer);

    @Select("""
            SELECT u.id FROM sys_user u WHERE u.id = #{actor} AND u.customer_id = #{customer}
            AND u.role_code = 'CUSTOMER' AND u.status = 'ACTIVE'
            """)
    BigInteger activeCustomerActor(BigInteger actor, BigInteger customer);

    @Select("SELECT " + TASK_COLUMNS + " FROM agent_task WHERE id = #{id}")
    Task findTask(String id);

    @Select("""
            SELECT id AS taskId, trace_id AS traceId, status, intent, created_at AS createdAt
            FROM agent_task WHERE customer_id = #{customer}
            ORDER BY created_at DESC, id DESC LIMIT #{limit}
            """)
    List<TaskSummary> recentTasks(BigInteger customer, int limit);

    @Select("""
            SELECT event_seq AS sequence, event_type AS type, node_name AS node, occurred_at AS occurredAt,
                   duration_ms AS durationMs, status, span_id AS spanId, parent_span_id AS parentSpanId,
                   model_name AS model, error_code AS errorCode
            FROM agent_event WHERE task_id = #{taskId} AND event_seq > #{after}
            ORDER BY event_seq LIMIT #{limit}
            """)
    List<TimelineEvent> timeline(String taskId, long after, int limit);

    @Select("SELECT " + TASK_COLUMNS + " FROM agent_task WHERE id = #{id} FOR UPDATE")
    Task lockTask(String id);

    @Insert("""
            INSERT INTO agent_task (id,trace_id,customer_id,requested_by,worker_subject,request_text,status,created_at,updated_at)
            VALUES (#{id},#{traceId},#{customer},#{actor},#{workerSubject},#{message},'QUEUED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
            """)
    void insertTask(String id, String traceId, BigInteger customer, BigInteger actor, String workerSubject, String message);

    @Insert("""
            INSERT INTO agent_outbox (id,task_id,routing_key,traceparent,payload_json,next_attempt_at,created_at)
            VALUES (#{id},#{taskId},'agent.task.start.v1',#{traceparent},'{}',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
            """)
    void insertStart(String id, String taskId, String traceparent);

    @Select("""
            SELECT COUNT(*) FROM agent_outbox WHERE task_id = #{taskId} AND routing_key = 'agent.task.start.v1'
            AND attempt_count > 0
            """)
    int dispatched(String taskId);

    @Select("SELECT traceparent FROM agent_outbox WHERE task_id=#{taskId} AND dispatch_key='START'")
    String startTraceparent(String taskId);

    @Select("""
            SELECT id, task_id AS taskId, routing_key AS routingKey, dispatch_key AS dispatchKey, traceparent, payload_json AS payloadJson,
                   attempt_count AS attemptCount, created_at AS createdAt
            FROM agent_outbox o WHERE status = 'PENDING' AND next_attempt_at <= UTC_TIMESTAMP(6)
              AND (attempt_count > 0 OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.reason')),'') <> 'REFUND_DECISION'
                  OR EXISTS (SELECT 1 FROM agent_task t WHERE t.id=o.task_id
                      AND t.status='WAITING_APPROVAL' AND t.current_wait_id=o.dispatch_key))
            ORDER BY next_attempt_at,id LIMIT 8
            """)
    List<Command> dueCommands();

    @Update("""
            UPDATE agent_outbox SET attempt_count = attempt_count + 1,
                next_attempt_at = TIMESTAMPADD(SECOND, 20, UTC_TIMESTAMP(6))
            WHERE id = #{id} AND attempt_count = #{attemptCount} AND status = 'PENDING'
            AND next_attempt_at <= UTC_TIMESTAMP(6)
            """)
    int claim(String id, int attemptCount);

    @Insert("""
            INSERT INTO agent_outbox (id,task_id,routing_key,traceparent,payload_json,dispatch_key,next_attempt_at,created_at)
            VALUES (#{id},#{taskId},'agent.task.resume.v1',#{traceparent},#{payload},#{waitId},UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
            """)
    void insertResume(String id, String taskId, String traceparent, String payload, String waitId);

    @Select("""
            SELECT COUNT(*) FROM agent_outbox WHERE task_id=#{taskId} AND dispatch_key=#{waitId}
              AND routing_key='agent.task.resume.v1' AND attempt_count>0
            """)
    int resumeDispatched(String taskId, String waitId);

    @Update("""
            UPDATE agent_outbox SET status = 'PUBLISHED', published_at = UTC_TIMESTAMP(6), last_error_code = NULL
            WHERE id = #{id} AND attempt_count = #{attempt} AND status = 'PENDING'
            """)
    void markPublished(String id, int attempt);

    @Update("""
            UPDATE agent_outbox SET status = #{status}, last_error_code = 'COMMAND_PUBLISH_FAILED',
              next_attempt_at = TIMESTAMPADD(SECOND, #{delay}, UTC_TIMESTAMP(6))
            WHERE id = #{id} AND attempt_count = #{attempt} AND status = 'PENDING'
            """)
    int markPublishFailed(String id, int attempt, String status, int delay);

    @Update("""
            UPDATE agent_task
            SET status='NEEDS_REVIEW', review_required=TRUE, error_code='COMMAND_DELIVERY_UNCONFIRMED',
                result_json=JSON_OBJECT('reasonCode','COMMAND_DELIVERY_UNCONFIRMED','message','任务派发尚未确认，需核查处理结果'),
                current_wait_id=NULL, wait_kind=NULL, wait_ref=NULL,
                updated_at=UTC_TIMESTAMP(6), finished_at=UTC_TIMESTAMP(6)
            WHERE id=#{taskId} AND (
                (#{dispatchKey}='START' AND status='QUEUED') OR
                (status IN ('WAITING_CUSTOMER','WAITING_APPROVAL') AND current_wait_id=#{dispatchKey})
            )
            """)
    int markDeliveryUnconfirmed(String taskId, String dispatchKey);

    @Update("""
            UPDATE agent_outbox SET status='DEAD', last_error_code='TASK_REVIEW_REQUIRED'
            WHERE task_id=#{taskId} AND status='PENDING' AND attempt_count=0
              AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.reason'))='REFUND_DECISION'
            """)
    void retireUnsentApproval(String taskId);

    @Select("SELECT id, body_digest AS bodyDigest FROM agent_event WHERE task_id = #{taskId} AND event_seq = #{sequence}")
    RecordedEvent findEvent(String taskId, long sequence);

    @Select("SELECT payload_json FROM agent_event WHERE task_id=#{taskId} AND event_seq=#{sequence}")
    String eventPayload(String taskId, long sequence);

    @Insert("""
            INSERT INTO agent_event (id,task_id,event_seq,trace_id,span_id,parent_span_id,event_type,node_name,
                       occurred_at,duration_ms,status,model_name,token_usage,error_code,payload_json,body_digest,received_at)
            VALUES (#{id},#{taskId},#{sequence},#{traceId},#{spanId},#{parentId},#{type},#{node},#{occurredAt},
                    #{duration},#{status},#{model},#{tokenUsage},#{errorCode},#{payload},#{digest},UTC_TIMESTAMP(6))
            """)
    void insertEvent(AgentEvent event);

    @Update("""
            UPDATE agent_task SET last_event_seq = #{sequence}, status = #{status},
                intent = COALESCE(#{intent}, intent), result_json = #{result}, error_code = #{error},
                current_wait_id=#{waitId}, wait_kind=#{waitKind}, wait_ref=#{waitRef},
                updated_at = UTC_TIMESTAMP(6),
                finished_at = CASE WHEN #{status} IN ('SUCCEEDED','FAILED','NEEDS_REVIEW') THEN UTC_TIMESTAMP(6) ELSE NULL END
            WHERE id = #{id}
            """)
    void projectEvent(String id, long sequence, String status, String intent, String result, String error,
                      String waitId, String waitKind, String waitRef);

    @Update("UPDATE agent_task SET review_required=TRUE WHERE id=#{id}")
    void markReview(String id);

    record Task(String id, String traceId, BigInteger customerId, BigInteger requestedBy, String workerSubject,
                String requestText, String status, long lastEventSeq, String resultJson, String errorCode, String intent,
                String waitId, String waitKind, String waitRef, boolean reviewRequired) {}
    record Command(String id, String taskId, String routingKey, String dispatchKey, String traceparent, String payloadJson,
                   int attemptCount, LocalDateTime createdAt) {}
    record RecordedEvent(String id, byte[] bodyDigest) {}
    record TaskSummary(String taskId, String traceId, String status, String intent,
                       @com.fasterxml.jackson.annotation.JsonFormat(pattern = "uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
                       LocalDateTime createdAt) {}
    record TimelineEvent(long sequence, String type, String node,
                         @com.fasterxml.jackson.annotation.JsonFormat(pattern = "uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
                         LocalDateTime occurredAt, long durationMs, String status, String spanId, String parentSpanId,
                         String model, String errorCode) {}
}
