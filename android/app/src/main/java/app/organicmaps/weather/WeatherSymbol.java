package app.organicmaps.weather;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import androidx.annotation.NonNull;
import app.organicmaps.R;

/** Locally drawn WMO symbols. Each kind also has a textual name for accessibility. */
final class WeatherSymbol extends Drawable
{
  final int label;
  private final boolean day;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final int ink;

  WeatherSymbol(Forecast.Hour hour, int ink)
  {
    this.ink = ink;
    day = hour.daylight();
    label = label(hour.code());
    paint.setStrokeCap(Paint.Cap.ROUND);
    paint.setStrokeJoin(Paint.Join.ROUND);
  }

  static int label(int code)
  {
    return switch (code)
    {
      case 0, 1 -> R.string.weather_clear;
      case 2 -> R.string.weather_partly;
      case 3 -> R.string.weather_cloud;
      case 45, 48 -> R.string.weather_fog;
      case 51, 53, 55, 61, 63, 65, 80, 81, 82 -> R.string.weather_rain;
      case 56, 57, 66, 67 -> R.string.weather_ice;
      case 71, 73, 75, 77, 85, 86 -> R.string.weather_snow;
      case 95, 96, 99 -> R.string.weather_storm;
      default -> R.string.weather_unknown;
    };
  }

  @Override
  public void draw(@NonNull Canvas c)
  {
    Rect b = getBounds();
    c.save();
    c.translate(b.exactCenterX(), b.exactCenterY());
    float scale = Math.min(b.width(), b.height()) / 28f;
    c.scale(scale, scale);
    c.translate(-14, -14);
    paint.setColor(ink);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(1.8f);
    if (label == R.string.weather_clear || label == R.string.weather_partly)
    {
      c.save();
      if (label == R.string.weather_partly)
      {
        c.translate(1, -1);
        c.scale(.72f, .72f);
      }
      if (day)
      {
        c.drawCircle(14, 14, 5, paint);
        for (int i = 0; i < 8; i++)
        {
          c.drawLine(14, 3, 14, 6, paint);
          c.rotate(45, 14, 14);
        }
      }
      else
      {
        Path moon = new Path();
        moon.moveTo(17, 4);
        moon.cubicTo(3, 4, 3, 26, 22, 22);
        moon.cubicTo(12, 20, 10, 12, 17, 4);
        moon.close();
        c.drawPath(moon, paint);
      }
      c.restore();
    }
    if (label == R.string.weather_fog)
    {
      for (int y = 8; y <= 20; y += 4)
        c.drawLine(y % 8 == 0 ? 4 : 7, y, y % 8 == 0 ? 21 : 24, y, paint);
    }
    else if (label == R.string.weather_unknown)
    {
      c.drawCircle(14, 14, 8, paint);
      c.drawLine(11, 14, 17, 14, paint);
    }
    else if (label != R.string.weather_clear)
    {
      Path cloud = new Path();
      cloud.moveTo(7, 17);
      cloud.cubicTo(0, 17, 2, 8, 9, 9);
      cloud.cubicTo(12, 1, 22, 4, 22, 10);
      cloud.cubicTo(28, 10, 28, 17, 22, 17);
      cloud.close();
      c.drawPath(cloud, paint);
      if (label == R.string.weather_rain || label == R.string.weather_ice)
        for (int x = 9; x <= 21; x += 6)
          c.drawLine(x, 20, x - 2, 24, paint);
      if (label == R.string.weather_snow || label == R.string.weather_ice)
      {
        c.save();
        for (int i = 0; i < 3; ++i)
        {
          c.drawLine(9, 22, 17, 22, paint);
          c.rotate(60, 13, 22);
        }
        c.restore();
      }
      if (label == R.string.weather_storm)
      {
        Path bolt = new Path();
        bolt.moveTo(15, 17);
        bolt.lineTo(11, 22);
        bolt.lineTo(16, 22);
        bolt.lineTo(12, 27);
        c.drawPath(bolt, paint);
      }
    }
    c.restore();
  }
  @Override
  public void setAlpha(int alpha)
  {
    paint.setAlpha(alpha);
  }
  @Override
  public void setColorFilter(ColorFilter filter)
  {
    paint.setColorFilter(filter);
  }
  @Override
  public int getOpacity()
  {
    return android.graphics.PixelFormat.TRANSLUCENT;
  }
}
