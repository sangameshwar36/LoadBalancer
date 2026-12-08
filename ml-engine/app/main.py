from datetime import datetime, timezone

from fastapi import FastAPI

from .schemas import ScoreRequest, ScoreResponse
from .scorer import MODEL_VERSION, score_all

app = FastAPI(
    title="SmartLB-AI ML Engine",
    version="0.1.0",
    description="Scores backend servers for the SmartLB-AI gateway. Contract: CONTRACTS.md §2.",
)


@app.get("/health")
def health() -> dict:
    return {"status": "UP", "service": "ml-engine", "model_version": MODEL_VERSION}


@app.post("/score", response_model=ScoreResponse)
def score(req: ScoreRequest) -> ScoreResponse:
    return ScoreResponse(
        request_id=req.request_id,
        website_id=req.website_id,
        model_version=MODEL_VERSION,
        scored_at=datetime.now(timezone.utc),
        scores=score_all(req.servers),
    )
