package app.organicmaps.weather;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import androidx.work.ExistingWorkPolicy;
import androidx.work.ListenableWorker.Result;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.WorkerParameters;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.OrganicMaps;
import app.organicmaps.sdk.util.NetworkPolicy;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, manifest = Config.NONE, shadows = WeatherRefreshWorkerTest.Sdk.class)
public class WeatherRefreshWorkerTest
{
  @Implements(OrganicMaps.class)
  public static class Sdk
  {
    @Implementation
    protected static void __staticInitializer__()
    {}
  }

  @Test
  public void reconnectRefreshesSavedPointsAndStopsAfterTheWatchExpires() throws Exception
  {
    Context context = ApplicationProvider.getApplicationContext();
    var point = new Forecast.Point(40.1, 116.2, 850);
    long until = System.currentTimeMillis() + WeatherRefreshWorker.WATCH;
    WorkManager queue = mock(WorkManager.class);
    MwmApplication app = mock(MwmApplication.class);
    OrganicMaps core = mock(OrganicMaps.class);
    when(app.getOrganicMaps()).thenReturn(core);
    when(core.arePlatformAndCoreInitialized()).thenReturn(true);
    try (var jobs = mockStatic(WorkManager.class); var application = mockStatic(MwmApplication.class);
         var network = mockStatic(NetworkPolicy.class); var stores = mockConstruction(WeatherStore.class))
    {
      jobs.when(() -> WorkManager.getInstance(context)).thenReturn(queue);
      application.when(() -> MwmApplication.from(context)).thenReturn(app);
      WeatherRefreshWorker.schedule(context, List.of(point, point), until, 0);
      var request = ArgumentCaptor.forClass(OneTimeWorkRequest.class);
      verify(queue).enqueueUniqueWork(anyString(), eq(ExistingWorkPolicy.KEEP), request.capture());
      var spec = request.getValue().getWorkSpec();
      assertEquals(NetworkType.CONNECTED, spec.constraints.getRequiredNetworkType());
      assertArrayEquals(new String[] {point.key()}, spec.input.getStringArray("points"));

      WorkerParameters params = mock(WorkerParameters.class);
      when(params.getInputData()).thenReturn(spec.input);
      WeatherRefreshWorker worker = new WeatherRefreshWorker(context, params);
      network.when(NetworkPolicy::getCurrentNetworkUsageStatus).thenReturn(false, true);
      assertEquals(Result.retry(), worker.doWork());
      assertTrue(stores.constructed().isEmpty());
      assertEquals(Result.success(), worker.doWork());
      verify(stores.constructed().get(0)).refresh(List.of(point));
      verify(queue, times(2)).enqueueUniqueWork(anyString(), eq(ExistingWorkPolicy.KEEP), request.capture());
      assertEquals(WeatherStore.FRESH, request.getValue().getWorkSpec().initialDelay);
      assertEquals(until, request.getValue().getWorkSpec().input.getLong("until", 0));

      WeatherRefreshWorker.schedule(context, List.of(point), System.currentTimeMillis() - 1, 0);
      verifyNoMoreInteractions(queue);
    }
  }
}
