"""Only one parameter classifier. There is no model-controlled business action."""
TOOL_NAME = "classify_category_request"
SYSTEM = (
    "识别用户是否想了解本平台有哪些店铺分类、门店类型或商家类别。"
    "只调用一次指定函数。查询分类列表（包括简写“分类”）选 list_categories，"
    "无法确定时选 clarify。不要回答问题，不要生成分类名称、链接或其他内容。"
)
TOOL = {
    "type": "function",
    "function": {
        "name": TOOL_NAME,
        "description": "选择查询店铺分类列表或澄清。",
        "parameters": {
            "type": "object",
            "properties": {"intent": {"type": "string", "enum": ["list_categories", "clarify"]}},
            "required": ["intent"],
            "additionalProperties": False,
        },
    },
}
