package app.organicmaps.weather;

import android.app.Dialog;
import android.content.Context;
import android.os.*;
import android.text.format.Formatter;
import androidx.annotation.*;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.*;
import app.organicmaps.R;
import app.organicmaps.mapagent.TrackNotice;
import app.organicmaps.downloader.MapManagerHelper;
import app.organicmaps.downloader.OfflineRegionWorker;
import app.organicmaps.sdk.bookmarks.data.Track;
import app.organicmaps.sdk.downloader.CountryItem;
import app.organicmaps.sdk.downloader.MapManager;
import app.organicmaps.sdk.util.ConnectionState;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.concurrency.UiThread;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

public final class OfflineTrackDialog extends DialogFragment
{
  private static final String TAG = "offline-track";
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable refresh = this::readStatus;
  private int generation;
  private boolean requested, autoPrepare;

  private static void capture(Track track, Consumer<Bundle> callback)
  {
    // Snapshot before another selected relation can reuse the temporary native track ID.
    double[] bounds = track.getOfflineBounds();
    Bundle args = new Bundle();
    args.putString("title", track.getTitle());
    args.putString("noticeKey", TrackNotice.key(track));
    args.putBoolean("relation", track.isRelationTrack());
    args.putDoubleArray("samples", WeatherFragment.offlineSamples(track));
    ThreadPool.getWorker().execute(() -> {
      args.putStringArray("maps", Track.nativeResolveOfflineMaps(bounds));
      UiThread.run(() -> callback.accept(args));
    });
  }

  public static void open(FragmentManager manager, Track track, boolean prepare)
  {
    capture(track, args -> {
      if (manager.isDestroyed() || manager.isStateSaved() || manager.findFragmentByTag(TAG) != null)
        return;
      args.putBoolean("prepare", prepare);
      var dialog = new OfflineTrackDialog();
      dialog.setArguments(args);
      dialog.showNow(manager, TAG);
    });
  }

  public static void inspect(Context app, Track track, Consumer<JSONObject> callback)
  {
    capture(track, args -> read(app, args, status -> {
              try
              {
                callback.accept(
                    new JSONObject()
                        .put("ok", true)
                        .put("type", "offline_pack")
                        .put("reference", "selection")
                        .put("maps_ready", status.done)
                        .put("maps_total", status.names.size())
                        .put("map_failures", status.failed)
                        .put("remaining_bytes", status.bytes)
                        .put("forecast_points", status.points)
                        .put("cached_forecasts", status.usable)
                        .put("fresh_forecasts", status.recent)
                        .put("ready", status.ready())
                        .put("action",
                             "The phone offers a Prepare offline data button. This check does not start downloads."));
              }
              catch (JSONException e)
              {
                throw new AssertionError(e);
              }
            }));
  }

