"""One public query delta. Never ask the model to evaluate permission or execute a search."""
from app.schemas.discovery import KEYWORDS
from app.schemas.protocol import DiscoveryDelta

TOOL_NAME = "extract_shop_changes"
MAX_TOKENS = 256
SYSTEM = (
    "将本轮找店需求或任一条续轮修改提取成一次工具调用。只返回本轮明确的变化，"
    "不补历史或默认值，不回答问题。intent=find_shops，set为更改项，clear为清除项数组，"
    "两者必须都有，没更改填空对象，没清除填空数组。续轮未提及分类也有效。"
    "人均或预算上限maxPrice按整数元，评分下限minScore按星数乘10，"
    "范围radiusMeters用整数米，1公里=1000米，单说附近=5000。"
    "例如“附近1公里美食，评分至少4.7，人均80以内”只设置category=美食、radiusMeters=1000、"
    "minScore=47、maxPrice=80。人均可以到某金额只改maxPrice。"
    "不限价格只清除maxPrice，set={}，clear=[\"maxPrice\"]。"
    "关键词与分类同时给出，映射为" + "、".join(f"{k}对应{v}" for k, v in KEYWORDS.items()) + "。"
    "仅出现“推荐”设置recommend=true，明确找、搜索才设false，其他情况省略recommend。"
    "按我的偏好加personalize=true，不用画像则false。只看距离只设sort=distance。"
    "仅明确要求家数时才传limit。不提排序就不传sort。"
    "有券用listed，现在可抢用orderable，当餐可用用applicable。安静用quiet，包厢用privateRoom，"
    "最好用prefer，优先或最重要用priority，必须用required。"
    "仅将明示场景用餐、聊天、办公或看书、聚餐提取为scene=dinner、chat、work、group。"
    "不根据场景推断品类、安静、包厢或设施。明示插座、无线网、两者用facility=socket、wifi、both，"
    "明确必须才加facilityRequired=true。明确锁定、必须或不能超过的人均或距离加lockPrice或lockRadius=true。"
    "不要求插座只清除facility.socket，不要求无线网只清除facility.wifi，取消设施要求才清除facility。"
    "明确的时刻用24小时制visitTime，今天、明天、节假日用visitDay=today、tomorrow、special。"
    "例如今晚九点吃饭只设scene=dinner、visitDay=today、visitTime=21:00。不计算日期或营业状态。"
    "无法确认才选clarify并设置空对象和空数组。严禁其他内容。"
)


def _parameters():
    # Inline local references for the tool API. Don't send runtime defaults or internal metadata.
    schema = DiscoveryDelta.model_json_schema()
    definitions = schema.pop("$defs")

    def expand(node):
        if isinstance(node, dict):
            if "$ref" in node:
                return expand(definitions[node["$ref"].split("/")[-1]])
            return {k: expand(v) for k, v in node.items() if k not in ("title", "default", "description")}
        return node

    params = expand(schema)
    params["properties"]["intent"] = {"type": "string", "enum": ["find_shops", "clarify"]}
    return params


TOOL = {
    "type": "function",
    "function": {
        "name": TOOL_NAME,
        "description": "只提取本轮提到的公开查店条件变更或清除项。",
        "parameters": _parameters(),
    },
}
