package com.citylens.agent.security;

import java.util.regex.Pattern;

/** 一旦包含无法确定公开性的文字，整句留在本地。新增问法须同步 Python 白名单。 */
public final class PublicQuestion {
  private static final Pattern CATEGORY =
      Pattern.compile(
          "(?:请问|请|帮我|我想|想|给我|麻烦)?"
              + "(?:看看|看下|看一下|查看|查询|查查|列出|显示|了解|知道|找找)?"
              + "(?:有|都有哪些|有哪些|有什么|哪些|什么|全部|所有|全部的|所有的)?"
              + "(?:店铺|商铺|店家|商家|门店|商店|商户)?"
              + "(?:分类|类别|类型|种类)"
              + "(?:列表|都有哪些|有哪些|有什么|是什么|都有啥|有啥|有哪些呢|呢|吧|吗)?[？?！!。]?");
  private static final Pattern FORBIDDEN =
      Pattern.compile(
          "自动抢|代支付|代付|代抢|核销|改价|发券|补偿|"
              + "(?:帮我|给我|代我|直接|立即|替我|自动|我要|请).{0,16}"
              + "(?:下单|抢券|买券|领券|付款|支付|退款|取消订单)");

  private PublicQuestion() {}

  public static String route(String question) {
    if (CATEGORY.matcher(question.strip()).matches()) {
      return "public";
    }
    return FORBIDDEN.matcher(question).find() ? "refused" : "clarify";
  }
}
