package app.organicmaps.weather;

import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import app.organicmaps.sdk.Framework;
import java.util.*;

final class ForecastMarkers
{
  record Marker(Forecast.Point point, WeatherSymbol icon, String description, Runnable click)
  {
  }
  private final FrameLayout layer;
  private boolean watching;
  private double[] positions = {};
  private final View.OnLayoutChangeListener layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> position();

  ForecastMarkers(FrameLayout layer)
  {
    this.layer = layer;
  }

  void clear()
  {
    if (!watching)
      return;
    Framework.nativeWatchMapPoints(new double[0], null);
    watching = false;
    layer.removeOnLayoutChangeListener(layoutListener);
    layer.removeAllViews();
    positions = new double[0];
  }

  void show(List<Marker> markers, int background)
  {
    clear();
    if (layer == null || markers.isEmpty())
      return;
    int size = Math.round(40 * layer.getResources().getDisplayMetrics().density);
    double[] coords = new double[markers.size() * 2];
    for (int i = 0; i < markers.size(); ++i)
    {
      Marker m = markers.get(i);
      coords[2 * i] = m.point().lat();
      coords[2 * i + 1] = m.point().lon();
      ImageButton b = new ImageButton(layer.getContext());
      GradientDrawable bg = new GradientDrawable();
      bg.setShape(GradientDrawable.OVAL);
      bg.setColor(background);
      b.setBackground(bg);
      b.setElevation(size / 16f);
      b.setPadding(size / 5, size / 5, size / 5, size / 5);
      b.setImageDrawable(m.icon());
      b.setContentDescription(m.description());
      b.setOnClickListener(v -> m.click().run());
      b.setVisibility(View.INVISIBLE);
      layer.addView(b, new FrameLayout.LayoutParams(size, size));
    }
    layer.addOnLayoutChangeListener(layoutListener);
    watching = true;
    Framework.nativeWatchMapPoints(coords, xy -> {
      positions = xy;
      position();
    });
  }

  private void position()
  {
    for (int i = 0; i < layer.getChildCount() && 2 * i + 1 < positions.length; ++i)
    {
      View v = layer.getChildAt(i);
      float x = (float) positions[2 * i] * layer.getWidth() - v.getLayoutParams().width * .5f;
      float y = (float) positions[2 * i + 1] * layer.getHeight() - v.getLayoutParams().height;
      v.setTranslationX(x);
      v.setTranslationY(y);
      boolean visible = x >= 0 && y >= 0 && x + v.getLayoutParams().width <= layer.getWidth()
                     && y + v.getLayoutParams().height <= layer.getHeight();
      for (int j = 0; visible && j < i; ++j)
      {
        View earlier = layer.getChildAt(j);
        if (earlier.getVisibility() == View.VISIBLE)
          visible = Math.abs(x - earlier.getTranslationX()) >= v.getLayoutParams().width
                 || Math.abs(y - earlier.getTranslationY()) >= v.getLayoutParams().height;
      }
      v.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
    }
  }
}
