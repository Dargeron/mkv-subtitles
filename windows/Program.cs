using System;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using System.Runtime.InteropServices;

class Program {
    [DllImport("kernel32.dll")] static extern uint SetThreadExecutionState(uint flags);
    Window win;
    readonly Media media = new Media();
    CancellationTokenSource active;
    bool closing;
    string file;
    Movie movie;
    T Get<T>(string name) where T:class => (T)win.FindName(name);
    TextBlock Status => Get<TextBlock>("Status");
    StackPanel Tracks => Get<StackPanel>("Tracks");
    ProgressBar Bar => Get<ProgressBar>("Bar");
    [STAThread] static int Main(string[] args) {
        var app=new Application();
        var ui=new Program();
        try {
            ui.Setup();
            if(args.Length==2 && args[0]=="--self-test") {
                ui.win.Show();
                ui.Test(args[1]);
                return 0;
            }
            ui.win.Loaded += async (s,e)=>{
                await ui.Job("Preparing offline tools…",()=>Task.Run(ui.media.Prepare));
                if(ui.closing) return;
                if(!ui.ready) { ui.win.Close(); return; }
                ui.Status.Text="Choose a video to see its tracks.";
                if(args.Length==1) await ui.Load(args[0]);
            };
            return app.Run(ui.win);
        } catch(Exception ex) {
            if(args.Length==2 && args[0]=="--self-test") File.WriteAllText(Path.Combine(args[1],"failure.txt"),ex.ToString());
            else MessageBox.Show(ex.Message,"MKV Track Extractor");
            return 1;
        } finally { ui.media.Dispose(); }
    }
    bool ready;
    void Setup() {
        using(var xaml=Media.Resource("Window.xaml")) win=(Window)XamlReader.Load(xaml);
        var art=new BitmapImage();
        using(var stream=Media.Resource("art.png")) {
            art.BeginInit(); art.StreamSource=stream; art.CacheOption=BitmapCacheOption.OnLoad; art.EndInit();
        }
        win.Icon=art;
        Get<System.Windows.Shapes.Rectangle>("Art").Fill=new ImageBrush(art);
        Get<Button>("Open").Click+=async(s,e)=>{
            var pick=new OpenFileDialog{Filter="Videos (*.mkv, *.mp4)|*.mkv;*.mp4",Title="Open video"};
            if(pick.ShowDialog(win)==true) await Load(pick.FileName);
        };
        Get<Button>("Cancel").Click+=(s,e)=>active?.Cancel();
        win.Closing+=(s,e)=>{
            if(active!=null) { e.Cancel=true; closing=true; active.Cancel(); }
        };
        win.DragOver+=(s,e)=>{
            e.Effects=active==null && e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
            e.Handled=true;
        };
        win.Drop+=async(s,e)=>{
            var files=e.Data.GetData(DataFormats.FileDrop) as string[];
            if(active==null && files?.Length==1) await Load(files[0]);
            else if(active==null) Status.Text="Drop one video at a time.";
        };
    }
    async Task Job(string title, Func<Task> work) {
        if(active!=null) return;
        active=new CancellationTokenSource();
        Get<Button>("Open").IsEnabled=Tracks.IsEnabled=false;
        Get<Button>("Cancel").Visibility=ready ? Visibility.Visible : Visibility.Collapsed;
        Bar.Visibility=Visibility.Visible;
        Bar.IsIndeterminate=true;
        Status.Text=title;
        SetThreadExecutionState(0x80000001);
        try { await work(); ready=true; }
        catch(OperationCanceledException) { Status.Text="Cancelled."; }
        catch(Exception ex) {
            Status.Text="Could not finish. "+(movie!=null?"Try another output format.":"Check the video file.");
            if(!closing) MessageBox.Show(win,ex.Message,"MKV Track Extractor",MessageBoxButton.OK,MessageBoxImage.Warning);
        } finally {
            SetThreadExecutionState(0x80000000);
            Get<Button>("Open").IsEnabled=Tracks.IsEnabled=true;
            Get<Button>("Cancel").Visibility=Bar.Visibility=Visibility.Collapsed;
            Get<TextBlock>("Percent").Text="";
            active.Dispose(); active=null;
            if(closing) win.Close();
        }
    }
    async Task Load(string path) {
        if(!new[]{".mp4",".mkv"}.Contains(Path.GetExtension(path).ToLowerInvariant())) {
            Status.Text="Choose an MKV or MP4 video."; return;
        }
        file=Path.GetFullPath(path);
        movie=null;
        Tracks.Children.Clear();
        Get<StackPanel>("Empty").Visibility=Visibility.Collapsed;
        Get<TextBlock>("Filename").Text=Path.GetFileName(file);
        Get<TextBlock>("Filename").ToolTip=file;
        await Job("Reading tracks…",async()=>{
            movie=await Task.Run(()=>media.Scan(file,active.Token));
            Display();
        });
    }
    void Display() {
        Tracks.Children.Clear();
        Get<ScrollViewer>("Scroll").ScrollToTop();
        Status.Text=movie.streams.Length==0 ? "No audio or subtitle tracks found." : "Select a track to save it.";
        foreach(var group in movie.streams.GroupBy(t=>t.Audio).OrderByDescending(g=>g.Key)) {
            Tracks.Children.Add(new TextBlock{Text=group.Key?"Audio":"Subtitles",Foreground=(Brush)new BrushConverter().ConvertFromString(group.First().Accent),
                FontSize=20,FontWeight=FontWeights.Bold,Margin=new Thickness(0,18,0,1)});
            foreach(var track in group) {
                var button=new Button{Content=track,ContentTemplate=(DataTemplate)win.Resources["track"],Margin=new Thickness(0,8,0,0),
                    ToolTip=track.Label+Environment.NewLine+track.Detail};
                button.Click+=async(s,e)=>await Save(track);
                Tracks.Children.Add(button);
            }
        }
    }
    async Task Save(Track track) {
        var formats=track.Formats(Path.GetExtension(file).ToLowerInvariant()==".mp4");
        var dialog=new SaveFileDialog {
            Title="Save "+track.Label+"  ·  Choose format under Save as type",
            Filter=string.Join("|",formats.Select(f=>f.ToUpperInvariant()+" (*."+f+")|*."+f)),
            AddExtension=true,OverwritePrompt=true
        };
        dialog.FileName=Path.GetFileNameWithoutExtension(file)+" - Track "+(track.index+1)+"."+formats[0];
        dialog.FileOk+=(s,e)=>{
            if(!dialog.FileName.EndsWith("."+formats[dialog.FilterIndex-1],StringComparison.OrdinalIgnoreCase)) {
                e.Cancel=true;
                MessageBox.Show(win,"Use the extension shown in Save as type.");
            }
        };
        if(dialog.ShowDialog(win)!=true) return;
        string dest=dialog.FileName;
        await Job(track.Audio?"Extracting audio…":"Extracting subtitles…",async()=>{
            var job=active;
            await Task.Run(()=>media.Export(file,track,movie.Duration,dest,job.Token,n=>{
                win.Dispatcher.InvokeAsync(()=>{
                    if(job!=active) return;
                    Bar.IsIndeterminate=false; Bar.Value=n;
                    Get<TextBlock>("Percent").Text=n+"%";
                });
            }));
            Status.Text="Saved "+Path.GetFileName(dest);
        });
    }
    void Test(string dir) {
        media.Prepare();
        foreach(string input in new[]{"two-audio.mp4","with-subtitle.mkv"}) {
            file=Path.Combine(dir,input);
            movie=media.Scan(file,CancellationToken.None);
            Display(); win.UpdateLayout();
            if(movie.streams.Length!=2 || Tracks.Children.Count<3) throw new Exception("Track detection failed");
            foreach(var track in movie.streams) {
                foreach(var ext in track.Formats(input.EndsWith(".mp4"))) {
                    string dest=Path.Combine(dir,input+"-"+track.index+"."+ext);
                    int progress=0;
                    media.Export(file,track,movie.Duration,dest,CancellationToken.None,n=>progress=n);
                    if(progress!=100) throw new Exception("Incomplete export");
                    var original=File.ReadAllBytes(dest);
                    try {
                        media.Export(file,track,movie.Duration,dest,new CancellationToken(true),n=>{});
                        throw new Exception("Cancellation ignored");
                    } catch(OperationCanceledException) {}
                    if(!original.SequenceEqual(File.ReadAllBytes(dest))) throw new Exception("Cancelled export replaced file");
                }
            }
        }
    }
}
