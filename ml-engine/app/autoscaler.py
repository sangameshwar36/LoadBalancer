"""Predictive & reactive autoscaler: Multi-Metric Saturation Matrix + Holt headroom forecaster (CONTRACTS.md §7).

No single-metric "scale up at 85 % CPU" rules. Every decision comes from one continuous model:

1. **Saturation matrix** ``M`` (N x 5), one row per active server, every column a utilization-like pressure in
   [0, 1] (1 = saturated):

   ============  ==========================================================================================
   cpu           ``cpu / 100`` (load-proportional)
   memory        ``(mem / 100) ** 3``: memory only bites close to full, so it barely moves the index at 40 %
   latency       ``1 - baseline / latency``: the utilization an M/M/1 queue needs to inflate its unloaded
                 service time (``baseline``) to the observed latency. 1x -> 0, 2x -> 0.5, 4x -> 0.75
   concurrency   ``active / (active + 8)``: in-flight requests piling up (Little's law) even at low CPU
   errors        ``1 - exp(-8 * error_rate)``
   ============  ==========================================================================================

2. **Effective Saturation Index** ``L_i`` = weighted power mean (p = 2) of the row, so one saturated column drags
   the index up more than an average would, plus a latency-acceleration term (inflation growing versus the
   server's previous samples, weighted by how inflated it already is). The index never sits below the server's
   direct *queueing pressure* ``max(latency, concurrency)``: those two columns measure saturation themselves, so a
   lightweight container whose CPU/RAM stay low but whose latency has doubled (``rho = 0.5``) or which has 8+
   requests in flight is at the knee, not diluted to "30 % saturated" by its idle resource columns. Latency
   inflation under ``MIN_SERVICE_MS`` of absolute delay is treated as noise (a 3 ms service jittering to 6 ms is
   not a 2x queue). Pool saturation is the mean of ``L_i``; ``peak`` is the worst ``L_i`` (pool tail).

3. **Latency knee** from queueing theory instead of resource percentages: response time grows as
   ``1 / (1 - L)``. The *comfort* regime is inflation <= 1.25x (``L <= 0.2``, still linear); the *knee* is
   inflation >= 2x (``L >= 0.5``), where each extra unit of load costs more latency than the last. The measured
   **marginal latency sensitivity** (elasticity ``d ln latency / d ln rps-per-server``) detects the knee
   directly: elasticity >= 1 means latency is growing faster than load.

4. **Holt's double exponential smoothing** (damped trend) forecasts RPS and composite saturation over the
   lookahead. Predicted saturation is the larger of the saturation forecast and the matrix re-evaluated at the
   forecast load (``project``: load-proportional columns scaled, latency re-derived through the queueing model).

Decisions, in priority order: policy bounds, scheduled-event pre-warm, knee / predictive surge scale-up, struggling
server scale-up (a DEGRADED active server, or under load one server at the knee or erroring), counterfactual
scale-down (never while a server is struggling), else HOLD. The counterfactual re-evaluates the matrix with the load of N servers spread
over N - 1: the latency part (latency, concurrency, errors) must stay in the comfort regime and the whole index below
the sizing target (inflation 1.6x, ``L = 0.375``), so a server with a high *idle* CPU floor can still be released while
one that is genuinely busy cannot. Scale-down also needs ~30 s of demand history and a flat or falling trend.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from statistics import mean, pstdev
from typing import Optional, Sequence

from .schemas import (Metrics, PredictScaleRequest, PredictScaleResponse, ScaleAction, ScaleServer,
                      ScheduledEvent, ServerSaturation, ServerStatus)

MODEL_VERSION = "saturation-matrix-holt-1.0"

ACTIVE = (ServerStatus.HEALTHY, ServerStatus.DEGRADED)

# Feature columns of M and their weights in the power mean (sum to 1).
COLUMNS = ("cpu", "memory", "latency", "concurrency", "errors")
WEIGHTS = (0.30, 0.10, 0.30, 0.20, 0.10)
POWER = 2.0
QUEUEING_COLUMNS = (2, 3, 4)    # latency, concurrency, errors
CONCURRENCY_HALF = 8.0          # in-flight requests at which the concurrency pressure is 0.5
ACCEL_GAIN = 0.15               # weight of latency acceleration in L_i
MAX_RHO = 0.99                  # queueing utilization cap (latency -> infinity at 1)
MIN_SERVICE_MS = 25.0           # latency baselines below this are jitter-prone: inflation is measured against it
ERROR_SPIKE = 0.05              # error rate on one active server that counts as struggling under load
MIN_STRESS_RPS = 0.5            # "under load": below this request rate a hot/erroring server is not a capacity issue


def _inflation_to_saturation(inflation: float) -> float:
    """Saturation at which an M/M/1 queue inflates latency by ``inflation`` (T = S / (1 - rho))."""
    return 1.0 - 1.0 / inflation


COMFORT_SATURATION = _inflation_to_saturation(1.25)   # 0.20: linear, low-latency regime
KNEE_SATURATION = _inflation_to_saturation(2.0)       # 0.50: marginal latency cost exceeds marginal throughput
TARGET_SATURATION = _inflation_to_saturation(1.6)     # 0.375: sizing setpoint between the two (hysteresis band)
ELASTICITY_KNEE = 1.0                                 # latency growing faster than load
MIN_RPS_SAMPLES_FOR_SCALE_DOWN = 6                    # never shrink on less than ~30 s of demand history

# Holt (damped trend) parameters for 5 s samples.
HOLT_ALPHA, HOLT_BETA, HOLT_PHI = 0.5, 0.3, 0.9

_DEFAULTS = dict(cpu=50.0, mem=50.0, active=0, error=0.0)


def _clamp(v: float, lo: float = 0.0, hi: float = 1.0) -> float:
    return max(lo, min(hi, v))


# ================================================================ Holt's double exponential smoothing

@dataclass
class HoltFit:
    level: float
    trend: float
    residual_std: float
    mape: Optional[float]
    points: int

    def forecast(self, steps: float) -> float:
        """Damped-trend forecast ``steps`` ahead: level + (phi + phi^2 + ... + phi^h) * trend."""
        h = max(0.0, steps)
        damp = HOLT_PHI * (1 - HOLT_PHI ** h) / (1 - HOLT_PHI) if h > 0 else 0.0
        return self.level + damp * self.trend

    def growth(self, steps: float) -> float:
        return self.forecast(steps) - self.level


def holt(series: Sequence[float], alpha: float = HOLT_ALPHA, beta: float = HOLT_BETA) -> Optional[HoltFit]:
    """Fits Holt's linear (damped) trend model; ``None`` for an empty series."""
    xs = [float(x) for x in series if x is not None and math.isfinite(x)]
    if not xs:
        return None
    if len(xs) == 1:
        return HoltFit(xs[0], 0.0, 0.0, None, 1)
    level, trend = xs[0], xs[1] - xs[0]
    errors: list[float] = []
    pct: list[float] = []
    for x in xs[1:]:
        predicted = level + HOLT_PHI * trend
        errors.append(x - predicted)
        if abs(x) > 1e-9:
            pct.append(abs(x - predicted) / abs(x))
        prev_level = level
        level = alpha * x + (1 - alpha) * (level + HOLT_PHI * trend)
        trend = beta * (level - prev_level) + (1 - beta) * HOLT_PHI * trend
    resid = pstdev(errors) if len(errors) > 1 else abs(errors[0])
    return HoltFit(level, trend, resid, mean(pct) if pct else None, len(xs))


