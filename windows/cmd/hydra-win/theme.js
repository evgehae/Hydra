// Оформление: наборы, фоны, эффекты, ползунок, глаза, змея и паук. Всё нарисовано здесь, хранится в theme.json.
(()=>{
const BG={passion:'linear-gradient(#3d0614,#0a0004)',sakura:'linear-gradient(#3a1830,#0e050c)',graphite:'linear-gradient(#2b2f38,#0b0c0f)',sunset:'linear-gradient(#4a1d3f,#a8431c 60%,#1a0b10)',space:'radial-gradient(ellipse at 30% 20%,#1b1650,#02020a 70%)',military:'linear-gradient(#2c3320,#0c0f08)',cyber:'linear-gradient(135deg,#240046,#03071e 60%,#00343d)',fire:'linear-gradient(#3a0a05,#0a0201)',ice:'linear-gradient(#245a7a,#06151f)',ocean:'linear-gradient(#04506b,#01101c)',blood:'linear-gradient(#35040c,#070102)',steam:'linear-gradient(#3b2a17,#0e0904)',black:'#000',blue:'linear-gradient(#13305c,#081228)',forest:'linear-gradient(#10381c,#030c06)',purple:'linear-gradient(#2a0f4a,#08030f)'};
const OPT=[['bg','Фон',{black:'Чёрный',blue:'Синий',forest:'Ядовитый лес',purple:'Фиолетовый',space:'Космос',military:'Военный',cyber:'Киберпанк',fire:'Пожар',ice:'Лёд',ocean:'Океан',blood:'Демон',steam:'Стимпанк',passion:'Страсть',sakura:'Сакура',graphite:'Графит',sunset:'Закат'}],
['fx','Эффект на фоне',{none:'Нет',snow:'Снегопад',sparks:'Искры снизу',stars:'Звёзды',matrix:'Матрица',rain:'Дождь',bubbles:'Пузыри',fireflies:'Светлячки',sakura:'Сакура',petals:'Лепестки роз',leaves:'Листопад',storm:'Гроза с молнией',confetti:'Конфетти',warp:'Гиперскорость',bokeh:'Огни боке',fireworks:'Салют',aurora:'Северное сияние'}],
['title','Надпись WARP',{classic:'Обычная',snow:'Снежная',fire:'Огонь переливается',neon:'Неон',ice:'Ледяная',gold:'Золото',toxic:'Яд',rainbow:'Радуга',blood:'Кровь'}],
['knob','Ползунок',{classic:'Обычный',snowflake:'Снежинка',eye:'Глаз',tank:'Щит',rocket:'Ракета',ufo:'Тарелка',fish:'Рыбка'}],
['pets','Кто ползает',{none:'Никто',snake:'Змея',spider:'Паук',both:'Змея и паук',tanks:'Танки',jets:'Истребители',salvo:'Залпы',ufos:'Тарелки',aliens:'Пришельцы',rocks:'Астероиды',dragon:'Дракон',bats:'Летучие мыши',ghosts:'Призраки',fishes:'Рыбы',drones:'Дроны',penguins:'Пингвины',butterflies:'Бабочки',hearts:'Сердечки',octopus:'Осьминоги',bees:'Пчёлы',balloons:'Воздушные шары'}],
['eyes','Глаза наверху',{no:'Нет',yes:'Злые с ухмылкой',cat:'Кошачьи',robot:'Робот',ghost:'Призрак',fire:'Огненные',cute:'Милые',alien:'Пришелец',cyber:'Киберглаза',blood:'Демон'}],
['garland','Гирлянда',{no:'Нет',yes:'Да'}],
['meters','Приборы',{yes:'Показывать',no:'Скрыть'}],['live','Тема по времени суток',{no:'Нет',yes:'Да'}],
['edge','Обвод экрана',{none:'Нет',breath:'Дыхание',run:'Бегущий свет',double:'Два огня',rainbow:'Радуга',aurora:'Сияние',electric:'Электричество',garland:'Гирлянда',fire:'Огонь',neon:'Неон',dash:'Пунктир',stars:'Искорки',wave:'Волна',corners:'Уголки'}],
['ew','Толщина обвода',{'3':'Тонкий','6':'Средний','11':'Широкий'}],
['auto','Авто: новый набор каждый час',{no:'Нет',yes:'Да'}],
['anim','Анимации',{yes:'Включены',no:'Выключены'}]];
const BASE={auto:'no',bg:'black',fx:'none',title:'classic',knob:'classic',pets:'none',eyes:'no',garland:'no',meters:'yes',live:'no',edge:'none',ew:'6',anim:'yes',ec:'#2f6bff',accent:'#2f6bff'};
const SETS={'🎄 Новый год':{bg:'blue',fx:'snow',title:'snow',knob:'snowflake',garland:'yes',accent:'#1f9d55'},
'🎃 Жуть':{bg:'forest',fx:'sparks',title:'fire',knob:'eye',pets:'both',eyes:'yes',accent:'#58e02a'},
'💜 Неон':{bg:'purple',fx:'stars',title:'neon',accent:'#b84dff'},
'🟩 Матрица':{bg:'black',fx:'matrix',title:'neon',accent:'#1fbf4a'},
'🌑 Тихий чёрный':{meters:'no',accent:'#444b66'},'🚀 Космос':{bg:'space',fx:'stars',title:'neon',knob:'rocket',pets:'ufos',eyes:'alien',accent:'#7b5cff'},
'🪖 Военный':{bg:'military',title:'gold',knob:'tank',pets:'tanks',accent:'#7a9a3a'},
'🌆 Киберпанк':{bg:'cyber',fx:'rain',title:'rainbow',pets:'drones',eyes:'cyber',accent:'#ff2bd6'},
'☄️ Апокалипсис':{bg:'fire',fx:'sparks',title:'fire',pets:'rocks',eyes:'fire',accent:'#ff5a1f'},
'❄️ Лёд':{bg:'ice',fx:'snow',title:'ice',knob:'snowflake',pets:'penguins',accent:'#3ac7ff'},
'💻 Хакер':{bg:'black',fx:'matrix',title:'toxic',eyes:'robot',accent:'#19d94f'},
'😈 Демон':{bg:'blood',fx:'sparks',title:'blood',knob:'eye',pets:'bats',eyes:'blood',accent:'#e0102a'},
'🌊 Океан':{bg:'ocean',fx:'bubbles',title:'ice',knob:'fish',pets:'fishes',eyes:'cute',accent:'#12b5c9'},
'🌲 Лес':{bg:'forest',fx:'fireflies',title:'toxic',pets:'spider',eyes:'cat',accent:'#58a83a'},
'⚙️ Стимпанк':{bg:'steam',title:'gold',pets:'dragon',accent:'#c9933a'},
'🌹 Страсть':{bg:'passion',fx:'petals',title:'neon',pets:'hearts',edge:'breath',accent:'#e0243f',ec:'#d1123a'},
'🌸 Сакура':{bg:'sakura',fx:'sakura',title:'neon',pets:'butterflies',edge:'aurora',accent:'#ff7fae',ec:'#ff9cc2'},
'⚡ Гроза':{bg:'graphite',fx:'storm',title:'ice',edge:'electric',accent:'#5aa9ff',ec:'#8fd0ff'},
'↩ Как было':{}};
let T={...BASE};
const $=id=>document.getElementById(id),k=location.search.replace('&mini=1','');
const css=document.createElement('style');document.head.appendChild(css);
document.body.insertAdjacentHTML('afterbegin','<canvas id="cv" style="position:fixed;inset:0;pointer-events:none;z-index:0"></canvas><div id="gar" style="position:fixed;top:0;left:0;right:0;display:flex;justify-content:space-around;pointer-events:none;z-index:1"></div>');
for(const id of['home','more']){$(id).style.position='relative';$(id).style.zIndex=1}
document.querySelector('.logo').insertAdjacentHTML('beforebegin','<svg id="eyes" viewBox="0 0 200 70" width="190" style="display:none;margin:0 auto"></svg>');
const panel=document.createElement('div');
panel.innerHTML='<h3>Оформление · готовые наборы</h3><div id="sets"></div>'+OPT.map(([id,t,o])=>'<label><span>'+t+'</span><select data-t="'+id+'" style="background:#2c2c2c;color:#fff;border:0;padding:8px;border-radius:8px;font:inherit">'+Object.entries(o).map(([v,n])=>'<option value="'+v+'">'+n+'</option>').join('')+'</select></label>').join('')+'<label><span>Основной цвет</span><input type="color" data-t="accent"></label><label><span>Цвет обвода</span><input type="color" data-t="ec"></label>';
$('c').before(panel);
panel.addEventListener('change',e=>{e.stopPropagation();const n=e.target.dataset.t;if(n){T[n]=e.target.value;apply();save()}});
for(const[n,s]of Object.entries(SETS)){const b=document.createElement('button');b.className='act';b.textContent=n;b.onclick=()=>{T={...BASE,...s};apply();save()};$('sets').appendChild(b)}
{const b=document.createElement('button');b.className='act';b.textContent='🎲 Случайная тема';b.onclick=()=>{const l=Object.values(SETS).slice(0,-1);T={...BASE,...l[Math.random()*l.length|0]};apply();save()};$('sets').prepend(b)}
const save=()=>fetch('/theme'+k,{method:'POST',body:JSON.stringify(T)});
function drawEyes(){const E={yes:['var(--a)',4,11,1,1],cat:['#e8c11a',3,13,0,0],robot:['#19d94f',7,7,2,0],ghost:['#dfe8ff',8,10,3,0],fire:['#ff7a1a',4,12,1,1],cute:['#fff',10,11,3,0],alien:['#7dff6a',12,7,0,0],cyber:['#00e5ff',3,8,2,0],blood:['#e0102a',2,12,1,1]}[T.eyes];
 const s=$('eyes');s.style.display=E?'block':'none';if(!E)return;const[c,rx,ry,shape,mouth]=E;
 s.innerHTML=[55,145].map((x,i)=>(shape===2?'<rect x="'+(x-28)+'" y="14" width="56" height="28" rx="4"':shape===3?'<circle cx="'+x+'" cy="28" r="22"':shape===1?'<path d="M'+(x-32)+' '+(i?38:8)+'Q'+x+' '+(i?8:14)+' '+(x+32)+' '+(i?8:38)+'Q'+x+' 48 '+(x-32)+' '+(i?38:8)+'Z"':'<path d="M'+(x-32)+' 28Q'+x+' 0 '+(x+32)+' 28Q'+x+' 56 '+(x-32)+' 28Z"')+' fill="'+c+'" style="filter:drop-shadow(0 0 6px '+c+')"/><ellipse class="pu" data-x="'+x+'" cx="'+x+'" cy="28" rx="'+rx+'" ry="'+ry+'" fill="#000"/>').join('')+(mouth?'<path d="M55 52Q100 74 145 52L135 56L128 66L118 59L109 69L100 60L91 69L82 59L72 66L65 56Z" fill="#eee"/>':'')}
const EM={butterflies:['🦋',7,.9],hearts:['❤️',9,.6],octopus:['🐙',4,.7],bees:['🐝',6,1.8],balloons:['🎈',6,.5],jets:['✈️',4,3.2,.785],ufos:['🛸',4,1.2],aliens:['👾',5,1],rocks:['☄️',5,2.4],dragon:['🐉',1,1.6],bats:['🦇',7,2.2],ghosts:['👻',5,.8],fishes:['🐠',7,1.1],drones:['🚁',4,1.4],penguins:['🐧',5,.6]};
let M=[],B=[];
function boom(){const x=rnd(W),y=rnd(H*.6),c='hsl('+rnd(360)+',90%,60%)';for(let i=0;i<40;i++){const a=rnd(6.3),v=1+rnd(3);B.push({x,y,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:50+rnd(30),c})}}
function drawEdge(t){ge.clearRect(0,0,W,H);const E=T.edge,w=+T.ew,c=T.ec;if(E==='none')return;
 const L=2*(W+H),at=p=>{let s=((p%1)+1)%1*L;if(s<W)return[s,w/2];s-=W;if(s<H)return[W-w/2,s];s-=H;return s<W?[W-s,H-w/2]:[w/2,H-(s-W)]};
 const dot2=(p,r,col)=>{const[x,y]=at(p);ge.fillStyle=col;ge.beginPath();ge.arc(x,y,r,0,6.3);ge.fill()};
 const frameIt=(col,a,lw)=>{ge.globalAlpha=a;ge.strokeStyle=col;ge.lineWidth=lw;ge.strokeRect(lw/2,lw/2,W-lw,H-lw);ge.globalAlpha=1};
 if(E==='breath')frameIt(c,.35+.6*Math.abs(Math.sin(t/900)),w);
 else if(E==='neon'){frameIt(c,.15,w*4);frameIt(c,.35,w*2);frameIt('#fff',.85,2)}
 else if(E==='run'||E==='double'){for(let k=0;k<(E==='double'?2:1);k++)for(let i=0;i<60;i++){ge.globalAlpha=1-i/60;dot2(t/4000+k/2-i*.003,w*(1-i/90),k?'#fff':c)}ge.globalAlpha=1}
 else if(E==='rainbow'||E==='aurora')for(let i=0;i<220;i++)dot2(i/220,w*(E==='aurora'?1+Math.sin(i/9+t/500):1),'hsl('+((E==='aurora'?130+70*Math.sin(i/30+t/900):i*1.64+t/12)%360)+',90%,60%)');
 else if(E==='electric'){ge.strokeStyle=c;ge.lineWidth=2;for(let k=0;k<2;k++){ge.beginPath();for(let i=0;i<=200;i++){const[x,y]=at(i/200),j=()=>(Math.random()-.5)*w*1.8;ge.lineTo(x+j(),y+j())}ge.stroke()}}
 else if(E==='garland')for(let i=0;i<60;i++){const col=['#ff3b30','#ffd60a','#30d158','#0a84ff','#bf5af2'][i%5];ge.globalAlpha=.3+.7*Math.abs(Math.sin(t/500+i*1.7));dot2(i/60,w,col);ge.globalAlpha=1}
 else if(E==='fire')for(let i=0;i<150;i++){const h=w*(1+1.8*Math.abs(Math.sin(t/170+i*7.3)));ge.globalAlpha=.6;dot2(i/150,h,i%3?'#ff5a1f':'#ffc21f');ge.globalAlpha=1}
 else if(E==='dash'){ge.setLineDash([22,14]);ge.lineDashOffset=-t/25;frameIt(c,1,w);ge.setLineDash([])}
 else if(E==='stars')for(let i=0;i<70;i++){ge.globalAlpha=Math.abs(Math.sin(t/600+i*2.4));dot2(i/70+Math.sin(i)*.01,w*.7,i%2?'#fff':c);ge.globalAlpha=1}
 else if(E==='wave')for(let i=0;i<200;i++)dot2(i/200,w*(.4+Math.abs(Math.sin(i/7-t/300))),c);
 else if(E==='corners'){ge.strokeStyle=c;ge.lineWidth=w;const s=60+20*Math.sin(t/600);for(const[x,y,a,b]of[[0,0,1,1],[W,0,-1,1],[0,H,1,-1],[W,H,-1,-1]]){ge.beginPath();ge.moveTo(x+a*w/2,y+b*s);ge.lineTo(x+a*w/2,y+b*w/2);ge.lineTo(x+a*s,y+b*w/2);ge.stroke()}}}
function extraPets(t){const e=EM[T.pets];
 if(e){g.font=(T.pets==='dragon'?90:34)+'px "Segoe UI Emoji"';g.textAlign='center';g.textBaseline='middle';g.fillStyle='#fff';
  for(const m of M){[m.x,m.y]=walk(m,m.x,m.y,e[2],t);g.save();g.translate(m.x,m.y);if(e[3])g.rotate(m.a+e[3]);else if(Math.cos(m.a)>0)g.scale(-1,1);g.fillText(e[0],0,0);g.restore()}g.textAlign='start';g.textBaseline='alphabetic'}
 if(T.pets==='tanks')M.forEach((m,i)=>{const d=i%2?1:-1;m.x+=d*.8;if(m.x>W+60)m.x=-60;if(m.x<-60)m.x=W+60;const y=H-24-i*3;g.fillStyle='#55692a';g.fillRect(m.x-30,y,60,14);g.fillRect(m.x-13,y-12,26,13);g.fillRect(d>0?m.x:m.x-42,y-9,42,5);for(let j=-2;j<=2;j++)dot(m.x+j*13,y+15,6,'#222');if(Math.random()<.006)B.push({x:m.x+d*44,y:y-7,vx:d*7,vy:-1.5,l:60,c:'#ffb000'})});
 if(T.pets==='salvo'&&Math.random()<.025){const x=rnd(W),y=rnd(H*.6),c='hsl('+rnd(360)+',90%,60%)';for(let i=0;i<40;i++){const a=rnd(6.3),v=1+rnd(3);B.push({x,y,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:50+rnd(30),c})}}
 B=B.filter(b=>b.l-->0);for(const b of B){b.x+=b.vx;b.y+=b.vy;b.vy+=.04;dot(b.x,b.y,2.2,b.c)}}
function apply(){
 panel.querySelectorAll('[data-t]').forEach(x=>x.value=T[x.dataset.t]);
 if(T.live==='yes'){const h=new Date().getHours();Object.assign(T,h<6?{bg:'space',fx:'stars'}:h<12?{bg:'ice',fx:'none'}:h<18?{bg:'blue',fx:'bubbles'}:{bg:'purple',fx:'fireflies'})}
 const title={ice:'linear-gradient(90deg,#e8fbff,#6fd3ff,#e8fbff)',gold:'linear-gradient(90deg,#8a5a12,#ffe27a,#b9841f)',toxic:'linear-gradient(90deg,#c6ff00,#19d94f)',rainbow:'linear-gradient(90deg,#ff3b30,#ffd60a,#30d158,#0a84ff,#bf5af2,#ff3b30)',blood:'linear-gradient(#ff2a2a,#5a0008)',classic:'linear-gradient(90deg,#ff5a36,#ff7a30,#e3301f)',snow:'linear-gradient(90deg,#fff,#ffb3a8,#ff3b30)',fire:'linear-gradient(90deg,#ffb000,#e3150f,#ffe066,#e3150f,#ffb000)',neon:'linear-gradient(90deg,#22e0f0,#9b4dff,#22e0f0)'}[T.title];
 const em=e=>'#main:before,#main:checked:before{content:"'+e+'";background:transparent;font-size:56px;line-height:70px;text-align:center}';
 const knob={classic:'',tank:em('🛡️'),rocket:em('🚀'),ufo:em('🛸'),fish:em('🐠'),snowflake:'#main:checked:before,#main:before{clip-path:polygon(50% 0,60% 30%,93% 25%,72% 50%,93% 75%,60% 70%,50% 100%,40% 70%,7% 75%,28% 50%,7% 25%,40% 30%)}',eye:'#main:before,#main:checked:before{background:radial-gradient(ellipse 14% 40% at 50% 50%,#000 98%,transparent),radial-gradient(circle,var(--a) 0 45%,#fff 47%)}'}[T.knob];
 css.textContent=':root{--a:'+T.accent+'}html{background:'+BG[T.bg]+' fixed;min-height:100%}body{background:transparent;min-height:100vh}input[type=checkbox]:checked{background:var(--a)}.next{color:var(--a)}.logo{background-image:'+title+';background-size:200% 100%;'+(['fire','neon','rainbow','ice','gold'].includes(T.title)?'animation:flow 3s linear infinite;':'')+(T.title!=='classic'?'filter:drop-shadow(0 0 10px '+(T.title==='neon'?'#22e0f0':'#ff5a36')+');':'')+'}@keyframes flow{to{background-position:200% 0}}@keyframes blink{50%{opacity:.25}}'+(T.meters==='no'?'.g{visibility:hidden}':'')+knob;
 drawEyes();
 $('gar').innerHTML=T.garland==='yes'?Array.from({length:22},(_,i)=>{const c=['#ff3b30','#ffd60a','#30d158','#0a84ff','#bf5af2'][i%5];return'<i style="width:9px;height:14px;margin-top:'+(i%2?6:2)+'px;border-radius:50%;background:'+c+';box-shadow:0 0 10px '+c+';animation:blink '+(1+i%3*.4)+'s infinite '+(i%4*.2)+'s"></i>'}).join(''):'';
 reset()}
addEventListener('mousemove',e=>{mouse=[e.clientX,e.clientY];const r=$('eyes').getBoundingClientRect();if(!r.width)return;document.querySelectorAll('.pu').forEach(p=>{const d=(e.clientX-(r.left+r.width*p.dataset.x/200))/60;p.setAttribute('cx',+p.dataset.x+Math.max(-8,Math.min(8,d)))})});
const cv=$('cv'),g=cv.getContext('2d');document.body.insertAdjacentHTML('beforeend','<canvas id="ce" style="position:fixed;inset:0;pointer-events:none;z-index:4"></canvas>');const ce=$('ce'),ge=ce.getContext('2d');let W,H,P=[],mouse=[0,0],snake,spider;
const rnd=n=>Math.random()*n;
function reset(){W=cv.width=ce.width=innerWidth;H=cv.height=ce.height=innerHeight;still=false;const n={sakura:45,petals:40,leaves:35,storm:150,confetti:90,warp:120,bokeh:22,fireworks:1,aurora:1,rain:120,bubbles:40,fireflies:35,snow:90,sparks:50,stars:110,matrix:Math.ceil(W/18)}[T.fx]||0;
 P=Array.from({length:n},(_,i)=>({x:T.fx==='matrix'?i*18:rnd(W),y:rnd(H),r:1+rnd(2.5),v:.3+rnd(1.2),a:rnd(6.3)}));
 B=[];M=Array.from({length:T.pets==='tanks'?3:(EM[T.pets]||[0,0])[1]},()=>({x:rnd(W),y:rnd(H),a:rnd(6.3)}));
 snake={p:Array.from({length:34},()=>[W*.15,H*.8]),a:0};spider={x:W*.85,y:H*.6,a:2}}
addEventListener('resize',reset);
function walk(o,x,y,speed,t){ // бродит сам, отворачивает от краёв
 o.a+=Math.sin(t/900+speed*7)*.03+(Math.random()-.5)*.12;
 if(x<40||x>W-40||y<40||y>H-40){let d=Math.atan2(H/2-y,W/2-x)-o.a;o.a+=Math.atan2(Math.sin(d),Math.cos(d))*.08}
 return[x+Math.cos(o.a)*speed,y+Math.sin(o.a)*speed]}
const dot=(x,y,r,c)=>{g.fillStyle=c;g.beginPath();g.arc(x,y,r,0,6.3);g.fill()};
let still=false;
function frame(t){requestAnimationFrame(frame);
 if(T.anim==='no'){if(!still){g.clearRect(0,0,W,H);ge.clearRect(0,0,W,H);still=true}return}still=false;drawEdge(t);
 if(T.fx==='storm'&&Math.random()<.006){g.fillStyle='rgba(220,235,255,.35)';setTimeout(()=>g.fillRect(0,0,W,H),30)}
 if(T.fx==='matrix'){g.globalCompositeOperation='destination-out';g.fillStyle='rgba(0,0,0,.12)';g.fillRect(0,0,W,H);g.globalCompositeOperation='source-over'}else g.clearRect(0,0,W,H);
 for(const p of P){
  if(T.fx==='sakura'||T.fx==='petals'||T.fx==='leaves'){p.y+=p.v*.8;p.x+=Math.sin(t/900+p.a)*.9;if(p.y>H){p.y=-8;p.x=rnd(W)}g.fillStyle=T.fx==='sakura'?'#ffb7d2cc':T.fx==='petals'?'#d1123acc':['#e0892acc','#b8451fcc','#d9b12acc'][p.r*3%3|0];g.beginPath();g.ellipse(p.x,p.y,p.r*2.6,p.r*1.4,p.a+t/900,0,6.3);g.fill()}
  else if(T.fx==='storm'){p.y+=11*p.v+6;p.x-=2;if(p.y>H){p.y=-10;p.x=rnd(W+100)}g.fillStyle='rgba(150,190,255,.45)';g.fillRect(p.x,p.y,1.2,16)}
  else if(T.fx==='confetti'){p.y+=p.v+.5;p.x+=Math.sin(t/400+p.a)*1.2;if(p.y>H){p.y=-8;p.x=rnd(W)}g.fillStyle='hsl('+(p.a*57|0)+',90%,60%)';g.fillRect(p.x,p.y,7,4+3*Math.abs(Math.sin(t/200+p.a)))}
  else if(T.fx==='warp'){const dx=p.x-W/2,dy=p.y-H/2;p.x+=dx*.02*p.v;p.y+=dy*.02*p.v;if(p.x<0||p.x>W||p.y<0||p.y>H){p.x=W/2+rnd(160)-80;p.y=H/2+rnd(160)-80}g.strokeStyle='#cfe0ff';g.lineWidth=p.r*.6;g.beginPath();g.moveTo(p.x,p.y);g.lineTo(p.x-dx*.05,p.y-dy*.05);g.stroke()}
  else if(T.fx==='bokeh'){p.y-=p.v*.15;if(p.y<-40){p.y=H+40;p.x=rnd(W)}dot(p.x,p.y,p.r*12,'hsla('+(p.a*57|0)+',90%,60%,'+(.07+.07*Math.abs(Math.sin(t/1400+p.a)))+')')}
  else if(T.fx==='fireworks'){if(Math.random()<.025)boom()}
  else if(T.fx==='aurora'){for(let b=0;b<3;b++){g.fillStyle='hsla('+(130+b*70)+',80%,60%,.08)';g.beginPath();g.moveTo(0,0);for(let x=0;x<=W;x+=20)g.lineTo(x,120+b*55+Math.sin(x/140+t/1300+b*2)*50);g.lineTo(W,0);g.fill()}}
  else if(T.fx==='rain'){p.y+=7*p.v+4;if(p.y>H){p.y=-10;p.x=rnd(W)}g.fillStyle='rgba(120,200,255,.5)';g.fillRect(p.x,p.y,1.3,12)}
  else if(T.fx==='bubbles'){p.y-=p.v*.7;p.x+=Math.sin(t/800+p.a)*.3;if(p.y<-12){p.y=H+12;p.x=rnd(W)}g.strokeStyle='rgba(170,230,255,.6)';g.lineWidth=1;g.beginPath();g.arc(p.x,p.y,p.r*3,0,6.3);g.stroke()}
  else if(T.fx==='fireflies'){p.x+=Math.sin(t/1200+p.a*3)*p.v*.6;p.y+=Math.cos(t/1500+p.a)*p.v*.5;dot(p.x,p.y,p.r,'rgba(220,255,90,'+Math.abs(Math.sin(t/600+p.a*5))+')')}
  else if(T.fx==='snow'){p.y+=p.v;p.x+=Math.sin(t/1000+p.a)*.4;if(p.y>H){p.y=-4;p.x=rnd(W)}dot(p.x,p.y,p.r,'rgba(255,255,255,.75)')}
  else if(T.fx==='sparks'){p.y-=p.v;p.x+=Math.sin(t/700+p.a)*.3;if(p.y<0){p.y=H;p.x=rnd(W)}dot(p.x,p.y,p.r,'rgba(255,'+(90+p.r*40|0)+',30,'+p.y/H+')')}
  else if(T.fx==='stars')dot(p.x,p.y,p.r*.7,'rgba(200,210,255,'+(.3+.7*Math.abs(Math.sin(t/900*p.v+p.a)))+')');
  else if(T.fx==='matrix'){p.y+=9*p.v;if(p.y>H&&Math.random()<.05)p.y=0;g.fillStyle='#1fbf4a';g.font='14px monospace';g.fillText(String.fromCharCode(0x30a0+rnd(90)|0),p.x,p.y)}}
 extraPets(t);
 if(T.pets==='snake'||T.pets==='both'){const s=snake.p;const h=walk(snake,s[0][0],s[0][1],1.6,t);s.unshift(h);s.pop();
  for(let i=s.length-1;i>=0;i--)dot(s[i][0]+Math.sin(t/120-i*.6)*3,s[i][1]+Math.cos(t/120-i*.6)*3,12-i*.29,i%4?'#3cbc3c':'#27802b');
  const a=snake.a;g.strokeStyle='#e22';g.lineWidth=2;g.beginPath();g.moveTo(h[0],h[1]);g.lineTo(h[0]+Math.cos(a)*23,h[1]+Math.sin(a)*23);g.stroke();
  for(const q of[-.7,.7]){const x=h[0]+Math.cos(a+q)*7,y=h[1]+Math.sin(a+q)*7;dot(x,y,3.5,'#ffe11a');dot(x,y,1.5,'#000')}}
 if(T.pets==='spider'||T.pets==='both'){const[x,y]=walk(spider,spider.x,spider.y,1,t);spider.x=x;spider.y=y;const a=spider.a;g.strokeStyle='#3cbc3c';g.lineWidth=2.5;
  for(let i=0;i<8;i++){const side=i<4?1:-1,b=a+side*(.6+(i%4)*.5)+Math.sin(t/90+i*2)*.12,kx=x+Math.cos(b)*19,ky=y+Math.sin(b)*19;g.beginPath();g.moveTo(x,y);g.lineTo(kx,ky);g.lineTo(kx+Math.cos(b+side*.5)*15,ky+Math.sin(b+side*.5)*15);g.stroke()}
  dot(x-Math.cos(a)*9,y-Math.sin(a)*9,11,'#3cbc3c');dot(x+Math.cos(a)*5,y+Math.sin(a)*5,7,'#3cbc3c');for(const q of[-.4,.4])dot(x+Math.cos(a+q)*10,y+Math.sin(a+q)*10,2,'#f22')}
}
// жесты: нажатие по глазам, надписи и приборам меняет вид, двойной щелчок по фону меняет фон
const step=key=>{const o=Object.keys(OPT.find(x=>x[0]===key)[2]);T[key]=o[(o.indexOf(T[key])+1)%o.length];apply();save()};
$('eyes').style.cursor='pointer';$('eyes').onclick=()=>step('eyes');
const lg=document.querySelector('.logo');lg.style.cursor='pointer';lg.onclick=()=>step('title');
document.querySelectorAll('.g svg').forEach(x=>{x.style.cursor='pointer';x.onclick=()=>step('edge')});
$('home').addEventListener('dblclick',e=>{if(e.target===$('home')||e.target.classList.contains('wrap'))step('bg')});
// удержание: ползунок меняет вид (без переключения), пустое место — живность
{let t,held=false;
const hold=(el,key,own)=>{el.addEventListener('pointerdown',e=>{held=false;if(own&&!own(e))return;t=setTimeout(()=>{held=true;step(key)},600)});
 for(const n of['pointerup','pointerleave','pointercancel'])el.addEventListener(n,()=>clearTimeout(t))};
hold($('main'),'knob');
hold($('home'),'pets',e=>e.target===$('home')||e.target.classList.contains('wrap'));
$('main').addEventListener('click',e=>{if(held){e.preventDefault();held=false}});}
// «Авто»: раз в час новый готовый набор
setInterval(()=>{if(T.auto!=='yes')return;const h=String(Math.floor(Date.now()/3600000));if(T.hour===h)return;
 const l=Object.values(SETS).slice(0,-1);T={...BASE,...l[Math.floor(Math.random()*l.length)],auto:'yes',hour:h};apply();save()},5000);
fetch('/theme'+k).then(r=>r.json()).then(s=>{T={...BASE,...s};apply()}).catch(apply);
apply();requestAnimationFrame(frame);
})();
