package app.midnight.queue;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.text.InputType;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The visible screen: playlist import, the dark now-playing card and the queue.
 * Playback itself lives in PlaybackService so it keeps running when this
 * activity is stopped or the screen is turned off.
 */
public final class MainActivity extends Activity {
    private static final int BG=0xff000000, PANEL=0xff141415, ELEV=0xff232326, TRACK=0xff3a3a3d,
            TEXT=0xffffffff, DIM=0xffa1a1a6, FAINT=0xff6e6e73;
    private static final Set<String> INPUT=new HashSet<>(Arrays.asList("youtube.com","www.youtube.com","m.youtube.com","music.youtube.com","youtu.be"));

    private final ExecutorService imports=Executors.newSingleThreadExecutor(), images=Executors.newFixedThreadPool(4);
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(12*1024*1024){
        @Override protected int sizeOf(String k,Bitmap b){return b.getByteCount();}
    };
    private final LruCache<String,PlaylistImporter.Playlist> playlists=new LruCache<>(6);

    private EditText link;
    private TextView refresh, load, message, hostLine, title, artist, queueTitle, clock, reshuffle, videoHint;
    private ImageView cover, prev, play, next;
    private LinearLayout playerCard;
    private FrameLayout videoBox, playbackSlot;
    private SeekBar seek;
    private ListView list;
    private Rows rows;

