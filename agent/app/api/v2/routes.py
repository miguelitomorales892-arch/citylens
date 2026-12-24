"""Private v2 endpoints. Live deployment modes never return phase-one fixtures."""
from fastapi import APIRouter, Depends, Request
from fastapi.security import HTTPBearer

from app.consumers import note_index
from app.core.http import Error, InternalRoute, error
from app.schemas.protocol import (
    CategoryPlan, CategoryRequest, DiscoveryClarification, DiscoveryPlan, DiscoveryRequest,
    EvidenceRequest, EvidenceResponse, Plan, PlanRequest, RequestModel, RetrieveRequest,
    RetrieveResponse, validate_reply,
)
from app.services import fixtures

router = APIRouter(
    prefix="/v2/agent",
    route_class=InternalRoute,
    dependencies=[Depends(HTTPBearer(scheme_name="agentBearer", auto_error=False))],
    responses={
        400: {"model": Error, "description": "无效请求、重复键、未授权的意图或错误的时限"},
        401: {"model": Error, "description": "需要唯一有效的服务凭据"},
        408: {"model": Error, "description": "读取正文超时"},
        413: {"model": Error, "description": "正文超过 32768 字节"},
        415: {"model": Error, "description": "仅接受未压缩的 UTF-8 JSON"},
        429: {"model": Error, "description": "内部服务并发已满"},
        500: {"model": Error, "description": "输出未通过关联校验"},
        503: {"model": Error, "description": "内部服务未配置、时限不足或解析失败"},
        "4XX": {"model": Error},
    },
)


def reply(request: RequestModel, handler):
    try:
        data = handler(request)
        return validate_reply(request, data)
    except PermissionError:
        return error(400, "invalid_request")
    except (TypeError, ValueError):
        return error(500, "invalid_response")


@router.post("/plan", response_model=Plan | CategoryPlan | DiscoveryPlan | DiscoveryClarification,
             response_model_exclude_unset=True, operation_id="plan")
async def plan(request: PlanRequest | CategoryRequest | DiscoveryRequest, http: Request):
    """只返回公开意图与变更，或请求澄清。未提及的条件保留。"""
    if isinstance(request, (CategoryRequest, DiscoveryRequest)):
        if http.app.state.mode == "fixture":
            return error(400, "invalid_request")
        planner = http.app.state.planner
        if planner is None:
            return error(503, "not_configured")
        return await planner.run(request, http.state.received_at)
    if http.app.state.mode != "fixture":
        return error(400, "invalid_request")
    return reply(request, fixtures.plan)


@router.post("/index-notes", include_in_schema=False)
async def index_notes(request: note_index.Delivery):
    return await note_index.index_notes(request)


@router.post("/retrieve", response_model=RetrieveResponse, operation_id="retrieve")
async def retrieve(request: RetrieveRequest, http: Request):
    """限定范围的合成候选。按门店请求顺序返回片段定位、版本与核验进度。"""
    version = request.snapshotVersion, request.indexVersion
    if version == note_index.SCOPE:
        return await note_index.retrieve(request, http.state.received_at)
    if request.snapshotVersion == note_index.SCOPE[0] or request.indexVersion == note_index.SCOPE[1]:
        return error(400, "invalid_request")
    if http.app.state.mode != "fixture":
        notes = http.app.state.notes
        if notes is None:
            return error(503, "not_configured")
        return await notes.serve(request, http.state.received_at)
    return reply(request, fixtures.retrieve)


@router.post("/evidence", response_model=EvidenceResponse, operation_id="evidence")
async def evidence(request: EvidenceRequest, http: Request):
    """仅从已核实短摘录里选择匿名编号。禁止返回摘录原文和业务结论。"""
    if http.app.state.mode != "fixture":
        notes = http.app.state.notes
        if notes is None:
            return error(503, "not_configured")
        return await notes.serve(request, http.state.received_at)
    return reply(request, fixtures.evidence)
