package com.citylens.agent.notes;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.notes.NoteChange.Source;
import com.citylens.agent.notes.NotePermissionMapper.Entry;
import com.citylens.agent.notes.NotePermissionService.Choice;
import com.citylens.dto.UserDTO;
import com.citylens.reliability.RateLimiter;
import com.citylens.utils.UserHolder;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class NotePermissionTest {
  private static final String VERSION = "d".repeat(64);
  private static final String BODY =
      "{\"id\":\"7\",\"action\":\"grant\",\"version\":\"" + VERSION + "\"}";
  private static final String TEXT = "店里有包厢。工作日午餐很安静。";
  private static final Entry NOTE = new Entry(7, 8, "标题", TEXT, "sha", VERSION, false, false);
  private final NotePermissionMapper db = mock(NotePermissionMapper.class);
  private final RateLimiter limits = mock(RateLimiter.class);
  private final TransactionTemplate tx =
      new TransactionTemplate(mock(PlatformTransactionManager.class));
  private final NotePermissionService service =
      new NotePermissionService(db, limits, tx, true, true);

  @BeforeEach
  void login() {
    var user = new UserDTO();
    user.setId(42L);
    UserHolder.saveUser(user);
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    when(db.lockControl()).thenReturn(1);
  }

  @AfterEach
  void logout() {
    UserHolder.removeUser();
  }

  @Test
  void explicitChoiceRejectsCoercionOwnerModelAndDuplicateFields() {
    assertEquals(7, Choice.parse(BODY.getBytes(UTF_8)).id());
    for (String input :
        List.of(
            BODY + BODY,
            BODY.replace("\"7\"", "7"),
            BODY.replace("7", "0"),
            BODY.replace("grant", "approve"),
            BODY.replace("{", "{\"id\":\"1\","),
            BODY.replace("{", "{\"author\":\"42\","),
            BODY.replace("{", "{\"message\":\"同意\","),
            BODY.replace(VERSION, "bad"),
            BODY + " ".repeat(512))) {
      assertEquals(
          400, assertThrows(TurnFailure.class, () -> Choice.parse(input.getBytes(UTF_8))).status());
    }
    logout();
    assertEquals(
        401, assertThrows(TurnFailure.class, () -> service.list(null, "token")).status());
    verifyNoInteractions(db);
  }

  @Test
  void listsOnlyOwnerAndOnlyEligibleTextAndRefusesUnsafeBody() {
    var unsafe = new Entry(6, 8, "标题", "电话一二三", "sha", VERSION, false, false);
    when(db.page(42, Long.MAX_VALUE)).thenReturn(List.of(NOTE, unsafe));
    var page = service.list(null, "token");
    assertEquals(TEXT, page.items().getFirst().text());
    assertFalse(page.items().getLast().eligible());
    assertEquals("", page.items().getLast().text());
    assertFalse(page.toString().contains(TEXT));
    when(db.own(42, 6)).thenReturn(unsafe);
    assertEquals(
        409,
        assertThrows(
                TurnFailure.class,
                () -> service.change(BODY.replace("7", "6").getBytes(UTF_8), "token"))
            .status());
    verify(db, never()).grant(anyLong(), any());
  }

  @Test
  void rejectsAnotherAuthorAndStaleReplayThenAcceptsOnlyTheCurrentVersion() {
    var body = BODY.getBytes(UTF_8);
    assertEquals(
        404, assertThrows(TurnFailure.class, () -> service.change(body, "token")).status());
    when(db.own(42, 7)).thenReturn(NOTE);
    assertEquals(
        409,
        assertThrows(
                TurnFailure.class,
                () ->
                    service.change(BODY.replace(VERSION, "b".repeat(64)).getBytes(UTF_8), "token"))
            .status());
    verify(db, never()).grant(anyLong(), any());
    when(db.grant(42, NOTE)).thenReturn(1);
    service.change(body, "token");
    verify(db).grant(42, NOTE);
  }

  @Test
  void revokedEvenWhenSyncIsStoppedAndOriginalHasChanged() {
    var stopped = new NotePermissionService(db, limits, tx, false, true);
    var changed = new Entry(7, 8, "标题", "修改后", "sha", VERSION, true, false);
    when(db.own(42, 7)).thenReturn(changed);
    when(db.revoke(42, 7)).thenReturn(1);
    stopped.change(BODY.replace("grant", "revoke").getBytes(UTF_8), "token");
    verify(db).revoke(42, 7);
    verify(db, never()).grant(anyLong(), any());
  }

  @Test
  void immediateRecheckUsesOnlyDailyPermissionsEvenWithAnOldVerifiedIndex() {
    var mapper = mock(NoteMapper.class);
    var registry = new NoteRegistry(mapper, tx, true);
    var ids = List.of(7L);
    var keys = List.of(new Candidate("7", "1", 0));
    when(mapper.epoch()).thenReturn(1L);
    when(mapper.catalog(ids))
        .thenReturn(List.of(new NoteMapper.Row(7, 8, "sha", 1, 1, 1, true, "event", true, 1)));
    when(mapper.sources(ids, false))
        .thenReturn(List.of(new Source(7, 8, "sha", 1, 1, TEXT)))
        .thenReturn(List.of(new Source(7, 8, "sha", 1, 2, null)))
        .thenReturn(List.of());
    assertEquals(1, registry.read(keys).size());
    assertTrue(registry.read(keys).isEmpty());
    assertTrue(registry.read(keys).isEmpty());
    verify(mapper, never()).sources(ids, true);
  }
}
