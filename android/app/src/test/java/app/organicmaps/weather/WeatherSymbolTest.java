package app.organicmaps.weather;

import static org.junit.Assert.*;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import androidx.core.graphics.ColorUtils;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class WeatherSymbolTest
{
  private Set<Integer> colors(int code, boolean day, int background)
  {
    Bitmap bitmap = Bitmap.createBitmap(56, 56, Bitmap.Config.ARGB_8888);
    var symbol = new WeatherSymbol(code, day, Color.GRAY, background);
    symbol.setBounds(0, 0, 56, 56);
    symbol.draw(new Canvas(bitmap));
    Set<Integer> colors = new HashSet<>();
    for (int y = 0; y < bitmap.getHeight(); ++y)
      for (int x = 0; x < bitmap.getWidth(); ++x)
      {
        int pixel = bitmap.getPixel(x, y);
        if (Color.alpha(pixel) == 255)
          colors.add(pixel);
      }
    assertFalse(colors.isEmpty());
    return colors;
  }

  @Test
  public void weatherAndNightSymbolsKeepTheirDistinctColorsOnBothSurfaces()
  {
    for (int background : new int[] {Color.WHITE, 0xff202428})
    {
      Set<Integer> seen = new HashSet<>();
      for (int code : new int[] {0, 3, 45, 61, 66, 71, 95})
      {
        Set<Integer> drawn = colors(code, true, background);
        assertTrue(Collections.disjoint(seen, drawn));
        seen.addAll(drawn);
        for (int color : drawn)
          assertTrue(ColorUtils.calculateContrast(color, background) >= 3.0);
      }
      assertTrue(Collections.disjoint(seen, colors(0, false, background)));
      for (boolean day : new boolean[] {true, false})
      {
        Set<Integer> partly = colors(2, day, background);
        assertTrue(partly.containsAll(colors(0, day, background)));
        assertTrue(partly.containsAll(colors(3, day, background)));
      }
    }
    assertNotEquals(colors(61, true, Color.WHITE), colors(61, true, Color.BLACK));
  }
}