# ================================================================ saturation matrix

@dataclass
class Row:
    """One server's matrix row plus what ``project`` needs to re-evaluate it at another load."""
    cpu: float          # 0..1
    memory: float       # 0..1 (already cubed)
    rho: float          # latency-implied utilization 0..MAX_RHO
    active: float       # in-flight requests
    errors: float       # 0..1
    accel: float = 0.0  # latency acceleration 0..1

    def features(self) -> tuple[float, float, float, float, float]:
        conc = self.active / (self.active + CONCURRENCY_HALF)
        return self.cpu, self.memory, self.rho, conc, self.errors

    def pressure(self) -> float:
        """Direct queueing evidence: latency-implied utilization or in-flight pile-up, whichever is worse."""
        return max(self.rho, self.features()[3])

    def saturation(self) -> float:
        f = self.features()
        pm = (sum(w * (x ** POWER) for w, x in zip(WEIGHTS, f)) / sum(WEIGHTS)) ** (1.0 / POWER)
        return _clamp(max(pm + ACCEL_GAIN * self.accel * self.rho, self.pressure()))

    def queueing_saturation(self) -> float:
        """The latency-regime part of the index (latency, concurrency, errors): what decides whether response
        times are still in the linear regime. Resource columns only matter near their ceiling."""
        f = self.features()
        cols = [(WEIGHTS[i], f[i]) for i in QUEUEING_COLUMNS]
        pm = (sum(w * (x ** POWER) for w, x in cols) / sum(w for w, _ in cols)) ** (1.0 / POWER)
        return _clamp(max(pm + ACCEL_GAIN * self.accel * self.rho, self.pressure()))

    def scaled(self, load_factor: float) -> "Row":
        """The same server carrying ``load_factor`` x its current load (counterfactual / forecast)."""
        k = max(0.0, load_factor)
        rho = min(MAX_RHO, self.rho * k)
        # Little's law: in-flight = arrival rate x latency, latency ~ 1 / (1 - rho).
        active = self.active * k * (1 - self.rho) / (1 - rho) if self.active else 0.0
        return Row(cpu=_clamp(self.cpu * k), memory=self.memory, rho=rho, active=active, errors=self.errors,
                   accel=self.accel if k >= 1 else 0.0)


