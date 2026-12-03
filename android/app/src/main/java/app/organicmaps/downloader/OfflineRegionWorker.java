package app.organicmaps.downloader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.work.*;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.downloader.CountryItem;
import app.organicmaps.sdk.downloader.MapManager;
import app.organicmaps.sdk.util.ConnectionState;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;

/** A map requested without a connection. Keep the process alive while the native download is running. */
public final class OfflineRegionWorker extends Worker implements MapManager.StorageCallback
{
  private final Handler main = new Handler(Looper.getMainLooper());
  private final CompletableFuture<Result> result = new CompletableFuture<>();
  private String region;
  private int subscription = -1;
  private boolean started, sawActive;
  private final Runnable checkIdle = this::finishIfCancelled;
  private final Runnable download = this::downloadWhenReady;

  public OfflineRegionWorker(@NonNull Context context, @NonNull WorkerParameters parameters)
  {
    super(context, parameters);
  }

  public static void enqueue(Context app, String region)
  {
    NetworkType network = MapManager.nativeIsDownloadOn3gEnabled() ? NetworkType.CONNECTED : NetworkType.UNMETERED;
    var job = new OneTimeWorkRequest.Builder(OfflineRegionWorker.class)
                  .setInputData(new Data.Builder().putString("region", region).build())
                  .setConstraints(new Constraints.Builder().setRequiredNetworkType(network).build())
                  .build();
    WorkManager.getInstance(app).enqueueUniqueWork("offline-map/" + region, ExistingWorkPolicy.KEEP, job);
  }

  @NonNull
  @Override
  public Result doWork()
  {
    region = getInputData().getString("region");
    if (region == null)
      return Result.failure();
    main.post(() -> {
      if (isStopped() || result.isDone())
        return;
      var app = MwmApplication.from(getApplicationContext());
      try
      {
        if (!app.getOrganicMaps().arePlatformAndCoreInitialized())
          app.initOrganicMaps();
        app.getOrganicMaps().getMapsReadiness().runWhenReady(download);
      }
      catch (IOException | RuntimeException e)
      {
        result.complete(Result.retry());
      }
    });
    try
    {
      return result.get(8, TimeUnit.MINUTES);
    }
    catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
      return Result.retry();
    }
    catch (ExecutionException | TimeoutException e)
    {
      return Result.retry();
    }
    finally
    {
      result.complete(Result.retry());
      main.post(() -> {
        MwmApplication.from(getApplicationContext()).getOrganicMaps().getMapsReadiness().cancel(download);
        main.removeCallbacks(checkIdle);
        if (subscription >= 0)
          MapManager.nativeUnsubscribe(subscription);
      });
    }
  }

  private void downloadWhenReady()
  {
    if (isStopped() || result.isDone())
      return;
    if (!MapManager.isLeaf(region))
    {
      result.complete(Result.failure());
      return;
    }
    if (MapManager.nativeGetStatus(region) == CountryItem.STATUS_DONE)
    {
      result.complete(Result.success());
      return;
    }
    if (ConnectionState.INSTANCE.isMobileConnected() && !MapManager.nativeIsDownloadOn3gEnabled())
    {
      result.complete(Result.retry());
      return;
    }
    String[] ids = {region};
    if (!MapManager.nativeHasSpaceToDownloadAmount(MapManager.nativeGetDownloadSize(ids, true)))
    {
      result.complete(Result.failure());
      return;
    }
    subscription = MapManager.nativeSubscribe(this);
    if (MapManager.nativeGetStatus(region) == CountryItem.STATUS_FAILED)
      MapManager.retryDownload(region);
    MapManager.startDownload(ids, true);
    started = true;
    check();
  }

  private void check()
  {
    int status = MapManager.nativeGetStatus(region);
    if (status == CountryItem.STATUS_DONE)
      result.complete(Result.success());
    else if (status == CountryItem.STATUS_FAILED)
      result.complete(MapManager.nativeGetError(region) == CountryItem.ERROR_OOM ? Result.failure() : Result.retry());
    else if (status == CountryItem.STATUS_UNKNOWN)
      result.complete(Result.failure());
    else if (status == CountryItem.STATUS_PROGRESS || status == CountryItem.STATUS_APPLYING
             || status == CountryItem.STATUS_ENQUEUED)
    {
      sawActive = true;
      main.removeCallbacks(checkIdle);
    }
    else if (sawActive)
    {
      main.removeCallbacks(checkIdle);
      main.postDelayed(checkIdle, 1500);
    }
  }

  private void finishIfCancelled()
  {
    if (result.isDone())
      return;
    int status = MapManager.nativeGetStatus(region);
    // Let an explicit cancellation in the normal map downloader stand.
    if (status == CountryItem.STATUS_DOWNLOADABLE || status == CountryItem.STATUS_UPDATABLE)
      result.complete(Result.success());
  }

  @Override
  public void onStopped()
  {
    super.onStopped();
    result.complete(Result.retry());
  }

  @Override
  public void onStatusChanged(List<MapManager.StorageCallbackData> changes)
  {
    if (started && changes.stream().anyMatch(change -> region.equals(change.countryId)))
      check();
  }

  @Override
  public void onProgress(String countryId, MapManager.Progress progress)
  {}
}
