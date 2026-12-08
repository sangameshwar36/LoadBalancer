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
