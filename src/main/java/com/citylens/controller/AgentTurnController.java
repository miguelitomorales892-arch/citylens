package com.citylens.controller;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnFailure.Stage;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.dto.Result;
import com.citylens.service.IAgentTurnService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
@RequestMapping("/agent/turns")
public class AgentTurnController {
  private static final String STAGE = AgentTurnController.class.getName() + ".stage";
  private static final Pattern JSON =
      Pattern.compile(
          "application/json(?: *; *charset *= *(?:utf-8|\"utf-8\"))?", Pattern.CASE_INSENSITIVE);
  private final IAgentTurnService turns;

  public AgentTurnController(IAgentTurnService turns) {
    this.turns = turns;
  }

  @PostMapping
  public Result<?> submit(HttpServletRequest request) throws IOException {
    request.setAttribute(STAGE, Stage.INPUT);
    String token = login(request);
    if (request.getContentType() == null
        || !JSON.matcher(request.getContentType()).matches()
        || Collections.list(request.getHeaders("Content-Type")).size() != 1
        || request.getHeader("Content-Encoding") != null
        || request.getContentLengthLong() > TurnRequest.MAX_BYTES) {
      throw new TurnFailure(400);
    }
    byte[] bytes = request.getInputStream().readNBytes(TurnRequest.MAX_BYTES + 1);
    TurnRequest input = TurnRequest.parse(bytes);
    request.setAttribute(STAGE, Stage.SERVICE);
    return Result.ok(turns.submit(input, token));
  }

  @GetMapping("/{clientTurnId}")
  public Result<?> lookup(@PathVariable String clientTurnId, HttpServletRequest request) {
    request.setAttribute(STAGE, Stage.INPUT);
    String id = TurnRequest.turnId(clientTurnId);
    String token = login(request);
    request.setAttribute(STAGE, Stage.SERVICE);
    return Result.ok(turns.lookup(id, token));
  }

  @GetMapping("/{clientTurnId}/events")
  public ResponseEntity<SseEmitter> events(
      @PathVariable String clientTurnId, HttpServletRequest request) {
    request.setAttribute(STAGE, Stage.INPUT);
    String id = TurnRequest.turnId(clientTurnId);
    String token = login(request);
    if (!"GET".equals(request.getMethod())) {
      throw new TurnFailure(400);
    }
    request.setAttribute(STAGE, Stage.SERVICE);
    SseEmitter stream = turns.subscribe(id, token);
    if (stream == null) {
      return ResponseEntity.noContent().build();
    }
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .header("X-Accel-Buffering", "no")
        .body(stream);
  }

  private static String login(HttpServletRequest request) {
    if (Collections.list(request.getHeaders("Authorization")).size() != 1) {
      throw new TurnFailure(401);
    }
    if (request.getQueryString() != null) {
      throw new TurnFailure(400);
    }
    return request.getHeader("Authorization");
  }

  // 原站全局异常处理会记录异常正文。对话原文和下游异常不进入全局日志。
  @ExceptionHandler(Exception.class)
  public ResponseEntity<Result<Void>> failure(Exception exception, HttpServletRequest request) {
    Stage stage = request.getAttribute(STAGE) instanceof Stage value ? value : Stage.PRE_HANDLE;
    TurnFailure problem =
        exception instanceof TurnFailure known ? known : TurnFailure.unavailable(stage, exception);
    var response = ResponseEntity.status(problem.status()).contentType(MediaType.APPLICATION_JSON);
    if (problem.status() == 503) {
      response.header("X-Agent-Incident-Id", turns.reportIncident(problem));
    }
    return response.body(Result.fail(problem.getMessage()));
  }
}
