using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Threading;
using System.Windows.Forms;

namespace BZView.Viewer
{
    /// <summary>The viewer window: toolbar, live picture and status line.</summary>
    internal sealed class MainForm : Form
    {
        private const long StallMs = 2500;

        private static readonly Color LiveColor = Color.FromArgb(76, 175, 80);
        private static readonly Color WaitColor = Color.FromArgb(255, 179, 0);
        private static readonly Color StalledColor = Color.FromArgb(255, 152, 0);
        private static readonly Color ButtonColor = Color.FromArgb(57, 73, 171);
        private static readonly Color DisabledColor = Color.FromArgb(70, 70, 70);

        /// <summary>One decoded frame waiting to be shown (only the newest is kept).</summary>
        private sealed class FramePacket
        {
            public Bitmap Image;
            public byte[] Jpeg;
            public long CameraTimeMs;
        }

        private readonly VideoView view = new VideoView();
        private readonly FlowLayoutPanel toolbar = new FlowLayoutPanel();
        private readonly StatusStrip statusStrip = new StatusStrip();
        private readonly ToolStripStatusLabel statusLabel = new ToolStripStatusLabel();
        private readonly System.Windows.Forms.Timer badgeTimer = new System.Windows.Forms.Timer();
        private readonly Stopwatch clock = Stopwatch.StartNew();

        private Button connectButton;
        private Button cameraButton;
        private Button torchButton;
        private Button brightButton;
        private Button snapshotButton;
        private Button folderButton;
        private Button fullscreenButton;
        private Button forgetButton;
        private Button tailscaleButton;
        private Button exitButton;
        private Button motionButton;
        private ToolStripMenuItem menuBright;
        private ToolStripMenuItem menuMotion;
        private ToolStripMenuItem menuFullscreen;
        private readonly MotionDetector motionDetector = new MotionDetector();
        /// <summary>A <see cref="MotionLevel"/> value; Off while the motion highlight is not wanted.</summary>
        private volatile int motionLevel;
        private volatile bool motionReset;
        /// <summary>The part of the picture the detector is watching (network thread only).</summary>
        private RectangleF motionArea;

        private PairingInfo info;
        private StreamClient client;
        private bool connected;
        /// <summary>True while the stream comes over the remote (VPN) route instead of the local network.</summary>
        private volatile bool viaRemote;
        private bool hasTorch;
        /// <summary>Camera-reported remote access state: none, ready, down or assist.</summary>
        private string remoteState = "none";
        private bool remoteStatusKnown;
        private int statusPollTicks;
        private bool torchOn;
        private bool fullscreen;

        private FramePacket pending;
        private long lastFrameArrivalMs;
        private long lastCameraTimeMs;
        private long connectedAtMs;

        // The original JPEG of the picture on screen, saved as-is by Snapshot.
        private byte[] currentJpeg;
        private long currentJpegTimeMs;
        private string lastSnapshotPath;

        private FormBorderStyle savedStyle;
        private FormWindowState savedState;
        private Rectangle savedBounds;

