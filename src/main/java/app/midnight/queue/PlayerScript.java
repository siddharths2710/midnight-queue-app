package app.midnight.queue;

import org.json.JSONObject;

/** JavaScript injected into the embedded player so the app sees state and the real end of a track. */
final class PlayerScript {
    private PlayerScript() {}

    static String observer(String id) {
        return "(()=>{const id=" + JSONObject.quote(id) + ";" + """
            // Keep the page "visible" to its own scripts: players such as YouTube's pause
            // on the Page Visibility API. Playback is owned by the foreground service, so
            // the page should never act on a hidden state while the queue is playing.
            try{
              const def=(k,v)=>{try{Object.defineProperty(document,k,{configurable:true,get:()=>v});}catch(e){}};
              def('hidden',false);def('webkitHidden',false);def('visibilityState','visible');def('webkitVisibilityState','visible');def('hasFocus',()=>true);
              const stop=e=>e.stopImmediatePropagation();
              for(const t of ['visibilitychange','webkitvisibilitychange']){document.addEventListener(t,stop,true);window.addEventListener(t,stop,true);}
            }catch(e){}
            const u=new URL(location.href);
            if(u.pathname!='/embed/'+id && !(u.hostname.endsWith('yout-ube.com')&&u.pathname=='/watch'&&u.searchParams.get('v')==id))return;
            const bridge=window.MidnightBridge; if(!bridge)return;
            const vid=()=>document.querySelector('video.html5-main-video')||document.querySelector('video');
            const active=v=>{const p=document.getElementById('movie_player'); return v&&!p?.classList.contains('ad-showing')&&(!p?.getVideoData?.()?.video_id||p.getVideoData().video_id===id);};
            const post=s=>bridge.postMessage(s); let tried=false, ended=false, prior=0, armed=false;
            bridge.onmessage=e=>{const v=vid();if(!active(v))return;const c=String(e.data);if(c==='play')v.play().catch(()=>{});else if(c==='pause')v.pause();else if(c.startsWith('seek:')&&Number.isFinite(v.duration)){armed=false;v.currentTime=v.duration*Math.max(0,Math.min(1000,Number(c.slice(5))))/1000;}};
            const tick=()=>{const v=vid();if(!active(v)||!Number.isFinite(v.duration)||v.duration<=0)return;
              if(!tried&&v.readyState>=2){tried=true;if(v.paused&&!v.ended&&v.currentTime===0)v.play().catch(()=>{});}
              if(v.ended&&!ended){ended=true;post('end');return;} if(!v.ended)ended=false;
              // Fallback for a player that wraps to 0 instead of firing ended.
              if(v.seeking){armed=false;}else if(!v.paused&&v.duration>5){
                if(v.currentTime>=v.duration-0.8)armed=true;
                else if(armed&&v.currentTime<1.0&&prior>v.duration-2){armed=false;ended=true;post('end');return;}
              }
              prior=v.currentTime;
              post('state|'+(v.paused?0:1)+'|'+v.currentTime+'|'+v.duration);
            };
            document.addEventListener('ended',tick,true);setInterval(tick,550);
            })();
            """;
    }
}
