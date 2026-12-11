package app.organicmaps.mapagent;

import android.app.Application;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import androidx.lifecycle.*;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.json.*;

public final class MapChatModel extends AndroidViewModel
{
  private final SavedStateHandle state;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final Handler main = new Handler(Looper.getMainLooper());
  private boolean running;
  private volatile boolean closed;
  private AtomicFile sessionFile;
  private String identity = "";

  private final MutableLiveData<List<ChatArchive.Message>> messages = new MutableLiveData<>(List.of());
  private final MutableLiveData<String> preview = new MutableLiveData<>("");
  private static final String[] TURN_KEYS = {"session",    "rid",          "message", "receipt",
                                             "attachment", "attachmentId", "draft"};
  private MapToolContext initialScope;
  private MapToolContext scope;
  private boolean archiveOnly;
  private JSONArray batchTracks;
  private boolean hasOriginalLocation = true;
  private long updated;

  void bind(MapToolContext selection)
  {
    if (scope != null)
      return;
    initialScope = selection;
    String id = state.get("archiveId");
    if (id != null && openHistory(id))
      return;
    scope = selection;
    identity = currentIdentity();
    File dir = ChatArchive.directory(getApplication());
    if (!dir.isDirectory() && !dir.mkdirs())
      return;
    sessionFile = sessionFor(dir);
    try
    {
      JSONObject data = ChatArchive.read(sessionFile);
      if (identity.equals(data.optString("gatewayIdentity")))
        load(data);
    }
    catch (IOException | JSONException ignored)
    { /* First visit to this map selection. */
    }
  }

  private AtomicFile sessionFor(File directory)
  {
    String key = ChatArchive.key(scope);
    AtomicFile legacy = new AtomicFile(new File(directory, key));
    try
    {
      if (identity.equals(ChatArchive.read(legacy).optString("gatewayIdentity")))
        return legacy;
    }
    catch (IOException | JSONException ignored)
    { /* No conversation in the older, selection-only format. */
    }
    String id = UUID.nameUUIDFromBytes((key + "/" + identity).getBytes(StandardCharsets.UTF_8)).toString();
    return new AtomicFile(new File(directory, id));
  }

  private String currentIdentity()
  {
    MapGateway gateway = MapGateway.load(getApplication());
    return gateway == null ? "" : gateway.identity();
  }

  MapToolContext scope()
  {
    return scope;
  }
  boolean hasOriginalLocation()
  {
    return hasOriginalLocation;
  }

  boolean archiveOnly()
  {
    return archiveOnly;
  }
  LiveData<String> preview()
  {
    return preview;
  }

