"""Autoscaler (CONTRACTS.md §7): saturation matrix, Holt forecaster and the three headline scenarios."""
from datetime import datetime, timedelta, timezone
from uuid import UUID

import pytest
from fastapi.testclient import TestClient

from app.autoscaler import (COMFORT_SATURATION, KNEE_SATURATION, Row, build_row, decide, holt, pool_saturation)
from app.main import app
from app.schemas import Metrics, PredictScaleRequest

NOW = datetime(2026, 12, 8, 12, 0, 0, tzinfo=timezone.utc)
client = TestClient(app)


def sid(i: int) -> str:
    return str(UUID(int=i))


def sample(cpu, latency, active, mem=40.0, err=0.0, ago=0):
    return {"cpu_usage": cpu, "memory_usage": mem, "response_time_ms": latency, "active_requests": active,
            "error_rate": err, "recorded_at": (NOW - timedelta(seconds=ago)).isoformat()}


def server(i, status="HEALTHY", score=80.0, history=(), current=None, baseline=None):
    s = {"server_id": sid(i), "server_name": f"Server-{i}", "status": status, "current_score": score,
         "metrics": current, "history": list(history)}
    if baseline is not None:
        s["baseline_response_time_ms"] = baseline
    return s


def steady(cpu, latency, active, n=8, mem=40.0):
    """n raw samples 5 s apart, oldest first, all alike."""
    return [sample(cpu, latency, active, mem, ago=5 * (n - k)) for k in range(n)]


def request(servers, rps, mn=2, mx=5, events=(), **extra):
    return PredictScaleRequest.model_validate({
        "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d", "website_id": sid(999), "servers": servers,
        "rps_history": rps, "sample_interval_seconds": 5, "lookahead_seconds": 60,
        "min_active_servers": mn, "max_active_servers": mx, "scheduled_events": list(events),
        "now": NOW.isoformat(), **extra})


# ---------------------------------------------------------------- building blocks

def test_holt_tracks_level_and_trend():
    fit = holt([10, 12, 14, 16, 18, 20, 22, 24])
    assert fit.level == pytest.approx(24, abs=1.0)
    assert fit.trend == pytest.approx(2, abs=0.6)
    assert fit.forecast(5) > fit.level + 4
    flat = holt([50, 50.5, 49.5, 50, 50.2, 49.8])
    assert abs(flat.growth(12)) < 1.5


def test_latency_column_is_queueing_utilization():
    base = 40.0
    assert build_row(Metrics(response_time_ms=40), base).rho == pytest.approx(0.0)
    assert build_row(Metrics(response_time_ms=80), base).rho == pytest.approx(0.5)
    assert build_row(Metrics(response_time_ms=160), base).rho == pytest.approx(0.75)


def test_saturation_index_is_bottleneck_sensitive_not_cpu_threshold():
    idle = build_row(Metrics(cpu_usage=20, memory_usage=40, response_time_ms=40, active_requests=1,
                             error_rate=0), 40)
    cpu_heavy_but_fast = build_row(Metrics(cpu_usage=85, memory_usage=40, response_time_ms=42,
                                           active_requests=2, error_rate=0), 40)
    latency_knee = build_row(Metrics(cpu_usage=50, memory_usage=45, response_time_ms=180,
                                     active_requests=30, error_rate=0.01), 40)
    assert idle.saturation() < COMFORT_SATURATION
    # 85 % CPU alone, latency flat: not in the knee (no static CPU rule)...
    assert cpu_heavy_but_fast.saturation() < KNEE_SATURATION
    # ...while 50 % CPU with queueing latency and piled-up concurrency is.
    assert latency_knee.saturation() >= KNEE_SATURATION


def test_projection_redistributes_load_through_the_queueing_model():
    row = Row(cpu=0.3, memory=0.064, rho=0.3, active=4, errors=0.0)
    more = row.scaled(2.0)
    assert more.cpu == pytest.approx(0.6)
    assert more.rho == pytest.approx(0.6)
    # Little's law: twice the arrivals at 1.75x the latency -> 3.5x in flight.
    assert more.active == pytest.approx(4 * 2 * 0.7 / 0.4)
    assert pool_saturation([row], 2.0) > pool_saturation([row])


# ---------------------------------------------------------------- scenario 1: 5 -> 3 at sustained low load

def low_load_pool(active_ids, paused_ids=(), scores=None):
    servers = []
    for i in active_ids:
        score = (scores or {}).get(i, 80.0)
        servers.append(server(i, score=score, history=steady(18, 32, 1), current=sample(18, 32, 1), baseline=30))
    for i in paused_ids:
        servers.append(server(i, status="PAUSED", score=0.0))
    return servers


