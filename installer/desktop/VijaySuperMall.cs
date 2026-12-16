// Vijay Super Mall desktop program: the shop app in its own window (like Word or Paint), no browser bar.
// It shows the app served by the main PC (http://<main-pc>:8765/) through WebView2, the Edge engine built into Windows.
// Built by build-desktop.ps1 with the C# compiler that comes with Windows (.NET Framework 4.8): no SDK needed.
//
// Server address, first found wins: command line (VijaySuperMall.exe http://192.168.1.10:8765/),
// HKCU\Software\VijaySuperMall ServerUrl (set by "Change address" here), HKLM\Software\VijaySuperMall ServerUrl (set by the installer).
using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Net;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

[assembly: System.Reflection.AssemblyTitle("Vijay Super Mall")]
[assembly: System.Reflection.AssemblyProduct("Vijay Super Mall")]
// the version comes from AssemblyInfo.cs, which build-desktop.ps1 writes from the VERSION file

namespace VijaySuperMall
{
  static class Program
  {
    [STAThread]
    static void Main(string[] args)
    {
      Application.EnableVisualStyles();
      Application.SetCompatibleTextRenderingDefault(false);
      Application.Run(new MainForm(args.Length > 0 ? args[0] : null));
    }
  }

  class MainForm : Form
  {
    const string RegKey = @"Software\VijaySuperMall";
    const string DefaultUrl = "http://localhost:8765/";
    static readonly Color Brand = Color.FromArgb(200, 30, 45);

    readonly string cmdLineUrl;
    string serverUrl;
    WebView2 web;
    Panel cover;            // "Connecting..." / "Cannot reach" screen, shown over the app
    Label title, message;
    Button retry, change;
    bool appShown;
    CancellationTokenSource waiting;
    string offeredVersion;  // the update this run has already asked about

    public MainForm(string urlFromCommandLine)
    {
      cmdLineUrl = urlFromCommandLine;
      Text = "Vijay Super Mall";
      try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }
      StartPosition = FormStartPosition.CenterScreen;
      Size = new Size(1280, 800);
      MinimumSize = new Size(900, 600);
      WindowState = FormWindowState.Maximized;
      // the barcode scanner types into the page: the page must have the keyboard whenever this window is in front
      Activated += delegate { if (appShown && web != null && !cover.Visible) web.Focus(); };
      BackColor = Color.White;

      web = new WebView2();
      web.Dock = DockStyle.Fill;
      web.DefaultBackgroundColor = Color.White;
      Controls.Add(web);

      cover = new Panel();
      cover.Dock = DockStyle.Fill;
      cover.BackColor = Color.White;
      title = new Label();
      title.Text = "Vijay Super Mall";
      title.Font = new Font("Segoe UI Semibold", 26f);
      title.ForeColor = Brand;
      title.AutoSize = true;
      message = new Label();
      message.Font = new Font("Segoe UI", 12f);
      message.ForeColor = Color.FromArgb(60, 60, 70);
      message.AutoSize = false;
      message.TextAlign = ContentAlignment.TopCenter;
      message.Size = new Size(700, 130);
      retry = MakeButton("Try again", true);
      retry.Click += delegate { Connect(); };
      change = MakeButton("Change address", false);
      change.Click += delegate { ChangeAddress(); };
      cover.Controls.Add(title);
      cover.Controls.Add(message);
      cover.Controls.Add(retry);
      cover.Controls.Add(change);
      cover.Resize += delegate { LayoutCover(); };
      Controls.Add(cover);
      cover.BringToFront();

      Shown += async delegate { await StartWebView(); };
      FormClosing += delegate { if (waiting != null) waiting.Cancel(); };
    }

    Button MakeButton(string text, bool primary)
    {
      Button b = new Button();
      b.Text = text;
      b.Font = new Font("Segoe UI Semibold", 11f);
      b.Size = new Size(170, 42);
      b.FlatStyle = FlatStyle.Flat;
      b.Cursor = Cursors.Hand;
      if (primary) { b.BackColor = Brand; b.ForeColor = Color.White; b.FlatAppearance.BorderSize = 0; }
      else { b.BackColor = Color.White; b.ForeColor = Brand; b.FlatAppearance.BorderColor = Brand; }
      return b;
    }

