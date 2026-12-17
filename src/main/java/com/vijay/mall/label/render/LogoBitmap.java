package com.vijay.mall.label.render;

import com.vijay.mall.label.domain.LabelElement;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;

/**
 * The shop logo as printer dots: fitted in its box with its proportions kept, on white (transparent parts stay white), and turned
 * into black and white with error diffusion so that colours and shades come out as dot patterns instead of solid black or nothing.
 */
final class LogoBitmap {
  /** Logos already converted, by picture and size; a print job repeats the same logo on every label. */
  private static final Map<String, Placed> CACHE = new ConcurrentHashMap<>();

  /**
   * A converted logo and where it goes.
   *
   * @param x left edge in dots
   * @param y top edge in dots
   */
  record Placed(int x, int y, GujaratiRenderer.Bitmap bitmap) {}

  private LogoBitmap() { }

  /** The logo of the element at the given resolution and offset; null when the picture cannot be read. */
  static Placed of(LabelElement.Logo l, int dpi, int dx, int dy) {
    if (l.picture() == null || l.picture().length == 0) return null;
    int boxW = PrinterSupport.dots(l.widthMm(), dpi), boxH = PrinterSupport.dots(l.heightMm(), dpi);
    if (boxW < 4 || boxH < 4) return null;
    String key = java.util.Arrays.hashCode(l.picture()) + ":" + l.picture().length + ":" + boxW + "x" + boxH;
    Placed fitted = CACHE.computeIfAbsent(key, k -> convert(l.picture(), boxW, boxH));
    if (fitted == null || fitted.bitmap() == null) return null;
    if (CACHE.size() > 64) CACHE.clear();
    return new Placed(Math.max(0, PrinterSupport.dots(l.xMm(), dpi) + dx + fitted.x()), Math.max(0, PrinterSupport.dots(l.yMm(), dpi) + dy + fitted.y()),
        fitted.bitmap());
  }

  private static Placed convert(byte[] picture, int boxW, int boxH) {
    BufferedImage src;
    try {
      src = ImageIO.read(new ByteArrayInputStream(picture));
    } catch (IOException | RuntimeException e) {
      return new Placed(0, 0, null);
    }
    if (src == null || src.getWidth() == 0 || src.getHeight() == 0) return new Placed(0, 0, null);
    double scale = Math.min((double) boxW / src.getWidth(), (double) boxH / src.getHeight());
    int w = Math.max(1, (int) Math.round(src.getWidth() * scale)), h = Math.max(1, (int) Math.round(src.getHeight() * scale));
    BufferedImage grey = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
    Graphics2D g = grey.createGraphics();
    g.setColor(Color.WHITE);
    g.fillRect(0, 0, w, h);
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
    g.drawImage(src, 0, 0, w, h, null);
    g.dispose();
    float[] v = new float[w * h];
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) v[y * w + x] = grey.getRaster().getSample(x, y, 0);
    byte[] out = new byte[w * h];
    // Floyd-Steinberg error diffusion
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        int i = y * w + x;
        float old = v[i];
        float now = old < 128 ? 0 : 255;
        out[i] = (byte) (now == 0 ? 0 : 255);
        float err = old - now;
        if (x + 1 < w) v[i + 1] += err * 7 / 16;
        if (y + 1 < h) {
          if (x > 0) v[i + w - 1] += err * 3 / 16;
          v[i + w] += err * 5 / 16;
          if (x + 1 < w) v[i + w + 1] += err / 16;
        }
      }
    }
    return new Placed((boxW - w) / 2, (boxH - h) / 2, new GujaratiRenderer.Bitmap(w, h, out));
  }
}
