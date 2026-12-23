package com.citylens.agent.dto;

import com.citylens.agent.diagnosis.Diagnosis;
import com.citylens.agent.notes.NoteReview;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record TurnReply(
    String clientTurnId,
    String requestId,
    String sessionId,
    long version,
    String executionState,
    String status,
    String text,
    List<?> cards,
    Grants grants,
    Instant asOf,
    Map<String, Object> filters,
    String listVersion,
    Integer page,
    Boolean hasMore,
    String selectedShopId,
    Long billCents,
    String selectedVoucherId,
    String bestVoucherId,
    Coverage coverage,
    Diagnosis diagnosis,
    NoteReview.Coverage notes) {
  public TurnReply(
      String id,
      String request,
      String session,
      long version,
      String state,
      String status,
      String text,
      List<?> cards,
      Grants grants,
      Instant time) {
    this(
        id, request, session, version, state, status, text, cards, grants, time, null, null, null,
        null, null, null, null, null, null, null, null);
  }

  public record Coverage(
      String scope, int planned, int checked, int eligibleOnPage, boolean hasMorePages) {}

  public record Card(String typeId, String name) {}

  public record Grants(boolean location, boolean profile) {}
}
