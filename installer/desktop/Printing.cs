// Prints straight to a Windows printer, without the print dialog: receipts as text (through the printer's own driver, so any printer works and
// Gujarati is drawn correctly), the bill with its logo and lines, labels as pictures at the sticker size, and label files as raw printer
// commands (TSPL, ZPL, ESC/POS).
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Drawing.Printing;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;

namespace VijaySuperMall
{
  static class Printing
  {
    // Papers up to this width (in 1/100 inch, about 110 mm) are receipt rolls: the page is made as long as the receipt.
    const int RollWidth = 433;

    public static List<string> Printers()
    {
      List<string> names = new List<string>();
      foreach (string n in PrinterSettings.InstalledPrinters) names.Add(n);
      names.Sort(StringComparer.CurrentCultureIgnoreCase);
      return names;
    }

    public static string DefaultPrinter()
    {
      PrinterSettings s = new PrinterSettings();
      return s.IsValid ? s.PrinterName : "";
    }

    static string Check(string printer)
    {
      if (string.IsNullOrEmpty(printer)) throw new ArgumentException("No printer is chosen.");
      PrinterSettings s = new PrinterSettings();
      s.PrinterName = printer;
      if (!s.IsValid) throw new ArgumentException("The printer \"" + printer + "\" is not installed on this PC.");
      return printer;
    }

    // Prints monospaced text of "columns" characters per line (32 = 58 mm paper, 48 = 80 mm paper).
    // toFile is only for testing, with a printer that writes files.
    public static void PrintText(string printer, string text, int columns, string title, string toFile)
    {
      if (string.IsNullOrEmpty(text)) throw new ArgumentException("Nothing to print.");
      columns = Math.Max(20, Math.Min(80, columns));
      string[] lines = text.Replace("\r\n", "\n").TrimEnd('\n', ' ').Split('\n');
      using (PrintDocument doc = new PrintDocument())
      {
        doc.PrinterSettings.PrinterName = Check(printer);
        doc.DocumentName = string.IsNullOrEmpty(title) ? "Receipt" : title;
        doc.PrintController = new StandardPrintController(); // no "printing page 1" window
        doc.OriginAtMargins = false;                         // draw from the edge of what the printer can reach
        if (toFile != null) { doc.PrinterSettings.PrintToFile = true; doc.PrinterSettings.PrintFileName = toFile; }

        PageSettings page = doc.DefaultPageSettings;
        page.Landscape = false;
        float paperMm = columns >= 48 ? 80f : 58f;
        // a receipt printed on an A4 printer keeps the width of receipt paper instead of filling the sheet
        float width = Math.Min(page.PrintableArea.Width, (paperMm - 4f) / 25.4f * 100f);
        StringFormat format = new StringFormat(StringFormat.GenericTypographic);
        format.FormatFlags |= StringFormatFlags.MeasureTrailingSpaces | StringFormatFlags.NoWrap;

        float size, lineHeight;
        using (Graphics g = doc.PrinterSettings.CreateMeasurementGraphics(page))
        using (Font probe = new Font("Consolas", 10f))
        {
          g.PageUnit = GraphicsUnit.Display;
          size = 10f * width / g.MeasureString(new string('0', columns), probe, int.MaxValue, format).Width;
          size = Math.Min(size, 11f);
          using (Font f = new Font("Consolas", size)) lineHeight = f.GetHeight(g) * 1.08f;
        }
        if (page.PaperSize.Width > 0 && page.PaperSize.Width <= RollWidth)
        {
          float unprintable = Math.Max(0, page.PaperSize.Height - page.PrintableArea.Height);
          int height = (int)Math.Ceiling(lines.Length * lineHeight + unprintable + 20);
          page.PaperSize = new PaperSize("Receipt", page.PaperSize.Width, Math.Max(height, 200));
        }

        int next = 0;
        doc.PrintPage += delegate(object o, PrintPageEventArgs e)
        {
          float bottom = e.PageSettings.PrintableArea.Height;
          float y = 0;
          using (Font f = new Font("Consolas", size, FontStyle.Bold)) // bold: thin letters come out pale on receipt paper
          {
            while (next < lines.Length && (y == 0 || y + lineHeight <= bottom))
            {
              e.Graphics.DrawString(lines[next++], f, Brushes.Black, 0, y, format);
              y += lineHeight;
            }
          }
          e.HasMorePages = next < lines.Length;
        };
        doc.Print();
      }
    }

