package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface RefundMapper {
    String APPLICATION = """
            a.id, a.application_no AS applicationNo, a.order_item_id AS itemId, a.requested_quantity AS quantity,
            a.task_id AS taskId, a.wait_id AS waitId, a.reason, a.status, a.eligibility_snapshot AS snapshot,
            a.created_at AS createdAt, t.customer_id AS customerId
            """;
    String FROM = " FROM refund_application a JOIN agent_task t ON t.id=a.task_id ";

    @Select("""
            SELECT oi.id, oi.product_id AS productId, oi.quantity, oi.status, oi.delivered_at AS deliveredAt
            FROM order_item oi JOIN orders o ON o.id=oi.order_id
            WHERE oi.id=#{id} AND o.order_no=#{orderNo} AND o.customer_id=#{customer} FOR UPDATE OF oi
            """)
    Item lockItem(BigInteger id, String orderNo, BigInteger customer);

    @Select("SELECT id FROM order_item WHERE id=#{id} FOR UPDATE")
    BigInteger lockItemById(BigInteger id);

    @Select("""
            SELECT id, policy_code AS policyCode, version, window_days AS windowDays, source_ref AS sourceRef
            FROM refund_policy WHERE product_id=#{product} AND effective_from<=#{date}
            AND (effective_to IS NULL OR #{date}<effective_to) ORDER BY effective_from,id LIMIT 2 FOR SHARE
            """)
    List<Policy> activePolicies(BigInteger product, LocalDate date);

    @Select("SELECT " + APPLICATION + FROM + " WHERE a.blocking_order_item_id=#{itemId}")
    Application blocking(BigInteger itemId);

    @Select("SELECT " + APPLICATION + FROM + " WHERE a.id=#{id}")
    Application byId(BigInteger id);

    @Select("SELECT " + APPLICATION + FROM + " WHERE a.id=#{id} FOR UPDATE OF a")
    Application lockApplication(BigInteger id);

    @Select("SELECT " + APPLICATION + FROM + " WHERE a.task_id=#{taskId}")
    Application byTask(String taskId);

    @Select("""
            SELECT id FROM sys_user WHERE id=#{id} AND role_code='SUPERVISOR'
              AND status='ACTIVE' FOR SHARE
            """)
    BigInteger supervisor(BigInteger id);

    @Select("SELECT id FROM sys_user WHERE id=#{id} AND role_code='SUPERVISOR' AND status='ACTIVE' FOR UPDATE")
    BigInteger lockSupervisor(BigInteger id);

    @Select("""
            SELECT input_json FROM agent_input WHERE task_id=#{taskId}
              AND wait_id=#{waitId} AND input_kind='REFUND_REASON'
            """)
    String refundInput(String taskId, String waitId);

    @Insert("""
            INSERT INTO refund_application (application_no,order_item_id,requested_quantity,task_id,wait_id,
                refund_policy_id,eligibility_snapshot,reason,status,created_at,updated_at)
            VALUES (#{number},#{item.id},#{item.quantity},#{taskId},#{waitId},#{policy},#{snapshot},
                #{reason},'PENDING_APPROVAL',#{now},#{now})
            """)
    void insert(String number, Item item, String taskId, String waitId, BigInteger policy, String snapshot,
                String reason, LocalDateTime now);

    @Select("""
            SELECT approver_user_id AS approverUserId, decision, reason, decided_at AS decidedAt
            FROM approval_record WHERE application_id=#{id}
            """)
    Approval approval(BigInteger id);

    @Insert("""
            INSERT INTO approval_record (application_id,approver_user_id,decision,reason,decided_at)
            VALUES (#{id},#{actor},#{decision},#{reason},#{now})
            """)
    void insertApproval(BigInteger id, BigInteger actor, String decision, String reason, LocalDateTime now);

    @Update("UPDATE refund_application SET status=#{decision},updated_at=#{now} WHERE id=#{id} AND status='PENDING_APPROVAL'")
    int decide(BigInteger id, String decision, LocalDateTime now);

    @Select("""
            <script>
            SELECT id, application_no AS applicationNo, order_item_id AS itemId, status, created_at AS createdAt
            FROM refund_application WHERE status='PENDING_APPROVAL'
            <if test="after != null">
                AND (created_at &gt; #{after} OR (created_at=#{after} AND id &gt; #{afterId}))
            </if>
            ORDER BY created_at,id LIMIT #{limit}
            </script>
            """)
    List<Pending> pending(LocalDateTime after, BigInteger afterId, int limit);

    record Item(BigInteger id, BigInteger productId, int quantity, String status, LocalDateTime deliveredAt) {}
    record Policy(BigInteger id, String policyCode, long version, int windowDays, String sourceRef) {}
    record Application(BigInteger id, String applicationNo, BigInteger itemId, int quantity, String taskId, String waitId,
                       String reason, String status, String snapshot, LocalDateTime createdAt, BigInteger customerId) {}
    record Approval(BigInteger approverUserId, String decision, String reason, LocalDateTime decidedAt) {}
    record Pending(BigInteger id, String applicationNo, BigInteger itemId, String status, LocalDateTime createdAt) {}
}