    void LayoutCover()
    {
      int cx = cover.ClientSize.Width / 2, top = Math.Max(40, cover.ClientSize.Height / 2 - 150);
      title.Location = new Point(cx - title.Width / 2, top);
      message.Location = new Point(cx - message.Width / 2, top + 70);
      retry.Location = new Point(cx - retry.Width - 8, top + 210);
      change.Location = new Point(cx + 8, top + 210);
    }

    void ShowCover(string text, bool withButtons)
    {
      message.Text = text;
      retry.Visible = withButtons;
      change.Visible = withButtons;
      cover.Visible = true;
      cover.BringToFront();
      LayoutCover();
    }

    // ---- server address ----
    static string ReadUrl(RegistryHive hive)
    {
      try
      {
        using (RegistryKey baseKey = RegistryKey.OpenBaseKey(hive, RegistryView.Registry64))
        using (RegistryKey k = baseKey.OpenSubKey(RegKey))
        {
          object v = k == null ? null : k.GetValue("ServerUrl");
          return v == null ? null : v.ToString();
        }
      }
      catch { return null; }
    }

    static string Normalize(string s)
    {
      if (string.IsNullOrEmpty(s)) return null;
      s = s.Trim();
      if (s.Length == 0) return null;
      if (s.IndexOf("://", StringComparison.Ordinal) < 0) s = "http://" + s;
      Uri u;
      if (!Uri.TryCreate(s, UriKind.Absolute, out u)) return null;
      // no port typed (e.g. "192.168.1.10"): the shop server's port
      string port = (u.IsDefaultPort && s.IndexOf(":" + u.Port, StringComparison.Ordinal) < 0) ? ":8765" : ":" + u.Port;
      return u.Scheme + "://" + u.Host + port + "/";
    }

    string ResolveUrl()
    {
      return Normalize(cmdLineUrl) ?? Normalize(ReadUrl(RegistryHive.CurrentUser)) ?? Normalize(ReadUrl(RegistryHive.LocalMachine)) ?? DefaultUrl;
    }

    void ChangeAddress()
    {
      string now = serverUrl ?? DefaultUrl;
      string typed = Microsoft.VisualBasic.Interaction.InputBox(
        "Address of the main PC (the PC that keeps the database).\r\n\r\nFor example:  192.168.1.10   or   SHOP-PC\r\n\r\n" +
        "On the main PC, the Start menu item \"Vijay Super Mall - server address\" shows it.",
        "Vijay Super Mall - main PC address", now);
      if (string.IsNullOrEmpty(typed)) return;
      string url = Normalize(typed);
      if (url == null) { MessageBox.Show(this, "That is not a valid address.", "Vijay Super Mall"); return; }
      try { using (RegistryKey k = Registry.CurrentUser.CreateSubKey(RegKey)) k.SetValue("ServerUrl", url); } catch { }
      Connect();
    }

    // ---- WebView2 ----
    async Task StartWebView()
    {
      ShowCover("Starting...", false);
      try
      {
        // the browser profile (sign-in, settings) lives in the user's own folder: Program Files is read-only
        string data = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "VijaySuperMall", "WebView2");
        CoreWebView2Environment env = await CoreWebView2Environment.CreateAsync(null, data);
        await web.EnsureCoreWebView2Async(env);
      }
      catch (WebView2RuntimeNotFoundException)
      {
        if (MessageBox.Show(this, "This PC needs the Microsoft Edge WebView2 Runtime (free, from Microsoft).\r\n\r\nOpen the download page now?",
            "Vijay Super Mall", MessageBoxButtons.YesNo, MessageBoxIcon.Warning) == DialogResult.Yes)
          System.Diagnostics.Process.Start("https://go.microsoft.com/fwlink/p/?LinkId=2124703");
        Close();
        return;
      }
      catch (Exception e)
      {
        MessageBox.Show(this, "The app window could not start:\r\n\r\n" + e.Message, "Vijay Super Mall", MessageBoxButtons.OK, MessageBoxIcon.Error);
        Close();
        return;
      }

