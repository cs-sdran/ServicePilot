-- Dedicated benchmark orders. Apply in a fresh practice database after the M7 fixture.
START TRANSACTION;
SET @recent = UTC_TIMESTAMP(6) - INTERVAL 1 DAY;
INSERT INTO orders (id,order_no,customer_id,status,placed_at,updated_at) VALUES
    (4911,'SP2026121901',7002,'SIGNED',@recent - INTERVAL 1 DAY,@recent),
    (4912,'SP2026121902',7001,'SIGNED',@recent - INTERVAL 1 DAY,@recent),
    (4913,'SP2026121903',7001,'SIGNED',@recent - INTERVAL 1 DAY,@recent);

INSERT INTO order_item (id,order_id,line_no,product_id,product_name_snapshot,model_snapshot,
    quantity,status,delivered_at,updated_at) VALUES
    (49111,4911,1,81,'M9 demo laptop','DEMO-14',1,'SIGNED',@recent,@recent),
    (49121,4912,1,81,'M9 demo laptop','DEMO-14',2,'SIGNED',@recent,@recent),
    (49131,4913,1,81,'M9 demo laptop','DEMO-14',1,'SIGNED',@recent,@recent);
COMMIT;
