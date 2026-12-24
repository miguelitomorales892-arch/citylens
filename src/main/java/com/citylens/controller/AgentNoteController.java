package com.citylens.controller;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.dto.Result;
import com.citylens.service.IAgentNoteService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(
    name = {"citylens.agent.v2.enabled", "citylens.agent.note-daily-enabled"},
    havingValue = "true")
@RequestMapping("/agent/notes")
public class AgentNoteController {
  private static final Pattern JSON =
      Pattern.compile(
          "application/json(?: *; *charset *= *(?:utf-8|\"utf-8\"))?", Pattern.CASE_INSENSITIVE);
  private final IAgentNoteService notes;

  public AgentNoteController(IAgentNoteService notes) {
    this.notes = notes;
  }

  private static String token(HttpServletRequest request) {
    if (Collections.list(request.getHeaders("Authorization")).size() != 1) {
      throw new TurnFailure(401);
    }
    return request.getHeader("Authorization");
  }

  @GetMapping
  public Result<?> list(HttpServletRequest request) {
    String query = request.getQueryString();
    if (query != null && !query.matches("before=[1-9][0-9]{0,18}")) {
      throw new TurnFailure(400);
    }
    return Result.ok(
        notes.list(query == null ? null : request.getParameter("before"), token(request)));
  }

  @PostMapping
  public Result<?> change(HttpServletRequest request) throws IOException {
    String login = token(request);
    if (request.getQueryString() != null
        || request.getContentType() == null
        || !JSON.matcher(request.getContentType()).matches()
        || Collections.list(request.getHeaders("Content-Type")).size() != 1
        || request.getHeader("Content-Encoding") != null
        || request.getContentLengthLong() > 512) {
      throw new TurnFailure(400);
    }
    notes.change(request.getInputStream().readNBytes(513), login);
    return Result.ok();
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Result<Void>> failure(Exception exception) {
    int status = exception instanceof TurnFailure failure ? failure.status() : 503;
    return ResponseEntity.status(status).body(Result.fail("笔记授权未能核实，请刷新后核对。"));
  }
}
