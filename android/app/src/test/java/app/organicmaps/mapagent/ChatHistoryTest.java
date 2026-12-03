package app.organicmaps.mapagent;

import static org.junit.Assert.*;

import android.app.Application;
import androidx.lifecycle.SavedStateHandle;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class ChatHistoryTest
{
  @Test
  public void oldSessionsAreListedOfflineAfterPanningAndOnlyResumeAtKnownLocations() throws Exception
  {
    Application app = RuntimeEnvironment.getApplication();
    var gateway = MapGateway.from("https://example.org", "test-only-test-only-test-only-test-only");
    gateway.save(app);
    File dir = ChatArchive.directory(app);
    assertTrue(dir.isDirectory() || dir.mkdirs());
    var here = new MapToolContext("map_center", "", 34, 108, -1, 0, -1, "old");
    var elsewhere = new MapToolContext("map_center", "", 39, 116, -1, 0, -1, "new");
    String key = ChatArchive.key(here);
    File file = new File(dir, key);
    String old = "你\n今天会下雨吗？\n\n地图助手\n**气温** 12°C\n\n下午有风。";
    JSONObject record = new JSONObject()
                            .put("history", old)
                            .put("session", UUID.randomUUID().toString())
                            .put("gatewayIdentity", gateway.identity());
    Files.write(file.toPath(), record.toString().getBytes(StandardCharsets.UTF_8));
    var model = new MapChatModel(app, new SavedStateHandle());
    model.bind(elsewhere);
    assertEquals(key, ChatArchive.entries(app).get(0).id());
    assertTrue(model.openHistory(key));
    assertTrue(model.archiveOnly());
    assertEquals(2, model.transcript().getValue().size());
    assertEquals("**气温** 12°C\n\n下午有风。", model.transcript().getValue().get(1).text());
    model.send(elsewhere, "This must stay offline");
    assertFalse(model.pending());
    var located = new MapChatModel(app, new SavedStateHandle());
    located.bind(here);
    assertFalse(located.archiveOnly());
    located.draft("周末呢？");
    assertTrue(model.openHistory(key));
    assertFalse(model.archiveOnly());
    assertEquals(here, model.scope());
    assertEquals("周末呢？", model.draft());
    assertEquals(2, model.transcript().getValue().size());
    assertFalse(model.openHistory("../invalid"));
  }

  @Test
  public void structuredTurnsKeepSpeakerLikeTextAndLongHistory() throws Exception
  {
    var rows = List.of(new ChatArchive.Message(true, "You\nOne?"), new ChatArchive.Message(false, "x".repeat(50000)));
    assertEquals(rows, ChatArchive.messages(new JSONObject().put("messages", ChatArchive.encode(rows))));
  }
}
