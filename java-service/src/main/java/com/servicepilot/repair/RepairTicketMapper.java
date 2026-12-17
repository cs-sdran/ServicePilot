package com.servicepilot.repair;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RepairTicketMapper {

    @Insert("""
            INSERT INTO after_sales_ticket (ticket_no, order_item_id, device_instance_id, fault_summary,
                                            recommendation, status, created_at, updated_at)
            VALUES (#{ticketNo}, #{orderItemId}, #{deviceInstanceId}, #{faultSummary},
                    #{recommendation,jdbcType=VARCHAR}, 'OPEN', #{createdAt}, #{createdAt})
            """)
    void insertTicket(@Param("ticketNo") String ticketNo, @Param("orderItemId") BigInteger orderItemId,
                      @Param("deviceInstanceId") BigInteger deviceInstanceId, @Param("faultSummary") String faultSummary,
                      @Param("recommendation") String recommendation, @Param("createdAt") LocalDateTime createdAt);

    @Select("SELECT id FROM after_sales_ticket WHERE ticket_no = #{ticketNo}")
    BigInteger findTicketId(@Param("ticketNo") String ticketNo);

    @Insert("""
            INSERT INTO ticket_action (ticket_id, actor_user_id, action_code, from_status, to_status, acted_at)
            VALUES (#{ticketId}, #{actorUserId}, 'CREATED', NULL, 'OPEN', #{createdAt})
            """)
    void insertCreatedAction(@Param("ticketId") BigInteger ticketId, @Param("actorUserId") BigInteger actorUserId,
                             @Param("createdAt") LocalDateTime createdAt);


    @Select("""
            SELECT ticket.id AS ticket_id, ticket.ticket_no, ticket.status
            FROM after_sales_ticket AS ticket
            JOIN order_item AS item ON item.id = ticket.order_item_id
            JOIN orders AS o ON o.id = item.order_id
            WHERE ticket.ticket_no = #{ticketNo} AND o.customer_id = #{authorizedCustomerId}
            FOR UPDATE OF ticket FOR SHARE OF item, o
            """)
    @ConstructorArgs({
            @Arg(column = "ticket_id", javaType = BigInteger.class),
            @Arg(column = "ticket_no", javaType = String.class),
            @Arg(column = "status", javaType = TicketStatus.class)
    })
    Optional<LockedTicket> lockForCustomer(@Param("ticketNo") String ticketNo,
                                          @Param("authorizedCustomerId") BigInteger authorizedCustomerId);

    @Update("""
            UPDATE after_sales_ticket SET status = #{toStatus}, updated_at = #{actedAt}
            WHERE id = #{ticketId} AND status = #{fromStatus}
            """)
    int updateStatus(@Param("ticketId") BigInteger ticketId, @Param("fromStatus") TicketStatus fromStatus,
                     @Param("toStatus") TicketStatus toStatus, @Param("actedAt") LocalDateTime actedAt);

    @Insert("""
            INSERT INTO ticket_action (ticket_id, actor_user_id, action_code, from_status, to_status, note, acted_at)
            VALUES (#{ticketId}, #{actorUserId}, 'STATUS_CHANGED', #{fromStatus},
                    #{toStatus}, #{note,jdbcType=VARCHAR}, #{actedAt})
            """)
    void insertStatusChange(@Param("ticketId") BigInteger ticketId, @Param("actorUserId") BigInteger actorUserId,
                            @Param("fromStatus") TicketStatus fromStatus,
                            @Param("toStatus") TicketStatus toStatus, @Param("note") String note,
                            @Param("actedAt") LocalDateTime actedAt);

    @Select("SELECT EXISTS (SELECT 1 FROM ticket_archive WHERE ticket_id = #{ticketId})")
    boolean isArchived(@Param("ticketId") BigInteger ticketId);

    @Insert("""
            INSERT INTO ticket_archive (ticket_id, actor_user_id, archived_at)
            VALUES (#{ticketId}, #{actorUserId}, #{archivedAt})
            """)
    void insertArchive(@Param("ticketId") BigInteger ticketId, @Param("actorUserId") BigInteger actorUserId,
                       @Param("archivedAt") LocalDateTime archivedAt);

    @Select("""
            SELECT ticket.id AS ticket_id, ticket.ticket_no, o.order_no, ticket.order_item_id,
                   ticket.device_instance_id, device.serial_number, ticket.fault_summary,
                   ticket.recommendation, ticket.status, ticket.created_at, ticket.updated_at,
                   archive.actor_user_id AS archived_by, archive.archived_at
            FROM after_sales_ticket AS ticket
            JOIN order_item AS item ON item.id = ticket.order_item_id
            JOIN orders AS o ON o.id = item.order_id
            JOIN device_instance AS device
                ON device.device_instance_id = ticket.device_instance_id AND device.order_item_id = ticket.order_item_id
            LEFT JOIN ticket_archive AS archive ON archive.ticket_id = ticket.id
            WHERE ticket.ticket_no = #{ticketNo} AND o.customer_id = #{authorizedCustomerId}
            """)
    @ConstructorArgs({
            @Arg(column = "ticket_id", javaType = BigInteger.class),
            @Arg(column = "ticket_no", javaType = String.class),
            @Arg(column = "order_no", javaType = String.class),
            @Arg(column = "order_item_id", javaType = BigInteger.class),
            @Arg(column = "device_instance_id", javaType = BigInteger.class),
            @Arg(column = "serial_number", javaType = String.class),
            @Arg(column = "fault_summary", javaType = String.class),
            @Arg(column = "recommendation", javaType = String.class),
            @Arg(column = "status", javaType = String.class),
            @Arg(column = "created_at", javaType = LocalDateTime.class),
            @Arg(column = "updated_at", javaType = LocalDateTime.class),
            @Arg(column = "archived_by", javaType = BigInteger.class),
            @Arg(column = "archived_at", javaType = LocalDateTime.class)
    })
    Optional<Detail> findForCustomer(@Param("ticketNo") String ticketNo,
                                     @Param("authorizedCustomerId") BigInteger authorizedCustomerId);

    @Select("""
            SELECT actor_user_id, action_code, from_status, to_status, note, acted_at
            FROM ticket_action WHERE ticket_id = #{ticketId}
            ORDER BY acted_at, id
            """)
    @ConstructorArgs({
            @Arg(column = "actor_user_id", javaType = BigInteger.class),
            @Arg(column = "action_code", javaType = String.class),
            @Arg(column = "from_status", javaType = String.class),
            @Arg(column = "to_status", javaType = String.class),
            @Arg(column = "note", javaType = String.class),
            @Arg(column = "acted_at", javaType = LocalDateTime.class)
    })
    List<Action> findActions(@Param("ticketId") BigInteger ticketId);

    @Select("""
            <script>
            SELECT ticket.id AS ticket_id, ticket.ticket_no, o.order_no, ticket.order_item_id,
                   ticket.device_instance_id, ticket.status, ticket.updated_at
            FROM after_sales_ticket AS ticket
            JOIN order_item AS item ON item.id = ticket.order_item_id
            JOIN orders AS o ON o.id = item.order_id
            LEFT JOIN ticket_archive AS archive ON archive.ticket_id = ticket.id
            WHERE o.customer_id = #{authorizedCustomerId}
            <choose>
                <when test="archived">AND archive.ticket_id IS NOT NULL</when>
                <otherwise>AND archive.ticket_id IS NULL</otherwise>
            </choose>
            <if test="status != null">
                AND ticket.status = #{status}
            </if>
            <if test="beforeId != null">
                AND ticket.id &lt; #{beforeId}
            </if>
            ORDER BY ticket.id DESC
            LIMIT #{rowLimit}
            </script>
            """)
    @ConstructorArgs({
            @Arg(column = "ticket_id", javaType = BigInteger.class),
            @Arg(column = "ticket_no", javaType = String.class),
            @Arg(column = "order_no", javaType = String.class),
            @Arg(column = "order_item_id", javaType = BigInteger.class),
            @Arg(column = "device_instance_id", javaType = BigInteger.class),
            @Arg(column = "status", javaType = TicketStatus.class),
            @Arg(column = "updated_at", javaType = LocalDateTime.class)
    })
    List<Summary> listForCustomer(@Param("authorizedCustomerId") BigInteger authorizedCustomerId,
                                  @Param("status") TicketStatus status, @Param("beforeId") BigInteger beforeId,
                                  @Param("rowLimit") int rowLimit, @Param("archived") boolean archived);

    record LockedTicket(BigInteger ticketId, String ticketNo, TicketStatus status) {}

    record Detail(BigInteger ticketId, String ticketNo, String orderNo, BigInteger orderItemId,
                  BigInteger deviceInstanceId, String serialNumber, String faultSummary, String recommendation,
                  String status, LocalDateTime createdAtUtc, LocalDateTime updatedAtUtc,
                  BigInteger archivedBy, LocalDateTime archivedAtUtc) {}

    record Action(BigInteger actorUserId, String actionCode, String fromStatus, String toStatus, String note,
                  LocalDateTime actedAtUtc) {}

    record Summary(BigInteger ticketId, String ticketNo, String orderNo, BigInteger orderItemId,
                   BigInteger deviceInstanceId, TicketStatus status, LocalDateTime updatedAtUtc) {}
}
