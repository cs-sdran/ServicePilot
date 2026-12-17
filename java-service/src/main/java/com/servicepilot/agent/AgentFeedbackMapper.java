package com.servicepilot.agent;

import java.math.BigInteger;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface AgentFeedbackMapper {
    @Select("""
            SELECT f.id AS feedbackId, f.rating, f.category, b.id AS badCaseId
            FROM agent_feedback f LEFT JOIN agent_bad_case b ON b.feedback_id=f.id
            WHERE f.task_id=#{taskId} AND f.user_id=#{actor}
            """)
    Feedback find(String taskId, BigInteger actor);

    @Insert("""
            INSERT INTO agent_feedback(id,task_id,user_id,rating,category,created_at)
            VALUES(#{id},#{task},#{actor},#{rating},#{category},UTC_TIMESTAMP(6))
            """)
    void insert(String id, String task, BigInteger actor, int rating, String category);

    @Insert("""
            INSERT INTO agent_bad_case(id,feedback_id,category,input_summary,expected_summary,actual_summary,review_required,created_at)
            VALUES(#{id},#{feedbackId},#{category},JSON_OBJECT('taskId',#{taskId}),
                JSON_OBJECT('outcome','CUSTOMER_CONCERN_RESOLVED'),
                JSON_OBJECT('taskStatus',#{taskStatus},'rating',#{rating}),TRUE,UTC_TIMESTAMP(6))
            """)
    void insertCase(String id, String feedbackId, String category, String taskId, String taskStatus, int rating);

    record Feedback(String feedbackId, int rating, String category, String badCaseId) {}
}
