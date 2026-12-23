/*
 * Radar 2.0 backdrop. Three rings match the signal bands people are placed on (radar-model.mjs);
 * the sweep only runs while WESH is really searching. No range, position or direction is inferred.
 */
const Radar = {
  RINGS: [0.36, 0.62, 0.88],
  mount(box,{isScanning=()=>false}={}) {
    const canvas=box.querySelector('canvas'),ctx=canvas.getContext('2d');
    const still=matchMedia('(prefers-reduced-motion: reduce)');
    let width=0,height=0,frame=0,timer=0,last=0,closed=false;
    const stop=()=>{closed=true;cancelAnimationFrame(frame);clearTimeout(timer);resize.disconnect();document.removeEventListener('visibilitychange',visibility);};
    const radius=()=>Math.max(30,Math.min(width,height)/2-35);
    const draw=(now=0)=>{
      if(closed||!canvas.isConnected){stop();return;}
      const active=isScanning()&&!still.matches&&!document.hidden;
      if(!document.hidden && (now-last>=66||!active)) {
        last=now;ctx.clearRect(0,0,width,height);
        const cx=width/2,cy=height/2-8,r=radius();
        const sweep=active?(now%2400)/2400:-1;
        for(const k of Radar.RINGS){
          const pulse=active?Math.exp(-((k-sweep)**2)/.012):0;
          ctx.strokeStyle=`rgba(28,201,142,${.16+.34*pulse})`;ctx.lineWidth=1.2;
          ctx.beginPath();ctx.arc(cx,cy,r*k,0,Math.PI*2);ctx.stroke();
        }
        if(active){
          const g=ctx.createRadialGradient(cx,cy,0,cx,cy,r*sweep);
          g.addColorStop(0,'rgba(28,201,142,0)');g.addColorStop(1,'rgba(28,201,142,.07)');
          ctx.fillStyle=g;ctx.beginPath();ctx.arc(cx,cy,Math.max(1,r*sweep),0,Math.PI*2);ctx.fill();
        }
      }
      if(!document.hidden) timer=setTimeout(()=>draw(performance.now()),active?66:600);
    };
    const fit=()=>{const d=Math.min(devicePixelRatio||1,2);width=box.clientWidth;height=box.clientHeight;canvas.width=width*d;canvas.height=height*d;ctx.setTransform(d,0,0,d,0,0);box.style.setProperty('--rr',radius()+'px');};
    const visibility=()=>{cancelAnimationFrame(frame);clearTimeout(timer);if(!closed) draw(performance.now());};
    const resize=new ResizeObserver(fit);resize.observe(box);document.addEventListener('visibilitychange',visibility);fit();draw(performance.now());return stop;
  }
};
