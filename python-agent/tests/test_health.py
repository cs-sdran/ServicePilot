from fastapi.testclient import TestClient

from app.main import app


def test_health_returns_up():
    with TestClient(app) as client:
        response = client.get("/health")

    assert response.status_code == 200
    assert response.headers["content-type"].split(";", 1)[0] == "application/json"
    assert response.json() == {"status": "UP"}
