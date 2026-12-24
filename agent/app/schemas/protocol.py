"""CityLens internal v2 contracts. No account, payment, position or tool parameters."""
import json
from typing import Annotated, Literal, Self

from pydantic import (
    AfterValidator, BaseModel, ConfigDict, Field, TypeAdapter, model_validator,
)
from typing_extensions import TypedDict

from app.schemas.discovery import AREAS, CATEGORIES, KEYWORDS

MAX_BODY = 32 * 1024
MAX_SHOPS = 20
MAX_NOTES = 5
MAX_FRAGMENTS = 20  # Only a shortlist of verified excerpts is eligible.


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate key")
        result[key] = value
    return result


def _reject_constant(_):
    raise ValueError("invalid JSON constant")


def decode(raw: bytes) -> dict:
    """Do this before ordinary decoding can discard duplicate keys on either side."""
    if len(raw) > MAX_BODY:
        raise ValueError("body too large")
    try:
        data = json.loads(
            raw.decode("utf-8"),
            object_pairs_hook=_unique_object,
            parse_constant=_reject_constant,
        )
    except RecursionError:
        raise ValueError("nesting too deep") from None
    if type(data) is not dict:
        raise ValueError("expected JSON object")
    return data


def _positive_long(value: str) -> str:
    if int(value) > 2**63 - 1:
        raise ValueError("outside Java long range")
    return value


def _unique(values):
    if len(set(values)) != len(values):
        raise ValueError("duplicate entries")
    return values


def _different_features(values):
    _unique([p.feature for p in values])
    return values


def _nonblank(text: str) -> str:
    if not text.strip() or any(ord(c) < 32 for c in text):
        raise ValueError("invalid text")
    return text


Key = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")]
EntityId = Annotated[str, Field(pattern=r"^[1-9][0-9]{0,18}$"), AfterValidator(_positive_long)]
Name = Annotated[str, Field(min_length=1, max_length=64), AfterValidator(_nonblank)]
Intent = Literal["find_shops", "list_vouchers", "compare_vouchers", "find_notes"]
Feature = Literal["quiet", "privateRoom"]
ClearField = Literal[
    "category", "keyword", "area", "maxPrice", "radiusMeters", "minScore",
    "voucherNeed", "sort", "preferences.quiet", "preferences.privateRoom", "people", "billCents"
]


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Preference(StrictModel):
    feature: Feature
    strength: Literal["prefer", "priority", "required"]


class Conditions(TypedDict, total=False):
    """Absence keeps the previous value. Only a clear entry removes a field."""
    __pydantic_config__ = ConfigDict(extra="forbid", strict=True)
    category: Name
    keyword: Name
    area: Name
    maxPrice: Annotated[int, Field(ge=0, le=2**31 - 1)]
    radiusMeters: Annotated[int, Field(ge=1, le=5000)]
    minScore: Annotated[int, Field(ge=0, le=50)]
    voucherNeed: Literal["listed", "orderable", "applicable"]
    sort: Literal["default", "distance", "score", "price"]
    preferences: Annotated[list[Preference], Field(min_length=1, max_length=2),
                           AfterValidator(_different_features)]
    people: Annotated[int, Field(ge=1, le=100)]
    billCents: Annotated[int, Field(ge=0, le=2**31 - 1)]


class Message(StrictModel):
    requestId: Key


class PlanRequest(Message):
    question: Annotated[str, Field(min_length=1, max_length=1000), AfterValidator(_nonblank)]
    allowedIntents: Annotated[list[Intent], Field(min_length=1, max_length=4), AfterValidator(_unique)]
    conditions: Conditions = Field(default_factory=dict)


class EmptyConditions(StrictModel):
    """The public category lookup has no parameters."""


class CategoryRequest(Message):
    question: Annotated[str, Field(min_length=1, max_length=64), AfterValidator(_nonblank)]
    allowedIntents: list[Literal["list_categories"]] = Field(min_length=1, max_length=1)
    conditions: EmptyConditions = Field(default_factory=EmptyConditions)
    remainingMs: int = Field(ge=1, le=7000)


class DiscoveryRequest(Message):
    question: Annotated[str, Field(min_length=1, max_length=160), AfterValidator(_nonblank)]
    allowedIntents: list[Literal["find_shops"]] = Field(min_length=1, max_length=1)
    conditions: EmptyConditions = Field(default_factory=EmptyConditions)
    remainingMs: int = Field(ge=1, le=7000)


