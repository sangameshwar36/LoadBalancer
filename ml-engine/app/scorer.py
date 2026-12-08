"""Multi-factor server efficiency scorer (CONTRACTS.md §2).

score = 100 * base * overload_penalty * latency_penalty * error_penalty * failure_penalty * trend_penalty

* ``base``      weighted mean of normalized "headroom" features in [0, 1]
                (CPU, memory, latency, error rate, in-flight requests).
* penalties     multiplicative, so a single saturated resource drags the whole score down
                no matter how good the other features are:
                - overload: exponential decay above 85 % CPU / memory (95 % CPU -> x0.05)
                - latency:  quadratic decay above 500 ms (2 000 ms -> x0.10)
                - errors:   (1 - error_rate)^3
                - failures: 0.85 ^ consecutive_failures
                - trend:    latency spikes / CPU ramps versus the recent history (if supplied)
* weights       softmax over the scores of routable servers (temperature 12 points), so a
                10-point score gap is ~2.3x the traffic. DOWN / CIRCUIT_OPEN get score 0 and weight 0.

Everything is deterministic and dependency-free; the trained model of a later prompt keeps this I/O.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from statistics import mean, median
from typing import Optional

from .schemas import Metrics, ServerScore, ServerSnapshot, ServerStatus

MODEL_VERSION = "multifactor-0.2"

# Feature weights of the base score (sum to 1).
W_CPU, W_MEM, W_LATENCY, W_ERRORS, W_ACTIVE = 0.30, 0.15, 0.30, 0.15, 0.10

SATURATION_THRESHOLD = 85.0     # % CPU / memory where exponential overload decay starts
SATURATION_DECAY = 0.30         # per percentage point above the threshold
LATENCY_SCALE_MS = 250.0        # latency at which the latency feature is 0.5
LATENCY_PENALTY_START_MS = 500.0
ACTIVE_SCALE = 100.0            # in-flight requests at which the activity feature is 0.5
FAILURE_DECAY = 0.85
SOFTMAX_TEMPERATURE = 12.0
DEGRADED_SCORE = 30.0

UNROUTABLE = (ServerStatus.DOWN, ServerStatus.CIRCUIT_OPEN, ServerStatus.DRAINING, ServerStatus.PAUSED)

# Neutral assumptions when a metric is missing (null = unknown, not zero).
_DEFAULTS = dict(cpu=50.0, mem=50.0, latency=200.0, active=0, error=0.0)


@dataclass
class Evaluation:
    score: float
    status: ServerStatus
    reasons: list[str] = field(default_factory=list)

    @property
    def reason(self) -> str:
        return "; ".join(self.reasons) if self.reasons else "nominal"


def _clamp(v: float, lo: float = 0.0, hi: float = 100.0) -> float:
    return max(lo, min(hi, v))


def _or(v, default):
    return default if v is None else v


# ---------------------------------------------------------------- features (each in [0, 1], 1 = best)

def headroom(utilization_pct: float) -> float:
    return 1.0 - _clamp(utilization_pct) / 100.0


def latency_feature(ms: float) -> float:
    return 1.0 / (1.0 + (max(ms, 0.0) / LATENCY_SCALE_MS) ** 2)


def error_feature(rate: float) -> float:
    return math.exp(-10.0 * _clamp(rate, 0.0, 1.0))


def activity_feature(active: int) -> float:
    return 1.0 / (1.0 + max(active, 0) / ACTIVE_SCALE)


# ---------------------------------------------------------------- penalties (multipliers in (0, 1])

def overload_penalty(cpu: float, mem: float) -> float:
    excess = max(0.0, cpu - SATURATION_THRESHOLD) + max(0.0, mem - SATURATION_THRESHOLD)
    return math.exp(-SATURATION_DECAY * excess)


def latency_penalty(ms: float) -> float:
    over = max(0.0, ms - LATENCY_PENALTY_START_MS) / LATENCY_PENALTY_START_MS
    return 1.0 / (1.0 + over ** 2)


def error_penalty(rate: float) -> float:
    return (1.0 - _clamp(rate, 0.0, 1.0)) ** 3


def failure_penalty(consecutive_failures: int) -> float:
    return FAILURE_DECAY ** max(consecutive_failures, 0)


def trend_penalty(current: Metrics, history: list[Metrics]) -> tuple[float, list[str]]:
    """Lightweight anomaly/trend awareness: latency spikes and CPU ramps against recent samples."""
    if len(history) < 3:
        return 1.0, []
    factor, reasons = 1.0, []

    past_latency = [h.response_time_ms for h in history if h.response_time_ms is not None]
    if current.response_time_ms is not None and len(past_latency) >= 3:
        baseline = max(median(past_latency), 1.0)
        ratio = current.response_time_ms / baseline
        if ratio > 1.5:
            factor *= max(0.6, 1.0 - 0.15 * (ratio - 1.5))
            reasons.append(f"latency spike x{ratio:.1f} vs recent median")

    past_cpu = [h.cpu_usage for h in history if h.cpu_usage is not None]
    if current.cpu_usage is not None and len(past_cpu) >= 3:
        rise = current.cpu_usage - mean(past_cpu)
        if rise > 15.0:
            factor *= max(0.7, 1.0 - 0.01 * (rise - 15.0) - 0.05)
            reasons.append(f"cpu rising +{rise:.0f} pts vs recent mean")

    return factor, reasons


# ---------------------------------------------------------------- scoring

def evaluate(server: ServerSnapshot) -> Evaluation:
    if server.status in UNROUTABLE:
        return Evaluation(0.0, server.status, [f"server is {server.status.value}"])

    if server.metrics is None:
        # No fresh sample: keep the gateway's view, decayed toward neutral and by failures.
        decayed = (0.8 * server.current_score + 0.2 * 50.0) * failure_penalty(server.consecutive_failures)
        score = round(_clamp(decayed), 2)
        return Evaluation(score, _status_for(score, None, server), ["no metrics; decayed current score"])

    m = server.metrics
    cpu, mem = _or(m.cpu_usage, _DEFAULTS["cpu"]), _or(m.memory_usage, _DEFAULTS["mem"])
    latency = _or(m.response_time_ms, _DEFAULTS["latency"])
    active, err = _or(m.active_requests, _DEFAULTS["active"]), _or(m.error_rate, _DEFAULTS["error"])

    base = (W_CPU * headroom(cpu) + W_MEM * headroom(mem) + W_LATENCY * latency_feature(latency)
            + W_ERRORS * error_feature(err) + W_ACTIVE * activity_feature(active))

    reasons: list[str] = []
    over = overload_penalty(cpu, mem)
    if over < 1.0:
        reasons.append(f"resource saturation (cpu {cpu:.0f}%, mem {mem:.0f}%)")
    lat_p = latency_penalty(latency)
    if lat_p < 1.0:
        reasons.append(f"high latency {latency:.0f} ms")
    err_p = error_penalty(err)
    if err > 0.05:
        reasons.append(f"error rate {err:.1%}")
    fail_p = failure_penalty(server.consecutive_failures)
    if server.consecutive_failures:
        reasons.append(f"{server.consecutive_failures} consecutive health failures")
    trend_p, trend_reasons = trend_penalty(m, server.history)
    reasons.extend(trend_reasons)

    score = round(_clamp(100.0 * base * over * lat_p * err_p * fail_p * trend_p), 2)
    return Evaluation(score, _status_for(score, m, server), reasons)


def _status_for(score: float, m: Optional[Metrics], server: ServerSnapshot) -> ServerStatus:
    # Never recommends DOWN/CIRCUIT_OPEN for a reachable server: health checks own those states.
    degraded = (score < DEGRADED_SCORE
                or server.consecutive_failures > 0
                or (m is not None and (m.error_rate or 0.0) >= 0.10)
                or (m is not None and (m.cpu_usage or 0.0) >= 90.0))
    return ServerStatus.DEGRADED if degraded else ServerStatus.HEALTHY


def softmax_weights(scores: list[Optional[float]]) -> list[float]:
    """Softmax over routable scores; ``None`` marks an unroutable server (weight 0)."""
    routable = [s for s in scores if s is not None]
    if not routable:
        return [0.0] * len(scores)
    top = max(routable)
    exps = [None if s is None else math.exp((s - top) / SOFTMAX_TEMPERATURE) for s in scores]
    total = sum(e for e in exps if e is not None)
    return [0.0 if e is None else round(e / total, 6) for e in exps]


def score_all(servers: list[ServerSnapshot]) -> list[ServerScore]:
    evaluations = [evaluate(s) for s in servers]
    weights = softmax_weights([None if s.status in UNROUTABLE else e.score
                               for s, e in zip(servers, evaluations)])
    return [ServerScore(server_id=s.server_id, score=e.score, weight=w,
                        recommended_status=e.status, reason=e.reason)
            for s, e, w in zip(servers, evaluations, weights)]
