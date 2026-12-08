"""Unit tests for the multi-factor scorer."""
from uuid import uuid4

import pytest

from app.schemas import Metrics, ServerSnapshot, ServerStatus
from app.scorer import evaluate, score_all, softmax_weights


def snap(status="HEALTHY", failures=0, history=None, **metrics) -> ServerSnapshot:
    m = dict(cpu_usage=30.0, memory_usage=40.0, response_time_ms=80.0, active_requests=10, error_rate=0.0)
    m.update(metrics)
    return ServerSnapshot(server_id=uuid4(), server_name="s", status=status, consecutive_failures=failures,
                          current_score=50.0, metrics=Metrics(**m),
                          history=[Metrics(**h) for h in (history or [])])


# (a) trade-offs -----------------------------------------------------------------------------------

def test_moderate_cpu_fast_latency_beats_low_cpu_slow_latency():
    idle_but_slow = snap(cpu_usage=10, response_time_ms=1500)
    busy_but_fast = snap(cpu_usage=55, response_time_ms=60)
    assert evaluate(busy_but_fast).score > evaluate(idle_but_slow).score * 3


def test_lower_cpu_wins_when_latency_is_equal():
    assert evaluate(snap(cpu_usage=20)).score > evaluate(snap(cpu_usage=60)).score


def test_latency_2000ms_drops_score_sharply_vs_50_to_100ms():
    fast = evaluate(snap(response_time_ms=50)).score
    ok = evaluate(snap(response_time_ms=100)).score
    slow = evaluate(snap(response_time_ms=2000)).score
    assert fast >= ok > 70
    assert slow < 10
    assert "high latency" in evaluate(snap(response_time_ms=2000)).reason


def test_error_rate_is_penalized():
    assert evaluate(snap(error_rate=0.0)).score > evaluate(snap(error_rate=0.05)).score \
        > evaluate(snap(error_rate=0.3)).score
    assert evaluate(snap(error_rate=0.2)).status == ServerStatus.DEGRADED


# (b) overload ------------------------------------------------------------------------------------

def test_cpu_over_90_is_heavily_penalized_even_with_low_latency():
    normal = evaluate(snap(cpu_usage=50, response_time_ms=40))
    overloaded = evaluate(snap(cpu_usage=95, response_time_ms=20))
    assert overloaded.score < 10
    assert overloaded.score < normal.score / 8
    assert overloaded.status == ServerStatus.DEGRADED
    assert "saturation" in overloaded.reason


def test_overload_decay_is_steep_above_85_percent():
    s80, s85, s90, s95 = (evaluate(snap(cpu_usage=c)).score for c in (80, 85, 90, 95))
    assert s80 - s85 < 5                    # gentle below the threshold
    assert s90 < s85 * 0.3 and s95 < s90 * 0.3   # exponential above it


def test_memory_saturation_also_penalized():
    assert evaluate(snap(memory_usage=96)).score < evaluate(snap(memory_usage=50)).score / 8


def test_overloaded_server_gets_negligible_weight():
    scores = score_all([snap(cpu_usage=30), snap(cpu_usage=96)])
    assert scores[0].weight > 0.95
    assert scores[1].weight < 0.05


# (c) DOWN / CIRCUIT_OPEN -------------------------------------------------------------------------

@pytest.mark.parametrize("status", ["DOWN", "CIRCUIT_OPEN"])
def test_unroutable_server_gets_zero_score_and_weight(status):
    scores = score_all([snap(), snap(status=status, cpu_usage=1, response_time_ms=1), snap(cpu_usage=60)])
    assert scores[1].score == 0.0
    assert scores[1].weight == 0.0
    assert scores[1].recommended_status.value == status
    assert sum(s.weight for s in scores) == pytest.approx(1.0, abs=1e-4)


def test_all_servers_down_gives_all_zero_weights():
    scores = score_all([snap(status="DOWN"), snap(status="CIRCUIT_OPEN")])
    assert [s.weight for s in scores] == [0.0, 0.0]


# weights / misc ----------------------------------------------------------------------------------

def test_weights_are_normalized_and_ordered_by_score():
    scores = score_all([snap(cpu_usage=20), snap(cpu_usage=50), snap(cpu_usage=80)])
    weights = [s.weight for s in scores]
    assert sum(weights) == pytest.approx(1.0, abs=1e-4)
    assert weights[0] > weights[1] > weights[2] > 0
    assert all(0.0 <= w <= 1.0 for w in weights)


def test_softmax_handles_unroutable_markers():
    assert softmax_weights([None, None]) == [0.0, 0.0]
    assert softmax_weights([50.0, None]) == [1.0, 0.0]


def test_consecutive_failures_reduce_score_and_mark_degraded():
    clean, flaky = evaluate(snap()), evaluate(snap(failures=2))
    assert flaky.score < clean.score
    assert flaky.status == ServerStatus.DEGRADED


def test_missing_metrics_decay_current_score():
    s = ServerSnapshot(server_id=uuid4(), server_name="s", status="HEALTHY", current_score=90.0)
    assert evaluate(s).score == pytest.approx(82.0)


def test_latency_spike_against_history_is_penalized():
    steady = [dict(response_time_ms=80, cpu_usage=30)] * 5
    calm = evaluate(snap(response_time_ms=90, history=steady))
    spike = evaluate(snap(response_time_ms=400, history=steady))
    no_history = evaluate(snap(response_time_ms=400))
    assert spike.score < no_history.score
    assert "latency spike" in spike.reason
    assert "spike" not in calm.reason


def test_cpu_ramp_against_history_is_penalized():
    history = [dict(cpu_usage=20)] * 4
    assert evaluate(snap(cpu_usage=60, history=history)).score < evaluate(snap(cpu_usage=60)).score


def test_scores_are_deterministic_and_bounded():
    s = snap(cpu_usage=100, memory_usage=100, response_time_ms=10_000, error_rate=1.0, active_requests=10_000)
    assert evaluate(s).score == evaluate(s).score
    assert 0.0 <= evaluate(s).score <= 100.0
