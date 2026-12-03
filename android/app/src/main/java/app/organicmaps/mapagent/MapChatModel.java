package app.organicmaps.mapagent;

import android.app.Application;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import androidx.lifecycle.*;
import app.organicmaps.R;
import java.io.*;
import java.nio.charset.StandardCharsets;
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

  void bind(MapToolContext scope)
  {
    MapGateway gateway = MapGateway.load(getApplication());
    String scopeKey =
        scope.source() + "/"
        + (scope.trackId() >= 0 ? scope.process() + "/" + scope.trackId() : scope.lat() + "/" + scope.lon());
    File directory = new File(getApplication().getNoBackupFilesDir(), "map-conversations");
    if (!directory.isDirectory() && !directory.mkdirs())
      return;
    sessionFile = new AtomicFile(
        new File(directory, UUID.nameUUIDFromBytes(scopeKey.getBytes(StandardCharsets.UTF_8)).toString()));
    identity = gateway == null ? "" : gateway.identity();
    if (state.get("session") != null)
    {
      if (!identity.equals(state.get("gatewayIdentity")))
        newConnection();
      return;
    }
    try
    {
      JSONObject saved = new JSONObject(new String(sessionFile.readFully(), StandardCharsets.UTF_8));
      if (!identity.equals(saved.optString("gatewayIdentity")))
        return;
      for (String k : new String[] {"gatewayIdentity", "session", "rid", "message", "history", "receipt", "attachment",
                                    "attachmentId", "draft"})
        if (saved.has(k))
          state.set(k, saved.getString(k));
    }
    catch (IOException | JSONException ignored)
    { /* First visit to this map selection. */
    }
  }

  private void persist()
  {
    state.set("gatewayIdentity", identity);
    if (sessionFile == null)
      return;
    try
    {
      JSONObject data = new JSONObject();
      for (String k : new String[] {"gatewayIdentity", "session", "rid", "message", "history", "receipt", "attachment",
                                    "attachmentId", "draft"})
      {
        String v = state.get(k);
        if (v != null)
          data.put(k, v);
      }
      FileOutputStream out = sessionFile.startWrite();
      try
      {
        out.write(data.toString().getBytes(StandardCharsets.UTF_8));
        sessionFile.finishWrite(out);
      }
      catch (IOException e)
      {
        sessionFile.failWrite(out);
      }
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
  LiveData<String> transcript()
  {
    return state.getLiveData("history", "");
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
    for (String key : new String[] {"session", "rid", "message", "attachmentId"})
      state.remove(key);
    state.set("history", "");
    state.set("attachment", "");
    state.set("receipt", "");
    state.set("status", 0);
    MapGateway gateway = MapGateway.load(getApplication());
    identity = gateway == null ? "" : gateway.identity();
    persist();
  }

  void send(MapToolContext scope, String question)
  {
    if (running)
      return;
    MapGateway gateway = MapGateway.load(getApplication());
    if (gateway == null)
    {
      state.set("status", R.string.agent_setup_needed);
      return;
    }
    if (!pending())
    {
      question = question.trim();
      if (question.isEmpty() || question.length() > 6000)
        return;
      if (state.get("session") == null)
        state.set("session", UUID.randomUUID().toString());
      state.set("rid", UUID.randomUUID().toString());
      state.set("message", question);
      append(getApplication().getString(R.string.agent_you), question);
      state.set("receipt", "");
      draft("");
    }
    String session = state.get("session"), rid = state.get("rid"), message = state.get("message");
    String uri = state.get("attachment"), aid = state.get("attachmentId");
    MapAgentTools.Attachment file =
        uri == null || uri.isEmpty() ? null : new MapAgentTools.Attachment(aid, Uri.parse(uri));
    running = true;
    state.set("status", R.string.agent_contacting);
    worker.execute(() -> exchange(gateway, scope, file, session, rid, message));
  }

  private void exchange(MapGateway gateway, MapToolContext scope, MapAgentTools.Attachment file, String session,
                        String rid, String message)
  {
    try
    {
      JSONObject base = new JSONObject().put("session", session).put("request", rid);
      JSONObject response = gateway.post("turn", new JSONObject(base.toString()).put("message", message));
      while (!closed)
      {
        if (response.has("answer") || response.has("error"))
        {
          String answer = response.has("answer") ? response.getString("answer") : null;
          main.post(() -> {
            if (closed)
              return;
            running = false;
            state.remove("rid");
            state.remove("message");
            if (answer != null)
              append(getApplication().getString(R.string.agent_title), answer);
            state.set("status", answer == null ? R.string.agent_model_failed : 0);
            persist();
          });
          return;
        }
        JSONArray calls = response.getJSONArray("calls");
        if (calls.length() == 0)
        {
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
          MapAgentTools.call(getApplication(), scope, id, name, arguments, file, r -> {
            if (!closed && r.optBoolean("ok") && r.has("reference"))
            {
              state.set("receipt", r.toString());
              persist();
            }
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
          state.set("status",
                    "HTTP 401".equals(e.getMessage()) ? R.string.agent_unauthorized : R.string.agent_disconnected);
        }
      });
    }
  }

  private void append(String speaker, String text)
  {
    String previous = state.get("history");
    String value = (previous == null || previous.isEmpty() ? "" : previous + "\n\n") + speaker + "\n" + text;
    state.set("history", value.length() > 45000 ? value.substring(value.length() - 45000) : value);
  }

  @Override
  protected void onCleared()
  {
    closed = true;
    worker.shutdownNow();
  }
}
