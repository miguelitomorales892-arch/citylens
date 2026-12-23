package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.CityLensAgent.Shop;
import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import java.io.BufferedReader;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 显式运行此用例才会启动本机 Python 测试进程。 */
class AgentHandshakeIT {

  @Test
  @Timeout(25)
  void javaCallsLocalPythonUsingAnEphemeralCredential() throws Exception {
    String token = UUID.randomUUID().toString();
    ProcessBuilder builder =
        new ProcessBuilder("python", "-B", "agent/legacy/stub.py", "--port", "0");
    builder.environment().put("CITYLENS_AGENT_TOKEN", token);
    builder.redirectError(ProcessBuilder.Redirect.INHERIT);
    Process process = builder.start();
    try (BufferedReader reader = process.inputReader()) {
      int port = awaitPort(reader, process);
      UserDTO current = new UserDTO();
      current.setId(888L);
      UserHolder.saveUser(current);
      var service = new PythonCityLensAgent(port, token, 2000);
      List<Shop> shops = List.of(new Shop("101", "湖边咖啡", "西湖"), new Shop("102", "城南店", ""));
      var response = service.ask("推荐一家咖啡店", shops).orElseThrow();
      assertEquals(List.of("101"), response.shopIds());
      assertTrue(response.answer().startsWith("联调成功"));
      assertTrue(service.ask("附近有店吗？", List.of()).orElseThrow().shopIds().isEmpty());
      var wrong = new PythonCityLensAgent(port, UUID.randomUUID().toString(), 2000);
      assertTrue(wrong.ask("找店", shops).isEmpty());
    } finally {
      UserHolder.removeUser();
      process.destroy();
      if (!process.waitFor(3, TimeUnit.SECONDS)) {
        process.destroyForcibly().waitFor(3, TimeUnit.SECONDS);
      }
    }
  }

  private int awaitPort(BufferedReader reader, Process process)
      throws IOException, InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!reader.ready()) {
      if (!process.isAlive() || System.nanoTime() >= deadline) {
        throw new IOException("Python 联调服务未就绪");
      }
      Thread.sleep(40);
    }
    return Integer.parseInt(reader.readLine());
  }
}