  static List<Forecast.Point> points(double[] samples)
  {
    Map<String, Forecast.Point> unique = new LinkedHashMap<>();
    for (int i = 0; i + 3 < samples.length; i += 4)
    {
      if (!Double.isFinite(samples[i]) || !Double.isFinite(samples[i + 1]) || !Double.isFinite(samples[i + 3]))
        continue;
      Forecast.Point point = new Forecast.Point(samples[i], samples[i + 1], samples[i + 2]);
      unique.put(point.key(), point);
    }
    return new ArrayList<>(unique.values());
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle saved)
  {
    autoPrepare = saved == null && requireArguments().getBoolean("prepare");
    requested = saved != null && saved.getBoolean("requested");
    return new MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.pack_title, requireArguments().getString("title", "")))
        .setMessage(R.string.pack_checking)
        .setNeutralButton(R.string.pack_last_notice, null)
        .setNegativeButton(R.string.close, null)
        .setPositiveButton(R.string.pack_prepare, null)
        .create();
  }

  @Override
  public void onSaveInstanceState(@NonNull Bundle state)
  {
    super.onSaveInstanceState(state);
    state.putBoolean("requested", requested);
  }

  @Override
  public void onStart()
  {
    super.onStart();
    var action = ((AlertDialog) requireDialog()).getButton(AlertDialog.BUTTON_POSITIVE);
    ((AlertDialog) requireDialog()).getButton(AlertDialog.BUTTON_NEUTRAL).setVisibility(android.view.View.GONE);
    action.setEnabled(false);
    action.setOnClickListener(v -> prepare());
    if (autoPrepare)
    {
      autoPrepare = false;
      prepare();
    }
    else
      readStatus();
  }

  @Override
  public void onStop()
  {
    generation++;
    handler.removeCallbacks(refresh);
    super.onStop();
  }

  private String[] regions()
  {
    return requireArguments().getStringArray("maps");
  }

  private List<Forecast.Point> forecasts()
  {
    return points(requireArguments().getDoubleArray("samples"));
  }

  private void prepare()
  {
    Context context = requireContext();
    String[] ids = regions();
    List<Forecast.Point> points = forecasts();
    WeatherRefreshWorker.schedule(context, points, System.currentTimeMillis() + WeatherRefreshWorker.WATCH, 0);
    var missing = new ArrayList<String>();
    for (String id : ids)
      if (MapManager.isLeaf(id) && MapManager.nativeGetStatus(id) != CountryItem.STATUS_DONE)
        missing.add(id);
    if (!missing.isEmpty())
    {
      String[] pending = missing.toArray(new String[0]);
      MapManagerHelper.warnOn3g(context, MapManager.nativeGetDownloadSize(pending, true), () -> {
        if (ConnectionState.INSTANCE.isConnected())
          MapManagerHelper.startDownload(context, pending, true);
        else
          for (String id : pending)
            OfflineRegionWorker.enqueue(context, id);
        requested = true;
        if (isAdded() && getDialog() != null)
          readStatus();
      });
    }
    else
      requested = true;
    readStatus();
  }

  private record
      Status(List<String> names, int done, int failed, int running, long bytes, int points, int usable, int recent, @Nullable JSONObject notice)
  {
    boolean ready()
    {
      return !names.isEmpty() && done == names.size() && points > 0 && recent == points;
    }
  }

  private static void read(Context app, Bundle args, Consumer<Status> callback)
  {
    String[] ids = args.getStringArray("maps");
    List<Forecast.Point> points = points(args.getDoubleArray("samples"));
    ThreadPool.getStorage().execute(() -> {
      int cached = 0, fresh = 0;
      var store = new WeatherStore(app);
      for (var point : points)
      {
        Forecast f = store.read(point);
        if (f == null || f.availableDays(System.currentTimeMillis() / 1000).isEmpty())
          continue;
        cached++;
        if (WeatherStore.isFresh(f))
          fresh++;
      }
      final int usable = cached, recent = fresh;
      JSONObject notice = TrackNotice.read(app, args.getString("noticeKey"));
      UiThread.run(() -> {
        List<String> names = new ArrayList<>();
        List<String> knownIds = new ArrayList<>();
        int done = 0, failed = 0, running = 0;
        for (String id : ids)
        {
          if (!MapManager.isLeaf(id))
          {
            names.add(id);
            failed++;
            continue;
          }
          knownIds.add(id);
          names.add(MapManager.nativeGetName(id));
          switch (MapManager.nativeGetStatus(id))
          {
          case CountryItem.STATUS_DONE -> done++;
          case CountryItem.STATUS_FAILED -> failed++;
          case CountryItem.STATUS_ENQUEUED, CountryItem.STATUS_PROGRESS, CountryItem.STATUS_APPLYING -> running++;
          }
        }
        callback.accept(new Status(names, done, failed, running,
                                   MapManager.nativeGetRemainingDownloadSize(knownIds.toArray(new String[0]), true),
                                   points.size(), usable, recent, notice));
      });
    });
  }

  private void readStatus()
  {
    int version = ++generation;
    handler.removeCallbacks(refresh);
    Context app = requireContext().getApplicationContext();
    read(app, requireArguments(), status -> {
      if (generation != version || getDialog() == null)
        return;
      String size = Formatter.formatFileSize(app, status.bytes);
      String maps = status.names.isEmpty() ? getString(R.string.pack_no_map)
                                           : getString(R.string.pack_maps, status.done, status.names.size(), size)
                                                 + "\n" + String.join(" · ", status.names);
      String message = maps + "\n\n" + getString(R.string.pack_weather, status.usable, status.points, status.recent);
      if (requireArguments().getBoolean("relation"))
        message += "\n\n" + getString(R.string.pack_relation);
      if (status.failed > 0)
        message += "\n\n" + getString(R.string.pack_failed, status.failed);
      else if (status.ready())
        message += "\n\n" + getString(R.string.pack_ready);
      else if (requested || status.running > 0)
        message += "\n\n" + getString(R.string.pack_pending);
      var dialog = (AlertDialog) requireDialog();
      dialog.setMessage(message);
      var noticeButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
      noticeButton.setVisibility(status.notice == null ? android.view.View.GONE : android.view.View.VISIBLE);
      if (status.notice != null)
        noticeButton.setOnClickListener(v -> TrackNotice.show(requireContext(), status.notice));
      dialog.getButton(AlertDialog.BUTTON_POSITIVE)
          .setEnabled(!status.ready() && (!status.names.isEmpty() || status.points > 0));
      if (!status.ready())
        handler.postDelayed(refresh, 5000);
    });
  }
}