    // ---- the bill: texts, lines and the logo at places (in mm) that the page worked out ----
    static float Num(IDictionary<string, object> o, string key)
    {
      object v;
      return o.TryGetValue(key, out v) && v != null ? Convert.ToSingle(v, CultureInfo.InvariantCulture) : 0f;
    }

    static string Str(IDictionary<string, object> o, string key)
    {
      object v;
      return o.TryGetValue(key, out v) && v != null ? Convert.ToString(v, CultureInfo.InvariantCulture) : "";
    }

    // "bill" has widthMm, heightMm, ops, breaks and ink (how much thicker, in mm, every letter and line is drawn: darker paper)
    // (see bill_doc.dart of the app); "logo" is a PNG file, or null.
    public static void PrintBill(string printer, IDictionary<string, object> bill, byte[] logo, string title, string toFile)
    {
      float width = Num(bill, "widthMm"), height = Num(bill, "heightMm");
      object[] ops = Items(bill, "ops");
      float ink = Math.Max(0f, Math.Min(0.4f, Num(bill, "ink")));
      if (ops.Length == 0 || width <= 0 || height <= 0) throw new ArgumentException("Nothing to print.");
      List<float> breaks = new List<float>();
      foreach (object b in Items(bill, "breaks")) breaks.Add(Convert.ToSingle(b, CultureInfo.InvariantCulture));
      using (PrintDocument doc = new PrintDocument())
      using (MemoryStream png = new MemoryStream(logo ?? new byte[0]))
      using (Image picture = logo == null || logo.Length == 0 ? null : Image.FromStream(png))
      {
        doc.PrinterSettings.PrinterName = Check(printer);
        doc.DocumentName = string.IsNullOrEmpty(title) ? "Bill" : title;
        doc.PrintController = new StandardPrintController();
        doc.OriginAtMargins = false;
        if (toFile != null) { doc.PrinterSettings.PrintToFile = true; doc.PrinterSettings.PrintFileName = toFile; }
        PageSettings page = doc.DefaultPageSettings;
        page.Landscape = false;
        // a little smaller when the printer reaches less of the paper than usual
        float reach = page.PrintableArea.Width * 0.254f;
        float scale = reach > 0 && reach < width ? reach / width : 1f;
        if (page.PaperSize.Width > 0 && page.PaperSize.Width <= RollWidth)
        {
          float unprintable = Math.Max(0, page.PaperSize.Height - page.PrintableArea.Height);
          int length = (int)Math.Ceiling(height * scale / 0.254f + unprintable + 2);   // ends on the frame line
          page.PaperSize = new PaperSize("Bill", page.PaperSize.Width, Math.Max(length, 200));
        }

        float done = 0;
        doc.PrintPage += delegate(object o, PrintPageEventArgs e)
        {
          float room = e.PageSettings.PrintableArea.Height * 0.254f / scale;
          float to = height;
          if (height - done > room)
          {
            to = done + room;
            foreach (float b in breaks) if (b > done + 1 && b <= done + room) to = b;
          }
          Graphics g = e.Graphics;
          g.PageUnit = GraphicsUnit.Millimeter;
          g.ScaleTransform(scale, scale);
          g.SetClip(new RectangleF(0, 0, width, to - done));
          g.TranslateTransform(0, -done);
          foreach (object op in ops) Draw(g, (IDictionary<string, object>)op, picture, scale, ink);
          done = to;
          e.HasMorePages = done < height - 0.5f;
        };
        doc.Print();
      }
    }

    static object[] Items(IDictionary<string, object> o, string key)
    {
      object v;
      if (!o.TryGetValue(key, out v) || v == null) return new object[0];
      System.Collections.ArrayList list = v as System.Collections.ArrayList;
      return list != null ? list.ToArray() : (object[])v;
    }