def test_scale_down_from_five_to_three_under_sustained_low_load():
    active, paused = [1, 2, 3, 4, 5], []
    rps = [6.0, 5.8, 6.1, 5.9, 6.0, 5.7, 5.9, 6.0, 5.8, 5.9, 6.0, 5.9]
    removed = []
    for _ in range(4):  # more rounds than needed: it must stop at the floor
        res = decide(request(low_load_pool(active, paused, {4: 61.0, 5: 60.0}), rps, mn=3, mx=5))
        if res.action.value != "SCALE_DOWN":
            break
        assert res.reason == "EXCESS_CAPACITY_SCALE_DOWN"
        assert len(res.target_server_ids) == 1
        victim = res.target_server_ids[0].int
        removed.append(victim)
        active.remove(victim)
        paused.append(victim)
    assert removed == [5, 4]          # lowest AI score first
    assert sorted(active) == [1, 2, 3]
    assert res.action.value == "HOLD" and res.reason == "STABLE"
    assert res.current_saturation < COMFORT_SATURATION


def test_scale_down_needs_some_demand_history_first():
    res = decide(request(low_load_pool([1, 2, 3, 4, 5]), [6.0, 6.0], mn=2, mx=5))
    assert res.action.value == "HOLD"


def test_idle_cpu_floor_does_not_block_scale_down():
    # Demo-like servers: 25-29 % CPU even when idle, latency at baseline, nothing in flight.
    servers = [server(i, history=steady(28, 31, 0), current=sample(28, 31, 0), baseline=30) for i in (1, 2, 3)]
    res = decide(request(servers, [6.0] * 12, mn=2, mx=5))
    assert res.action.value == "SCALE_DOWN"


def test_no_scale_down_while_traffic_is_rising():
    rising = [4, 6, 8, 10, 12, 14, 16, 18, 20, 22, 24, 26]
    res = decide(request(low_load_pool([1, 2, 3, 4, 5]), rising, mn=2, mx=5))
    assert res.action.value != "SCALE_DOWN"
    assert res.predicted_rps > 26


def test_no_scale_down_when_n_minus_1_would_leave_the_linear_regime():
    # Moderate load: fine with 3 servers, but 2 would push latency inflation past the comfort band.
    servers = [server(i, history=steady(45, 50, 4), current=sample(45, 50, 4), baseline=40) for i in (1, 2, 3)]
    res = decide(request(servers, [40.0] * 12, mn=1, mx=5))
    assert res.action.value == "HOLD"


# ---------------------------------------------------------------- scenario 2: knee at moderate CPU

def test_scale_up_on_latency_and_concurrency_knee_with_moderate_cpu():
    # Latency climbs 45 -> 190 ms and in-flight 4 -> 30 while CPU sits around 50 %.
    hist = [sample(48, lat, act, ago=5 * (8 - k))
            for k, (lat, act) in enumerate([(45, 4), (48, 5), (55, 7), (70, 10), (95, 15), (125, 20), (160, 26),
                                            (190, 30)])]
    servers = [server(i, history=hist, current=sample(50, 190, 30), baseline=40) for i in (1, 2, 3)]
    servers += [server(i, status="PAUSED", score=0.0) for i in (4, 5)]
    rps = [60, 62, 66, 72, 80, 88, 96, 104, 112, 118, 124, 130]
    res = decide(request(servers, rps, mn=2, mx=5))
    assert res.action.value == "SCALE_UP"
    assert res.reason in ("SATURATION_KNEE_SCALE_UP", "PREDICTIVE_SURGE")
    assert {u.int for u in res.target_server_ids} <= {4, 5} and res.target_server_ids
    assert res.current_saturation >= KNEE_SATURATION
    assert res.predicted_saturation >= res.current_saturation - 0.05
    assert res.predicted_rps > 130
    assert all(m["cpu_usage"] <= 50 for m in hist)  # never a CPU threshold