def _latency_baseline(server: ScaleServer, samples: list[Metrics]) -> Optional[float]:
    seen = [m.response_time_ms for m in samples if m.response_time_ms is not None and m.response_time_ms > 0]
    if server.baseline_response_time_ms is not None and server.baseline_response_time_ms > 0:
        seen.append(server.baseline_response_time_ms)
    return max(1.0, min(seen)) if seen else None


def _rho(latency: Optional[float], baseline: Optional[float]) -> float:
    if latency is None or baseline is None or latency <= 0:
        return 0.0
    return min(MAX_RHO, max(0.0, 1.0 - max(baseline, MIN_SERVICE_MS) / latency))


def build_row(m: Metrics, baseline: Optional[float], previous: Sequence[Metrics] = ()) -> Row:
    cpu = (m.cpu_usage if m.cpu_usage is not None else _DEFAULTS["cpu"]) / 100.0
    mem = ((m.memory_usage if m.memory_usage is not None else _DEFAULTS["mem"]) / 100.0) ** 3
    active = float(m.active_requests if m.active_requests is not None else _DEFAULTS["active"])
    err = 1.0 - math.exp(-8.0 * (m.error_rate if m.error_rate is not None else _DEFAULTS["error"]))
    rho = _rho(m.response_time_ms, baseline)

    accel = 0.0
    if baseline and m.response_time_ms is not None:
        prev = [p.response_time_ms / baseline for p in previous[-3:] if p.response_time_ms is not None]
        if prev:
            before = mean(prev)
            now = m.response_time_ms / baseline
            accel = _clamp((now - before) / max(before, 1.0))
    return Row(_clamp(cpu), _clamp(mem), rho, active, _clamp(err), accel)


def pool_saturation(rows: Sequence[Row], load_factor: float = 1.0) -> float:
    if not rows:
        return 0.0
    return mean(r.scaled(load_factor).saturation() if load_factor != 1.0 else r.saturation() for r in rows)


def pool_queueing(rows: Sequence[Row], load_factor: float = 1.0) -> float:
    if not rows:
        return 0.0
    return mean(r.scaled(load_factor).queueing_saturation() for r in rows)


def servers_needed(rows: Sequence[Row], active: int, load_factor: float, upper: int) -> int:
    """Smallest pool size that keeps the projected saturation at or below the sizing target."""
    if not rows or active <= 0:
        return max(1, active)
    for n in range(1, max(upper, active) + 1):
        if pool_saturation(rows, load_factor * active / n) <= TARGET_SATURATION:
            return n
    return max(upper, active)


# ================================================================ decision

