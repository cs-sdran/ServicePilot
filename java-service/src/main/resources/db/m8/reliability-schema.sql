ALTER TABLE agent_task DROP CHECK chk_agent_task_status,
    ADD CONSTRAINT chk_agent_task_status CHECK (
        status IN ('QUEUED','RUNNING','WAITING_CUSTOMER','WAITING_APPROVAL','SUCCEEDED','FAILED','NEEDS_REVIEW')
    );
