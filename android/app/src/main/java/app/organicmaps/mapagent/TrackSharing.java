package app.organicmaps.mapagent;

import android.content.Context;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.concurrency.UiThread;
import java.io.*;
import java.net.HttpURLConnection;
import java.util.function.Consumer;
import org.json.*;

// A model call may prepare a review. Only the UI can apply it.
final class TrackSharing
{
  private TrackSharing() {}

  private static String path(String digest)
  {
    if (!digest.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException();
    return "/v1/library/tracks/" + digest + "/sharing";
  }

  private interface Operation
  {
    JSONObject run() throws Exception;
  }

  private static void work(Operation operation, Consumer<JSONObject> done)
  {
    ThreadPool.getWorker().execute(() -> {
      JSONObject result;
      try
      {
        result = operation.run();
      }
      catch (Exception e)
      {
        String reason = switch (String.valueOf(e.getMessage()))
        {
          case "HTTP 401", "HTTP 403" -> "unauthorized";
          case "HTTP 404" -> "own_track_or_sharing_endpoint_not_found";
          case "HTTP 409" -> "archived_or_already_shared_copy";
          case "HTTP 413", "gpx_too_large" -> "gpx_too_large";
          default ->
            e instanceof java.net.ConnectException || e instanceof java.net.UnknownHostException
                    || e instanceof java.net.SocketTimeoutException || e instanceof javax.net.ssl.SSLException
                ? "connection_unavailable"
                : "sharing_failed";
        };
        result = MapAgentTools.error(reason);
      }
      JSONObject response = result;
      UiThread.run(() -> done.accept(response));
    });
  }

  static void prepare(Context ctx, @Nullable MapGateway gateway, MapToolContext scope, JSONObject args,
                      @Nullable MapAgentTools.Attachment file, Consumer<JSONObject> done) throws JSONException
  {
    if (gateway == null || !(args.opt("shared") instanceof Boolean shared))
    {
      done.accept(MapAgentTools.error(gateway == null ? "gateway_not_configured" : "invalid_library_arguments"));
      return;
    }
    String source = args.optString("source");
    String ref, name;
    switch (source)
    {
    case "selected" ->
    {
      var track = MapAgentTools.selectedTrack(scope);
      if (track == null || args.length() != 2)
      {
        done.accept(MapAgentTools.error("reselect_saved_track"));
        return;
      }
      ref = Long.toString(scope.trackId());
      name = track.getName();
    }
    case "attachment" ->
    {
      if (file == null || args.length() != 3 || !file.id().equals(args.opt("attachment_id"))
          || !"content".equals(file.document().getScheme()))
      {
        done.accept(MapAgentTools.error("attachment_required"));
        return;
      }
      work(() -> {
        String title = RemoteTrackLibrary.filename(ctx, file.document());
        return proposal(source, file.id(), title.trim().isEmpty() ? "GPX" : title, shared, gateway);
      }, done);
      return;
    }
    case "library" ->
    {
      if (args.length() != 3 || !(args.opt("library_id") instanceof String digest) || !digest.matches("[0-9a-f]{64}"))
      {
        done.accept(MapAgentTools.error("invalid_library_arguments"));
        return;
      }
      work(() -> {
        HttpURLConnection c = gateway.open(path(digest), "GET");
        try
        {
          return proposal(source, digest, MapGateway.readJson(c, 8000).getString("name"), shared, gateway);
        }
        finally
        {
          c.disconnect();
        }
      }, done);
      return;
    }
    default ->
    {
      done.accept(MapAgentTools.error("invalid_library_arguments"));
      return;
    }
    }
    done.accept(proposal(source, ref, name, shared, gateway));
  }

  private static JSONObject proposal(String source, String ref, String name, boolean shared, MapGateway gateway)
      throws JSONException
  {
    return new JSONObject()
        .put("ok", true)
        .put("type", "track_sharing")
        .put("status", "awaiting_confirmation")
        .put("source", source)
        .put("reference", ref)
        .put("name", name)
        .put("shared", shared)
        .put("gateway_identity", gateway.identity());
  }

  static void apply(Context ctx, MapGateway gateway, MapToolContext scope, JSONObject review,
                    @Nullable MapAgentTools.Attachment file, Consumer<JSONObject> done) throws JSONException
  {
    if (!"track_sharing".equals(review.optString("type"))
        || !gateway.identity().equals(review.optString("gateway_identity")))
    {
      done.accept(MapAgentTools.error("sharing_context_changed"));
      return;
    }
    boolean shared = review.getBoolean("shared");
    String ref = review.getString("reference");
    switch (review.getString("source"))
    {
    case "library" -> work(() -> setVisibility(gateway, ref, shared), done);
    case "attachment" ->
    {
      if (file == null || !file.id().equals(ref) || !"content".equals(file.document().getScheme()))
      {
        done.accept(MapAgentTools.error("attachment_required"));
        return;
      }
      work(() -> {
        try (InputStream in = ctx.getContentResolver().openInputStream(file.document()))
        {
          if (in == null)
            throw new FileNotFoundException();
          return applyFile(ctx, gateway, review.getString("name"), in, shared);
        }
      }, done);
    }
    case "selected" ->
    {
      var track = MapAgentTools.selectedTrack(scope);
      if (track == null || !ref.equals(Long.toString(scope.trackId()))
          || !track.getName().equals(review.getString("name")))
      {
        done.accept(MapAgentTools.error("reselect_saved_track"));
        return;
      }
      export(ctx, gateway, scope.trackId(), track.getName(), shared ? Action.SHARE : Action.UNSHARE, done);
    }
    default -> done.accept(MapAgentTools.error("invalid_library_arguments"));
    }
  }

  enum Action
  {
    UPLOAD,
    SHARE,
    UNSHARE
  }

  static void export(Context ctx, MapGateway gateway, long id, String title, Action action, Consumer<JSONObject> done)
  {
    String filename = title.substring(0, Math.min(176, title.length())) + ".gpx";
    File snapshot;
    try
    {
      snapshot = File.createTempFile("share-track-", ".gpx", ctx.getCacheDir());
    }
    catch (IOException e)
    {
      done.accept(MapAgentTools.error("sharing_failed"));
      return;
    }
    BookmarkManager.TrackGpxCallback onExported = success -> work(() -> {
      try (InputStream in = new FileInputStream(snapshot))
      {
        if (!success)
          throw new IOException("export_failed");
        return action == Action.UNSHARE ? setVisibility(gateway, RemoteTrackLibrary.checksum(in, null), false)
                                        : RemoteTrackLibrary.upload(ctx, gateway, filename, in, action == Action.SHARE);
      }
      finally
      {
        snapshot.delete();
      }
    }, done);
    if (!BookmarkManager.nativeExportTrackGpx(id, snapshot.getAbsolutePath(), onExported))
    {
      snapshot.delete();
      done.accept(MapAgentTools.error("reselect_saved_track"));
    }
  }

  static JSONObject applyFile(Context ctx, MapGateway gateway, String name, InputStream in, boolean shared)
      throws Exception
  {
    if (shared)
      return RemoteTrackLibrary.upload(ctx, gateway, name.substring(0, Math.min(180, name.length())), in, true);
    return setVisibility(gateway, RemoteTrackLibrary.checksum(in, null), false);
  }

  private static JSONObject setVisibility(MapGateway gateway, String digest, boolean shared)
      throws IOException, JSONException
  {
    return gateway.postPath(path(digest), new JSONObject().put("shared", shared), 8000);
  }
}