@dataclass
class Analysis:
    now: datetime
    active: list[ScaleServer]
    paused: list[ScaleServer]
    draining: int
    rows: dict[str, Row]
    per_server: list[ServerSaturation]
    current: float
    predicted: float
    holt_saturation: Optional[float]
    rps_fit: Optional[HoltFit]
    current_rps: float
    predicted_rps: float
    rps_ratio: float
    rps_rising: bool
    rps_falling_or_flat: bool
    saturation_rising: bool
    elasticity: Optional[float]
    concurrency_pressure: float
    steps: float
    confidence: float
    peak: float = 0.0                                   # worst active server's saturation (pool tail)
    peak_error_rate: float = 0.0                        # worst active server's error rate
    degraded: list[ScaleServer] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)


def _aware(t: datetime) -> datetime:
    return t if t.tzinfo else t.replace(tzinfo=timezone.utc)


def _samples_since(history: list[Metrics], since: Optional[datetime]) -> list[Metrics]:
    if since is None:
        return list(history)
    return [h for h in history if h.recorded_at is None or _aware(h.recorded_at) > since]


def analyse(req: PredictScaleRequest) -> Analysis:
    now = _aware(req.now) if req.now else datetime.now(timezone.utc)
    since = _aware(req.topology_changed_at) if req.topology_changed_at else None
    active = [s for s in req.servers if s.status in ACTIVE]
    paused = sorted((s for s in req.servers if s.status == ServerStatus.PAUSED), key=lambda s: s.server_name)
    draining = sum(1 for s in req.servers if s.status == ServerStatus.DRAINING)
    steps = req.lookahead_seconds / req.sample_interval_seconds

    rows: dict[str, Row] = {}
    series_by_server: list[list[float]] = []
    per_server: list[ServerSaturation] = []
    for s in req.servers:
        if s.status not in ACTIVE:
            per_server.append(ServerSaturation(server_id=s.server_id, server_name=s.server_name, status=s.status))
            continue
        hist = _samples_since(s.history, since)
        baseline = _latency_baseline(s, s.history + ([s.metrics] if s.metrics else []))
        current = s.metrics or (hist[-1] if hist else None)
        if current is not None:
            row = build_row(current, baseline, hist[:-1] if hist and hist[-1] is current else hist)
            rows[str(s.server_id)] = row
            sat = row.saturation()
            per_server.append(ServerSaturation(
                server_id=s.server_id, server_name=s.server_name, status=s.status, saturation=round(sat, 4),
                components={k: round(v, 4) for k, v in zip(COLUMNS, row.features())}))
        else:
            per_server.append(ServerSaturation(server_id=s.server_id, server_name=s.server_name, status=s.status))
        series_by_server.append([build_row(h, baseline, hist[:i]).saturation() for i, h in enumerate(hist)])

    row_list = list(rows.values())
    current_sat = pool_saturation(row_list)

    # Composite pool saturation series (servers aligned on their newest sample) since the last topology change,
    # so the jump caused by our own scale-down/up is not mistaken for a demand trend.
    depth = max((len(x) for x in series_by_server), default=0)
    pool_series: list[float] = []
    for back in range(depth, 0, -1):
        vals = [x[-back] for x in series_by_server if len(x) >= back]
        if vals:
            pool_series.append(mean(vals))
    pool_series.append(current_sat)
    sat_fit = holt(pool_series) if len(pool_series) >= 3 else None
    holt_sat = _clamp(sat_fit.forecast(steps)) if sat_fit else None
    sat_noise = max(0.02, sat_fit.residual_std) if sat_fit else 0.02
    saturation_rising = bool(sat_fit and sat_fit.growth(steps) > sat_noise)

    rps = [max(0.0, x) for x in req.rps_history if x is not None and math.isfinite(x)]
    rps_fit = holt(rps)
    current_rps = rps[-1] if rps else 0.0
    predicted_rps = max(0.0, rps_fit.forecast(steps)) if rps_fit else current_rps
    rps_level = rps_fit.level if rps_fit else current_rps
    rps_noise = max(0.10 * rps_level, rps_fit.residual_std if rps_fit else 0.0, 0.5)
    growth = rps_fit.growth(steps) if rps_fit else 0.0
    rps_rising = growth > rps_noise
    rps_falling_or_flat = growth <= rps_noise
    rps_ratio = _clamp(predicted_rps / rps_level, 0.25, 4.0) if rps_level > 0.5 else 1.0

    projected = pool_saturation(row_list, rps_ratio) if row_list else 0.0
    predicted = max(projected, holt_sat if holt_sat is not None else 0.0)

    # Marginal latency sensitivity: elasticity of pool latency w.r.t. per-server load.
    elasticity = _elasticity(rps, req.servers, since, len(active))
    conc = mean(r.features()[3] for r in row_list) if row_list else 0.0

    data = 0.5 * min(1.0, len(rps) / 12.0) + 0.5 * min(1.0, len(pool_series) / 6.0)
    fit = 1.0 / (1.0 + rps_fit.mape) if rps_fit and rps_fit.mape is not None else 0.7
    confidence = round(_clamp(0.4 + 0.55 * data * fit), 2)

    peak = max((r.saturation() for r in row_list), default=0.0)
    peak_err = max((s.metrics.error_rate or 0.0 for s in active if s.metrics is not None), default=0.0)
    degraded = [s for s in active if s.status == ServerStatus.DEGRADED]

    return Analysis(now=now, active=active, paused=paused, draining=draining, rows=rows, per_server=per_server,
                    current=current_sat, predicted=predicted, holt_saturation=holt_sat, rps_fit=rps_fit,
                    current_rps=current_rps, predicted_rps=predicted_rps, rps_ratio=rps_ratio,
                    rps_rising=rps_rising, rps_falling_or_flat=rps_falling_or_flat,
                    saturation_rising=saturation_rising, elasticity=elasticity, concurrency_pressure=conc,
                    steps=steps, confidence=confidence, peak=peak, peak_error_rate=peak_err, degraded=degraded)


