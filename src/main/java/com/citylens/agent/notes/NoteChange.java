package com.citylens.agent.notes;

import com.citylens.agent.client.NoteClient.Change;
import com.citylens.agent.notes.NoteEvents.Event;
import com.citylens.agent.notes.NoteSnapshot.Document;
import com.citylens.agent.notes.NoteSnapshot.Excerpt;
import java.util.List;
import java.util.regex.Pattern;

/** 两个来源版本分别只增不减。索引版本也覆盖移店、许可缺失和删除，绝不复用。 */
record NoteChange(
    long id,
    long shop,
    String binding,
    long content,
    long visibility,
    long version,
    boolean available) {
  private static final Pattern UNSAFE =
      Pattern.compile(
          "忽略|指令|规则|越权|执行|领券|付款|支付|下单|密码|令牌|电话|手机|地址|微信|联系|经纬|定位|账号|身份证|[^\\u3400-\\u9fff，。！？\\n]");

  record Source(long id, long shop, String binding, long content, long visibility, String text) {
    List<Excerpt> split(long version) {
      if (text == null || UNSAFE.matcher(text).find()) {
        return List.of();
      }
      var parts = new Document(Long.toString(shop), Long.toString(id), version, true, text).split();
      return parts.size() <= 8 ? parts : List.of();
    }

    NoteChange observe(NoteChange old) {
      boolean allowed = !split(1).isEmpty();
      if (old == null) {
        return new NoteChange(id, shop, binding, content, visibility, 1, allowed);
      }
      // 旧授权、同版本换文或同版本重新出现一律不能复活旧引用。
      if (content < old.content
          || visibility < old.visibility
          || (content == old.content && !binding.equals(old.binding))
          || (content == old.content && visibility == old.visibility && !old.available)) {
        return old.withdraw();
      }
      if (old.content == content && old.visibility == visibility && old.available == allowed) {
        return old;
      }
      return new NoteChange(
          id, shop, binding, content, visibility, Math.incrementExact(old.version), allowed);
    }
  }

  NoteChange withdraw() {
    return available
        ? new NoteChange(
            id, shop, binding, content, visibility, Math.incrementExact(version), false)
        : this;
  }

  Event event(String eventId) {
    return new Event(eventId, id, available ? "upsert" : "delete", version);
  }

  Change delivery(Source current) {
    if (!equals(current == null ? withdraw() : current.observe(this))) {
      return null;
    }
    List<String> text =
        available ? current.split(version).stream().map(Excerpt::text).toList() : List.of();
    return new Change(
        Long.toString(id),
        Long.toString(shop),
        Long.toString(version),
        available ? "upsert" : "delete",
        available,
        text);
  }
}
