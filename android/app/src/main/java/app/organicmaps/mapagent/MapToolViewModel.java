package app.organicmaps.mapagent;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.SavedStateHandle;
import androidx.lifecycle.ViewModel;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.concurrency.UiThread;
import java.util.UUID;
import org.json.*;

/**
 * Rotation keeps an active call. After process recreation an interrupted GPX import can run against its digest again.
 */
public final class MapToolViewModel extends ViewModel
{
  private final SavedStateHandle state;
  private boolean running;

  public MapToolViewModel(SavedStateHandle state)
  {
    this.state = state;
  }
  LiveData<String> result()
  {
    return state.getLiveData("result", "");
  }
  boolean importing()
  {
    return running || state.contains("pendingDocument");
  }

  void add(Context ctx, MapToolContext scope, JSONObject args)
  {
    if (importing())
      return;
    String payload = args.toString();
    String id = state.get("callId");
    if (id == null || !payload.equals(state.get("args")))
    {
      id = UUID.randomUUID().toString();
      state.set("args", payload);
      state.set("callId", id);
    }
    MapAgentTools.call(ctx, scope, id, "add_waypoint", args, null, r -> state.set("result", r.toString()));
  }

  LiveData<String> document()
  {
    return state.getLiveData("document");
  }

  LiveData<String> attachmentName()
  {
    return state.getLiveData("attachmentName", "");
  }

  void attach(Context context, Uri uri)
  {
    if (importing())
      return;
    String id = UUID.randomUUID().toString();
    state.set("attachmentId", id);
    state.set("attachmentName", "");
    Context app = context.getApplicationContext();
    ThreadPool.getStorage().execute(() -> {
      try (Cursor cursor =
               app.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null))
      {
        if (cursor == null || !cursor.moveToFirst())
          return;
        String name = cursor.getString(0);
        UiThread.run(() -> {
          if (id.equals(state.get("attachmentId")))
            state.set("attachmentName", name);
        });
      }
      catch (RuntimeException ignored)
      {
        // Providers can omit metadata. Import will still try the selected document.
      }
    });
    state.set("document", uri.toString());
    state.set("result", "");
  }

  void importAttachment(Context app, MapToolContext scope)
  {
    String document = state.get("document");
    if (importing() || document == null)
      return;
    state.set("pendingDocument", document);
    resume(app, scope);
  }

  void resume(Context app, MapToolContext scope)
  {
    String uri = state.get("pendingDocument");
    if (running || uri == null)
      return;
    running = true;
    String id = state.get("attachmentId");
    state.set("result", "");
    try
    {
      MapAgentTools.call(app, scope, id, "import_track", new JSONObject().put("attachment_id", id),
                         new MapAgentTools.Attachment(id, Uri.parse(uri)), r -> {
                           state.remove("pendingDocument");
                           running = false;
                           if (r.optBoolean("ok"))
                             state.set("document", null);
                           state.set("result", r.toString());
                         });
    }
    catch (JSONException e)
    {
      throw new AssertionError(e);
    }
  }
}
