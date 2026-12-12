// Prints straight to a Windows printer, without the print dialog: receipts as text (through the printer's own driver, so any printer works and
// Gujarati is drawn correctly) and label files as raw printer commands (TSPL, ZPL, ESC/POS).
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Drawing;
using System.Drawing.Printing;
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
          using (Font f = new Font("Consolas", size))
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
