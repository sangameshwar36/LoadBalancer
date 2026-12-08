"""Placeholder scorer: a transparent weighted heuristic so the gateway <-> ml-engine wiring
works end to end. It will be replaced by the trained model in a later prompt; the I/O contract stays fixed."""
from .schemas import Metrics, ServerScore, ServerSnapshot, ServerStatus

MODEL_VERSION = "heuristic-stub-0.1"

# Latency above this is treated as "fully bad" for the latency component.
_LATENCY_CEILING_MS = 2000.0
_CONNECTIONS_CEILING = 500


def _clamp(v: float, lo: float = 0.0, hi: float = 100.0) -> float:
    return max(lo, min(hi, v))


def _score_metrics(m: Metrics) -> float:
    cpu = m.cpu_usage if m.cpu_usage is not None else 50.0
    mem = m.memory_usage if m.memory_usage is not None else 50.0
    lat = m.response_time_ms if m.response_time_ms is not None else _LATENCY_CEILING_MS / 4
    act = m.active_requests if m.active_requests is not None else 0
    err = m.error_rate if m.error_rate is not None else 0.0

    headroom = (
        0.30 * (100 - cpu)
        + 0.15 * (100 - mem)
        + 0.25 * (100 * (1 - min(lat, _LATENCY_CEILING_MS) / _LATENCY_CEILING_MS))
        + 0.10 * (100 * (1 - min(act, _CONNECTIONS_CEILING) / _CONNECTIONS_CEILING))
        + 0.20 * (100 * (1 - err))
    )
    return _clamp(headroom)


def score_server(s: ServerSnapshot) -> tuple[float, ServerStatus, str]:
    if s.status in (ServerStatus.DOWN, ServerStatus.CIRCUIT_OPEN):
        return 0.0, s.status, f"server is {s.status.value}"
    if s.metrics is None:
        # No fresh sample: keep the gateway's current score, slightly decayed toward neutral.
        return _clamp(0.8 * s.current_score + 0.2 * 50.0), s.status, "no metrics; decayed current score"

    score = _score_metrics(s.metrics)
    score *= max(0.0, 1.0 - 0.15 * s.consecutive_failures)
    score = round(_clamp(score), 2)

    err = s.metrics.error_rate or 0.0
    # The stub never recommends DOWN/CIRCUIT_OPEN for a reachable server: that is the poller's job.
    status = ServerStatus.DEGRADED if (err >= 0.1 or score < 35) else ServerStatus.HEALTHY
    return score, status, "heuristic"


def score_all(servers: list[ServerSnapshot]) -> list[ServerScore]:
    raw = [(s, *score_server(s)) for s in servers]
    total = sum(score for _, score, _, _ in raw)
    out = []
    for s, score, status, reason in raw:
        weight = round(score / total, 6) if total > 0 else 0.0
        out.append(ServerScore(server_id=s.server_id, score=score, weight=weight,
                               recommended_status=status, reason=reason))
    return out
