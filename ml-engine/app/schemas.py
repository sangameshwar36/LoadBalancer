"""Pydantic models mirroring CONTRACTS.md. Field names are the wire names (snake_case)."""
from datetime import datetime
from enum import Enum
from typing import Optional
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field


class ServerStatus(str, Enum):
    HEALTHY = "HEALTHY"
    DEGRADED = "DEGRADED"
    DOWN = "DOWN"
    CIRCUIT_OPEN = "CIRCUIT_OPEN"
    # v1.4 lifecycle states (autoscaling): never routable, scored 0.
    DRAINING = "DRAINING"
    PAUSED = "PAUSED"


class RoutingStrategy(str, Enum):
    AI_WEIGHTED = "AI_WEIGHTED"
    ROUND_ROBIN = "ROUND_ROBIN"


class Metrics(BaseModel):
    """CONTRACTS.md §1 values as forwarded by the gateway. Every field may be null (metrics unavailable)."""
    model_config = ConfigDict(extra="ignore")

    cpu_usage: Optional[float] = Field(None, ge=0, le=100)
    memory_usage: Optional[float] = Field(None, ge=0, le=100)
    response_time_ms: Optional[float] = Field(None, ge=0)
    active_requests: Optional[int] = Field(None, ge=0)
    error_rate: Optional[float] = Field(None, ge=0, le=1)
    recorded_at: Optional[datetime] = None


class ServerSnapshot(BaseModel):
    model_config = ConfigDict(extra="ignore")

    server_id: UUID
    server_name: str
    status: ServerStatus
    consecutive_failures: int = Field(0, ge=0)
    current_score: float = Field(50.0, ge=0, le=100)
    metrics: Optional[Metrics] = None
    # Optional (contract v1.1, additive): recent RAW samples, oldest first, for trend/anomaly detection.
    history: list[Metrics] = Field(default_factory=list, max_length=50)


class ScoreRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")

    request_id: UUID
    website_id: UUID
    routing_strategy: RoutingStrategy = RoutingStrategy.AI_WEIGHTED
    servers: list[ServerSnapshot] = Field(..., min_length=1, max_length=256)


class ServerScore(BaseModel):
    server_id: UUID
    score: float = Field(..., ge=0, le=100)
    weight: float = Field(..., ge=0, le=1)
    recommended_status: ServerStatus
    reason: Optional[str] = None


class ScoreResponse(BaseModel):
    request_id: UUID
    website_id: UUID
    model_version: str
    scored_at: datetime
    scores: list[ServerScore]


# ---------------------------------------------------------------------------------------------------------------
# POST /predict-scale (CONTRACTS.md §7, v1.4). Request is snake_case like every other contract; the response uses
# the camelCase keys the autoscaling spec asked for (the gateway reads it with matching names).

class ScaleAction(str, Enum):
    SCALE_UP = "SCALE_UP"
    SCALE_DOWN = "SCALE_DOWN"
    HOLD = "HOLD"


class ScaleServer(BaseModel):
    model_config = ConfigDict(extra="ignore")

    server_id: UUID
    server_name: str
    status: ServerStatus
    current_score: float = Field(50.0, ge=0, le=100)
    consecutive_failures: int = Field(0, ge=0)
    metrics: Optional[Metrics] = None
    history: list[Metrics] = Field(default_factory=list, max_length=120)
    # Lowest mean latency this server showed recently (its unloaded service time); improves the latency feature.
    baseline_response_time_ms: Optional[float] = Field(None, ge=0)


class ScheduledEvent(BaseModel):
    model_config = ConfigDict(extra="ignore")

    event_name: str = Field(..., min_length=1, max_length=200)
    start_time: datetime
    end_time: datetime
    pre_warm_minutes: int = Field(15, ge=0, le=7 * 24 * 60)
    target_min_servers: int = Field(1, ge=1, le=256)
    expected_traffic_multiplier: float = Field(1.0, ge=0.1, le=100.0)


class PredictScaleRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")

    request_id: Optional[UUID] = None
    website_id: Optional[UUID] = None
    servers: list[ScaleServer] = Field(..., min_length=1, max_length=256)
    rps_history: list[float] = Field(default_factory=list, max_length=720)
    sample_interval_seconds: float = Field(5.0, gt=0, le=3600)
    lookahead_seconds: float = Field(60.0, gt=0, le=24 * 3600)
    min_active_servers: int = Field(1, ge=1, le=256)
    max_active_servers: int = Field(256, ge=1, le=256)
    scheduled_events: list[ScheduledEvent] = Field(default_factory=list, max_length=100)
    # Last time the active pool changed size: history before it reflects another pool size, so the saturation
    # trend ignores it (RPS, which measures demand, is used in full).
    topology_changed_at: Optional[datetime] = None
    # Evaluation time; defaults to the engine clock (tests pin it for deterministic event windows).
    now: Optional[datetime] = None


class ServerSaturation(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    server_id: UUID = Field(..., serialization_alias="serverId")
    server_name: str = Field(..., serialization_alias="serverName")
    status: ServerStatus
    saturation: Optional[float] = None
    components: dict[str, float] = Field(default_factory=dict)


class PredictScaleResponse(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    request_id: Optional[UUID] = Field(None, serialization_alias="requestId")
    website_id: Optional[UUID] = Field(None, serialization_alias="websiteId")
    model_version: str = Field(..., serialization_alias="modelVersion")
    evaluated_at: datetime = Field(..., serialization_alias="evaluatedAt")
    action: ScaleAction
    target_server_ids: list[UUID] = Field(default_factory=list, serialization_alias="targetServerIds")
    current_saturation: float = Field(..., serialization_alias="currentSaturation")
    predicted_saturation: float = Field(..., serialization_alias="predictedSaturation")
    predicted_rps: float = Field(..., serialization_alias="predictedRps")
    current_rps: float = Field(..., serialization_alias="currentRps")
    confidence: float
    reason: str
    explanation: str
    active_servers: int = Field(..., serialization_alias="activeServers")
    paused_servers: int = Field(..., serialization_alias="pausedServers")
    desired_active_servers: int = Field(..., serialization_alias="desiredActiveServers")
    latency_elasticity: Optional[float] = Field(None, serialization_alias="latencyElasticity")
    knee_saturation: float = Field(..., serialization_alias="kneeSaturation")
    comfort_saturation: float = Field(..., serialization_alias="comfortSaturation")
    active_event: Optional[str] = Field(None, serialization_alias="activeEvent")
    servers: list[ServerSaturation] = Field(default_factory=list)
