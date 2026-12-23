"""Internal contract service. One Uvicorn worker, no business data stores."""
import json
from typing import Literal

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from app.api.v2.routes import router
from app.core.http import HEADERS, Error, credential, error
from app.schemas.protocol import StrictModel
from app.services.planner import Mode, lifespan

app = FastAPI(
    title="CityLens Agent v2 · 内部意图解析",
    description="公开分类、找店条件变更与独立样本回放。运行模式由部署配置，禁止客户端选择。",
    version="2.0.0-phase3",
    lifespan=lifespan,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
    redirect_slashes=False,
)
app.state.active = 0


class Health(StrictModel):
    status: Literal["ok"] = "ok"
    mode: Mode


@app.exception_handler(RequestValidationError)
async def invalid_fields(request, exc):
    # No raw values, source text or exception detail in the response.
    return error(400, "invalid_request")


@app.get("/health", response_model=Health, responses={503: {"model": Error}})
async def health():
    if credential() is None or (app.state.mode != "fixture" and app.state.planner is None):
        return error(503, "not_configured")
    headers = dict(HEADERS)
    notes = app.state.notes
    if notes is not None:
        headers["X-CityLens-Index"] = notes.index_state
        headers["X-CityLens-Provider"] = notes.provider
    return JSONResponse(Health(mode=app.state.mode).model_dump(), headers=headers)


app.include_router(router)

if __name__ == "__main__":
    print(json.dumps(app.openapi(), ensure_ascii=False, indent=2))