      CoreWebView2Settings s = web.CoreWebView2.Settings;
      s.AreDevToolsEnabled = false;
      s.IsStatusBarEnabled = false;
      s.IsPasswordAutosaveEnabled = false;
      s.IsGeneralAutofillEnabled = false;
      s.IsZoomControlEnabled = true;
      web.CoreWebView2.WebMessageReceived += FromPage;
      web.CoreWebView2.DocumentTitleChanged += delegate { Text = "Vijay Super Mall"; };
      web.CoreWebView2.NavigationCompleted += delegate(object o, CoreWebView2NavigationCompletedEventArgs a)
      {
        if (a.IsSuccess) { appShown = true; cover.Visible = false; web.Focus(); OfferUpdate(); }
        else if (!appShown || a.WebErrorStatus == CoreWebView2WebErrorStatus.CannotConnect || a.WebErrorStatus == CoreWebView2WebErrorStatus.HostNameNotResolved
                 || a.WebErrorStatus == CoreWebView2WebErrorStatus.ConnectionAborted || a.WebErrorStatus == CoreWebView2WebErrorStatus.Timeout)
        {
          if (a.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled) { appShown = false; Unreachable(); }
        }
      };
      Connect();
    }

    // Waits for the server (after switching on, the main PC needs a minute or two), then opens the app.
    async void Connect()
    {
      if (waiting != null) waiting.Cancel();
      CancellationTokenSource me = new CancellationTokenSource();
      waiting = me;
      serverUrl = ResolveUrl();
      DateTime until = DateTime.Now.AddSeconds(120);
      int tries = 0;
      while (!me.IsCancellationRequested)
      {
        tries++;
        ShowCover(tries == 1 ? "Connecting to " + serverUrl + " ..."
                             : "Waiting for the server at " + serverUrl + "\r\n\r\nIf the main PC was just switched on, this takes a minute or two.", tries > 1);
        bool up = await Task.Run(() => Reachable(serverUrl));
        if (me.IsCancellationRequested) return;
        if (up) { web.CoreWebView2.Navigate(serverUrl); return; }
        if (DateTime.Now > until) { Unreachable(); return; }
        try { await Task.Delay(3000, me.Token); } catch (TaskCanceledException) { return; }
      }
    }

    // ---- requests from the shop app's page: printers and version ----
    // The page sends {"id":1,"cmd":"info"} and gets {"id":1,"ok":true,...} back. Only the page of the configured server is answered.
    async void FromPage(object sender, CoreWebView2WebMessageReceivedEventArgs a)
    {
      Uri from, server;
      if (!Uri.TryCreate(a.Source, UriKind.Absolute, out from) || !Uri.TryCreate(serverUrl, UriKind.Absolute, out server)) return;
      if (!string.Equals(from.GetLeftPart(UriPartial.Authority), server.GetLeftPart(UriPartial.Authority), StringComparison.OrdinalIgnoreCase)) return;
      JavaScriptSerializer json = new JavaScriptSerializer();
      json.MaxJsonLength = 32 * 1024 * 1024;
      Dictionary<string, object> reply = new Dictionary<string, object>();
      try
      {
        Dictionary<string, object> m = json.Deserialize<Dictionary<string, object>>(a.TryGetWebMessageAsString());
        reply["id"] = m.ContainsKey("id") ? m["id"] : null;
        Func<string, string> text = k => m.ContainsKey(k) ? Convert.ToString(m[k]) : "";
        switch (text("cmd"))
        {
          case "info":
            reply["version"] = Updater.Own.ToString(3);
            await Task.Run(() => { reply["printers"] = Printing.Printers(); reply["defaultPrinter"] = Printing.DefaultPrinter(); });
            break;
          case "printText":
            int columns = Convert.ToInt32(m["columns"]);
            await Task.Run(() => Printing.PrintText(text("printer"), text("text"), columns, text("title"), null));
            break;
          case "printBill":
            await Task.Run(() => Printing.PrintBill(text("printer"), (Dictionary<string, object>)m["bill"], Convert.FromBase64String(text("logo")), text("title"), null));
            break;
          case "printLabels":
            await Task.Run(() => Printing.PrintLabels(text("printer"), (Dictionary<string, object>)m["job"], null));
            break;
          case "printRaw":
            await Task.Run(() => Printing.PrintRaw(text("printer"), Convert.FromBase64String(text("data")), text("title")));
            break;
          case "reload":
            if (Updater.OnDisk(Application.ExecutablePath) > Updater.Own) { Restart(); return; }
            web.CoreWebView2.Reload();
            return;
          default:
            throw new InvalidOperationException("Unknown request.");
        }
        reply["ok"] = true;
      }
      catch (Exception e)
      {
        reply["ok"] = false;
        reply["error"] = e.Message;
      }
      try { web.CoreWebView2.PostWebMessageAsString(json.Serialize(reply)); } catch { } // the window may have been closed meanwhile
    }

    void Restart()
    {
      System.Diagnostics.Process.Start(Application.ExecutablePath, cmdLineUrl == null ? "" : "\"" + cmdLineUrl + "\"");
      Close();
    }

    // An extra PC follows the version of the main PC: asks once per start, and installs only when the person says yes.
    async void OfferUpdate()
    {
      if (Updater.OnDisk(Application.ExecutablePath) > Updater.Own) return; // already updated; the page's "Reload" starts the new one
      if (Convert.ToString(Registry.GetValue(@"HKEY_LOCAL_MACHINE\" + RegKey, "Mode", "")) != "client") return;
      string url = serverUrl;
      try
      {
        Version server = await Task.Run(() => Updater.ServerVersion(url));
        if (server == null || server <= Updater.Own || offeredVersion == server.ToString()) return;
        offeredVersion = server.ToString();
        UpdateOffer offer = await Task.Run(() => Updater.Offer(url));
        if (offer == null || offer.Version != server.ToString(3))
        {
          MessageBox.Show(this, "The main PC runs version " + server + ", this PC has version " + Updater.Own + ".\r\n\r\n" +
            "Run the new Setup file on this PC too, when there is time.", "Vijay Super Mall", MessageBoxButtons.OK, MessageBoxIcon.Information);
          return;
        }
        if (MessageBox.Show(this, "Version " + offer.Version + " is ready for this PC (now: " + Updater.Own + ").\r\n\r\n" +
            "Update now? It takes about a minute. Windows will ask for permission. Finish any open bill first.",
            "Vijay Super Mall - update", MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
        ShowCover("Updating to version " + offer.Version + " ...\r\n\r\nThis window starts again by itself.", false);
        bool done = await Task.Run(() => Updater.Install(url, offer));
        if (done) { Restart(); return; }
        throw new InvalidOperationException("The installer stopped.");
      }
      catch (Exception e)
      {
        if (cover.Visible) // only when the person had said yes; a failed check alone is not worth a message
        {
          cover.Visible = false;
          MessageBox.Show(this, "The update was not installed:\r\n\r\n" + e.Message + "\r\n\r\nYou can go on working; it is offered again at the next start.",
            "Vijay Super Mall", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
      }
    }

    void Unreachable()
    {
      bool local = serverUrl != null && (serverUrl.Contains("://localhost") || serverUrl.Contains("://127.0.0.1"));
      ShowCover("Cannot reach the shop server at " + serverUrl + "\r\n\r\n" +
        (local ? "The server on this PC is not running. Restart the PC, or open services.msc and start \"Vijay Super Mall - server\"."
               : "Check that the main PC is switched on and connected to the same network,\r\nthen click Try again. If the main PC's address changed, click Change address."), true);
    }

    static bool Reachable(string url)
    {
      try
      {
        HttpWebRequest r = (HttpWebRequest)WebRequest.Create(url);
        r.Method = "GET";
        r.Timeout = 4000;
        r.Proxy = null;
        using (HttpWebResponse resp = (HttpWebResponse)r.GetResponse()) return (int)resp.StatusCode < 500;
      }
      catch (WebException e)
      {
        HttpWebResponse resp = e.Response as HttpWebResponse;
        return resp != null && (int)resp.StatusCode < 500;
      }
      catch { return false; }
    }
  }
}
