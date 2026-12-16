package com.vijay.mall.label.render;

import com.vijay.mall.label.domain.PrintJob;
import com.vijay.mall.label.domain.RollLayout;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

/**
 * Roll labels as black-and-white pictures at the printer's own resolution, one per row of the roll, for the Windows program to print
 * through the printer's driver at the exact sticker size. Unlike a PDF opened in the browser, the driver then cannot pick its own
 * paper, turn the label sideways or spread one label over two stickers; unlike TSPL it works with any label printer.
 */
public class ImageLabelRenderer {
  private final PdfLabelRenderer pdf;

  /** Creates the renderer on top of the PDF one, so the pictures look exactly like the PDF preview. */
  public ImageLabelRenderer(PdfLabelRenderer pdf) { this.pdf = pdf; }

  /**
   * The description the Windows program prints: {@code widthMm} and {@code heightMm} of one row of the roll (the paper size),
   * {@code dpi}, the offsets, and {@code pages}, one PNG (base64) per printed row in order.
   */
  public Map<String, Object> render(PrintJob job) {
    byte[] bytes = pdf.render(job);
    List<String> pages = new ArrayList<>();
    try (PDDocument doc = Loader.loadPDF(bytes)) {
      PDFRenderer r = new PDFRenderer(doc);
      String last = null;
      for (int i = 0; i < doc.getNumberOfPages(); i++) {
        // copies of one label are the same picture: draw it once
        if (i > 0 && last != null && sameAsPrevious(job, i)) {
          pages.add(last);
          continue;
        }
        BufferedImage img = r.renderImageWithDPI(i, job.dpi(), ImageType.BINARY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        last = Base64.getEncoder().encodeToString(out.toByteArray());
        pages.add(last);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("widthMm", RollLayout.rowWidthMm(job.template()));
    m.put("heightMm", job.template().heightMm());
    m.put("dpi", job.dpi());
    m.put("offsetXMm", job.offsetXMm());
    m.put("offsetYMm", job.offsetYMm());
    m.put("pages", pages);
    return m;
  }

  /** Whether page {@code index} repeats the row before it (a row printed several times in a row). */
  private static boolean sameAsPrevious(PrintJob job, int index) {
    int page = 0;
    for (RollLayout.Row row : RollLayout.rows(job)) {
      if (index < page + row.repeat()) return index > page;
      page += row.repeat();
    }
    return false;
  }
}