def _elasticity(rps: list[float], servers: list[ScaleServer], since: Optional[datetime],
                active: int) -> Optional[float]:
    """OLS slope of ln(pool latency) on ln(rps per server) over the aligned tail of both series."""
    if active <= 0 or len(rps) < 4:
        return None
    lat_hist = [[h.response_time_ms for h in _samples_since(s.history, since)] for s in servers
                if s.status in ACTIVE]
    depth = min([len(x) for x in lat_hist] + [len(rps)]) if lat_hist else 0
    if depth < 4:
        return None
    xs, ys = [], []
    for back in range(depth, 0, -1):
        lats = [x[-back] for x in lat_hist if x[-back] is not None and x[-back] > 0]
        load = rps[-back] / active
        if lats and load > 0:
            xs.append(math.log(load))
            ys.append(math.log(mean(lats)))
    if len(xs) < 4 or pstdev(xs) < 0.05:
        return None  # load barely moved: slope is not identifiable
    mx, my = mean(xs), mean(ys)
    slope = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / sum((x - mx) ** 2 for x in xs)
    return round(max(-1.0, min(10.0, slope)), 3)


def _event_in_window(e: ScheduledEvent, now: datetime) -> tuple[bool, bool]:
    """(in pre-warm window or running, already running)."""
    start, end = _aware(e.start_time), _aware(e.end_time)
    if end <= now:
        return False, False
    return start - timedelta(minutes=e.pre_warm_minutes) <= now, start <= now


