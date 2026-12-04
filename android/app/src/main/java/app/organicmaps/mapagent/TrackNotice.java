package app.organicmaps.mapagent;

import android.content.Context;
import android.util.AtomicFile;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.Track;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.json.*;

public final class TrackNotice
{
  private TrackNotice() {}

  public static String key(Track track)
  {
    String geometry = track.getTitle() + "/" + Arrays.toString(track.getForecastPoints());
    return UUID.nameUUIDFromBytes(geometry.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static AtomicFile file(Context context, String key)
  {
    return new AtomicFile(new File(context.getNoBackupFilesDir(), "trail-notices/" + key));
  }

  static void save(Context context, String key, JSONObject notice, String answer)
  {
    ThreadPool.getStorage().execute(() -> {
      try
      {
        Instant checked = Instant.parse(notice.getString("checked_at"));
        JSONObject previous = read(context, key);
        if (previous != null && checked.isBefore(Instant.parse(previous.getString("checked_at"))))
          return;
        ChatArchive.write(file(context, key), new JSONObject(notice.toString()).put("answer", answer));
      }
      catch (IOException | JSONException | java.time.DateTimeException ignored)
      { /* The conversation archive still contains the answer. */
      }
    });
  }

  public static JSONObject read(Context context, String key)
  {
    try
    {
      return key == null ? null : ChatArchive.read(file(context, key));
    }
    catch (IOException | JSONException e)
    {
      return null;
    }
  }

  public static void show(Context context, JSONObject notice)
  {
    ScrollView scroll = new ScrollView(context);
    LinearLayout content = new LinearLayout(context);
    content.setOrientation(LinearLayout.VERTICAL);
    int padding = Math.round(20 * context.getResources().getDisplayMetrics().density);
    content.setPadding(padding, padding, padding, padding);
    scroll.addView(content);
    String text = context.getString(R.string.pack_notice_checked, notice.optString("checked_at")) + "\n\n"
                + notice.optString("answer");
    new ChatMarkdown(context).bind(content, new ChatArchive.Message(false, text));
    new MaterialAlertDialogBuilder(context)
        .setTitle(notice.optString("place"))
        .setView(scroll)
        .setPositiveButton(R.string.close, null)
        .show();
  }
}
