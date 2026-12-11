package app.organicmaps.mapagent;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import java.util.HashSet;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;
import org.json.*;

final class LocalTrackBatch
{
  static final String TYPE = "local_track_batch";
  static final String IDS = "local_track_ids";
  private static final String PROCESS = UUID.randomUUID().toString();

  // Recognize direct commands even on gateways with an older tool catalogue. Free-form questions go to the model.
  private static final String LOCATION = "(?:我(?:的)?|手机(?:上)?|本地|已保存(?:的)?|收藏夹(?:里)?|的)*+";
  private static final String TRACKS =
      LOCATION + "(?:(?:所有|全部)(?:的|本地|已保存的)?(?:轨迹|估计)|(?:轨迹|估计)(?=全都|全部|都))";
  private static final String ACTION = "(上传|保存|备份|分享或者上传|分享或上传|共享|分享)";
  private static final String DEST = "(?:到|至|进|入|给)?(?:我(?:的)?)?(?:远程|云端|个人)?(?:轨迹库)?";
  private static final Pattern OBJECT_FIRST =
      Pattern.compile("(?:把|将)?" + TRACKS + "(?:全都|全部|都)?" + ACTION + DEST);
  private static final Pattern VERB_FIRST = Pattern.compile(ACTION + TRACKS + DEST);

  @Nullable
  static String command(String question)
  {
    if (question.length() > 6000)
      return null;
    String text = question.trim()
                      .toLowerCase(Locale.ROOT)
                      .replaceAll("[\\s，,。！!]+", "")
                      .replaceFirst("^(?:请)?(?:帮我)?", "")
                      .replaceFirst("(分享|共享)出去$", "$1");
    var match = OBJECT_FIRST.matcher(text);
    if (!match.matches())
    {
      match = VERB_FIRST.matcher(text);
      if (!match.matches())
        return null;
    }
    return switch (match.group(1))
    {
      case "分享", "共享" -> "share";
      case "保存", "备份" -> text.contains("轨迹库") ? "upload" : null;
      default -> "upload";
    };
  }

  static JSONObject prepare(BookmarkManager bm, @Nullable MapGateway gateway, String mode) throws JSONException
  {
    if (gateway == null)
      return MapAgentTools.error("gateway_not_configured");
    if (!mode.equals("upload") && !mode.equals("share"))
      return MapAgentTools.error("invalid_library_arguments");
    if (bm.isAsyncBookmarksLoadingInProgress())
      return MapAgentTools.error("bookmarks_loading");
    JSONArray ids = new JSONArray();
    var seen = new HashSet<Long>();
    for (var category : bm.getCategories())
      for (long id : category.getTrackIds())
        if (seen.add(id))
          ids.put(id);
    if (ids.length() == 0)
      return MapAgentTools.error("no_saved_tracks");
    return new JSONObject()
        .put("ok", true)
        .put("status", "awaiting_confirmation")
        .put("type", TYPE)
        .put("reference", UUID.randomUUID().toString())
        .put("shared", "share".equals(mode))
        .put("gateway_identity", gateway.identity())
        .put("process", PROCESS)
        .put("generation", bm.getLoadingGeneration())
        .put("count", ids.length())
        .put(IDS, ids);
  }

  // The full snapshot stays in the phone's chat archive; the gateway and Android saved-state Bundle only need a count.
  @Nullable
  static JSONArray takeIds(JSONObject proposal)
  {
    JSONArray ids = proposal.optJSONArray(IDS);
    proposal.remove(IDS);
    return ids;
  }

  interface Exporter
  {
    void send(long id, String name, Consumer<JSONObject> done);
  }

  record Result(int succeeded, int alreadyPresent, JSONArray failed, String failedNames, int status)
  {
  }

  static void apply(Context ctx, MapGateway gateway, JSONObject review, JSONArray ids, BooleanSupplier active,
                    IntConsumer progress, Consumer<Result> done)
  {
    var bm = BookmarkManager.INSTANCE;
    boolean share = review.optBoolean("shared");
    run(bm, review, ids, active, progress,
        (id, name, result)
            -> TrackSharing.export(ctx, gateway, id, name,
                                   share ? TrackSharing.Action.SHARE : TrackSharing.Action.UPLOAD, result),
        done);
  }

  static void run(BookmarkManager bm, JSONObject review, JSONArray ids, BooleanSupplier active, IntConsumer progress,
                  Exporter exporter, Consumer<Result> done)
  {
    Handler main = new Handler(Looper.getMainLooper());
    main.post(new Runnable() {
      final JSONArray failed = new JSONArray();
      final StringBuilder names = new StringBuilder();
      int index, succeeded, existing;
      public void run()
      {
        if (!active.getAsBoolean())
          return;
        boolean stale = !PROCESS.equals(review.optString("process")) || bm.isAsyncBookmarksLoadingInProgress()
                     || bm.getLoadingGeneration() != review.optInt("generation", -1)
                     || review.optInt("count") != ids.length();
        if (stale || index == ids.length())
        {
          done.accept(new Result(succeeded, existing, failed, names.toString(), stale ? R.string.batch_reload : 0));
          return;
        }
        long id = ids.optLong(index++, -1);
        progress.accept(index);
        if (!bm.hasTrack(id))
        {
          fail(id, "#" + id);
          main.post(this);
          return;
        }
        String name = bm.getTrack(id).getName();
        exporter.send(id, name, response -> {
          if (response.optBoolean("ok") && (!review.optBoolean("shared") || response.optBoolean("shared")))
          {
            ++succeeded;
            if (response.optBoolean("already_present"))
              ++existing;
          }
          else
          {
            fail(id, name.trim().isEmpty() ? "#" + id : name);
            int status = switch (response.optString("error"))
            {
              case "own_track_or_sharing_endpoint_not_found" -> R.string.batch_endpoint_missing;
              case "unauthorized" -> R.string.agent_unauthorized;
              case "connection_unavailable" -> R.string.agent_disconnected;
              default -> 0;
            };
            if (status != 0)
            {
              // A gateway-wide failure applies to every subsequent request as well.
              while (index < ids.length())
                failed.put(ids.optLong(index++, -1));
              if (active.getAsBoolean())
                done.accept(new Result(succeeded, existing, failed, names.toString(), status));
              return;
            }
          }
          main.post(this);
        });
      }
      private void fail(long id, String name)
      {
        failed.put(id);
        if (failed.length() <= 5)
        {
          if (names.length() != 0)
            names.append(", ");
          names.append(name);
        }
      }
    });
  }
}