        public MainForm(string startAddress)
        {
            AutoScaleMode = AutoScaleMode.Dpi;
            AutoScaleDimensions = new SizeF(96f, 96f);
            Text = "BZ View Viewer";
            BackColor = Color.Black;
            ClientSize = new Size(1000, 680);
            MinimumSize = new Size(700, 460);
            StartPosition = FormStartPosition.CenterScreen;
            try
            {
                Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch (Exception)
            {
            }

            BuildToolbar();
            BuildStatusStrip();
            BuildContextMenu();
            view.Dock = DockStyle.Fill;
            Controls.Add(view);
            Controls.Add(toolbar);
            Controls.Add(statusStrip);

            Settings.Load();
            view.Bright = Settings.Bright;
            UpdateBrightTexts();
            motionLevel = Settings.Motion;
            UpdateMotionTexts();

            badgeTimer.Interval = 500;
            badgeTimer.Tick += delegate
            {
                UpdateBadge();
                // Ask the camera for its status every 20 s (500 ms ticks) to follow the remote access state.
                if (connected && ++statusPollTicks >= 40)
                {
                    statusPollTicks = 0;
                    FetchStatus(0);
                }
            };
            badgeTimer.Start();

            string address = startAddress ?? Settings.Address;
            string error;
            info = PairingInfo.Parse(address, out error);
            if (info != null && startAddress != null)
            {
                Settings.Address = info.ToUri();
                Settings.Save();
            }
            UpdateButtons();
            UpdateBadge();
            Shown += delegate
            {
                if (info != null)
                {
                    Connect();
                }
                else
                {
                    ShowNotPaired();
                }
            };
        }

        // ---------------------------------------------------------------- building the window

        private void BuildToolbar()
        {
            toolbar.Dock = DockStyle.Top;
            toolbar.AutoSize = true;
            toolbar.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            toolbar.WrapContents = true;
            toolbar.BackColor = Color.FromArgb(28, 28, 32);
            toolbar.Padding = new Padding(6, 4, 6, 4);

            connectButton = MakeButton("Connect...", delegate { ShowConnectDialog(); });
            cameraButton = MakeButton("Camera...", delegate { ShowCameraMenu(); });
            torchButton = MakeButton("Light on", delegate { RunCommand(Protocol.CmdTorch, Protocol.ArgToggle); });
            brightButton = MakeButton("Bright", delegate { ToggleBright(); });
            motionButton = MakeButton("Motion: Off", delegate { CycleMotion(); });
            snapshotButton = MakeButton("Snapshot (Ctrl+S)", delegate { SaveSnapshot(); });
            folderButton = MakeButton("Snapshots folder", delegate { OpenSnapshotFolder(); });
            fullscreenButton = MakeButton("Full screen (F11)", delegate { SetFullscreen(!fullscreen); });
            // Two tidy rows: picture controls, then window and setup controls.
            toolbar.SetFlowBreak(folderButton, true);
            forgetButton = MakeButton("Forget", delegate { ForgetCamera(); });
            tailscaleButton = MakeButton("Get Tailscale", delegate { OpenTailscaleDownload(); });
            tailscaleButton.Font = new Font("Segoe UI", 8.5f, FontStyle.Regular);
            exitButton = MakeButton("Exit", delegate { Close(); });
        }

        private Button MakeButton(string text, EventHandler onClick)
        {
            Button b = new Button();
            b.Text = text;
            b.AutoSize = true;
            b.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            b.FlatStyle = FlatStyle.Flat;
            b.UseVisualStyleBackColor = false;
            b.BackColor = ButtonColor;
            b.ForeColor = Color.White;
            b.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
            b.Padding = new Padding(6, 0, 6, 0);
            b.Margin = new Padding(2);
            b.Cursor = Cursors.Hand;
            b.FlatAppearance.BorderColor = Color.FromArgb(121, 134, 203);
            b.FlatAppearance.MouseOverBackColor = Color.FromArgb(92, 107, 192);
            b.FlatAppearance.MouseDownBackColor = Color.FromArgb(40, 53, 147);
            b.Click += onClick;
            b.EnabledChanged += delegate
            {
                b.BackColor = b.Enabled ? ButtonColor : DisabledColor;
                b.ForeColor = b.Enabled ? Color.White : Color.FromArgb(150, 150, 150);
            };
            toolbar.Controls.Add(b);
            return b;
        }

        private void BuildStatusStrip()
        {
            statusStrip.BackColor = Color.FromArgb(28, 28, 32);
            statusStrip.SizingGrip = false;
            statusLabel.ForeColor = Color.FromArgb(210, 210, 210);
            statusLabel.Spring = true;
            statusLabel.TextAlign = ContentAlignment.MiddleLeft;
            statusStrip.Items.Add(statusLabel);
        }

        private void BuildContextMenu()
        {
            ContextMenuStrip menu = new ContextMenuStrip();
            menu.Items.Add("Connect...", null, delegate { ShowConnectDialog(); });
            menu.Items.Add("Reset zoom", null, delegate { view.ResetZoom(); });
            menuBright = new ToolStripMenuItem("Bright", null, delegate { ToggleBright(); });
            menu.Items.Add(menuBright);
            menuMotion = new ToolStripMenuItem("Motion: Off", null, delegate { CycleMotion(); });
            menu.Items.Add(menuMotion);
            menu.Items.Add("Save snapshot", null, delegate { SaveSnapshot(); });
            menu.Items.Add("Open snapshots folder", null, delegate { OpenSnapshotFolder(); });
            menuFullscreen = new ToolStripMenuItem("Full screen", null, delegate { SetFullscreen(!fullscreen); });
            menu.Items.Add(menuFullscreen);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Exit", null, delegate { Close(); });
            view.ContextMenuStrip = menu;
        }

        // ---------------------------------------------------------------- pairing and connection

        private void ShowConnectDialog()
        {
            string initial = info != null ? info.ToUri() : "";
            if (initial.Length == 0 && Clipboard.ContainsText())
            {
                string clip = Clipboard.GetText().Trim();
                if (clip.StartsWith(Protocol.Scheme + "://", StringComparison.OrdinalIgnoreCase))
                {
                    initial = clip;
                }
            }
            using (ConnectDialog dialog = new ConnectDialog(initial))
            {
                if (dialog.ShowDialog(this) == DialogResult.OK && dialog.Result != null)
                {
                    Pair(dialog.Result);
                }
            }
        }

        private void Pair(PairingInfo newInfo)
        {
            Disconnect();
            view.ClearFrame();
            currentJpeg = null;
            info = newInfo;
            Settings.Address = newInfo.ToUri();
            Settings.Save();
            Connect();
        }

        private void ForgetCamera()
        {
            Disconnect();
            info = null;
            Settings.Address = null;
            Settings.Save();
            view.ClearFrame();
            currentJpeg = null;
            ShowNotPaired();
            UpdateButtons();
            UpdateBadge();
        }

        private void ShowNotPaired()
        {
            view.Message = "Not connected.\r\n\r\nClick Connect and type the address shown on the camera phone.";
            SetStatus("Not connected");
        }

        private void Connect()
        {
            if (info == null)
            {
                return;
            }
            Disconnect();
            view.Message = "Connecting to " + info.Host + "...";
            SetStatus("Connecting to " + info.Host + "...");
            StreamClient c = new StreamClient(info);
            client = c;
            motionReset = true;
            string host = info.Host;
            c.Connected += delegate
            {
                Post(delegate
                {
                    if (c != client)
                    {
                        return;
                    }
                    connected = true;
                    connectedAtMs = clock.ElapsedMilliseconds;
                    string where = viaRemote && info != null && info.RemoteHost != null ? info.RemoteHost : host;
                    SetStatus("Connected to " + where + (viaRemote ? " (remote)" : " (local network)"));
                    UpdateButtons();
                    UpdateBadge();
                    FetchStatus(0);
                });
            };
            c.RouteChosen += delegate(bool remote) { viaRemote = remote; };
            c.FrameReceived += delegate(byte[] jpeg, long cameraTimeMs) { OnFrameBytes(c, jpeg, cameraTimeMs); };
            c.Disconnected += delegate(string reason)
            {
                Post(delegate
                {
                    if (c != client)
                    {
                        return;
                    }
                    connected = false;
                    SetStatus(reason + ". Retrying...");
                    if (!view.HasFrame)
                    {
                        view.Message = reason + ".\r\nRetrying...";
                    }
                    UpdateButtons();
                    UpdateBadge();
                });
            };
            c.Start();
            UpdateButtons();
            UpdateBadge();
        }

        private void Disconnect()
        {
            if (client != null)
            {
                client.Stop();
                client = null;
            }
            connected = false;
            hasTorch = false;
            torchOn = false;
            remoteState = "none";
            remoteStatusKnown = false;
            FramePacket old = Interlocked.Exchange(ref pending, null);
            if (old != null && old.Image != null)
            {
                old.Image.Dispose();
            }
            lastFrameArrivalMs = 0;
            UpdateButtons();
        }

        // ---------------------------------------------------------------- frames

        /// <summary>Runs on the network thread: decode, then hand over only the newest frame.</summary>
        private void OnFrameBytes(StreamClient source, byte[] jpeg, long cameraTimeMs)
        {
            Bitmap bitmap;
            try
            {
                using (MemoryStream ms = new MemoryStream(jpeg))
                using (Image decoded = Image.FromStream(ms))
                {
                    bitmap = new Bitmap(decoded);
                }
            }
            catch (Exception)
            {
                return; // a damaged frame is simply skipped
            }
            MotionLevel level = (MotionLevel)motionLevel;
            if (level != MotionLevel.Off)
            {
                try
                {
                    HighlightMotion(bitmap, level);
                }
                catch (Exception)
                {
                    // the picture is still shown, just without a highlight
                }
            }
            FramePacket packet = new FramePacket();
            packet.Image = bitmap;
            packet.Jpeg = jpeg;
            packet.CameraTimeMs = cameraTimeMs;
            FramePacket old = Interlocked.Exchange(ref pending, packet);
            if (old != null)
            {
                old.Image.Dispose(); // a newer frame replaced it before it was shown
            }
            else
            {
                Post(delegate { ShowPendingFrame(source); });
            }
        }

        private void ShowPendingFrame(StreamClient source)
        {
            FramePacket packet = Interlocked.Exchange(ref pending, null);
            if (packet == null)
            {
                return;
            }
            if (source != client)
            {
                packet.Image.Dispose();
                return;
            }
            view.SetFrame(packet.Image);
            bool firstPicture = currentJpeg == null;
            currentJpeg = packet.Jpeg;
            currentJpegTimeMs = packet.CameraTimeMs;
            lastFrameArrivalMs = clock.ElapsedMilliseconds;
            lastCameraTimeMs = packet.CameraTimeMs;
            if (firstPicture)
            {
                UpdateButtons();
            }
            UpdateBadge();
        }

        // ---------------------------------------------------------------- snapshots

        private static string SnapshotFolder()
        {
            string pictures = Environment.GetFolderPath(Environment.SpecialFolder.MyPictures);
            if (string.IsNullOrEmpty(pictures))
            {
                pictures = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
            }
            return Path.Combine(pictures, "BZ View");
        }

        /// <summary>Saves the picture on screen as a JPEG, exactly as the camera sent it (no Bright, no zoom).</summary>
        private void SaveSnapshot()
        {
            byte[] jpeg = currentJpeg;
            if (jpeg == null)
            {
                SetStatus("No picture to save yet.");
                view.ShowToast("No picture yet");
                return;
            }
            try
            {
                string folder = SnapshotFolder();
                Directory.CreateDirectory(folder);
                DateTime taken = currentJpegTimeMs > 0
                        ? new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc).AddMilliseconds(currentJpegTimeMs).ToLocalTime()
                        : DateTime.Now;
                string name = "BZ-View-" + taken.ToString("yyyyMMdd-HHmmss");
                string path = Path.Combine(folder, name + ".jpg");
                for (int n = 2; File.Exists(path); n++)
                {
                    path = Path.Combine(folder, name + "-" + n + ".jpg");
                }
                File.WriteAllBytes(path, jpeg);
                lastSnapshotPath = path;
                SetStatus("Saved " + path);
                view.ShowToast("Snapshot saved");
            }
            catch (Exception e)
            {
                SetStatus("Could not save the snapshot: " + e.Message);
                view.ShowToast("Could not save snapshot");
            }
        }

