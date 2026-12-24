package com.citylens.service;

import java.util.List;

/** 本人直接管理站内笔记授权，不属于对话动作或模型工具。 */
public interface IAgentNoteService {
  record Item(
      String id, String title, String version, boolean approved, boolean eligible, String text) {
    @Override
    public String toString() {
      return "Item[redacted]";
    }
  }

  record Page(List<Item> items, boolean more) {}

  Page list(String before, String token);

  void change(byte[] input, String token);
}
