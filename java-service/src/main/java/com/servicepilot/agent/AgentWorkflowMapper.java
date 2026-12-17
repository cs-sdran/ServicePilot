package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface AgentWorkflowMapper {
    String DRAFT_FIELDS = """
            id, task_id AS taskId, order_no AS orderNo, order_item_id AS orderItemId, device_instance_id AS deviceId,
            draft_version AS version, product_snapshot AS productJson, serial_number_snapshot AS serialNumber,
            fault_summary AS fault, recommendation, status, decided_by AS decidedBy, expires_at AS expiresAt
            """;

    @Select("SELECT " + DRAFT_FIELDS + " FROM repair_confirmation WHERE id=#{id}")
    Draft draft(String id);

    @Select("SELECT COALESCE(MAX(draft_version),0)+1 FROM repair_confirmation WHERE task_id=#{taskId}")
    int nextVersion(String taskId);

    @Insert("""
            INSERT INTO repair_confirmation (id,task_id,order_no,order_item_id,device_instance_id,draft_version,
                product_snapshot,serial_number_snapshot,fault_summary,recommendation,content_digest,status,expires_at,created_at)
            VALUES (#{draft.id},#{draft.taskId},#{draft.orderNo},#{draft.orderItemId},#{draft.deviceId},#{draft.version},
                #{draft.productJson},#{draft.serialNumber},#{draft.fault},#{draft.recommendation},#{digest},'PENDING',
                #{draft.expiresAt},UTC_TIMESTAMP(6))
            """)
    void insertDraft(Draft draft, byte[] digest);

    @Update("UPDATE repair_confirmation SET status=#{status},decided_by=#{actor},decided_at=UTC_TIMESTAMP(6) WHERE id=#{id}")
    void decide(String id, String status, BigInteger actor);

    @Insert("""
            INSERT INTO agent_input (id,task_id,wait_id,wait_seq,submitted_by,input_kind,input_json,created_at)
            VALUES (#{id},#{taskId},#{waitId},#{waitSeq},#{actor},#{kind},#{inputJson},UTC_TIMESTAMP(6))
            """)
    void insertInput(String id, String taskId, String waitId, long waitSeq, BigInteger actor, String kind, String inputJson);

    @Select("""
            SELECT id, wait_id AS waitId, input_kind AS inputKind, input_json AS inputJson, created_at AS createdAt
            FROM agent_input WHERE task_id=#{taskId} ORDER BY wait_seq
            """)
    List<Input> history(String taskId);

    @Select("SELECT COUNT(*) FROM agent_input WHERE task_id=#{taskId} AND wait_id=#{waitId}")
    int hasInput(String taskId, String waitId);

    @Select("""
            SELECT id, ticket_no AS ticketNo, device_instance_id AS deviceId, status, created_at AS createdAt
            FROM after_sales_ticket WHERE confirmation_id=#{confirmation}
            """)
    CreatedTicket createdTicket(String confirmation);

    @Select("""
            SELECT t.id, t.ticket_no AS ticketNo, t.device_instance_id AS deviceId, t.status, t.created_at AS createdAt
            FROM after_sales_ticket t JOIN repair_confirmation c ON c.id=t.confirmation_id
            WHERE t.ticket_no=#{ticketNo} AND c.task_id=#{taskId}
            """)
    CreatedTicket ticketForTask(String taskId, String ticketNo);

    @Select("""
            SELECT t.id, t.ticket_no AS ticketNo, t.device_instance_id AS deviceId, t.status, t.created_at AS createdAt
            FROM after_sales_ticket t JOIN repair_confirmation c ON c.id=t.confirmation_id
            WHERE c.task_id=#{taskId} ORDER BY c.draft_version DESC LIMIT 1
            """)
    CreatedTicket ticketForReview(String taskId);

    @Select("""
            SELECT COUNT(*) FROM after_sales_ticket t JOIN repair_confirmation c ON c.id=t.confirmation_id
            WHERE t.ticket_no=#{ticketNo} AND c.task_id=#{taskId}
            """)
    int ownsTicket(String taskId, String ticketNo);

    @Update("UPDATE after_sales_ticket SET confirmation_id=#{confirmation} WHERE id=#{ticketId}")
    void attachConfirmation(BigInteger ticketId, String confirmation);

    @Insert("""
            INSERT INTO ticket_action (ticket_id, actor_user_id, task_id, action_code, from_status, to_status, acted_at)
            VALUES (#{ticketId},#{actor},#{taskId},'CREATED',NULL,'OPEN',#{createdAt})
            """)
    void insertTicketAction(BigInteger ticketId, BigInteger actor, String taskId, LocalDateTime createdAt);

    @Insert("""
            INSERT INTO agent_bad_case (id,event_id,category,input_summary,expected_summary,actual_summary,review_required,created_at)
            VALUES (#{id},#{eventId},'POLICY_CONFLICT',#{input},#{expected},#{actual},TRUE,UTC_TIMESTAMP(6))
            """)
    void saveConflict(String id, String eventId, String input, String expected, String actual);

    @Select("SELECT order_no AS orderNo, order_item_id AS itemId, assessment_json AS assessmentJson FROM agent_warranty_assessment WHERE task_id=#{taskId}")
    WarrantyAssessment assessment(String taskId);

    @Insert("""
            INSERT INTO agent_warranty_assessment (task_id, order_no, order_item_id, assessment_json, created_at)
            VALUES (#{taskId}, #{orderNo}, #{itemId}, #{assessmentJson}, UTC_TIMESTAMP(6))
            """)
    void saveAssessment(String taskId, String orderNo, BigInteger itemId, String assessmentJson);

    record WarrantyAssessment(String orderNo, BigInteger itemId, String assessmentJson) {}
    record Draft(String id, String taskId, String orderNo, BigInteger orderItemId, BigInteger deviceId, int version,
                 String productJson, String serialNumber, String fault, String recommendation, String status,
                 BigInteger decidedBy, LocalDateTime expiresAt) {}
    record Input(String id, String waitId, String inputKind, String inputJson, LocalDateTime createdAt) {}
    record CreatedTicket(BigInteger id, String ticketNo, BigInteger deviceId, String status, LocalDateTime createdAt) {}
}
