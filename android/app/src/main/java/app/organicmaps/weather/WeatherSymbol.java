package app.organicmaps.weather;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;
import app.organicmaps.R;

/** Locally drawn WMO symbols. Each kind also has a textual name for accessibility. */
final class WeatherSymbol extends Drawable
{
  private enum Kind
  {
    SUN(R.string.weather_clear, 0xFFA55B00, 0xFFFFD166),
    MOON(R.string.weather_clear, 0xFF5551A9, 0xFFBCBBFF),
    PARTLY(R.string.weather_partly, 0xFF526477, 0xFFB6C5D1),
    CLOUD(R.string.weather_cloud, 0xFF526477, 0xFFB6C5D1),
    FOG(R.string.weather_fog, 0xFF626F71, 0xFFAFBEC0),
    RAIN(R.string.weather_rain, 0xFF1266AA, 0xFF79C5FF),
    ICE(R.string.weather_ice, 0xFF006D61, 0xFF6FE5C8),
    SNOW(R.string.weather_snow, 0xFF00728A, 0xFF87E2F5),
    STORM(R.string.weather_storm, 0xFF7B3FAA, 0xFFD9A6FF),
    UNKNOWN(R.string.weather_unknown, 0, 0);

    final int label, onLight, onDark;
    Kind(int label, int onLight, int onDark)
    {
      this.label = label;
      this.onLight = onLight;
      this.onDark = onDark;
    }
  }

  private final Kind kind, sky;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final boolean darkBackground;
  private final int foreground;
  private int alpha = 255;

  WeatherSymbol(Forecast.Hour hour, int foreground, int background)
  {
    this(hour.code(), hour.daylight(), foreground, background);
  }

  WeatherSymbol(int code, boolean day, int foreground, int background)
  {
    this.foreground = foreground;
    darkBackground = ColorUtils.calculateLuminance(background) < 0.35;
    sky = day ? Kind.SUN : Kind.MOON;
    kind = kind(code);
    paint.setStrokeCap(Paint.Cap.ROUND);
    paint.setStrokeJoin(Paint.Join.ROUND);
  }

  static int label(int code)
  {
    return kind(code).label;
  }

  private static Kind kind(int code)
  {
    return switch (code)
    {
      case 0, 1 -> Kind.SUN;
      case 2 -> Kind.PARTLY;
      case 3 -> Kind.CLOUD;
      case 45, 48 -> Kind.FOG;
      case 51, 53, 55, 61, 63, 65, 80, 81, 82 -> Kind.RAIN;
      case 56, 57, 66, 67 -> Kind.ICE;
      case 71, 73, 75, 77, 85, 86 -> Kind.SNOW;
      case 95, 96, 99 -> Kind.STORM;
      default -> Kind.UNKNOWN;
    };
  }

  private void useColor(Kind part)
  {
    int color = part == Kind.UNKNOWN ? foreground : darkBackground ? part.onDark : part.onLight;
    paint.setColor(color);
    paint.setAlpha(Color.alpha(color) * alpha / 255);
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
    useColor(kind);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(1.8f);
    if (kind == Kind.SUN || kind == Kind.PARTLY)
    {
      c.save();
      useColor(sky);
      if (kind == Kind.PARTLY)
      {
        c.translate(1, -1);
        c.scale(.72f, .72f);
      }
      if (sky == Kind.SUN)
      {
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(alpha / 3);
        c.drawCircle(14, 14, 5, paint);
        useColor(sky);
        paint.setStyle(Paint.Style.STROKE);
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
    if (kind == Kind.FOG)
    {
      for (int y = 8; y <= 20; y += 4)
        c.drawLine(y % 8 == 0 ? 4 : 7, y, y % 8 == 0 ? 21 : 24, y, paint);
    }
    else if (kind == Kind.UNKNOWN)
    {
      c.drawCircle(14, 14, 8, paint);
      c.drawLine(11, 14, 17, 14, paint);
    }
    else if (kind != Kind.SUN)
    {
      useColor(kind);
      Path cloud = new Path();
      cloud.moveTo(7, 17);
      cloud.cubicTo(0, 17, 2, 8, 9, 9);
      cloud.cubicTo(12, 1, 22, 4, 22, 10);
      cloud.cubicTo(28, 10, 28, 17, 22, 17);
      cloud.close();
      paint.setStyle(Paint.Style.FILL);
      paint.setAlpha(alpha / 4);
      c.drawPath(cloud, paint);
      useColor(kind);
      paint.setStyle(Paint.Style.STROKE);
      c.drawPath(cloud, paint);
      if (kind == Kind.RAIN || kind == Kind.ICE)
        for (int x = 9; x <= 21; x += 6)
          c.drawLine(x, 20, x - 2, 24, paint);
      if (kind == Kind.SNOW || kind == Kind.ICE)
      {
        c.save();
        for (int i = 0; i < 3; ++i)
        {
          c.drawLine(9, 22, 17, 22, paint);
          c.rotate(60, 13, 22);
        }
        c.restore();
      }
      if (kind == Kind.STORM)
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
  // The map FAB uses intrinsic bounds to scale its drawable into the icon slot.
  @Override
  public int getIntrinsicWidth()
  {
    return 28;
  }
  @Override
  public int getIntrinsicHeight()
  {
    return 28;
  }

  @Override
  public void setAlpha(int alpha)
  {
    this.alpha = alpha;
    invalidateSelf();
  }
  @Override
  public void setColorFilter(ColorFilter filter)
  {
    paint.setColorFilter(filter);
    invalidateSelf();
  }
  @Override
  public int getOpacity()
  {
    return android.graphics.PixelFormat.TRANSLUCENT;
  }
}