def _catalog(values):
    def member(value):
        if value not in values:
            raise ValueError("outside public catalog")
        return value

    return AfterValidator(member)


class DiscoveryFields(TypedDict, total=False):
    """Closed per-turn patch. No identities, switches granting permission, coordinates or profiles."""
    __pydantic_config__ = ConfigDict(extra="forbid", strict=True)
    category: Annotated[str, Field(json_schema_extra={"enum": list(CATEGORIES)}), _catalog(CATEGORIES)]
    keyword: Annotated[str, Field(json_schema_extra={"enum": list(KEYWORDS)}), _catalog(KEYWORDS)]
    area: Annotated[str, Field(json_schema_extra={"enum": list(AREAS)}), _catalog(AREAS)]
    maxPrice: Annotated[int, Field(ge=0, le=99999)]
    radiusMeters: Annotated[int, Field(ge=1, le=5000)]
    minScore: Annotated[int, Field(ge=0, le=50)]
    voucherNeed: Literal["listed", "orderable", "applicable"]
    sort: Literal["default", "distance", "score", "price"]
    preferences: Annotated[list[Preference], Field(min_length=1, max_length=2),
                           AfterValidator(_different_features)]
    recommend: bool
    personalize: bool
    lockPrice: bool
    lockRadius: bool
    scene: Literal["dinner", "chat", "work", "group"]
    visitDay: Literal["today", "tomorrow", "special"]
    visitTime: Annotated[str, Field(pattern=r"^(?:[01][0-9]|2[0-3]):[0-5][0-9]$")]
    facility: Literal["socket", "wifi", "both"]
    facilityRequired: bool


DiscoveryClear = Literal[
    "category", "keyword", "area", "maxPrice", "radiusMeters", "minScore",
    "voucherNeed", "sort", "preferences.quiet", "preferences.privateRoom",
    "lockPrice", "lockRadius", "scene", "visitDay", "visitTime", "facility",
    "facility.socket", "facility.wifi",
]


class DiscoveryDelta(StrictModel):
    intent: Literal["find_shops"]
    set: DiscoveryFields
    clear: Annotated[list[DiscoveryClear], Field(max_length=18), AfterValidator(_unique)]
    limit: int = Field(default=3, ge=1, le=MAX_SHOPS, description="Only when explicitly requested.")

    @model_validator(mode="after")
    def consistent(self) -> Self:
        changed = set(self.set)
        changed.update(f"preferences.{p.feature}" for p in self.set.get("preferences", []))
        if changed.intersection(self.clear):
            raise ValueError("overlapping set and clear")
        if "facilityRequired" in changed and "facility" not in changed:
            raise ValueError("missing facility")
        if "facility" in changed and any(key.startswith("facility.") for key in self.clear):
            raise ValueError("overlapping facility change")
        if (("maxPrice" in self.clear and self.set.get("lockPrice"))
                or ("radiusMeters" in self.clear and self.set.get("lockRadius"))):
            raise ValueError("locking a cleared condition")
        if not changed and not self.clear and "limit" not in self.model_fields_set:
            raise ValueError("empty patch")
        if self.set.get("keyword") and self.set.get("category") != KEYWORDS[self.set["keyword"]]:
            raise ValueError("inconsistent category")
        return self


class DiscoveryPlan(DiscoveryDelta, Message):
    pass


class DiscoveryClarification(Message):
    intent: Literal["clarify"]
    reason: Literal["unsupported", "radius_limit", "budget_scope", "time_scope"]


class CategoryPlan(Message):
    intent: Literal["list_categories"]
    set: EmptyConditions
    clear: list[str] = Field(max_length=0)


class ChangePlan(Message):
    intent: Intent
    set: Conditions
    clear: Annotated[list[ClearField], Field(max_length=12), AfterValidator(_unique)]
    limit: int = Field(default=3, ge=1, le=MAX_SHOPS, description="Omit on follow-ups to keep prior limit.")

    @model_validator(mode="after")
    def disjoint_changes(self) -> Self:
        changed = set(self.set)
        changed.update(f"preferences.{p.feature}" for p in self.set.get("preferences", []))
        if changed.intersection(self.clear):
            raise ValueError("overlapping set and clear")
        return self


