import httpx2
import pytest

from app.java_health import JavaHealthCheckError, check_java_health


JAVA_TEST_BASE_URL = "http://java-service.test:8080"


def test_checks_java_health_at_the_configured_address():
    def java_response(request: httpx2.Request) -> httpx2.Response:
        assert request.method == "GET"
        assert str(request.url) == "http://java-service.test:8080/health"
        return httpx2.Response(200, json={"status": "UP"})

    with httpx2.Client(base_url=JAVA_TEST_BASE_URL, transport=httpx2.MockTransport(java_response)) as client:
        assert check_java_health(client) == {"status": "UP"}


@pytest.mark.parametrize(
    ("error_type", "expected_code"),
    [
        (httpx2.ConnectError, "JAVA_CONNECTION_FAILED"),
        (httpx2.ConnectTimeout, "JAVA_TIMEOUT"),
        (httpx2.ReadTimeout, "JAVA_TIMEOUT"),
        (httpx2.RemoteProtocolError, "JAVA_INVALID_RESPONSE"),
    ],
)
def test_classifies_request_failures(error_type, expected_code):
    def failed_request(request: httpx2.Request) -> httpx2.Response:
        raise error_type("test failure", request=request)

    with httpx2.Client(base_url=JAVA_TEST_BASE_URL, transport=httpx2.MockTransport(failed_request)) as client:
        with pytest.raises(JavaHealthCheckError) as error:
            check_java_health(client)

    assert error.value.code == expected_code


@pytest.mark.parametrize(
    "response",
    [
        pytest.param(httpx2.Response(503, json={"status": "UP"}), id="unexpected-status-code"),
        pytest.param(httpx2.Response(200, text='{"status":"UP"}'), id="wrong-content-type"),
        pytest.param(
            httpx2.Response(200, content=b"{", headers={"Content-Type": "application/json"}),
            id="malformed-json",
        ),
        pytest.param(httpx2.Response(200, json={"status": "DOWN"}), id="unexpected-health-status"),
    ],
)
def test_rejects_invalid_java_health_responses(response):
    transport = httpx2.MockTransport(lambda request: response)
    with httpx2.Client(base_url=JAVA_TEST_BASE_URL, transport=transport) as client:
        with pytest.raises(JavaHealthCheckError) as error:
            check_java_health(client)

    assert error.value.code == "JAVA_INVALID_RESPONSE"
