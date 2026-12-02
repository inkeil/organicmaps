package app.organicmaps.weather;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import app.organicmaps.sdk.Framework;

/** The weather sheet owns one temporary marker, including when viewing a track. */
final class ForecastMarkers
{
  private final FrameLayout layer;
  private final Runnable viewportChanged;
  private Forecast.Point point;
  private ImageView pin;
  private double[] position;
  private final View.OnLayoutChangeListener layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> positionPin();

  ForecastMarkers(FrameLayout layer, Runnable viewportChanged)
  {
    this.layer = layer;
    this.viewportChanged = viewportChanged;
  }

  void clear()
  {
    if (pin == null)
      return;
    Framework.nativeWatchMapPoints(new double[0], null);
    layer.removeOnLayoutChangeListener(layoutListener);
    layer.removeView(pin);
    pin = null;
    point = null;
    position = null;
  }

  void show(Forecast.Point target, Drawable icon, String description, int background)
  {
    if (layer == null)
      return;
    if (pin == null)
    {
      int size = Math.round(36 * layer.getResources().getDisplayMetrics().density);
      pin = new ImageView(layer.getContext());
      GradientDrawable bg = new GradientDrawable();
      bg.setShape(GradientDrawable.OVAL);
      bg.setColor(background);
      pin.setBackground(bg);
      pin.setElevation(size / 14f);
      pin.setPadding(size / 6, size / 6, size / 6, size / 6);
      pin.setVisibility(View.INVISIBLE);
      layer.addView(pin, new FrameLayout.LayoutParams(size, size));
      layer.addOnLayoutChangeListener(layoutListener);
    }
    pin.setImageDrawable(icon);
    pin.setContentDescription(description);
    if (target.equals(point))
      return;
    point = target;
    Framework.nativeWatchMapPoints(new double[] {target.lat(), target.lon()}, xy -> {
      if (!target.equals(point))
        return;
      position = xy;
      positionPin();
      viewportChanged.run();
    });
  }

  private void positionPin()
  {
    if (pin == null || position == null || position.length != 2)
      return;
    int size = pin.getLayoutParams().width;
    pin.setTranslationX((float) position[0] * layer.getWidth() - size * .5f);
    pin.setTranslationY((float) position[1] * layer.getHeight() - size * .5f);
    pin.setVisibility(position[0] >= 0 && position[0] <= 1 && position[1] >= 0 && position[1] <= 1 ? View.VISIBLE
                                                                                                   : View.INVISIBLE);
  }
}
