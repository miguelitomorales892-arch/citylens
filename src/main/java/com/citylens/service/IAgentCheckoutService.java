package com.citylens.service;

import com.citylens.agent.checkout.CheckoutInput.Keys;
import com.citylens.agent.checkout.CheckoutInput.Selection;

/** 专用于组合版独立确认卡，不注册成对话工具。 */
public interface IAgentCheckoutService {
  record Draft(
      String draftId,
      String idempotencyKey,
      String proof,
      String shopId,
      String shopName,
      String voucherId,
      String title,
      String rules,
      long payCents,
      long faceCents,
      long expiresAtMs) {
    @Override
    public String toString() {
      return "Draft[redacted]";
    }
  }

  record Outcome(String outcome, String orderId, Integer status, Long payCents, String title) {
    @Override
    public String toString() {
      return "Outcome[redacted]";
    }
  }

  Draft draft(Selection selection, String login);

  Outcome confirm(Keys keys, String login);

  Outcome result(Keys keys, String login);
}
