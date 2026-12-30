package app.midnight.queue;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int BG=0xff110f1a, PANEL=0xff211c30, TEXT=0xfffaf5ff, DIM=0xffbeb4cc, ACCENT=0xffd2bbff;
    private static final Set<String> INPUT=new HashSet<>(Arrays.asList("youtube.com","www.youtube.com","m.youtube.com","music.youtube.com","youtu.be"));
    private static final Set<String> HOSTS=new HashSet<>(Arrays.asList("yout-ube.com","www.yout-ube.com","m.yout-ube.com","music.yout-ube.com","www.youtube-nocookie.com","youtube-nocookie.com","www.youtube.com","youtube.com","m.youtube.com","music.youtube.com"));
    private static final Set<String> ORIGINS=new HashSet<>();
    static { for (String h:HOSTS) ORIGINS.add("https://"+h); }
    private final ExecutorService imports=Executors.newSingleThreadExecutor(), images=Executors.newFixedThreadPool(4);
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(12*1024*1024){
        @Override protected int sizeOf(String k,Bitmap b){return b.getByteCount();}
    };
    private final LruCache<String,Playlist> playlists=new LruCache<>(6);
    private final ArrayList<Track> queue=new ArrayList<>();
    private EditText link;
    private TextView refresh, load, message, hostLine, title, artist, queueTitle, clock, prev, play, next, reshuffle, videoHint;
    private ImageView cover;
    private FrameLayout videoBox;
    private SeekBar seek;
    private ListView list;
    private Rows rows;
    private WebView player;
    private JavaScriptReplyProxy bridge;
    private int current=-1, request=0;
    private boolean playing, seeking, foreground;
    private String sourceHost="", playlistTitle="";
    private static final class Track {
        final String id,title,artist,thumb;
        Track(String i,String t,String a,String m){id=i;title=t;artist=a;thumb=m;}
    }
    private static final class Playlist {
        final String title; final ArrayList<Track> tracks; final boolean partial;
        Playlist(String t,ArrayList<Track> q,boolean p){title=t;tracks=q;partial=p;}
    }

    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        LinearLayout root=column(); root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,in)->{v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());return in.consumeSystemWindowInsets();});
        list=new ListView(this); list.setDivider(null); list.setClipToPadding(false); list.setPadding(dp(16),dp(5),dp(14),dp(20)); list.setSelector(android.R.color.transparent);
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1)); setContentView(root); root.requestApplyInsets();
        LinearLayout header=column();
        LinearLayout top=row(); top.addView(label("MIDNIGHT QUEUE",23,TEXT,true),new LinearLayout.LayoutParams(0,-2,1));
        refresh=button("Refresh",PANEL,()->loadPlaylist(true)); top.addView(refresh); header.addView(top);
        header.addView(label("Public playlists · Shuffled playback",14,DIM,false)); gap(header,14);
        link=new EditText(this); link.setSingleLine(true); link.setTextColor(TEXT); link.setHintTextColor(DIM);
        link.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI); link.setTextSize(14);
        link.setHint("Paste a YouTube or YouTube Music playlist"); link.setContentDescription("Public playlist URL"); link.setGravity(Gravity.CENTER_VERTICAL);
        link.setBackground(bg(PANEL,12)); link.setPadding(dp(12),0,dp(12),0); header.addView(link,new LinearLayout.LayoutParams(-1,dp(50))); gap(header,8);
        load=button("Shuffle & play",ACCENT,()->loadPlaylist(false)); header.addView(load,new LinearLayout.LayoutParams(-1,dp(46)));
        message=label("Paste a public playlist link. No API key needed.",13,DIM,false); message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); header.addView(message); gap(header,14);
        LinearLayout card=column(); card.setBackground(bg(PANEL,20)); card.setPadding(dp(12),dp(12),dp(12),dp(12));
        videoBox=new FrameLayout(this); videoBox.setBackground(bg(0xff100d18,12)); videoBox.setClipToOutline(true);
        videoHint=label("\u266b",42,ACCENT,true); videoHint.setGravity(Gravity.CENTER); videoBox.addView(videoHint,new FrameLayout.LayoutParams(-1,-1));
        int width=(int)(getResources().getDisplayMetrics().widthPixels/getResources().getDisplayMetrics().density);
        card.addView(videoBox,new LinearLayout.LayoutParams(-1,dp(Math.max(200,Math.min(300,(width-56)*9/16))))); gap(card,12);
        LinearLayout now=row(); cover=art(dp(56)); cover.setContentDescription("Current track thumbnail"); now.addView(cover,new LinearLayout.LayoutParams(dp(56),dp(56)));
        LinearLayout text=column(); text.setPadding(dp(12),0,0,0); text.addView(label("NOW PLAYING",10,ACCENT,true));
        title=label("Nothing playing yet",18,TEXT,true); artist=label("Import a playlist to get started",13,DIM,false);
        title.setMaxLines(2); artist.setMaxLines(1); artist.setEllipsize(TextUtils.TruncateAt.END); text.addView(title); text.addView(artist); now.addView(text,new LinearLayout.LayoutParams(0,-2,1)); card.addView(now);
        seek=new SeekBar(this); seek.setContentDescription("Playback position"); seek.setMax(1000); seek.setProgressTintList(ColorStateList.valueOf(ACCENT)); seek.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){ public void onProgressChanged(SeekBar b,int p,boolean u){} public void onStartTrackingTouch(SeekBar b){seeking=true;} public void onStopTrackingTouch(SeekBar b){if(bridge!=null)command("seek:"+b.getProgress());seeking=false;} });
        card.addView(seek,new LinearLayout.LayoutParams(-1,dp(36))); clock=label("0:00 / 0:00",12,DIM,false); card.addView(clock);
        LinearLayout controls=row(); controls.setGravity(Gravity.CENTER);
        prev=button("Previous",BG,()->openTrack(current-1)); play=button("Play",ACCENT,this::toggle); next=button("Next",BG,()->openTrack(current+1));
        controls.addView(prev,new LinearLayout.LayoutParams(0,dp(46),1)); LinearLayout.LayoutParams middle=new LinearLayout.LayoutParams(0,dp(46),1); middle.setMargins(dp(6),0,dp(6),0); controls.addView(play,middle); controls.addView(next,new LinearLayout.LayoutParams(0,dp(46),1)); card.addView(controls);
        hostLine=label("",11,DIM,false); card.addView(hostLine); header.addView(card); gap(header,14);
        LinearLayout q=row(); queueTitle=label("Up next",20,TEXT,true); queueTitle.setMaxLines(2); queueTitle.setEllipsize(TextUtils.TruncateAt.END); q.addView(queueTitle,new LinearLayout.LayoutParams(0,-2,1));
        reshuffle=button("Reshuffle",PANEL,()->{if(current>=0&&current+1<queue.size()){Collections.shuffle(queue.subList(current+1,queue.size()));rows.notifyDataSetChanged();message.setText("Upcoming tracks reshuffled.");}}); q.addView(reshuffle); header.addView(q);
        list.addHeaderView(header,null,false); rows=new Rows(); list.setAdapter(rows);
        list.setOnItemClickListener((p,v,i,id)->{int pos=i-list.getHeaderViewsCount(); if(pos>=0&&pos<queue.size())openTrack(pos);});
        update();
    }

    private void loadPlaylist(boolean force){
        final Uri u=Uri.parse(link.getText().toString().trim());
        String candidate=u.getHost(), id=null;
        if(https(u)&&candidate!=null&&INPUT.contains(candidate.toLowerCase(Locale.ROOT))&&u.getUserInfo()==null){id=u.getQueryParameter("list");}
        if(id==null||!id.matches("[A-Za-z0-9_-]{2,200}")){message.setText("Paste an HTTPS YouTube playlist link that contains list=.");return;}
        final String h=candidate.toLowerCase(Locale.ROOT), playlistId=id;
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(link.getWindowToken(),0); link.clearFocus();
        Playlist saved=force?null:playlists.get(playlistId);
        if(saved!=null){showPlaylist(saved,h,true);return;}
        int token=++request; load.setEnabled(false);refresh.setEnabled(false);message.setText("Loading public playlist…");
        imports.execute(()->{
            try{Playlist p=fetch(playlistId);runOnUiThread(()->{
                if(token!=request||isDestroyed())return;load.setEnabled(true);refresh.setEnabled(true);
                if(!p.partial)playlists.put(playlistId,p);showPlaylist(p,h,false);
            });}catch(Exception e){runOnUiThread(()->{if(token!=request||isDestroyed())return;load.setEnabled(true);refresh.setEnabled(true);message.setText("Import failed: "+(e instanceof ImportError?e.getMessage():"could not read the public playlist. Check your connection and try again."));});}
        });
    }
    private void showPlaylist(Playlist p,String host,boolean cached){
        queue.clear();queue.addAll(p.tracks);Collections.shuffle(queue);sourceHost=host;playlistTitle=p.title;openTrack(0);
        message.setText(queue.size()+" tracks · shuffled"+(p.partial?" · partial: some pages could not be loaded":cached?" · cached":""));list.setSelection(0);
    }
    private static final String WEB="https://www.youtube.com";
    private static final String UA="Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final class ImportError extends IOException{ImportError(String message){super(message);}}
    private static Playlist fetch(String id)throws Exception{
        String url=WEB+"/playlist?list="+id+"&hl=en";
        String html=download(url,null,null,null);
        JSONObject data=pageObject(html,"(?:\\bvar\\s+ytInitialData|window\\s*\\[\\s*[\"']ytInitialData[\"']\\s*\\]|\\bytInitialData)\\s*=\\s*");
        JSONObject list=data==null?null:find(data,"playlistVideoListRenderer");
        JSONArray items=list==null?null:list.optJSONArray("contents");
        if(items==null)throw new ImportError("YouTube did not return a readable playlist page. It may be unavailable or require consent.");
        JSONObject meta=find(data,"playlistMetadataRenderer");String title=meta==null?"Playlist":meta.optString("title","Playlist");
        ArrayList<Track> tracks=new ArrayList<>(); String token=append(items,tracks); boolean partial=false;
        if(!token.isEmpty()){
            JSONObject context=pageObject(html,"[\"']INNERTUBE_CONTEXT[\"']\\s*:\\s*");
            JSONObject client=context==null?null:context.optJSONObject("client");
            HashSet<String> seen=new HashSet<>();
            while(!token.isEmpty()){
                if(client==null||client.optString("clientVersion").isEmpty()||seen.size()>=60||!seen.add(token)){partial=true;break;}
                try{
                    JSONObject body=new JSONObject().put("context",context).put("continuation",token);
                    JSONObject response=new JSONObject(download(WEB+"/youtubei/v1/browse?prettyPrint=false",body,client,url));
                    JSONArray more=continuationItems(response);
                    if(more==null||more.length()==0){partial=true;break;}
                    token=append(more,tracks);
                }catch(IOException|JSONException e){partial=true;break;}
            }
        }
        if(tracks.isEmpty())throw new ImportError("No available videos were found on the playlist pages returned.");
        return new Playlist(title,tracks,partial);
    }
    private static JSONObject pageObject(String html,String pattern){
        java.util.regex.Matcher marker=java.util.regex.Pattern.compile(pattern+"(?=\\{)").matcher(html);
        while(marker.find())try{Object value=new JSONTokener(html.substring(marker.end())).nextValue();if(value instanceof JSONObject)return (JSONObject)value;}catch(JSONException ignored){}
        return null;
    }
    private static JSONObject find(Object node,String name){
        if(node instanceof JSONObject){JSONObject o=(JSONObject)node;JSONObject exact=o.optJSONObject(name);if(exact!=null)return exact;
            for(Iterator<String> it=o.keys();it.hasNext();){JSONObject child=find(o.opt(it.next()),name);if(child!=null)return child;}}
        else if(node instanceof JSONArray){JSONArray a=(JSONArray)node;for(int i=0;i<a.length();i++){JSONObject child=find(a.opt(i),name);if(child!=null)return child;}}
        return null;
    }
    private static JSONArray continuationItems(JSONObject response){
        for(String key:new String[]{"appendContinuationItemsAction","reloadContinuationItemsCommand","playlistVideoListContinuation"}){
            JSONObject match=find(response,key);if(match!=null){JSONArray rows=match.optJSONArray("continuationItems");if(rows==null)rows=match.optJSONArray("contents");if(rows!=null)return rows;}
        }
        return null;
    }
    private static String append(JSONArray items,ArrayList<Track> tracks){
        String token="";
        for(int i=0;i<items.length();i++){
            JSONObject row=items.optJSONObject(i);if(row==null)continue;
            JSONObject r=row.optJSONObject("playlistVideoRenderer");
            if(r==null){
                Object control=row.opt("continuationItemRenderer");if(control==null)control=row.opt("continuationItemViewModel");
                JSONObject c=find(control,"continuationCommand");if(c!=null)token=c.optString("token");
                continue;
            }
            String v=r.optString("videoId"), title=text(r.optJSONObject("title")), byline=text(r.optJSONObject("shortBylineText"));
            if(!v.matches("[A-Za-z0-9_-]{11}")||!r.optBoolean("isPlayable",true)||"Private video".equalsIgnoreCase(title)||"Deleted video".equalsIgnoreCase(title))continue;
            String image="";JSONObject media=r.optJSONObject("thumbnail");JSONArray thumbs=media==null?null:media.optJSONArray("thumbnails");
            if(thumbs!=null)for(int j=thumbs.length()-1;j>=0;j--){JSONObject t=thumbs.optJSONObject(j);if(t!=null&&!t.optString("url").isEmpty()){image=t.optString("url");break;}}
            if(image.startsWith("//"))image="https:"+image;
            if(image.isEmpty())image="https://i.ytimg.com/vi/"+v+"/mqdefault.jpg";
            tracks.add(new Track(v,title.isEmpty()?"Untitled video":title,byline.isEmpty()?"YouTube":byline,image));
        }
        return token;
    }
    private static String text(JSONObject o){
        if(o==null)return "";String simple=o.optString("simpleText");if(!simple.isEmpty())return simple;
        StringBuilder result=new StringBuilder();JSONArray runs=o.optJSONArray("runs");
        if(runs!=null)for(int i=0;i<runs.length();i++){JSONObject r=runs.optJSONObject(i);if(r!=null)result.append(r.optString("text"));}
        return result.toString();
    }
    private static String download(String url,JSONObject body,JSONObject client,String referer)throws IOException{
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(10000);c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent",UA);c.setRequestProperty("Accept-Language","en-US,en;q=0.8");
        try{
            if(body!=null){c.setRequestMethod("POST");c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/json");c.setRequestProperty("Origin",WEB);c.setRequestProperty("Referer",referer);
                c.setRequestProperty("X-YouTube-Client-Name","1");c.setRequestProperty("X-YouTube-Client-Version",client.optString("clientVersion"));
                String visitor=client.optString("visitorData");if(!visitor.isEmpty())c.setRequestProperty("X-Goog-Visitor-Id",visitor);
                byte[] payload=body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);c.setFixedLengthStreamingMode(payload.length);
                try(OutputStream out=c.getOutputStream()){out.write(payload);}
            }
            int code=c.getResponseCode();if(code>=300&&code<400)throw new ImportError("YouTube redirected the public request, possibly to a consent or sign-in page.");
            if(code!=200)throw new ImportError("YouTube returned HTTP "+code+" for the playlist.");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] chunk=new byte[8192];for(int n;(n=in.read(chunk))!=-1;){if(out.size()+n>8*1024*1024)throw new ImportError("The playlist page is too large.");out.write(chunk,0,n);}
                return out.toString("UTF-8");
            }
        }finally{c.disconnect();}
    }

    private static boolean https(Uri u){return "https".equalsIgnoreCase(u.getScheme())&&(u.getPort()==-1||u.getPort()==443);}
    private static Uri playback(String host,String id){String rewritten=host.equals("youtu.be")?"www.yout-ube.com":host.substring(0,host.length()-"youtube.com".length())+"yout-ube.com";return new Uri.Builder().scheme("https").authority(rewritten).path("/watch").appendQueryParameter("v",id).build();}
    private static boolean topAllowed(Uri u,Uri start,String id){if(!https(u)||u.getUserInfo()!=null||!HOSTS.contains(u.getHost()))return false;String p=u.getPath();return (Objects.equals(u.getHost(),start.getHost())&&"/watch".equals(p)&&id.equals(u.getQueryParameter("v")))||("/embed/"+id).equals(p);}
    private void openTrack(int i){
        if(i<0||i>=queue.size())return; dispose();current=i;Track t=queue.get(i); Uri url=playback(sourceHost,t.id); update();hostLine.setText("Playback host: "+url.getHost());
        clock.setText("0:00 / 0:00");seek.setProgress(0);if(!foreground){hostLine.setText("Tap Play when you return to the app.");return;}
        WebView w=new WebView(this);player=w;w.setBackgroundColor(BG); WebSettings s=w.getSettings();s.setJavaScriptEnabled(true);s.setDomStorageEnabled(true);s.setMediaPlaybackRequiresUserGesture(false);s.setAllowFileAccess(false);s.setAllowContentAccess(false);s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);s.setGeolocationEnabled(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w,false); w.setWebChromeClient(new WebChromeClient());
        w.setWebViewClient(new WebViewClient(){
            private boolean identifiedEmbed;
            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){if(!r.isForMainFrame())return false;Uri target=r.getUrl();if(!topAllowed(target,url,t.id))return true;if(!identifiedEmbed&&("/embed/"+t.id).equals(target.getPath())){identifiedEmbed=true;v.loadUrl(target.toString(),Collections.singletonMap("Referer","https://"+getPackageName()+"/"));return true;}return false;}
            @Override public void onReceivedError(WebView v,WebResourceRequest r,WebResourceError e){if(v==player&&r.isForMainFrame())hostLine.setText("Could not load "+url.getHost()+". Retry or choose Next.");}
            @Override public void onReceivedHttpError(WebView v,WebResourceRequest r,WebResourceResponse e){if(v==player&&r.isForMainFrame())hostLine.setText("Playback host returned HTTP "+e.getStatusCode()+". Try Next.");}
        });
        if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)&&WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
            WebViewCompat.addWebMessageListener(w,"MidnightBridge",ORIGINS,(v,msg,origin,main,reply)->{if(v==player&&foreground&&ORIGINS.contains(origin.toString()))event(msg.getData(),reply);});
            WebViewCompat.addDocumentStartJavaScript(w,observer(t.id),ORIGINS);
        }else hostLine.append(" · In-video controls only on this WebView");
        videoBox.addView(w,new FrameLayout.LayoutParams(-1,-1));videoHint.setVisibility(View.GONE);w.loadUrl(url.toString());
        w.postDelayed(()->{if(w==player&&bridge==null&&hostLine.getText().toString().equals("Playback host: "+url.getHost()))hostLine.append(" · Tap the video if it hasn’t started");},10000);
    }
    private static String observer(String id){return "(()=>{const id="+JSONObject.quote(id)+";"+"""
        const u=new URL(location.href);
        if(u.pathname!='/embed/'+id && !(u.hostname.endsWith('yout-ube.com')&&u.pathname=='/watch'&&u.searchParams.get('v')==id))return;
        const bridge=window.MidnightBridge; if(!bridge)return;
        const vid=()=>document.querySelector('video.html5-main-video')||document.querySelector('video');
        const active=v=>{const p=document.getElementById('movie_player'); return v&&!p?.classList.contains('ad-showing')&&(!p?.getVideoData?.()?.video_id||p.getVideoData().video_id===id);};
        const post=s=>bridge.postMessage(s); let tried=false, ended=false;
        bridge.onmessage=e=>{const v=vid();if(!active(v))return;const c=String(e.data);if(c==='play')v.play().catch(()=>{});else if(c==='pause')v.pause();else if(c.startsWith('seek:')&&Number.isFinite(v.duration))v.currentTime=v.duration*Math.max(0,Math.min(1000,Number(c.slice(5))))/1000;};
        const tick=()=>{const v=vid();if(!active(v)||!Number.isFinite(v.duration)||v.duration<=0)return;
          if(!tried&&v.readyState>=2){tried=true;if(v.paused&&!v.ended&&v.currentTime===0)v.play().catch(()=>{});}
          if(v.ended&&!ended){ended=true;post('end');return;} if(!v.ended)ended=false;
          post('state|'+(v.paused?0:1)+'|'+v.currentTime+'|'+v.duration);
        };
        document.addEventListener('ended',tick,true);setInterval(tick,550);
        })();
        """;}
    private void event(String data,JavaScriptReplyProxy reply){
        if(data==null||data.length()>120)return;
        if("end".equals(data)){if(bridge==null||!bridge.equals(reply))return;if(current+1<queue.size())openTrack(current+1);else{playing=false;play.setText("Play");message.setText("End of the queue.");}return;}
        String[] a=data.split("\\|");if(a.length!=4||!"state".equals(a[0]))return;
        try{double at=Double.parseDouble(a[2]),total=Double.parseDouble(a[3]);if(!Double.isFinite(at)||!Double.isFinite(total)||total<=0)return;
            bridge=reply;playing="1".equals(a[1]);play.setText(playing?"Pause":"Play");seek.setEnabled(true);if(!seeking)seek.setProgress((int)(1000*Math.max(0,Math.min(1,at/total))));clock.setText(time(at)+" / "+time(total));
        }catch(NumberFormatException ignored){}
    }
    private static String time(double n){int seconds=(int)Math.max(0,n);return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);}
    private void command(String s){if(bridge!=null)try{bridge.postMessage(s);}catch(RuntimeException e){bridge=null;}}
    private void toggle(){if(current<0)return;if(player==null){openTrack(current);return;}if(bridge!=null)command(playing?"pause":"play");else hostLine.setText("Tap the video to play, or use Next to skip it.");}
    private void dispose(){bridge=null;playing=false;WebView old=player;player=null;if(old!=null){old.stopLoading();videoBox.removeView(old);old.destroy();}videoHint.setVisibility(View.VISIBLE);seek.setEnabled(false);}
    @Override protected void onStart(){super.onStart();foreground=true;}
    @Override protected void onStop(){foreground=false;dispose();update();super.onStop();}
    @Override protected void onDestroy(){++request;imports.shutdownNow();images.shutdownNow();super.onDestroy();}

    private void update(){boolean has=current>=0&&current<queue.size();play.setText(playing?"Pause":"Play");play.setEnabled(has);prev.setEnabled(current>0);next.setEnabled(has&&current+1<queue.size());reshuffle.setEnabled(has&&current+2<queue.size());seek.setEnabled(bridge!=null);
        if(has){Track t=queue.get(current); title.setText(t.title);artist.setText(t.artist);image(cover,t.thumb);queueTitle.setText(playlistTitle+" · Queue");} rows.notifyDataSetChanged();}
    private final class Rows extends BaseAdapter {
        public int getCount(){return queue.size();}public Object getItem(int i){return queue.get(i);}public long getItemId(int i){return i;}
        public View getView(int i,View v,ViewGroup p){Tile cell=v instanceof Tile?(Tile)v:new Tile();Track t=queue.get(i);
            cell.setBackground(bg(i==current?PANEL:BG,10));cell.name.setText(t.title);cell.detail.setText(i==current?"Now playing · "+t.artist:t.artist);cell.index.setText(i==current?"\u266b":Integer.toString(i+1));image(cell.art,t.thumb);return cell;}
    }
    private final class Tile extends LinearLayout{
        final ImageView art;final TextView name,detail,index;
        Tile(){super(MainActivity.this);setOrientation(HORIZONTAL);setGravity(Gravity.CENTER_VERTICAL);setPadding(dp(7),dp(6),dp(7),dp(6));art=art(dp(48));addView(art,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout words=column();words.setPadding(dp(10),0,dp(8),0);name=label("",14,TEXT,true);detail=label("",12,DIM,false);for(TextView v:new TextView[]{name,detail}){v.setSingleLine();v.setEllipsize(TextUtils.TruncateAt.END);words.addView(v);}addView(words,new LinearLayout.LayoutParams(0,-2,1));index=label("",12,ACCENT,true);index.setGravity(Gravity.END);addView(index,new LinearLayout.LayoutParams(dp(36),-2));}
    }
    private void image(ImageView view,String url){if(url.equals(view.getTag()))return;view.setTag(url);view.setImageDrawable(null);if(url.isEmpty())return;Bitmap b=cache.get(url);if(b!=null){view.setImageBitmap(b);return;}
        Uri uri=Uri.parse(url);String h=uri.getHost();if(!https(uri)||uri.getUserInfo()!=null||h==null||!(h.equals("i.ytimg.com")||h.matches("i[1-9]\\.ytimg\\.com")))return;
        images.execute(()->{try{HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();c.setInstanceFollowRedirects(false);c.setConnectTimeout(6500);c.setReadTimeout(6500);
        try{if(c.getResponseCode()!=200)return;try(InputStream in=c.getInputStream()){BitmapFactory.Options opts=new BitmapFactory.Options();opts.inSampleSize=2;Bitmap bmp=BitmapFactory.decodeStream(in,null,opts);if(bmp!=null){cache.put(url,bmp);runOnUiThread(()->{if(url.equals(view.getTag()))view.setImageBitmap(bmp);});}}}finally{c.disconnect();}}catch(IOException ignored){}});}
    private ImageView art(int size){ImageView v=new ImageView(this);v.setScaleType(ImageView.ScaleType.CENTER_CROP);v.setClipToOutline(true);v.setBackground(bg(0xff352747,9));v.setMinimumHeight(size);return v;}
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    private TextView label(String s,int size,int color,boolean bold){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;}
    private TextView button(String s,int color,Runnable action){TextView t=label(s,14,color==ACCENT?Color.rgb(31,19,52):TEXT,true);t.setGravity(Gravity.CENTER);t.setPadding(dp(10),0,dp(10),0);t.setMinHeight(dp(46));t.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x40888888),bg(color,24),null));t.setOnClickListener(v->{if(v.isEnabled())action.run();});return t;}
    private GradientDrawable bg(int color,int radius){GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(radius));return g;}
    private void gap(LinearLayout l,int amount){l.addView(new View(this),new LinearLayout.LayoutParams(1,dp(amount)));}
    private int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
}