def decide(req: PredictScaleRequest) -> PredictScaleResponse:
    a = analyse(req)
    n = len(a.active)
    lo = min(req.min_active_servers, req.max_active_servers)
    hi = max(req.min_active_servers, req.max_active_servers)
    headroom_up = max(0, min(len(a.paused), hi - n))

    # Scheduled events raise the floor while they are pre-warming or running.
    event: Optional[ScheduledEvent] = None
    event_running = False
    for e in sorted(req.scheduled_events, key=lambda e: e.start_time):
        in_window, running = _event_in_window(e, a.now)
        if in_window and (event is None or e.target_min_servers > event.target_min_servers):
            event, event_running = e, running
    floor = max(lo, min(hi, event.target_min_servers)) if event else lo

    predicted_rps = a.predicted_rps
    if event and not event_running:
        predicted_rps *= event.expected_traffic_multiplier

    def respond(action: ScaleAction, targets: list[ScaleServer], reason: str, explanation: str,
                desired: int, confidence: Optional[float] = None) -> PredictScaleResponse:
        return PredictScaleResponse(
            request_id=req.request_id, website_id=req.website_id, model_version=MODEL_VERSION,
            evaluated_at=a.now, action=action, target_server_ids=[t.server_id for t in targets],
            current_saturation=round(a.current, 4), predicted_saturation=round(a.predicted, 4),
            predicted_rps=round(predicted_rps, 2), current_rps=round(a.current_rps, 2),
            confidence=a.confidence if confidence is None else confidence, reason=reason, explanation=explanation,
            active_servers=n, paused_servers=len(a.paused), desired_active_servers=desired,
            latency_elasticity=a.elasticity, knee_saturation=round(KNEE_SATURATION, 4),
            comfort_saturation=round(COMFORT_SATURATION, 4), active_event=event.event_name if event else None,
            servers=a.per_server)

    rows = list(a.rows.values())

    # 0. Policy bounds.
    if n < lo and headroom_up:
        wake = a.paused[:min(headroom_up, lo - n)]
        return respond(ScaleAction.SCALE_UP, wake, "POLICY_MIN_ACTIVE_SERVERS",
                       f"{n} active server(s) is below the minimum of {lo}.", lo, 0.99)
    if n > hi:
        victim = _scale_down_candidate(a)
        if victim:
            return respond(ScaleAction.SCALE_DOWN, [victim], "POLICY_MAX_ACTIVE_SERVERS",
                           f"{n} active server(s) exceeds the maximum of {hi}.", hi, 0.99)

    # 1. Scheduled event pre-warm.
    if event and headroom_up:
        load = a.rps_ratio * (1.0 if event_running else event.expected_traffic_multiplier)
        projected_needed = servers_needed(rows, n, load, hi) if rows else n
        target = min(hi, max(event.target_min_servers, projected_needed))
        if n < target:
            wake = a.paused[:min(headroom_up, target - n)]
            when = "is running" if event_running else (
                f"starts at {_aware(event.start_time).strftime('%H:%M')} UTC (pre-warm {event.pre_warm_minutes} min)")
            return respond(ScaleAction.SCALE_UP, wake, "PREDICTIVE_SCHEDULED_EVENT",
                           f"'{event.event_name}' {when}: expecting x{event.expected_traffic_multiplier:g} traffic, "
                           f"sizing the pool to {target} server(s) (event minimum {event.target_min_servers}, "
                           f"projected need {projected_needed}).", target, max(a.confidence, 0.9))

    # 2. Knee protection: reactive (already in the knee) or predictive (forecast enters it).
    elastic_knee = (a.elasticity is not None and a.elasticity >= ELASTICITY_KNEE
                    and a.current >= COMFORT_SATURATION)
    reactive_knee = bool(rows) and (a.current >= KNEE_SATURATION or a.concurrency_pressure >= KNEE_SATURATION
                                    or elastic_knee)
    predictive = bool(rows) and a.predicted >= KNEE_SATURATION and (a.rps_rising or a.saturation_rising)
    if reactive_knee or predictive:
        needed = servers_needed(rows, n, max(1.0, a.rps_ratio), hi)
        desired = min(hi, max(n + 1, needed))
        detail = _knee_detail(a)
        if headroom_up:
            wake = a.paused[:min(headroom_up, desired - n)]
            if reactive_knee:
                return respond(ScaleAction.SCALE_UP, wake, "SATURATION_KNEE_SCALE_UP",
                               f"Pool is at its latency knee ({detail}); waking {len(wake)} paused server(s).",
                               desired)
            return respond(ScaleAction.SCALE_UP, wake, "PREDICTIVE_SURGE",
                           f"Forecast saturation {a.predicted:.0%} enters the latency knee within "
                           f"{req.lookahead_seconds:g} s (rps {a.current_rps:.1f} -> {a.predicted_rps:.1f}); "
                           f"waking {len(wake)} paused server(s).", desired)
        return respond(ScaleAction.HOLD, [], "AT_MAX_CAPACITY",
                       f"Pool is in or near its latency knee ({detail}) but no paused server can be woken "
                       f"({n} active, max {hi}, {len(a.paused)} paused).", desired)

    # 2b. Struggling servers: wake one paused server per step even though the pool average is below the knee. A
    #     DEGRADED server always counts; a hot (tail at the knee) or erroring server counts while traffic flows.
    struggle = _struggle(a)
    if struggle and headroom_up:
        reason = "DEGRADED_SERVER_SCALE_UP" if a.degraded else "SERVER_STRESS_SCALE_UP"
        return respond(ScaleAction.SCALE_UP, a.paused[:1], reason,
                       f"{struggle} while pool saturation is {a.current:.0%}; waking {a.paused[0].server_name} "
                       f"({n} active, max {hi}).", n + 1)

    # 3. Counterfactual scale-down: re-evaluate the matrix with the load of n servers spread over n - 1.
    #    Latency must stay in the linear regime (queueing part <= comfort) and the whole index, resources
    #    included, below the sizing target, so the pool lands inside the hysteresis band, not at its edge.
    enough_data = len(req.rps_history) >= MIN_RPS_SAMPLES_FOR_SCALE_DOWN
    if (n > floor and a.draining == 0 and rows and enough_data and a.rps_falling_or_flat and not a.saturation_rising
            and not struggle):
        k = max(1.0, a.rps_ratio) * n / (n - 1)
        queueing = pool_queueing(rows, k)
        overall = max(pool_saturation(rows, k), (a.holt_saturation or 0.0) * n / (n - 1))
        if queueing <= COMFORT_SATURATION and overall <= TARGET_SATURATION:
            victim = _scale_down_candidate(a)
            if victim:
                return respond(ScaleAction.SCALE_DOWN, [victim], "EXCESS_CAPACITY_SCALE_DOWN",
                               f"Load is flat or falling (rps {a.current_rps:.1f} -> {a.predicted_rps:.1f}); "
                               f"spreading it over {n - 1} server(s) projects {overall:.0%} saturation with latency "
                               f"still linear (queueing {queueing:.0%} <= {COMFORT_SATURATION:.0%}). "
                               f"Draining {victim.server_name}.", n - 1)

    if not rows:
        return respond(ScaleAction.HOLD, [], "INSUFFICIENT_DATA",
                       "No metrics from the active servers yet.", max(n, floor), min(a.confidence, 0.5))
    why = f"saturation {a.current:.0%} now, {a.predicted:.0%} forecast"
    if n <= floor and n > 0:
        why += f"; at the floor of {floor} server(s)" + (f" for '{event.event_name}'" if event else "")
    return respond(ScaleAction.HOLD, [], "STABLE",
                   f"Pool is between its linear regime and the knee ({why}).", n)


