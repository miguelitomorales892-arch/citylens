package com.citylens.agent.diagnosis;

import java.util.List;

/** 对话只展示当前核验的引用和结论，不传渠道凭据、错误原文或身份字段。 */
public record Diagnosis(
    String status, String text, List<Candidate> candidates, List<Detail> records) {
  public Diagnosis {
    candidates = List.copyOf(candidates);
    records = List.copyOf(records);
  }

  public record Candidate(String kind, String id, String label) {}

  public record Detail(
      String kind,
      String id,
      String voucherId,
      String admission,
      String order,
      String payment,
      String history,
      Long amountCents,
      String environment,
      String progressId) {}
}