    static void Draw(Graphics g, IDictionary<string, object> o, Image logo, float scale, float ink)
    {
      float x = Num(o, "x"), y = Num(o, "y");
      switch (Str(o, "t"))
      {
        case "line":
          using (Pen p = new Pen(Color.Black, Num(o, "w") + ink / 2))
          {
            if (Str(o, "d") == "True") { p.DashStyle = DashStyle.Custom; p.DashPattern = new float[] { 4f, 2.4f }; }
            g.DrawLine(p, x, y, Num(o, "x2"), Num(o, "y2"));
          }
          break;
        case "logo":
          if (logo != null) DrawLogo(g, logo, new RectangleF(x, y, Num(o, "w"), Num(o, "h")), scale);
          break;
        case "text":
          bool bold = Str(o, "b") == "True";
          FontStyle style = bold ? FontStyle.Bold : FontStyle.Regular;
          float size = Num(o, "s") * 25.4f / 72f;
          // drawn as filled shapes with a thicker edge, not as printer text: solid black on every driver
          using (FontFamily family = Family())
          using (GraphicsPath path = new GraphicsPath())
          using (Pen edge = new Pen(Color.Black, ink))
          using (StringFormat format = new StringFormat(StringFormat.GenericTypographic))
          {
            format.FormatFlags |= StringFormatFlags.NoWrap | StringFormatFlags.NoClip;
            string a = Str(o, "a");
            format.Alignment = a == "c" ? StringAlignment.Center : a == "r" ? StringAlignment.Far : StringAlignment.Near;
            float ascent = size * family.GetCellAscent(style) / family.GetEmHeight(style);
            path.AddString(Str(o, "v"), family, (int)style, size, new PointF(x, y - ascent), format);
            edge.LineJoin = LineJoin.Round;
            g.FillPath(Brushes.Black, path);
            if (ink > 0) g.DrawPath(edge, path);
          }
          break;
      }
    }

    static FontFamily Family()
    {
      try { return new FontFamily("Cambria"); }
      catch (ArgumentException) { return new FontFamily(System.Drawing.Text.GenericFontFamilies.Serif); }
    }

    // Pure black and white dots of exactly the printer's size: a receipt printer turns grey edges into a rough pattern.
    static void DrawLogo(Graphics g, Image logo, RectangleF at, float scale)
    {
      int w = Math.Max(1, (int)Math.Round(at.Width * scale / 25.4f * g.DpiX)), h = Math.Max(1, (int)Math.Round(at.Height * scale / 25.4f * g.DpiY));
      if (w > logo.Width * 2) { w = logo.Width * 2; h = logo.Height * 2; }
      using (Bitmap dots = new Bitmap(w, h, PixelFormat.Format24bppRgb))
      {
        using (Graphics b = Graphics.FromImage(dots))
        {
          b.Clear(Color.White);
          b.InterpolationMode = InterpolationMode.HighQualityBicubic;
          b.PixelOffsetMode = PixelOffsetMode.HighQuality;
          b.DrawImage(logo, 0, 0, w, h);
        }
        using (Bitmap black = dots.Clone(new Rectangle(0, 0, w, h), PixelFormat.Format24bppRgb))
        using (ImageAttributes cut = new ImageAttributes())
        {
          cut.SetThreshold(0.5f);
          using (Graphics b = Graphics.FromImage(black)) b.DrawImage(dots, new Rectangle(0, 0, w, h), 0, 0, w, h, GraphicsUnit.Pixel, cut);
          InterpolationMode was = g.InterpolationMode;
          g.InterpolationMode = InterpolationMode.NearestNeighbor;
          g.DrawImage(black, at);
          g.InterpolationMode = was;
        }
      }
    }

    // ---- raw bytes through the Windows spooler ----
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    class DocInfo
    {
      public string Name;
      public string OutputFile;
      public string DataType;
    }

