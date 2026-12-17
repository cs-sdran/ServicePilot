import json
import os
import sys

import httpx2

DEFAULT_JAVA_BASE_URL = "http://127.0.0.1:8080"
JAVA_HEALTH_TIMEOUT = httpx2.Timeout(2.0, connect=3.0)


class JavaHealthCheckError(Exception):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


def check_java_health(client: httpx2.Client) -> dict[str, str]:
    try:
        response = client.get("/health")
    except httpx2.TimeoutException as exc:
        raise JavaHealthCheckError("JAVA_TIMEOUT", "Java health check timed out.") from exc
    except (httpx2.RemoteProtocolError, httpx2.DecodingError) as exc:
        raise JavaHealthCheckError("JAVA_INVALID_RESPONSE", "Java sent an invalid HTTP response.") from exc
    except httpx2.UnsupportedProtocol:
        raise
    except httpx2.RequestError as exc:
        raise JavaHealthCheckError("JAVA_CONNECTION_FAILED", "Could not communicate with the Java service.") from exc

    if response.status_code != 200:
        raise JavaHealthCheckError("JAVA_INVALID_RESPONSE", f"Expected HTTP 200, got {response.status_code}.")

    content_type = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    if content_type != "application/json":
        raise JavaHealthCheckError("JAVA_INVALID_RESPONSE", "Expected an application/json response.")

    try:
        payload = response.json()
    except ValueError as exc:
        raise JavaHealthCheckError("JAVA_INVALID_RESPONSE", "Java returned malformed JSON.") from exc

    if payload != {"status": "UP"}:
        raise JavaHealthCheckError("JAVA_INVALID_RESPONSE", 'Expected {"status":"UP"}.')
    return payload


def main() -> int:
    base_url = os.environ.get("SERVICEPIL BASE_URL", DEFAULT_JAVA_BASE_URL)
    try:
        with httpx2.Client(base_url=base_url, timeout=JAVA_HEALTH_TIMEOUT, trust_env=False) as client:
            payload = check_java_health(client)
    except (httpx2.InvalidURL, httpx2.UnsupportedProtocol):
        print("JAVA_INVALID_URL: Set SERVICEPILOT_JAVA_BASE_URL to an HTTP or HTTPS base URL.", file=sys.stderr)
        return 1
    except JavaHealthCheckError as exc:
        print(f"{exc.code}: {exc}", file=sys.stderr)
        return 1

    print(json.dumps(payload, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
