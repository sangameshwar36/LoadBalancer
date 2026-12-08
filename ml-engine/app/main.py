from datetime import datetime, timezone

from fastapi import FastAPI

from .autoscaler import decide
from .schemas import PredictScaleRequest, PredictScaleResponse, ScoreRequest, ScoreResponse
from .scorer import MODEL_VERSION, score_all

app = FastAPI(
    title="SmartLB-AI ML Engine",
    version="0.1.0",
    description="Scores backend servers (CONTRACTS.md §2) and makes autoscaling decisions (§7) for the SmartLB-AI gateway.",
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


@app.post("/predict-scale", response_model=PredictScaleResponse, response_model_by_alias=True)
def predict_scale(req: PredictScaleRequest) -> PredictScaleResponse:
    """Autoscaling decision for one website pool (CONTRACTS.md §7)."""
    return decide(req)