  boolean openHistory(String id)
  {
    if (running || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
      return false;
    AtomicFile file = new AtomicFile(new File(ChatArchive.directory(getApplication()), id));
    try
    {
      JSONObject data = ChatArchive.read(file);
      MapToolContext original = data.has("scope") ? MapToolContext.restore(data.getJSONObject("scope"))
                                                  : (id.equals(ChatArchive.key(initialScope)) ? initialScope : null);
      List<ChatArchive.Message> rows = ChatArchive.messages(data);
      for (String key : TURN_KEYS)
        state.set(key, null);
      sessionFile = file;
      identity = currentIdentity();
      hasOriginalLocation = original != null;
      archiveOnly = original == null || !identity.equals(data.optString("gatewayIdentity"));
      scope = original == null ? initialScope : original;
      state.set("archiveId", id);
      restoreState(data, rows);
      state.set("status", pending() && !archiveOnly ? R.string.agent_disconnected : 0);
      return true;
    }
    catch (IOException | JSONException e)
    {
      return false;
    }
  }

  private void load(JSONObject data) throws JSONException
  {
    restoreState(data, ChatArchive.messages(data));
  }

  private void restoreState(JSONObject data, List<ChatArchive.Message> rows)
  {
    for (String key : TURN_KEYS)
      if (data.has(key))
        state.set(key, data.optString(key));
    batchTracks = data.optJSONArray(LocalTrackBatch.IDS);
    updated = data.optLong("updated", sessionFile.getBaseFile().lastModified());
    messages.setValue(rows);
    preview.setValue(pending() ? data.optString("partial") : "");
  }

  private void persist()
  {
    if (sessionFile == null || archiveOnly
        || (messages.getValue().isEmpty() && !pending() && android.text.TextUtils.isEmpty(draft())
            && android.text.TextUtils.isEmpty(state.<String>get("attachment")) && !sessionFile.getBaseFile().exists()))
      return;
    try
    {
      JSONObject data = new JSONObject()
                            .put("gatewayIdentity", identity)
                            .put("scope", scope.snapshot())
                            .put("messages", ChatArchive.encode(messages.getValue()))
                            .put("updated", updated);
      if (batchTracks != null)
        data.put(LocalTrackBatch.IDS, batchTracks);
      if (pending())
        data.put("partial", preview.getValue());
      for (String k : TURN_KEYS)
      {
        String v = state.get(k);
        if (v != null)
          data.put(k, v);
      }
      ChatArchive.write(sessionFile, data);
    }
    catch (IOException | JSONException ignored)
    { /* Rotation still retains SavedStateHandle. */
    }
  }

  public MapChatModel(Application app, SavedStateHandle state)
  {
    super(app);
    this.state = state;
  }
  LiveData<Integer> status()
  {
    return state.getLiveData("status", 0);
  }
  LiveData<List<ChatArchive.Message>> transcript()
  {
    return messages;
  }
  LiveData<String> receipt()
  {
    return state.getLiveData("receipt", "");
  }
  LiveData<String> attachment()
  {
    return state.getLiveData("attachment", "");
  }
  String draft()
  {
    return state.get("draft");
  }
  void draft(String value)
  {
    if (!pending())
      state.set("draft", value);
    persist();
  }
  boolean busy()
  {
    return running;
  }
  boolean pending()
  {
    return state.get("rid") != null;
  }

  void attach(Uri uri)
  {
    if (pending())
      return;
    state.set("attachment", uri.toString());
    state.set("attachmentId", UUID.randomUUID().toString());
    persist();
  }

  void newConnection()
  {
    if (running)
      return;
    for (String key : TURN_KEYS)
      state.set(key, null);
    state.remove("archiveId");
    batchTracks = null;
    messages.setValue(List.of());
    preview.setValue("");
    state.set("attachment", "");
    state.set("receipt", "");
    state.set("status", 0);
    identity = currentIdentity();
    sessionFile = sessionFor(ChatArchive.directory(getApplication()));
    try
    {
      load(ChatArchive.read(sessionFile));
    }
    catch (IOException | JSONException ignored)
    { /* The new gateway can start a fresh conversation at this location. */
    }
  }

  // Existing paired gateways already expose these tool signatures. Store the wire message once so retries are
  // identical.
  static String phoneQuestion(String question)
  {
    String tools = "手机地图工具提示：推荐附近徒步路线时用 search_online_tracks。"
                 + "从所选点或地图中心出发用 nearby:selected，仅在用户要求从本人位置出发时用 nearby:gps。"
                 + "按实际里程、爬升和周末天气比较；车程、路况或海拔缺失时说明未知。"
                 + "查所选轨迹的离线资料或用户要求缓存时用 search_tracks，query 为 "
                 + "offline:selected。按返回状态说明，用户可点准备按钮。"
                 + "查登山口管控用 search_trail_notices。旧会话没有此工具时用 search_online_tracks，query 以 notice: "
                 + "开头，关联所选轨迹则以 notice:track: 开头，后接地名和入口。缺少官方原文时说明尚未核实。 "
                 + "按名字导入或查远程轨迹库时用 search_library_tracks，选定后用 "
                 + "import_library_track。只有明确要求上传才用 save_library_attachment；简单导入附件用 import_track。"
                 + "用户明确要求将手机里全部已保存轨迹上传或共享时，调用 search_tracks，query 分别用 batch:upload 或 "
                 + "batch:share。"
                 + "上传或备份默认仅存入自己的库；共享才对配对账号可见。不要逐条搜索或要求选择附件。等手机确认。"
                 + "明确共享或撤回时用 prepare_track_sharing 提议，等待手机确认。旧会话可用 search_tracks 的 "
                 + "share:selected 或 unshare:library:完整ID。仅咨询时不要发起操作。"
                 + "轨迹爬升和分段节奏用 get_map_context，指定日期的天气用 get_weather_forecast。";
    return tools.length() + 2 + question.length() <= 6000 ? tools + "\n\n" + question : question;
  }

  void offlineMessage(String question, int reply)
  {
    if (pending() || running || archiveOnly)
      return;
    append(true, question);
    batchTracks = null;
    append(false, getApplication().getString(reply));
    state.set("receipt", "");
    state.set("draft", "");
    persist();
  }

  boolean send(MapToolContext scope, String question)
  {
    if (running || archiveOnly)
      return false;
    MapGateway gateway = MapGateway.load(getApplication());
    if (gateway == null)
    {
      state.set("status", R.string.agent_setup_needed);
      return false;
    }
    if (!pending())
    {
      question = question.trim();
      if (question.isEmpty() || question.length() > 6000)
        return false;
      String mode = LocalTrackBatch.command(question);
      batchTracks = null;
      if (mode != null)
      {
        append(true, question);
        state.set("draft", "");
        state.set("receipt", "");
        state.set("status", 0);
        try
        {
          JSONObject proposal = LocalTrackBatch.prepare(BookmarkManager.INSTANCE, gateway, mode);
          if (proposal.optBoolean("ok"))
          {
            storeReceipt(proposal);
            append(false, getApplication().getString(
                              "share".equals(mode) ? R.string.batch_prompt_share : R.string.batch_prompt_upload,
                              proposal.getInt("count")));
          }
          else
            append(false, getApplication().getString("no_saved_tracks".equals(proposal.optString("error"))
                                                         ? R.string.batch_empty
                                                         : R.string.batch_reload));
        }
        catch (JSONException e)
        {
          state.set("status", R.string.agent_share_failed);
        }
        persist();
        return true;
      }
      if (state.get("session") == null)
        state.set("session", UUID.randomUUID().toString());
      state.set("rid", UUID.randomUUID().toString());
      state.set("message", phoneQuestion(question));
      append(true, question);
      state.set("receipt", "");
      state.set("draft", "");
      persist();
    }
    String session = state.get("session"), rid = state.get("rid"), message = state.get("message");
    String uri = state.get("attachment"), aid = state.get("attachmentId");
    MapAgentTools.Attachment file =
        uri == null || uri.isEmpty() ? null : new MapAgentTools.Attachment(aid, Uri.parse(uri));
    running = true;
    state.set("status", R.string.agent_contacting);
    worker.execute(() -> exchange(gateway, scope, file, session, rid, message));
    return true;
  }

  private void storeReceipt(JSONObject proposal)
  {
    batchTracks = LocalTrackBatch.takeIds(proposal);
    state.set("receipt", proposal.toString());
  }

  void applyBatch(String expected)
  {
    if (running || pending() || archiveOnly || !expected.equals(receipt().getValue()))
      return;
    try
    {
      JSONObject review = new JSONObject(expected);
      MapGateway gateway = MapGateway.load(getApplication());
      if (gateway == null || !identity.equals(gateway.identity())
          || !identity.equals(review.optString("gateway_identity")))
      {
        state.set("status", R.string.agent_setup_needed);
        return;
      }
      if (batchTracks == null || !LocalTrackBatch.TYPE.equals(review.optString("type")))
      {
        state.set("status", R.string.batch_reload);
        return;
      }
      int count = batchTracks.length();
      running = true;
      state.set("status", R.string.agent_using_tool);
      LocalTrackBatch.apply(
          getApplication(), gateway, review, batchTracks,
          ()
              -> !closed,
          i -> preview.setValue(getApplication().getString(R.string.batch_progress, i, count)), result -> {
            running = false;
            preview.setValue("");
            batchTracks = null;
            state.set("receipt", "");
            int failures = result.failed().length();
            String summary =
                getApplication().getString(review.optBoolean("shared") ? R.string.batch_shared : R.string.batch_saved,
                                           result.succeeded(), count, result.alreadyPresent());
            if (result.status() != 0)
              summary += "\n" + getApplication().getString(result.status());
            if (result.status() != R.string.batch_reload && failures > 0)
            {
              summary += "\n" + getApplication().getString(R.string.batch_failures, failures, result.failedNames());
              try
              {
                review.put("count", failures).put("retry", true);
                batchTracks = result.failed();
                state.set("receipt", review.toString());
              }
              catch (JSONException e)
              {
                throw new AssertionError(e);
              }
            }
            append(false, summary);
            state.set("status", 0);
            persist();
          });
    }
    catch (JSONException e)
    {
      running = false;
      state.set("status", R.string.agent_share_failed);
    }
  }

  void applySharing(String expected)
  {
    if (running || pending() || archiveOnly || !expected.equals(receipt().getValue()))
      return;
    MapGateway gateway = MapGateway.load(getApplication());
    if (gateway == null || !identity.equals(gateway.identity()))
    {
      state.set("status", R.string.agent_setup_needed);
      return;
    }
    String uri = state.get("attachment"), aid = state.get("attachmentId");
    var file = uri == null || uri.isEmpty() ? null : new MapAgentTools.Attachment(aid, Uri.parse(uri));
    running = true;
    state.set("status", R.string.agent_using_tool);
    try
    {
      JSONObject review = new JSONObject(expected);
      boolean shared = review.getBoolean("shared");
      TrackSharing.apply(getApplication(), gateway, scope, review, file, result -> {
        if (closed)
          return;
        running = false;
        if (result.optBoolean("ok") && Boolean.valueOf(shared).equals(result.opt("shared")))
        {
          state.set("receipt", "");
          append(false, getApplication().getString(shared ? R.string.agent_track_shared : R.string.agent_track_unshared,
                                                   result.optString("name", review.optString("name"))));
          state.set("status", 0);
        }
        else
        {
          int status = switch (result.optString("error"))
          {
            case "reselect_saved_track", "attachment_required" -> R.string.agent_reselect;
            case "own_track_or_sharing_endpoint_not_found" -> R.string.agent_share_missing;
            case "archived_or_already_shared_copy" -> R.string.agent_share_conflict;
            default -> R.string.agent_share_failed;
          };
          state.set("status", status);
        }
        persist();
      });
    }
    catch (JSONException e)
    {
      running = false;
      state.set("status", R.string.agent_share_failed);
    }
  }

  private void exchange(MapGateway gateway, MapToolContext scope, MapAgentTools.Attachment file, String session,
                        String rid, String message)
  {
    try
    {
      JSONObject base = new JSONObject().put("session", session).put("request", rid);
      base.put("stream", true);
      JSONObject response = gateway.post("turn", new JSONObject(base.toString()).put("message", message));
      while (!closed)
      {
        if (response.has("answer") || response.has("error"))
        {
          String answer = response.has("answer") ? response.getString("answer") : null;
          JSONObject notice = response.optJSONObject("trail_notice");
          main.post(() -> {
            if (closed)
              return;
            if (answer != null && notice != null && notice.optBoolean("for_selected_track"))
            {
              var track = MapAgentTools.selectedTrack(scope);
              if (track != null)
                TrackNotice.save(getApplication(), TrackNotice.key(track), notice, answer);
            }
            running = false;
            state.remove("rid");
            state.remove("message");
            preview.setValue("");
            if (answer != null)
              append(false, answer);
            state.set("status", answer == null ? R.string.agent_model_failed : 0);
            persist();
          });
          return;
        }
        if (response.has("partial"))
        {
          String partial = response.getString("partial");
          main.post(() -> {
            if (!closed && !partial.equals(preview.getValue()))
            {
              preview.setValue(partial);
              if (!partial.isEmpty() && !Integer.valueOf(R.string.agent_responding).equals(state.get("status")))
                state.set("status", R.string.agent_responding);
            }
          });
        }
        JSONArray calls = response.getJSONArray("calls");
        if (calls.length() == 0)
        {
          if (response.has("revision"))
            base.put("after", response.getLong("revision"));
          else
            Thread.sleep(800);
          response = gateway.post("poll", base);
          continue;
        }
        JSONObject call = calls.getJSONObject(0);
        String id = call.getString("id"), name = call.getString("name");
        JSONObject arguments = call.getJSONObject("arguments");
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        main.post(() -> {
          if (closed)
          {
            result.cancel(false);
            return;
          }
          state.set("status",
                    name.equals("get_weather_forecast") ? R.string.agent_fetch_weather : R.string.agent_using_tool);
          MapAgentTools.call(getApplication(), scope, id, name, arguments, file, gateway, r -> {
            if (!closed && r.optBoolean("ok") && r.has("reference"))
            {
              storeReceipt(r);
              persist();
            }
            if (!closed)
              state.set("status", R.string.agent_contacting);
            r.remove(LocalTrackBatch.IDS);
            r.remove("gateway_identity");
            r.remove("process");
            result.complete(r);
          });
        });
        response = gateway.post(
            "result", new JSONObject(base.toString()).put("call", id).put("result", result.get(150, TimeUnit.SECONDS)));
      }
    }
    catch (Exception e)
    {
      if (e instanceof InterruptedException)
        Thread.currentThread().interrupt();
      main.post(() -> {
        if (!closed)
        {
          running = false;
          persist();
          state.set("status",
                    "HTTP 401".equals(e.getMessage()) ? R.string.agent_unauthorized : R.string.agent_disconnected);
        }
      });
    }
  }

  private void append(boolean user, String text)
  {
    ArrayList<ChatArchive.Message> rows = new ArrayList<>(messages.getValue());
    rows.add(new ChatArchive.Message(user, text));
    updated = System.currentTimeMillis();
    messages.setValue(rows);
  }

  @Override
  protected void onCleared()
  {
    closed = true;
    worker.shutdownNow();
  }
}