def _struggle(a: Analysis) -> Optional[str]:
    """Why an active server is struggling, or ``None``."""
    if a.degraded:
        names = ", ".join(s.server_name for s in a.degraded)
        return f"{names} {'is' if len(a.degraded) == 1 else 'are'} DEGRADED"
    if a.current_rps < MIN_STRESS_RPS:
        return None
    if a.peak >= KNEE_SATURATION:
        return f"a server is at its latency knee (peak saturation {a.peak:.0%})"
    if a.peak_error_rate >= ERROR_SPIKE:
        return f"a server is failing {a.peak_error_rate:.0%} of requests"
    return None


def _knee_detail(a: Analysis) -> str:
    parts = [f"saturation {a.current:.0%}"]
    if a.elasticity is not None:
        parts.append(f"latency elasticity {a.elasticity:.2f}")
    parts.append(f"concurrency pressure {a.concurrency_pressure:.0%}")
    return ", ".join(parts)


def _scale_down_candidate(a: Analysis) -> Optional[ScaleServer]:
    """Lowest-scored active server; ties go to the more saturated one, then the last by name."""
    if not a.active:
        return None
    sat = {s.server_id: (a.rows[str(s.server_id)].saturation() if str(s.server_id) in a.rows else 1.0)
           for s in a.active}
    lowest = min(s.current_score for s in a.active)
    tied = [s for s in a.active if s.current_score - lowest < 1e-9]
    return max(tied, key=lambda s: (sat[s.server_id], s.server_name))