class Clarification(Message):
    intent: Literal["clarify"]
    reason: Literal["category_required", "area_required", "unsupported"]


Plan = Annotated[ChangePlan | Clarification, Field(discriminator="intent")]
PLAN = TypeAdapter(Plan)


class VersionedMessage(Message):
    snapshotVersion: Key
    indexVersion: Key


class RetrieveRequest(VersionedMessage):
    shopIds: Annotated[list[EntityId], Field(min_length=1, max_length=MAX_SHOPS), AfterValidator(_unique)]
    query: Annotated[str, Field(min_length=1, max_length=80), AfterValidator(_nonblank)]
    perShopLimit: int = Field(ge=1, le=MAX_NOTES)
    remainingMs: int = Field(ge=1, le=7000, description="Time available after reserving Java assembly.")


class Candidate(StrictModel):
    noteId: EntityId
    version: Key
    segment: int = Field(ge=0, le=2**31 - 1)


class ShopNotes(StrictModel):
    shopId: EntityId
    status: Literal["matched", "empty", "incomplete", "failed"]
    candidates: list[Candidate] = Field(max_length=MAX_NOTES)

    @model_validator(mode="after")
    def consistent(self) -> Self:
        if bool(self.candidates) != (self.status == "matched"):
            raise ValueError("inconsistent retrieval status")
        _unique([note.noteId for note in self.candidates])
        return self


class RetrieveResponse(VersionedMessage):
    shops: list[ShopNotes] = Field(min_length=1, max_length=MAX_SHOPS)


class Fragment(StrictModel):
    id: Key
    text: Annotated[str, Field(min_length=1, max_length=200), AfterValidator(_nonblank)]


class EvidenceRequest(Message):
    feature: Feature
    fragments: list[Fragment] = Field(min_length=1, max_length=MAX_FRAGMENTS)

    @model_validator(mode="after")
    def unique_fragments(self) -> Self:
        _unique([fragment.id for fragment in self.fragments])
        return self


class EvidenceResponse(Message):
    verdict: Literal["supported", "contradicted", "conflict", "unknown"]
    fragmentIds: Annotated[list[Key], Field(max_length=MAX_FRAGMENTS), AfterValidator(_unique)]

    @model_validator(mode="after")
    def consistent(self) -> Self:
        if (self.verdict == "unknown") != (not self.fragmentIds):
            raise ValueError("inconsistent evidence")
        if self.verdict == "conflict" and len(self.fragmentIds) < 2:
            raise ValueError("conflict requires more than one source")
        return self


RequestModel = PlanRequest | CategoryRequest | DiscoveryRequest | RetrieveRequest | EvidenceRequest


def validate_reply(request: RequestModel, payload: dict | bytes):
    """Check output structure and request-relative rules missing from JSON Schema."""
    data = decode(payload) if isinstance(payload, bytes) else payload
    if not isinstance(data, dict) or data.get("requestId") != request.requestId:
        raise ValueError("mismatched request")
    if isinstance(request, DiscoveryRequest):
        if data.get("intent") == "clarify":
            return DiscoveryClarification.model_validate(data)
        return DiscoveryPlan.model_validate(data)
    if isinstance(request, CategoryRequest):
        if data.get("intent") == "clarify" and data.get("reason") == "unsupported":
            return Clarification.model_validate(data)
        return CategoryPlan.model_validate(data)
    if isinstance(request, PlanRequest):
        result = PLAN.validate_python(data)
        if isinstance(result, ChangePlan) and result.intent not in request.allowedIntents:
            raise ValueError("intent not allowed")
        return result
    if isinstance(request, RetrieveRequest):
        result = RetrieveResponse.model_validate(data)
        if (result.snapshotVersion, result.indexVersion) != (request.snapshotVersion, request.indexVersion):
            raise ValueError("wrong snapshot or index")
        if [shop.shopId for shop in result.shops] != request.shopIds:
            raise ValueError("missing, foreign or reordered shops")
        if any(len(shop.candidates) > request.perShopLimit for shop in result.shops):
            raise ValueError("retrieval budget exceeded")
        _unique([n.noteId for s in result.shops for n in s.candidates])
        return result
    result = EvidenceResponse.model_validate(data)
    if not set(result.fragmentIds).issubset(f.id for f in request.fragments):
        raise ValueError("foreign fragment")
    return result