    [DllImport("winspool.drv", EntryPoint = "OpenPrinterW", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern bool OpenPrinter(string name, out IntPtr printer, IntPtr defaults);
    [DllImport("winspool.drv", SetLastError = true)]
    static extern bool ClosePrinter(IntPtr printer);
    [DllImport("winspool.drv", EntryPoint = "StartDocPrinterW", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern int StartDocPrinter(IntPtr printer, int level, [In] DocInfo info);
    [DllImport("winspool.drv", SetLastError = true)]
    static extern bool EndDocPrinter(IntPtr printer);
    [DllImport("winspool.drv", SetLastError = true)]
    static extern bool StartPagePrinter(IntPtr printer);
    [DllImport("winspool.drv", SetLastError = true)]
    static extern bool EndPagePrinter(IntPtr printer);
    [DllImport("winspool.drv", SetLastError = true)]
    static extern bool WritePrinter(IntPtr printer, byte[] data, int count, out int written);

    // Labels as pictures (one per row of the roll), each printed on a page exactly the size of the row (for example 100 x 50 mm), so
    // the driver neither turns them sideways nor spreads one label over two stickers. Any label printer with a Windows driver works.
    public static void PrintLabels(string printer, IDictionary<string, object> job, string toFile)
    {
      float width = Num(job, "widthMm"), height = Num(job, "heightMm");
      float offX = Num(job, "offsetXMm"), offY = Num(job, "offsetYMm");
      object[] pages = Items(job, "pages");
      if (pages.Length == 0 || width <= 0 || height <= 0) throw new ArgumentException("Nothing to print.");
      List<Image> pictures = new List<Image>();
      try
      {
        Dictionary<string, Image> seen = new Dictionary<string, Image>();
        foreach (object p in pages)
        {
          string b64 = Convert.ToString(p);
          Image img;
          if (!seen.TryGetValue(b64, out img))
          {
            img = Image.FromStream(new MemoryStream(Convert.FromBase64String(b64)));
            seen[b64] = img;
          }
          pictures.Add(img);
        }
        using (PrintDocument doc = new PrintDocument())
        {
          doc.PrinterSettings.PrinterName = Check(printer);
          doc.DocumentName = "Labels";
          doc.PrintController = new StandardPrintController();
          doc.OriginAtMargins = false;
          if (toFile != null) { doc.PrinterSettings.PrintToFile = true; doc.PrinterSettings.PrintFileName = toFile; }
          PageSettings page = doc.DefaultPageSettings;
          page.Landscape = false;
          page.Margins = new Margins(0, 0, 0, 0);
          page.PaperSize = LabelPaper(doc.PrinterSettings, width, height);
          int next = 0;
          doc.PrintPage += delegate(object o, PrintPageEventArgs e)
          {
            Graphics g = e.Graphics;
            g.PageUnit = GraphicsUnit.Millimeter;
            g.InterpolationMode = InterpolationMode.NearestNeighbor;   // sharp bars: never blur the picture
            g.PixelOffsetMode = PixelOffsetMode.Half;
            // the picture's (0,0) is the paper's corner, not the corner of what the printer can reach
            float x = offX - e.PageSettings.HardMarginX * 0.254f, y = offY - e.PageSettings.HardMarginY * 0.254f;
            g.DrawImage(pictures[next], new RectangleF(x, y, width, height));
            next++;
            e.HasMorePages = next < pictures.Count;
          };
          doc.Print();
        }
      }
      finally
      {
        foreach (Image i in new HashSet<Image>(pictures)) i.Dispose();
      }
    }

    // The driver's own paper of this size when it has one (within 1.5 mm), else a paper made to measure.
    static PaperSize LabelPaper(PrinterSettings s, float widthMm, float heightMm)
    {
      int w = (int)Math.Round(widthMm / 0.254f), h = (int)Math.Round(heightMm / 0.254f);
      foreach (PaperSize p in s.PaperSizes)
      {
        if (p.Kind == PaperKind.Custom && p.Width == 0) continue;
        if (Math.Abs(p.Width - w) <= 6 && Math.Abs(p.Height - h) <= 6) return p;
      }
      return new PaperSize("Label " + widthMm.ToString("0.#", CultureInfo.InvariantCulture) + " x " + heightMm.ToString("0.#", CultureInfo.InvariantCulture) + " mm", w, h);
    }

    public static void PrintRaw(string printer, byte[] data, string title)
    {
      if (data == null || data.Length == 0) throw new ArgumentException("Nothing to print.");
      IntPtr h;
      if (!OpenPrinter(Check(printer), out h, IntPtr.Zero)) throw new Win32Exception();
      try
      {
        DocInfo info = new DocInfo();
        info.Name = string.IsNullOrEmpty(title) ? "Labels" : title;
        info.DataType = "RAW";
        if (StartDocPrinter(h, 1, info) == 0) throw new Win32Exception();
        try
        {
          if (!StartPagePrinter(h)) throw new Win32Exception();
          int written;
          if (!WritePrinter(h, data, data.Length, out written)) throw new Win32Exception();
          if (written != data.Length) throw new InvalidOperationException("The printer took only a part of the data.");
          EndPagePrinter(h);
        }
        finally { EndDocPrinter(h); }
      }
      finally { ClosePrinter(h); }
    }
  }
}
