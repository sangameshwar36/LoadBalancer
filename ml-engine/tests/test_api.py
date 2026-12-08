from fastapi.testclient import TestClient

from app.main import app

client = TestClient(app)

WEBSITE = "3f1c2a7e-7d0b-4a51-9b7e-0d6f1b2c3d4e"
S1 = "11111111-1111-1111-1111-111111111111"
S2 = "22222222-2222-2222-2222-222222222222"
S3 = "33333333-3333-3333-3333-333333333333"


def test_health():
    r = client.get("/health")
    assert r.status_code == 200
    assert r.json()["status"] == "UP"


def test_score_contract():
    body = {
        "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d",
        "website_id": WEBSITE,
        "routing_strategy": "AI_WEIGHTED",
        "servers": [
            {"server_id": S1, "server_name": "Server-1", "status": "HEALTHY", "consecutive_failures": 0,
             "current_score": 50.0,
             "metrics": {"cpu_usage": 20, "memory_usage": 30, "response_time_ms": 80,
                         "active_requests": 5, "error_rate": 0.0, "recorded_at": "2026-12-08T10:15:30Z"}},
            {"server_id": S2, "server_name": "Server-2", "status": "HEALTHY", "consecutive_failures": 1,
             "current_score": 50.0,
             "metrics": {"cpu_usage": 90, "memory_usage": 85, "response_time_ms": 1500,
                         "active_requests": 300, "error_rate": 0.2, "recorded_at": "2026-12-08T10:15:30Z"}},
            {"server_id": S3, "server_name": "Server-3", "status": "DOWN", "consecutive_failures": 5,
             "current_score": 12.0, "metrics": None},
        ],
    }
    r = client.post("/score", json=body)
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["website_id"] == WEBSITE
    scores = {s["server_id"]: s for s in data["scores"]}
    assert scores[S1]["score"] > scores[S2]["score"] > scores[S3]["score"] == 0
    assert abs(sum(s["weight"] for s in data["scores"]) - 1.0) < 1e-4
    assert scores[S3]["recommended_status"] == "DOWN"


def test_score_rejects_out_of_range():
    r = client.post("/score", json={
        "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d", "website_id": WEBSITE,
        "servers": [{"server_id": S1, "server_name": "x", "status": "HEALTHY",
                     "metrics": {"cpu_usage": 150}}]})
    assert r.status_code == 422
