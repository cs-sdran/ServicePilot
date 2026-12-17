-- Dates use UTC. Recent deliveries are initialized relative to the load time.
START TRANSACTION;
SET @refund_delivered = UTC_TIMESTAMP(6) - INTERVAL 1 DAY;

INSERT INTO sys_user (id,username,password_hash,role_code,customer_id,status,created_at,updated_at) VALUES
    (7401,'m7-supervisor','unused-demo-placeholder','SUPERVISOR',NULL,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
    (7402,'m7-inactive-supervisor','unused-demo-placeholder','SUPERVISOR',NULL,'INACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
    (7403,'m7-support','unused-demo-placeholder','SUPPORT',NULL,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));

INSERT INTO orders (id,order_no,customer_id,status,placed_at,updated_at) VALUES
    (4701,'SP2026121601',7001,'SIGNED',@refund_delivered - INTERVAL 1 DAY,@refund_delivered),
    (4702,'SP2026121602',7001,'SIGNED',@refund_delivered - INTERVAL 1 DAY,@refund_delivered),
    (4703,'SP2026121603',7001,'SIGNED',@refund_delivered - INTERVAL 10 DAY,@refund_delivered);

INSERT INTO order_item (id,order_id,line_no,product_id,product_name_snapshot,model_snapshot,quantity,status,delivered_at,updated_at) VALUES
    (47011,4701,1,81,'ServicePilot demo laptop','DEMO-14',2,'SIGNED',@refund_delivered,@refund_delivered),
    (47012,4701,2,82,'ServicePilot demo mouse','DEMO-MOUSE',1,'SIGNED',@refund_delivered,@refund_delivered),
    (47021,4702,1,81,'ServicePilot demo laptop','DEMO-14',1,'SIGNED',@refund_delivered,@refund_delivered),
    (47031,4703,1,81,'ServicePilot demo laptop','DEMO-14',1,'SIGNED',@refund_delivered - INTERVAL 8 DAY,@refund_delivered);

INSERT INTO refund_policy (id,product_id,policy_code,version,window_days,effective_from,effective_to,source_ref,created_at) VALUES
    (8701,81,'R-DEMO14',1,7,'2025-01-01',NULL,'mock-policy/refund/v1',UTC_TIMESTAMP(6));
COMMIT;
