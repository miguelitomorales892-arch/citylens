package com.citylens.service;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnReply;
import com.citylens.agent.dto.TurnRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public interface IAgentTurnService {
  TurnReply submit(TurnRequest request, String loginToken);

  TurnReply lookup(String clientTurnId, String loginToken);

  SseEmitter subscribe(String clientTurnId, String loginToken);

  String reportIncident(TurnFailure problem);
}