    private PlaybackService service;
    private Runnable pendingCommand;
    private boolean bound, seeking;
    private int request, lastCurrent=-2, lastSize=-1, lastVersion=-1;
    private String lastPlaylist="";
    private final ServiceConnection connection=new ServiceConnection(){
        @Override public void onServiceConnected(ComponentName name,IBinder binder){
            service=((PlaybackService.LocalBinder)binder).service();
            service.setListener(MainActivity.this::refreshUi);
            refreshUi();
            service.attachTo(playbackSlot);
            Runnable run=pendingCommand; pendingCommand=null;
            if(run!=null)run.run();
            refreshUi();
        }
        @Override public void onServiceDisconnected(ComponentName name){service=null;}
    };

    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        LinearLayout root=column(); root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,in)->{v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());return in.consumeSystemWindowInsets();});
        list=new ListView(this); list.setDivider(null); list.setClipToPadding(false); list.setPadding(dp(16),dp(6),dp(16),dp(24)); list.setSelector(android.R.color.transparent);
        root.requestApplyInsets();

        LinearLayout header=column();
        LinearLayout top=row();
        top.addView(label("Midnight Queue",28,TEXT,true),new LinearLayout.LayoutParams(0,-2,1));
        refresh=pill("Refresh",ELEV,TEXT,()->loadPlaylist(true)); top.addView(refresh); header.addView(top);
        header.addView(label("Public playlists · Shuffled playback",14,DIM,false)); gap(header,16);

        link=new EditText(this); link.setSingleLine(true); link.setTextColor(TEXT); link.setHintTextColor(FAINT);
        link.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI); link.setTextSize(14);
        link.setHint("Paste a YouTube or YouTube Music playlist"); link.setContentDescription("Public playlist URL"); link.setGravity(Gravity.CENTER_VERTICAL);
        link.setBackground(bg(PANEL,14)); link.setPadding(dp(14),0,dp(14),0); header.addView(link,new LinearLayout.LayoutParams(-1,dp(50))); gap(header,10);
        load=bigButton("Shuffle & play",()->loadPlaylist(false)); header.addView(load,new LinearLayout.LayoutParams(-1,dp(48)));
        message=label("Paste a public playlist link. No API key needed.",13,DIM,false); message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); message.setPadding(0,dp(8),0,0); header.addView(message); gap(header,14);

        LinearLayout card=column(); card.setBackground(bg(PANEL,22)); card.setPadding(dp(12),dp(12),dp(12),dp(12));
        videoBox=new FrameLayout(this); videoBox.setBackground(bg(0xff0a0a0b,14)); videoBox.setClipToOutline(true);
        videoHint=label("\u266a",40,0xff5a5a5f,true); videoHint.setGravity(Gravity.CENTER);
        videoBox.addView(videoHint,new FrameLayout.LayoutParams(-1,-1));
        playbackSlot=new FrameLayout(this); videoBox.addView(playbackSlot,new FrameLayout.LayoutParams(-1,-1));
        int width=(int)(getResources().getDisplayMetrics().widthPixels/getResources().getDisplayMetrics().density);
        card.addView(videoBox,new LinearLayout.LayoutParams(-1,dp(Math.max(190,Math.min(300,(width-64)*9/16))))); gap(card,14);

        LinearLayout now=row(); cover=art(dp(60)); cover.setContentDescription("Current track thumbnail"); now.addView(cover,new LinearLayout.LayoutParams(dp(60),dp(60)));
        LinearLayout text=column(); text.setPadding(dp(12),0,0,0); text.addView(label("NOW PLAYING",10,DIM,true));
        title=label("Nothing playing yet",19,TEXT,true); artist=label("Import a playlist to get started",13,DIM,false);
        title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END); artist.setMaxLines(1); artist.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(title); text.addView(artist); now.addView(text,new LinearLayout.LayoutParams(0,-2,1)); card.addView(now);

        seek=new SeekBar(this); seek.setContentDescription("Playback position"); seek.setMax(1000); seek.setProgress(0);
        seek.setProgressTintList(ColorStateList.valueOf(TEXT)); seek.setThumbTintList(ColorStateList.valueOf(TEXT)); seek.setProgressBackgroundTintList(ColorStateList.valueOf(TRACK));
        seek.setPadding(0,0,0,0);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){ public void onProgressChanged(SeekBar b,int p,boolean u){} public void onStartTrackingTouch(SeekBar b){seeking=true;} public void onStopTrackingTouch(SeekBar b){if(service!=null)service.seekTo(b.getProgress());seeking=false;} });
        card.addView(seek,new LinearLayout.LayoutParams(-1,dp(34))); clock=label("0:00 / 0:00",12,DIM,false); card.addView(clock); gap(card,6);

        LinearLayout controls=row(); controls.setGravity(Gravity.CENTER);
        prev=circle(R.drawable.ic_prev,ELEV,0x33ffffff,TEXT,48,"Previous track",()->skip(-1));
        play=circle(R.drawable.ic_play,TEXT,0x33000000,0xff000000,64,"Play",()->send(PlaybackService.Command.TOGGLE));
        next=circle(R.drawable.ic_next,ELEV,0x33ffffff,TEXT,48,"Next track",()->skip(1));
        controls.addView(prev,new LinearLayout.LayoutParams(dp(48),dp(48))); gapH(controls,26);
        controls.addView(play,new LinearLayout.LayoutParams(dp(64),dp(64))); gapH(controls,26);
        controls.addView(next,new LinearLayout.LayoutParams(dp(48),dp(48))); card.addView(controls); gap(card,10);

        hostLine=label("",11,FAINT,false); hostLine.setGravity(Gravity.CENTER); hostLine.setMaxLines(2); card.addView(hostLine);
        // The player card lives above the scrolling queue, never inside the ListView: a
        // list that scrolls its header off-screen detaches the WebView from the window,
        // which makes Chromium pause the video. Pinned here, scrolling the queue can
        // never touch the player. Hidden until there is a track to show.
        playerCard=card; card.setVisibility(View.GONE);
        LinearLayout.LayoutParams cardLp=new LinearLayout.LayoutParams(-1,-2); cardLp.setMargins(dp(16),dp(6),dp(16),0);
        root.addView(card,cardLp);
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));

        LinearLayout q=row(); queueTitle=label("Up next",21,TEXT,true); queueTitle.setMaxLines(2); queueTitle.setEllipsize(TextUtils.TruncateAt.END); q.addView(queueTitle,new LinearLayout.LayoutParams(0,-2,1));
        reshuffle=pill("Reshuffle",ELEV,TEXT,()->{ if(service!=null&&service.reshuffleUpcoming())message.setText("Upcoming tracks reshuffled."); }); q.addView(reshuffle); header.addView(q); gap(header,4);

        list.addHeaderView(header,null,false); rows=new Rows(); list.setAdapter(rows);
        list.setOnItemClickListener((p,v,i,id)->{ PlaylistImporter.Track t=rows.trackAt(i-list.getHeaderViewsCount()); if(t!=null)playTrack(service.queue().indexOf(t)); });
        setContentView(root); root.requestApplyInsets();
        refreshUi();
    }

    @Override protected void onStart(){
        super.onStart();
        if(!bound) bound=bindService(new Intent(this,PlaybackService.class),connection,Context.BIND_AUTO_CREATE);
        else if(service!=null){ service.setListener(MainActivity.this::refreshUi); service.attachTo(playbackSlot); refreshUi(); }
    }
    @Override protected void onStop(){
        // The WebView stays exactly where it is when the activity stops (Home, screen off):
        // it remains a child of this activity's hidden window, and BackgroundWebView keeps
        // Chromium from seeing that window become invisible, so the video keeps playing.
        // Moving it to another window here would detach it and make Chromium pause.
        if(service!=null) service.setListener(null);
        super.onStop();
    }
    @Override protected void onDestroy(){
        ++request;imports.shutdownNow();images.shutdownNow();
        // Only when the activity is really going away does the service take the player
        // onto its off-screen host. The binding is kept until now so it can do so.
        if(bound){
            if(service!=null){ service.setListener(null); service.detachFrom(playbackSlot); service=null; }
            unbindService(connection); bound=false;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- commands to the service

    /** Starts (or keeps) the media-playback foreground service, then runs the command on it. */
    private void send(PlaybackService.Command command){
        startForegroundService(new Intent(this,PlaybackService.class));
        withService(()->service.run(command));
    }
    private void skip(int delta){ if(service==null)return; int target=service.currentIndex()+delta; if(target<0||target>=service.queue().size())return; send(delta<0?PlaybackService.Command.PREVIOUS:PlaybackService.Command.NEXT); }
    private void playTrack(int index){ if(service==null||index<0)return; startForegroundService(new Intent(this,PlaybackService.class)); withService(()->service.open(index)); }
    private void withService(Runnable r){ if(service!=null)r.run(); else pendingCommand=r; }

    // ---------------------------------------------------------------- playlist import

    private void loadPlaylist(boolean force){
        String raw=link.getText().toString().trim();if(!raw.contains("://"))raw="https://"+raw;
        final Uri u=Uri.parse(raw);
        String candidate=u.getHost(), id=null;
        if(https(u)&&candidate!=null&&INPUT.contains(candidate.toLowerCase(Locale.ROOT))&&u.getUserInfo()==null){id=u.getQueryParameter("list");}
        if(id==null||!id.matches("[A-Za-z0-9_-]{2,200}")){message.setText("Paste an HTTPS YouTube playlist link that contains list=.");return;}
        final String h=candidate.toLowerCase(Locale.ROOT), playlistId=id;
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(link.getWindowToken(),0); link.clearFocus();
        PlaylistImporter.Playlist saved=force?null:playlists.get(playlistId);
        if(saved!=null){showPlaylist(saved,h,true);return;}
        int token=++request; load.setEnabled(false);refresh.setEnabled(false);message.setText("Loading public playlist…");
        imports.execute(()->{
            try{PlaylistImporter.Playlist p=PlaylistImporter.fetch(playlistId);runOnUiThread(()->{
                if(token!=request||isDestroyed())return;load.setEnabled(true);refresh.setEnabled(true);
                if(!p.partial)playlists.put(playlistId,p);showPlaylist(p,h,false);
            });}catch(Exception e){runOnUiThread(()->{if(token!=request||isDestroyed())return;load.setEnabled(true);refresh.setEnabled(true);message.setText("Import failed: "+(e instanceof PlaylistImporter.ImportError?e.getMessage():"could not read the public playlist. Check your connection and try again."));});}
        });
    }
    private void showPlaylist(PlaylistImporter.Playlist p,String host,boolean cached){
        final List<PlaylistImporter.Track> shuffled=new ArrayList<>(p.tracks);Collections.shuffle(shuffled);
        startForegroundService(new Intent(this,PlaybackService.class));
        withService(()->service.setQueue(shuffled,host,p.title));
        message.setText(p.tracks.size()+" tracks · shuffled"+(p.partial?" · partial: some pages could not be loaded":cached?" · cached":"")+" · keeps playing with the screen off");
        list.setSelection(0);
    }

    // ---------------------------------------------------------------- UI state

    private void refreshUi(){
        if(service==null){
            enable(play,false);enable(prev,false);enable(next,false);enable(reshuffle,false);enable(seek,false);
            videoHint.setVisibility(View.VISIBLE); rows.notifyDataSetChanged(); return;
        }
        List<PlaylistImporter.Track> q=service.queue(); int cur=service.currentIndex(); boolean has=cur>=0&&cur<q.size();
        boolean playing=service.isPlaying();
        play.setImageResource(playing?R.drawable.ic_pause:R.drawable.ic_play);
        play.setContentDescription(playing?"Pause":"Play");
        enable(play,has); enable(prev,cur>0); enable(next,has&&cur+1<q.size()); enable(reshuffle,has&&cur+2<q.size()); enable(seek,service.hasBridge());
        playerCard.setVisibility(has?View.VISIBLE:View.GONE);
        if(has){
            PlaylistImporter.Track t=q.get(cur);
            title.setText(t.title); artist.setText(t.artist); image(cover,t.thumb);
            long d=service.durationMs(), pos=service.positionMs();
            if(!seeking&&d>0)seek.setProgress((int)Math.max(0,Math.min(1000,1000*pos/d)));
            if(d>0||pos>0)clock.setText(time(pos/1000.0)+" / "+time(d/1000.0)); else clock.setText("0:00 / 0:00");
            String status=service.status();
            if(!service.scriptSupported()&&!status.contains("In-video"))status=status+" · In-video controls only on this WebView";
            hostLine.setText(status);
            queueTitle.setText(service.playlistTitle()+" · Queue");
        }else{
            title.setText("Nothing playing yet"); artist.setText("Import a playlist to get started");
            if(cover.getTag()!=null){cover.setTag(null);cover.setImageDrawable(null);}
            seek.setProgress(0); clock.setText("0:00 / 0:00"); hostLine.setText("");
            String pt=service.playlistTitle(); queueTitle.setText(pt.isEmpty()?"Up next":pt+" · Queue");
        }
        videoHint.setVisibility(playbackSlot.getChildCount()>0?View.GONE:View.VISIBLE);
        if(cur!=lastCurrent||q.size()!=lastSize||service.version()!=lastVersion||!service.playlistTitle().equals(lastPlaylist)){
            lastCurrent=cur; lastSize=q.size(); lastVersion=service.version(); lastPlaylist=service.playlistTitle(); rows.notifyDataSetChanged();
        }
    }

    private final class Rows extends BaseAdapter {
        PlaylistImporter.Track trackAt(int i){ if(service==null||i<0||i>=service.queue().size())return null; return service.queue().get(i); }
        public int getCount(){return service==null?0:service.queue().size();}public Object getItem(int i){return service.queue().get(i);}public long getItemId(int i){return i;}
        public View getView(int i,View v,ViewGroup p){
            Tile cell=v instanceof Tile?(Tile)v:new Tile(); PlaylistImporter.Track t=trackAt(i); if(t==null)return cell;
            boolean now=service!=null&&service.currentIndex()==i;
            cell.setBackground(bg(now?ELEV:BG,12)); cell.name.setText(t.title); cell.detail.setText(now?"Now playing · "+t.artist:t.artist);
            cell.index.setText(now?"\u266b":Integer.toString(i+1)); cell.index.setTextColor(now?TEXT:FAINT); image(cell.art,t.thumb); return cell;
        }
    }
    private final class Tile extends LinearLayout{
        final ImageView art;final TextView name,detail,index;
        Tile(){super(MainActivity.this);setOrientation(HORIZONTAL);setGravity(Gravity.CENTER_VERTICAL);setPadding(dp(8),dp(6),dp(8),dp(6));art=art(dp(48));addView(art,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout words=column();words.setPadding(dp(12),0,dp(8),0);name=label("",14,TEXT,true);detail=label("",12,DIM,false);for(TextView v:new TextView[]{name,detail}){v.setSingleLine();v.setEllipsize(TextUtils.TruncateAt.END);words.addView(v);}addView(words,new LinearLayout.LayoutParams(0,-2,1));index=label("",12,FAINT,true);index.setGravity(Gravity.END);addView(index,new LinearLayout.LayoutParams(dp(36),-2));}
    }

    // ---------------------------------------------------------------- thumbnails

    private void image(ImageView view,String url){
        if(url.equals(view.getTag()))return; view.setTag(url); view.setImageDrawable(null); if(url.isEmpty())return;
        Bitmap b=cache.get(url); if(b!=null){view.setImageBitmap(b);return;}
        Uri uri=Uri.parse(url);String h=uri.getHost();
        if(!https(uri)||uri.getUserInfo()!=null||h==null||!(h.equals("i.ytimg.com")||h.matches("i[1-9]\\.ytimg\\.com")))return;
        images.execute(()->{try{HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();c.setInstanceFollowRedirects(false);c.setConnectTimeout(6500);c.setReadTimeout(6500);
        try{if(c.getResponseCode()!=200)return;try(InputStream in=c.getInputStream()){BitmapFactory.Options opts=new BitmapFactory.Options();opts.inSampleSize=2;Bitmap bmp=BitmapFactory.decodeStream(in,null,opts);if(bmp!=null){cache.put(url,bmp);runOnUiThread(()->{if(url.equals(view.getTag()))view.setImageBitmap(bmp);});}}}finally{c.disconnect();}}catch(IOException ignored){}});
    }
    private static boolean https(Uri u){return "https".equalsIgnoreCase(u.getScheme())&&(u.getPort()==-1||u.getPort()==443);}
    private static String time(double n){int seconds=(int)Math.max(0,n);return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);}

    // ---------------------------------------------------------------- view helpers

    private void enable(View v,boolean on){v.setEnabled(on);v.setAlpha(on?1f:0.3f);}
    private ImageView art(int size){ImageView v=new ImageView(this);v.setScaleType(ImageView.ScaleType.CENTER_CROP);v.setClipToOutline(true);v.setBackground(bg(ELEV,10));v.setMinimumHeight(size);return v;}
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    private TextView label(String s,int size,int color,boolean bold){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;}
    private TextView pill(String s,int color,int textColor,Runnable action){
        TextView t=label(s,13,textColor,true);t.setGravity(Gravity.CENTER);t.setPadding(dp(16),0,dp(16),0);t.setMinHeight(dp(40));
        t.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33ffffff),bg(color,20),null));
        t.setOnClickListener(v->{if(v.isEnabled())action.run();});return t;
    }
    private TextView bigButton(String s,Runnable action){
        TextView t=label(s,15,0xff000000,true);t.setGravity(Gravity.CENTER);t.setPadding(dp(12),0,dp(12),0);t.setMinHeight(dp(48));
        t.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33000000),bg(TEXT,14),null));
        t.setOnClickListener(v->{if(v.isEnabled())action.run();});return t;
    }
    private ImageView circle(int icon,int bgColor,int rippleColor,int tint,int sizeDp,String description,Runnable action){
        ImageView v=new ImageView(this);v.setImageResource(icon);v.setColorFilter(tint);v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad=Math.round(sizeDp*0.28f);v.setPadding(dp(pad),dp(pad),dp(pad),dp(pad));v.setContentDescription(description);
        GradientDrawable circle=new GradientDrawable();circle.setShape(GradientDrawable.OVAL);circle.setColor(bgColor);
        v.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(rippleColor),circle,null));
        v.setOnClickListener(x->{if(x.isEnabled())action.run();});return v;
    }
    private GradientDrawable bg(int color,int radius){GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(radius));return g;}
    private void gap(LinearLayout l,int amount){l.addView(new View(this),new LinearLayout.LayoutParams(1,dp(amount)));}
    private void gapH(LinearLayout l,int amount){l.addView(new View(this),new LinearLayout.LayoutParams(dp(amount),1));}
    private int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
}
