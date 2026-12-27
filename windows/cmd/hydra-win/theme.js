// Оформление: наборы, фоны, эффекты, ползунок, глаза, змея и паук. Всё нарисовано здесь, хранится в theme.json.
(()=>{
const BG={black:'#000',blue:'linear-gradient(#13305c,#081228)',forest:'linear-gradient(#10381c,#030c06)',purple:'linear-gradient(#2a0f4a,#08030f)'};
const OPT=[['bg','Фон',{black:'Чёрный',blue:'Синий',forest:'Ядовитый лес',purple:'Фиолетовый'}],
['fx','Эффект на фоне',{none:'Нет',snow:'Снегопад',sparks:'Искры снизу',stars:'Звёзды',matrix:'Матрица'}],
['title','Надпись WARP',{classic:'Обычная',snow:'Снежная',fire:'Огонь переливается',neon:'Неон'}],
['knob','Ползунок',{classic:'Обычный',snowflake:'Снежинка',eye:'Глаз'}],
['pets','Кто ползает',{none:'Никто',snake:'Змея',spider:'Паук',both:'Змея и паук'}],
['eyes','Глаза наверху',{no:'Нет',yes:'Следят за мышью'}],
['garland','Гирлянда',{no:'Нет',yes:'Да'}],
['meters','Приборы',{yes:'Показывать',no:'Скрыть'}]];
const BASE={bg:'black',fx:'none',title:'classic',knob:'classic',pets:'none',eyes:'no',garland:'no',meters:'yes',accent:'#2f6bff'};
const SETS={'🎄 Новый год':{bg:'blue',fx:'snow',title:'snow',knob:'snowflake',garland:'yes',accent:'#1f9d55'},
'🎃 Жуть':{bg:'forest',fx:'sparks',title:'fire',knob:'eye',pets:'both',eyes:'yes',accent:'#58e02a'},
'💜 Неон':{bg:'purple',fx:'stars',title:'neon',accent:'#b84dff'},
'🟩 Матрица':{bg:'black',fx:'matrix',title:'neon',accent:'#1fbf4a'},
'🌑 Тихий чёрный':{meters:'no',accent:'#444b66'},'↩ Как было':{}};
let T={...BASE};
const $=id=>document.getElementById(id),k=location.search;
const css=document.createElement('style');document.head.appendChild(css);
document.body.insertAdjacentHTML('afterbegin','<canvas id="cv" style="position:fixed;inset:0;pointer-events:none;z-index:0"></canvas><div id="gar" style="position:fixed;top:0;left:0;right:0;display:flex;justify-content:space-around;pointer-events:none;z-index:1"></div>');
for(const id of['home','more']){$(id).style.position='relative';$(id).style.zIndex=1}
document.querySelector('.logo').insertAdjacentHTML('beforebegin','<svg id="eyes" viewBox="0 0 200 70" width="190" style="display:none;margin:0 auto">'+[55,145].map((x,i)=>'<path d="M'+(x-32)+' '+(i?38:8)+'Q'+x+' '+(i?8:14)+' '+(x+32)+' '+(i?8:38)+'Q'+x+' 48 '+(x-32)+' '+(i?38:8)+'Z" fill="var(--a)"/><ellipse class="pu" data-x="'+x+'" cx="'+x+'" cy="28" rx="4" ry="11" fill="#000"/>').join('')+'<path d="M55 52Q100 74 145 52L135 56L128 66L118 59L109 69L100 60L91 69L82 59L72 66L65 56Z" fill="#eee"/></svg>');
const panel=document.createElement('div');
panel.innerHTML='<h3>Оформление · готовые наборы</h3><div id="sets"></div>'+OPT.map(([id,t,o])=>'<label><span>'+t+'</span><select data-t="'+id+'" style="background:#2c2c2c;color:#fff;border:0;padding:8px;border-radius:8px;font:inherit">'+Object.entries(o).map(([v,n])=>'<option value="'+v+'">'+n+'</option>').join('')+'</select></label>').join('')+'<label><span>Основной цвет</span><input type="color" data-t="accent"></label>';
$('c').before(panel);
panel.addEventListener('change',e=>{e.stopPropagation();const n=e.target.dataset.t;if(n){T[n]=e.target.value;apply();save()}});
for(const[n,s]of Object.entries(SETS)){const b=document.createElement('button');b.className='act';b.textContent=n;b.onclick=()=>{T={...BASE,...s};apply();save()};$('sets').appendChild(b)}
const save=()=>fetch('/theme'+k,{method:'POST',body:JSON.stringify(T)});
function apply(){
 panel.querySelectorAll('[data-t]').forEach(x=>x.value=T[x.dataset.t]);
 const title={classic:'linear-gradient(90deg,#ff5a36,#ff7a30,#e3301f)',snow:'linear-gradient(90deg,#fff,#ffb3a8,#ff3b30)',fire:'linear-gradient(90deg,#ffb000,#e3150f,#ffe066,#e3150f,#ffb000)',neon:'linear-gradient(90deg,#22e0f0,#9b4dff,#22e0f0)'}[T.title];
 const knob={classic:'',snowflake:'#main:checked:before,#main:before{clip-path:polygon(50% 0,60% 30%,93% 25%,72% 50%,93% 75%,60% 70%,50% 100%,40% 70%,7% 75%,28% 50%,7% 25%,40% 30%)}',eye:'#main:before,#main:checked:before{background:radial-gradient(ellipse 14% 40% at 50% 50%,#000 98%,transparent),radial-gradient(circle,var(--a) 0 45%,#fff 47%)}'}[T.knob];
 css.textContent=':root{--a:'+T.accent+'}html{background:'+BG[T.bg]+' fixed;min-height:100%}body{background:transparent;min-height:100vh}input[type=checkbox]:checked{background:var(--a)}.next{color:var(--a)}.logo{background-image:'+title+';background-size:200% 100%;'+(T.title==='fire'||T.title==='neon'?'animation:flow 3s linear infinite;':'')+(T.title!=='classic'?'filter:drop-shadow(0 0 10px '+(T.title==='neon'?'#22e0f0':'#ff5a36')+');':'')+'}@keyframes flow{to{background-position:200% 0}}@keyframes blink{50%{opacity:.25}}'+(T.meters==='no'?'.g{visibility:hidden}':'')+knob;
 $('eyes').style.display=T.eyes==='yes'?'block':'none';
 $('gar').innerHTML=T.garland==='yes'?Array.from({length:22},(_,i)=>{const c=['#ff3b30','#ffd60a','#30d158','#0a84ff','#bf5af2'][i%5];return'<i style="width:9px;height:14px;margin-top:'+(i%2?6:2)+'px;border-radius:50%;background:'+c+';box-shadow:0 0 10px '+c+';animation:blink '+(1+i%3*.4)+'s infinite '+(i%4*.2)+'s"></i>'}).join(''):'';
 reset()}
addEventListener('mousemove',e=>{mouse=[e.clientX,e.clientY];const r=$('eyes').getBoundingClientRect();if(!r.width)return;document.querySelectorAll('.pu').forEach(p=>{const d=(e.clientX-(r.left+r.width*p.dataset.x/200))/60;p.setAttribute('cx',+p.dataset.x+Math.max(-8,Math.min(8,d)))})});
const cv=$('cv'),g=cv.getContext('2d');let W,H,P=[],mouse=[0,0],snake,spider;
const rnd=n=>Math.random()*n;
function reset(){W=cv.width=innerWidth;H=cv.height=innerHeight;const n={snow:90,sparks:50,stars:110,matrix:Math.ceil(W/18)}[T.fx]||0;
 P=Array.from({length:n},(_,i)=>({x:T.fx==='matrix'?i*18:rnd(W),y:rnd(H),r:1+rnd(2.5),v:.3+rnd(1.2),a:rnd(6.3)}));
 snake={p:Array.from({length:34},()=>[W*.15,H*.8]),a:0};spider={x:W*.85,y:H*.6,a:2}}
addEventListener('resize',reset);
function walk(o,x,y,speed,t){ // бродит сам, отворачивает от краёв
 o.a+=Math.sin(t/900+speed*7)*.03+(Math.random()-.5)*.12;
 if(x<40||x>W-40||y<40||y>H-40){let d=Math.atan2(H/2-y,W/2-x)-o.a;o.a+=Math.atan2(Math.sin(d),Math.cos(d))*.08}
 return[x+Math.cos(o.a)*speed,y+Math.sin(o.a)*speed]}
const dot=(x,y,r,c)=>{g.fillStyle=c;g.beginPath();g.arc(x,y,r,0,6.3);g.fill()};
function frame(t){requestAnimationFrame(frame);
 if(T.fx==='matrix'){g.globalCompositeOperation='destination-out';g.fillStyle='rgba(0,0,0,.12)';g.fillRect(0,0,W,H);g.globalCompositeOperation='source-over'}else g.clearRect(0,0,W,H);
 for(const p of P){
  if(T.fx==='snow'){p.y+=p.v;p.x+=Math.sin(t/1000+p.a)*.4;if(p.y>H){p.y=-4;p.x=rnd(W)}dot(p.x,p.y,p.r,'rgba(255,255,255,.75)')}
  else if(T.fx==='sparks'){p.y-=p.v;p.x+=Math.sin(t/700+p.a)*.3;if(p.y<0){p.y=H;p.x=rnd(W)}dot(p.x,p.y,p.r,'rgba(255,'+(90+p.r*40|0)+',30,'+p.y/H+')')}
  else if(T.fx==='stars')dot(p.x,p.y,p.r*.7,'rgba(200,210,255,'+(.3+.7*Math.abs(Math.sin(t/900*p.v+p.a)))+')');
  else if(T.fx==='matrix'){p.y+=9*p.v;if(p.y>H&&Math.random()<.05)p.y=0;g.fillStyle='#1fbf4a';g.font='14px monospace';g.fillText(String.fromCharCode(0x30a0+rnd(90)|0),p.x,p.y)}}
 if(T.pets==='snake'||T.pets==='both'){const s=snake.p;const h=walk(snake,s[0][0],s[0][1],1.6,t);s.unshift(h);s.pop();
  for(let i=s.length-1;i>=0;i--)dot(s[i][0]+Math.sin(t/120-i*.6)*3,s[i][1]+Math.cos(t/120-i*.6)*3,12-i*.29,i%4?'#3cbc3c':'#27802b');
  const a=snake.a;g.strokeStyle='#e22';g.lineWidth=2;g.beginPath();g.moveTo(h[0],h[1]);g.lineTo(h[0]+Math.cos(a)*23,h[1]+Math.sin(a)*23);g.stroke();
  for(const q of[-.7,.7]){const x=h[0]+Math.cos(a+q)*7,y=h[1]+Math.sin(a+q)*7;dot(x,y,3.5,'#ffe11a');dot(x,y,1.5,'#000')}}
 if(T.pets==='spider'||T.pets==='both'){const[x,y]=walk(spider,spider.x,spider.y,1,t);spider.x=x;spider.y=y;const a=spider.a;g.strokeStyle='#3cbc3c';g.lineWidth=2.5;
  for(let i=0;i<8;i++){const side=i<4?1:-1,b=a+side*(.6+(i%4)*.5)+Math.sin(t/90+i*2)*.12,kx=x+Math.cos(b)*19,ky=y+Math.sin(b)*19;g.beginPath();g.moveTo(x,y);g.lineTo(kx,ky);g.lineTo(kx+Math.cos(b+side*.5)*15,ky+Math.sin(b+side*.5)*15);g.stroke()}
  dot(x-Math.cos(a)*9,y-Math.sin(a)*9,11,'#3cbc3c');dot(x+Math.cos(a)*5,y+Math.sin(a)*5,7,'#3cbc3c');for(const q of[-.4,.4])dot(x+Math.cos(a+q)*10,y+Math.sin(a+q)*10,2,'#f22')}
}
fetch('/theme'+k).then(r=>r.json()).then(s=>{T={...BASE,...s};apply()}).catch(apply);
apply();requestAnimationFrame(frame);
})();
