from types import SimpleNamespace
from unittest.mock import Mock
from uuid import UUID

import pytest
from langgraph.checkpoint.sqlite import SqliteSaver

from app.java_orders import JavaOrderError
from app.refund_workflow import RefundWorkflow

TASK = UUID("7da6c277-75f7-44cd-b2ff-8ac865441b22")
INPUT = UUID("56aabce8-808c-4f74-bcf9-229cc0171795")
INPUT_WAIT = UUID("9a70deb0-a833-47ee-84ef-648ad23e3858")
NUMBER = "REF-0123456789ABCDEF0123456789AB"


@pytest.fixture
def tools():
    instance = Mock()
    instance.task_id = TASK
    instance.resume_input.return_value = SimpleNamespace(
        input_kind="REFUND_REASON",
        input={"orderNo": "SP2026121601", "orderItemId": "47011", "reason": "只在 Java 保存的申请理由"},
    )
    instance.submit_refund.return_value = SimpleNamespace(application_id="9101", application_no=NUMBER)
    return instance


@pytest.mark.parametrize("decision", ["APPROVED", "REJECTED"])
def test_interrupt_survives_a_closed_connection_and_does_not_repeat_submission(tmp_path, tools, decision):
    db = str(tmp_path / "refund.sqlite")
    with SqliteSaver.from_conn_string(db) as saver:
        initial = RefundWorkflow(tools, saver)
        suspension = initial.begin(INPUT, INPUT_WAIT)
        assert suspension["applicationId"] == "9101"
        assert "reason" not in initial.graph.get_state(initial.config).values
        tools.refund.assert_not_called()

    tools.refund.return_value = SimpleNamespace(application_no=NUMBER, status=decision, approval=SimpleNamespace(decision=decision))
    with SqliteSaver.from_conn_string(db) as saver:
        reopened = RefundWorkflow(tools, saver)
        assert reopened.begin(INPUT, INPUT_WAIT) == suspension
        result = reopened.resume(UUID(suspension["waitId"]), "9101")
        assert result["refs"] == {"applicationNo": NUMBER, "refundStatus": decision}
        assert reopened.resume(UUID(suspension["waitId"]), "9101") == result

    assert tools.submit_refund.call_count == 1
    assert tools.refund.call_count == 1


def test_only_matching_application_can_resume_and_java_must_confirm_the_decision(tmp_path, tools):
    db = str(tmp_path / "refund.sqlite")
    with SqliteSaver.from_conn_string(db) as saver:
        graph = RefundWorkflow(tools, saver)
        suspension = graph.begin(INPUT, INPUT_WAIT)
        wait = UUID(suspension["waitId"])
        with pytest.raises(ValueError, match="does not match"):
            graph.resume(wait, "9102")
        tools.refund.assert_not_called()
        tools.refund.return_value = SimpleNamespace(application_no=NUMBER, status="PENDING_APPROVAL", approval=None)
        with pytest.raises(JavaOrderError) as error:
            graph.resume(wait, "9101")
        assert error.value.code == "REFUND_DECISION_NOT_VERIFIED"

    tools.refund.return_value = SimpleNamespace(
        application_no=NUMBER, status="APPROVED", approval=SimpleNamespace(decision="APPROVED")
    )
    with SqliteSaver.from_conn_string(db) as saver:
        result = RefundWorkflow(tools, saver).resume(wait, "9101")
    assert result["refs"]["refundStatus"] == "APPROVED"
    assert tools.submit_refund.call_count == 1
