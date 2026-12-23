package com.citylens.agent.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;

/** 共享固定内网地址的传输限制。各能力独立校验响应结构和预算。 */
final class AgentTransport {
  private AgentTransport() {}

  record Response(byte[] body, String method, String degraded) {}

  static Response post(URI endpoint, String token, byte[] body, int budget, long deadline)
      throws IOException {
    HttpURLConnection http = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
    try {
      http.setInstanceFollowRedirects(false);
      http.setConnectTimeout(Math.min(1000, budget));
      http.setReadTimeout(budget);
      http.setRequestMethod("POST");
      http.setDoOutput(true);
      http.setUseCaches(false);
      http.setRequestProperty("Authorization", "Bearer " + token);
      http.setRequestProperty("Content-Type", "application/json");
      http.setRequestProperty("Accept", "application/json");
      http.setRequestProperty("Connection", "close");
      http.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = http.getOutputStream()) {
        out.write(body);
      }
      String type = http.getContentType();
      if (http.getResponseCode() != 200
          || type == null
          || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())
          || http.getContentEncoding() != null) {
        throw new IOException();
      }
      try (InputStream in = http.getInputStream()) {
        // 连续滴入少量字节也不能长期占用解析线程。
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int n;
        while ((n = in.read(chunk)) != -1) {
          if (Thread.currentThread().isInterrupted()
              || System.nanoTime() >= deadline
              || response.size() + n > 32768) {
            throw new IOException();
          }
          response.write(chunk, 0, n);
        }
        return new Response(
            response.toByteArray(),
            http.getHeaderField("X-CityLens-Retrieval"),
            http.getHeaderField("X-CityLens-Degraded"));
      }
    } finally {
      http.disconnect();
    }
  }
}