        /// <summary>Opens the Tailscale download page (needed on this PC for remote access).</summary>
        private void OpenTailscaleDownload()
        {
            try
            {
                Process.Start("https://tailscale.com/download/windows");
            }
            catch (Exception e)
            {
                SetStatus("Could not open the browser: " + e.Message);
            }
        }

        private void OpenSnapshotFolder()
        {
            try
            {
                if (lastSnapshotPath != null && File.Exists(lastSnapshotPath))
                {
                    Process.Start("explorer.exe", "/select,\"" + lastSnapshotPath + "\"");
                    return;
                }
                string folder = SnapshotFolder();
                Directory.CreateDirectory(folder);
                Process.Start("explorer.exe", "\"" + folder + "\"");
            }
            catch (Exception e)
            {
                SetStatus("Could not open the folder: " + e.Message);
            }
        }

        // ---------------------------------------------------------------- live badge

        /// <summary>
        /// Shows whether the stream is alive. The badge is not part of the zoomed picture:
        /// green with the camera's capture time while frames arrive, amber while connecting,
        /// red when no frame has arrived for a few seconds.
        /// </summary>
        private void UpdateBadge()
        {
            if (info == null)
            {
                view.SetBadge(null, Color.Gray);
                return;
            }
            long now = clock.ElapsedMilliseconds;
            bool haveFrame = connected && lastFrameArrivalMs > 0 && lastFrameArrivalMs >= connectedAtMs;
            string text;
            int clockFrom = -1;
            Color color;
            if (!connected)
            {
                color = WaitColor;
                text = "CONNECTING";
            }
            else if (haveFrame && now - lastFrameArrivalMs <= StallMs)
            {
                DateTime t = lastCameraTimeMs > 0
                        ? new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc).AddMilliseconds(lastCameraTimeMs).ToLocalTime()
                        : DateTime.Now;
                color = LiveColor;
                string label = viaRemote ? "REMOTE  " : "LOCAL  ";
                clockFrom = label.Length;
                text = label + t.ToString("HH:mm:ss");
            }
            else if (!haveFrame && now - connectedAtMs <= StallMs)
            {
                color = WaitColor;
                text = "CONNECTING";
            }
            else
            {
                long stalledSince = haveFrame ? lastFrameArrivalMs : connectedAtMs;
                color = StalledColor;
                text = "NO VIDEO " + ((now - stalledSince) / 1000) + "s";
            }
            view.SetBadge(text, color, clockFrom);
            bool tailscaleRunning = TailscaleRunning();
            bool remotePossible = tailscaleRunning && ((connected && viaRemote) || remoteState == "ready");
            view.SetBadgeExtras(remotePossible, VersionLabel());
            view.SetHint(remotePossible ? null : RemoteHint(tailscaleRunning));
        }