def test_predictive_surge_before_the_knee_is_reached():
    # Still below the knee now, but RPS is ramping hard: forecast saturation crosses it within the lookahead.
    hist = [sample(30 + 2 * k, 40 + 4 * k, 1 + k // 2, ago=5 * (8 - k)) for k in range(8)]
    servers = [server(i, history=hist, current=sample(46, 72, 4), baseline=40) for i in (1, 2)]
    servers += [server(3, status="PAUSED", score=0.0)]
    rps = [20, 24, 28, 33, 38, 44, 50, 57, 64, 72, 80, 89]
    res = decide(request(servers, rps, mn=1, mx=4))
    assert res.current_saturation < KNEE_SATURATION
    assert res.action.value == "SCALE_UP" and res.reason == "PREDICTIVE_SURGE"
    assert res.predicted_saturation >= KNEE_SATURATION > res.current_saturation


def test_knee_without_paused_servers_holds_at_max_capacity():
    servers = [server(i, history=steady(50, 200, 30), current=sample(50, 200, 30), baseline=40) for i in (1, 2)]
    res = decide(request(servers, [100.0] * 12, mn=1, mx=2))
    assert res.action.value == "HOLD" and res.reason == "AT_MAX_CAPACITY"


# ---------------------------------------------------------------- scenario 2b: struggling servers below the knee

def two_active_three_paused(statuses=("HEALTHY", "HEALTHY"), current=None, hist=None, baseline=30):
    servers = [server(i, status=st, history=hist or steady(20, 35, 1), current=current or sample(20, 35, 1),
                      baseline=baseline) for i, st in zip((1, 2), statuses)]
    return servers + [server(i, status="PAUSED", score=0.0) for i in (3, 4, 5)]


def test_degraded_server_wakes_one_paused_server_below_the_knee():
    res = decide(request(two_active_three_paused(("HEALTHY", "DEGRADED")), [30.0] * 12, mn=1, mx=5))
    assert res.current_saturation < KNEE_SATURATION       # pool average alone would HOLD
    assert res.action.value == "SCALE_UP" and res.reason == "DEGRADED_SERVER_SCALE_UP"
    assert [u.int for u in res.target_server_ids] == [3]  # one step at a time
    assert res.desired_active_servers == 3
    assert "Server-2" in res.explanation


def test_degraded_server_respects_max_and_blocks_scale_down():
    at_max = decide(request(two_active_three_paused(("HEALTHY", "DEGRADED")), [30.0] * 12, mn=1, mx=2))
    assert at_max.action.value == "HOLD"
    # Idle enough to shrink, but never while a server is struggling.
    servers = low_load_pool([1, 2, 3])
    servers[2]["status"] = "DEGRADED"
    assert decide(request(servers, [6.0] * 12, mn=1, mx=5)).action.value == "HOLD"
    assert decide(request(low_load_pool([1, 2, 3]), [6.0] * 12, mn=1, mx=5)).action.value == "SCALE_DOWN"


def test_lightweight_container_latency_spike_counts_as_saturation():
    # CPU/RAM barely move, but latency is 3x its baseline with requests piling up: the queue is saturated.
    row = build_row(Metrics(cpu_usage=12, memory_usage=20, response_time_ms=105, active_requests=9,
                            error_rate=0), 35)
    assert row.saturation() >= KNEE_SATURATION
    servers = two_active_three_paused(current=sample(12, 105, 9, mem=20), hist=steady(12, 100, 9, mem=20),
                                      baseline=35)
    res = decide(request(servers, [40.0] * 12, mn=1, mx=5))
    assert res.action.value == "SCALE_UP"
    assert res.current_saturation >= KNEE_SATURATION


def test_millisecond_jitter_is_not_queueing():
    # A 3 ms service answering in 7 ms is not a 2x queue: inflation is measured against MIN_SERVICE_MS.
    assert build_row(Metrics(response_time_ms=7), 3).rho == pytest.approx(0.0)
    assert build_row(Metrics(response_time_ms=100), 3).rho == pytest.approx(0.75)


def test_hot_or_erroring_server_under_load_wakes_capacity():
    hot = two_active_three_paused()
    hot[1]["metrics"] = sample(25, 80, 3)             # one server at 2.7x latency, the other fine
    hot[1]["history"] = steady(25, 80, 3)
    res = decide(request(hot, [30.0] * 12, mn=1, mx=5))
    assert res.current_saturation < KNEE_SATURATION
    assert res.action.value == "SCALE_UP" and res.reason == "SERVER_STRESS_SCALE_UP"

    erroring = two_active_three_paused()
    erroring[0]["metrics"] = sample(20, 35, 1, err=0.08)
    res = decide(request(erroring, [30.0] * 12, mn=1, mx=5))
    assert res.action.value == "SCALE_UP" and res.reason == "SERVER_STRESS_SCALE_UP"
    # No traffic: an erroring idle server is not a capacity problem.
    assert decide(request(erroring, [0.0] * 12, mn=1, mx=5)).action.value != "SCALE_UP"


# ---------------------------------------------------------------- scenario 3: scheduled event pre-warm

def sale(start_in_min, end_in_min=120, pre_warm=15, target=5, mult=3.0):
    return {"event_name": "Seasonal Sale", "start_time": (NOW + timedelta(minutes=start_in_min)).isoformat(),
            "end_time": (NOW + timedelta(minutes=end_in_min)).isoformat(), "pre_warm_minutes": pre_warm,
            "target_min_servers": target, "expected_traffic_multiplier": mult}


def test_pre_warms_paused_servers_before_a_seasonal_sale():
    servers = low_load_pool([1, 2], paused_ids=[3, 4, 5])
    res = decide(request(servers, [6.0] * 12, mn=2, mx=5, events=[sale(start_in_min=10, target=4)]))
    assert res.action.value == "SCALE_UP"
    assert res.reason == "PREDICTIVE_SCHEDULED_EVENT"
    assert [u.int for u in res.target_server_ids] == [3, 4]
    assert res.active_event == "Seasonal Sale"
    assert res.predicted_rps == pytest.approx(18.0, rel=0.1)  # x3 multiplier
    assert res.confidence >= 0.9


def test_no_pre_warm_outside_the_window_and_floor_blocks_scale_down_during_it():
    servers = low_load_pool([1, 2, 3, 4, 5])
    far = decide(request(servers, [6.0] * 12, mn=2, mx=5, events=[sale(start_in_min=60, target=5)]))
    assert far.action.value == "SCALE_DOWN"  # sale is an hour away: nothing to protect yet
    near = decide(request(servers, [6.0] * 12, mn=2, mx=5, events=[sale(start_in_min=5, target=5)]))
    assert near.action.value == "HOLD"       # inside pre-warm: the event floor holds all 5
    ended = decide(request(servers, [6.0] * 12, mn=2, mx=5, events=[sale(-120, end_in_min=-1, target=5)]))
    assert ended.action.value == "SCALE_DOWN"


# ---------------------------------------------------------------- policy + API

def test_policy_minimum_wakes_paused_servers():
    servers = low_load_pool([1], paused_ids=[2, 3])
    res = decide(request(servers, [3.0] * 12, mn=2, mx=5))
    assert res.action.value == "SCALE_UP" and res.reason == "POLICY_MIN_ACTIVE_SERVERS"
    assert [u.int for u in res.target_server_ids] == [2]


def test_draining_and_down_servers_are_not_capacity():
    servers = low_load_pool([1, 2, 3]) + [server(4, status="DRAINING", score=0.0),
                                         server(5, status="CIRCUIT_OPEN", score=0.0)]
    res = decide(request(servers, [6.0] * 12, mn=2, mx=5))
    assert res.active_servers == 3
    assert res.action.value == "HOLD"  # one drain at a time


def test_topology_change_hides_the_step_caused_by_our_own_scale_down():
    # Before the scale-down 2 minutes ago the same servers carried less: a naive trend would see a "surge".
    old = [sample(10, 31, 0, ago=150 + 5 * k) for k in range(6)]
    new = [sample(22, 33, 1, ago=5 * (6 - k)) for k in range(6)]
    servers = [server(i, history=old[::-1] + new, current=sample(22, 33, 1), baseline=30) for i in (1, 2, 3)]
    res = decide(request(servers, [6.0] * 24, mn=2, mx=5,
                         topology_changed_at=(NOW - timedelta(seconds=60)).isoformat()))
    assert res.action.value in ("HOLD", "SCALE_DOWN")


def test_predict_scale_endpoint_contract():
    body = request(low_load_pool([1, 2, 3, 4, 5]), [6.0] * 12, mn=3, mx=5).model_dump(mode="json")
    r = client.post("/predict-scale", json=body)
    assert r.status_code == 200, r.text
    data = r.json()
    for key in ("action", "targetServerIds", "currentSaturation", "predictedSaturation", "predictedRps",
                "confidence", "reason", "modelVersion", "desiredActiveServers", "servers"):
        assert key in data
    assert data["action"] == "SCALE_DOWN"
    assert data["servers"][0]["serverId"] == sid(1)
    assert 0 <= data["confidence"] <= 1


def test_predict_scale_validation():
    r = client.post("/predict-scale", json={"servers": []})
    assert r.status_code == 422


def test_score_accepts_lifecycle_states():
    r = client.post("/score", json={
        "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d", "website_id": sid(999),
        "servers": [server(1, current=sample(20, 40, 1)), server(2, status="PAUSED", score=0.0),
                    server(3, status="DRAINING", score=10.0)]})
    assert r.status_code == 200, r.text
    scores = {s["server_id"]: s for s in r.json()["scores"]}
    assert scores[sid(2)]["score"] == 0 and scores[sid(2)]["weight"] == 0
    assert scores[sid(3)]["score"] == 0 and scores[sid(1)]["weight"] == pytest.approx(1.0)