        /// <summary>Why remote viewing is not possible and what to do about it (shown below the badge).</summary>
        private string RemoteHint(bool tailscaleRunning)
        {
            const string off = "Remote viewing is off: ";
            if (!tailscaleRunning)
            {
                return TailscaleInstalled()
                        ? off + "Tailscale is not running on this PC.\nOpen Tailscale and connect."
                        : off + "Tailscale is not installed on this PC.\nInstall it from tailscale.com/download and sign in.";
            }
            if (!connected || !remoteStatusKnown)
            {
                return null;
            }
            if (remoteState == "down")
            {
                return off + "the camera phone lost Tailscale and is retrying.\nIf it stays off, open Tailscale on the camera phone.";
            }
            if (remoteState == "assist")
            {
                return off + "the camera phone needs help.\nOpen Tailscale on the camera phone and switch it on (or sign in again).";
            }
            return off + "the camera phone is not on Tailscale.\nInstall Tailscale and sign in on the camera phone.";
        }

        private static bool TailscaleInstalled()
        {
            foreach (string dir in new string[] {
                    Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                    Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86) })
            {
                if (!string.IsNullOrEmpty(dir) && File.Exists(Path.Combine(dir, "Tailscale", "tailscale-ipn.exe")))
                {
                    return true;
                }
            }
            return false;
        }

        /// <summary>True while this PC has an address on the Tailscale adapter (100.64.0.0/10).</summary>
        private static bool TailscaleRunning()
        {
            try
            {
                foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up
                            || (ni.Name + " " + ni.Description).IndexOf("tailscale", StringComparison.OrdinalIgnoreCase) < 0)
                    {
                        continue;
                    }
                    foreach (UnicastIPAddressInformation address in ni.GetIPProperties().UnicastAddresses)
                    {
                        byte[] b = address.Address.GetAddressBytes();
                        if (address.Address.AddressFamily == AddressFamily.InterNetwork && b[0] == 100 && b[1] >= 64 && b[1] <= 127)
                        {
                            return true;
                        }
                    }
                }
            }
            catch (Exception)
            {
            }
            return false;
        }

        private static string VersionLabel()
        {
            Version v = System.Reflection.Assembly.GetExecutingAssembly().GetName().Version;
            return "v." + v.Build;
        }

        // ---------------------------------------------------------------- camera controls

        /// <summary>Asks the camera phone for its state (torch, camera list) after a delay.</summary>
        private void FetchStatus(int delayMs)
        {
            PairingInfo target = info;
            if (target == null)
            {
                return;
            }
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    if (delayMs > 0)
                    {
                        Thread.Sleep(delayMs);
                    }
                    string status = StreamClient.SendCommand(target, Protocol.CmdStatus, null);
                    Post(delegate { ApplyStatus(status); });
                }
                catch (Exception)
                {
                    // the next status request will try again
                }
            });
        }

        private void ApplyStatus(string status)
        {
            // The camera reports its remote (Tailscale) address; remember it for the fallback route.
            PairingInfo learned = info != null ? info.WithReportedRemote(status) : null;
            if (learned != null)
            {
                info = learned;
                Settings.Address = learned.ToUri();
                Settings.Save();
                if (client != null)
                {
                    client.UpdatePairing(learned);
                }
            }
            bool torch = false;
            bool flash = false;
            string state = null;
            bool hasRemoteAddress = false;
            foreach (string line in status.Split('\n'))
            {
                string t = line.Trim();
                if (t.StartsWith("remoteState="))
                {
                    state = t.Substring("remoteState=".Length);
                }
                else if (t.StartsWith("remote="))
                {
                    hasRemoteAddress = true;
                }
                if (t == "torch=1")
                {
                    torch = true;
                }
                else if (t == "hasTorch=1")
                {
                    flash = true;
                }
            }
            torchOn = torch;
            hasTorch = flash;
            if (state == null)
            {
                state = hasRemoteAddress ? "ready" : "none";
            }
            if (state == "assist" && remoteState != "assist")
            {
                SetStatus("Remote access is down and needs help: open Tailscale on the camera phone.");
            }
            remoteState = state;
            remoteStatusKnown = true;
            UpdateBadge();
            UpdateButtons();
        }

        private void RunCommand(string name, string arg)
        {
            PairingInfo target = info;
            if (target == null)
            {
                return;
            }
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    ApplyStatusLater(StreamClient.SendCommand(target, name, arg));
                }
                catch (Exception)
                {
                    Post(delegate { SetStatus("Could not reach the camera."); });
                }
            });
            // The camera applies the change a moment later; read the state again afterwards.
            FetchStatus(900);
        }

        private void ApplyStatusLater(string status)
        {
            Post(delegate { ApplyStatus(status); });
        }

        private void ShowCameraMenu()
        {
            PairingInfo target = info;
            if (target == null)
            {
                return;
            }
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    string status = StreamClient.SendCommand(target, Protocol.CmdStatus, null);
                    List<CameraOption> options = CameraOption.ParseAll(status);
                    string current = CameraOption.ParseCurrent(status);
                    Post(delegate { PresentCameraMenu(target, options, current); });
                }
                catch (Exception)
                {
                    Post(delegate { SetStatus("Could not reach the camera."); });
                }
            });
        }

        private void PresentCameraMenu(PairingInfo target, List<CameraOption> options, string current)
        {
            if (options.Count == 0)
            {
                SetStatus("The camera phone reports no cameras.");
                return;
            }
            ContextMenuStrip menu = new ContextMenuStrip();
            foreach (CameraOption option in options)
            {
                CameraOption chosen = option;
                ToolStripMenuItem item = new ToolStripMenuItem(option.Label);
                item.Checked = option.Id == current;
                item.Click += delegate { RunCommand(Protocol.CmdSelectCamera, chosen.Id); };
                menu.Items.Add(item);
            }
            menu.Show(cameraButton, new Point(0, cameraButton.Height));
        }

        // ---------------------------------------------------------------- window state

        private void ToggleBright()
        {
            view.Bright = !view.Bright;
            Settings.Bright = view.Bright;
            Settings.Save();
            UpdateBrightTexts();
        }

        private void CycleMotion()
        {
            motionLevel = (motionLevel + 1) % 4;
            motionReset = true;
            Settings.Motion = motionLevel;
            Settings.Save();
            UpdateMotionTexts();
        }

        private void UpdateMotionTexts()
        {
            string[] names = { "Off", "Low", "Med", "High" };
            string text = "Motion: " + names[motionLevel];
            if (motionButton != null)
            {
                motionButton.Text = text;
            }
            if (menuMotion != null)
            {
                menuMotion.Text = text;
            }
        }

        /// <summary>
        /// Network thread: finds the moving areas in a frame and draws a frame around each straight
        /// into the picture, so the highlight follows zoom, pan and Bright.
        /// </summary>
        private void HighlightMotion(Bitmap bitmap, MotionLevel level)
        {
            if (motionReset)
            {
                motionReset = false;
                motionDetector.Reset();
            }
            // Only the part of the picture on screen is watched: zoomed in, that is a smaller area,
            // looked at in finer detail, and movement off screen is ignored.
            RectangleF visible = view.VisibleArea(bitmap.Width, bitmap.Height);
            bool whole = visible.Left <= 0.001f && visible.Top <= 0.001f && visible.Right >= 0.999f && visible.Bottom >= 0.999f;
            Rectangle area = whole
                ? new Rectangle(0, 0, bitmap.Width, bitmap.Height)
                : Rectangle.FromLTRB((int)Math.Round(visible.Left * bitmap.Width), (int)Math.Round(visible.Top * bitmap.Height),
                    (int)Math.Round(visible.Right * bitmap.Width), (int)Math.Round(visible.Bottom * bitmap.Height));
            if (area.Width < 32 || area.Height < 32)
            {
                return;
            }
            if (motionArea.IsEmpty || Math.Abs(visible.Left - motionArea.Left) > 0.003f || Math.Abs(visible.Top - motionArea.Top) > 0.003f
                || Math.Abs(visible.Right - motionArea.Right) > 0.003f || Math.Abs(visible.Bottom - motionArea.Bottom) > 0.003f)
            {
                motionArea = visible;
                motionDetector.Reset();
            }
            const int gridWidth = 80;
            int w = gridWidth;
            int h = Math.Max(1, (int)Math.Round(area.Height * (double)gridWidth / area.Width));
            if (area.Width < gridWidth)
            {
                w = area.Width;
                h = area.Height;
            }
            int[] luma = new int[w * h];
            using (Bitmap small = new Bitmap(w, h, System.Drawing.Imaging.PixelFormat.Format32bppArgb))
            {
                using (Graphics g = Graphics.FromImage(small))
                {
                    g.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.HighQualityBilinear;
                    g.PixelOffsetMode = System.Drawing.Drawing2D.PixelOffsetMode.HighQuality;
                    g.DrawImage(bitmap, new Rectangle(0, 0, w, h), area.X, area.Y, area.Width, area.Height, GraphicsUnit.Pixel);
                }
                System.Drawing.Imaging.BitmapData data = small.LockBits(new Rectangle(0, 0, w, h),
                    System.Drawing.Imaging.ImageLockMode.ReadOnly, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
                try
                {
                    int[] row = new int[w];
                    for (int y = 0; y < h; y++)
                    {
                        System.Runtime.InteropServices.Marshal.Copy(
                            new IntPtr(data.Scan0.ToInt64() + (long)y * data.Stride), row, 0, w);
                        for (int x = 0; x < w; x++)
                        {
                            int p = row[x];
                            luma[y * w + x] = (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 150 + (p & 0xFF) * 29) >> 8;
                        }
                    }
                }
                finally
                {
                    small.UnlockBits(data);
                }
            }            List<MotionRegion> regions = motionDetector.Detect(luma, w, h, level, clock.ElapsedMilliseconds);
            if (regions.Count == 0)
            {
                return;
            }
            float width = area.Width;
            float height = area.Height;
            float stroke = Math.Max(2f, width / 160f);
            using (Graphics g = Graphics.FromImage(bitmap))
            using (Pen pen = new Pen(Color.FromArgb(255, 235, 59), stroke))
            using (Brush fill = new SolidBrush(Color.FromArgb(36, 255, 235, 59)))
            {
                foreach (MotionRegion r in regions)
                {
                    RectangleF box = RectangleF.FromLTRB(area.X + r.Left * width, area.Y + r.Top * height, area.X + r.Right * width, area.Y + r.Bottom * height);
                    g.FillRectangle(fill, box);
                    g.DrawRectangle(pen, box.X, box.Y, box.Width, box.Height);
                }
            }
        }

        private void UpdateBrightTexts()
        {
            string text = view.Bright ? "Normal" : "Bright";
            if (brightButton != null)
            {
                brightButton.Text = text;
            }
            if (menuBright != null)
            {
                menuBright.Text = text;
            }
        }

        private void SetFullscreen(bool on)
        {
            if (on == fullscreen)
            {
                return;
            }
            fullscreen = on;
            if (on)
            {
                savedBounds = Bounds;
                savedState = WindowState;
                savedStyle = FormBorderStyle;
                toolbar.Visible = false;
                statusStrip.Visible = false;
                if (WindowState == FormWindowState.Maximized)
                {
                    WindowState = FormWindowState.Normal; // lets the window cover the taskbar
                }
                FormBorderStyle = FormBorderStyle.None;
                WindowState = FormWindowState.Maximized;
            }
            else
            {
                FormBorderStyle = savedStyle;
                WindowState = savedState;
                if (savedState == FormWindowState.Normal)
                {
                    Bounds = savedBounds;
                }
                toolbar.Visible = true;
                statusStrip.Visible = true;
            }
            string text = on ? "Exit full screen" : "Full screen";
            fullscreenButton.Text = on ? "Exit full screen (F11)" : "Full screen (F11)";
            menuFullscreen.Text = text;
        }

        protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
        {
            if (keyData == Keys.F11)
            {
                SetFullscreen(!fullscreen);
                return true;
            }
            if (keyData == (Keys.Control | Keys.S))
            {
                SaveSnapshot();
                return true;
            }
            if (keyData == Keys.Escape && fullscreen)
            {
                SetFullscreen(false);
                return true;
            }
            return base.ProcessCmdKey(ref msg, keyData);
        }

        private void UpdateButtons()
        {
            cameraButton.Enabled = connected;
            torchButton.Enabled = connected && hasTorch;
            torchButton.Text = torchOn ? "Light off" : "Light on";
            forgetButton.Enabled = info != null;
            snapshotButton.Enabled = currentJpeg != null;
        }

        private void SetStatus(string text)
        {
            statusLabel.Text = text;
            Text = "BZ View Viewer - " + text;
        }

        /// <summary>Runs the action on the UI thread (safe to call from any thread).</summary>
        private void Post(Action action)
        {
            if (IsDisposed || !IsHandleCreated)
            {
                return;
            }
            try
            {
                BeginInvoke(action);
            }
            catch (InvalidOperationException)
            {
                // window is closing
            }
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            badgeTimer.Stop();
            Disconnect();
            Settings.Bright = view.Bright;
            Settings.Save();
            base.OnFormClosing(e);
        }
    }
}
