// Настройки по разделам (как на телефоне), меню и виджеты.
(()=>{
const $=id=>document.getElementById(id),k=location.search.replace('&mini=1',''),mini=location.search.includes('mini=1');
const el=(tag,cls,html)=>{const e=document.createElement(tag);if(cls)e.className=cls;if(html!=null)e.innerHTML=html;return e};
document.head.appendChild(el('style','',`details{margin:10px;border:2px solid var(--a,#2f6bff);border-radius:16px;background:#1e1e1e;overflow:hidden}
summary{padding:16px 18px;cursor:pointer;text-transform:uppercase;letter-spacing:.04em;list-style:none;display:flex;justify-content:space-between}summary:after{content:"▼";color:#999}details[open]>summary:after{content:"▲"}
#menu{position:fixed;top:44px;right:12px;z-index:5;background:#22222a;border-radius:10px;box-shadow:0 6px 24px #000a}#menu button{display:block;width:100%;text-align:left;background:none;border:0;color:#fff;font:inherit;padding:12px 22px;cursor:pointer}
#wg{display:flex;flex-wrap:wrap;gap:10px;justify-content:center;margin-top:14px}.w{width:220px;min-height:96px;padding:10px 14px;border-radius:16px;background:#1e1e1ee6;box-sizing:border-box}
.w h5{margin:0 0 6px;color:#999;font-size:11px;letter-spacing:.2em;text-transform:uppercase;font-weight:600}.w b{font-size:24px}.w canvas{width:100%;height:52px}.w button{background:var(--a,#2f6bff);color:#fff;border:0;border-radius:8px;padding:7px 10px;margin:2px;cursor:pointer;font:inherit;font-size:13px}
#wg.k-glass .w{background:#ffffff14;backdrop-filter:blur(8px)}#wg.k-neon .w{border:2px solid var(--a,#2f6bff);box-shadow:0 0 14px var(--a,#2f6bff)}#wg.k-big .w{width:300px;min-height:124px}#wg.k-big .w b{font-size:34px}#wg.k-big canvas{height:74px}
.mv{background:#333;color:#fff;border:0;border-radius:6px;padding:6px 10px;margin-left:4px;cursor:pointer}
.mini .g,.mini #wg,.mini #aicard,.mini #news,.mini .bar,.mini #text,.mini #gar,.mini #eyes,.mini main>div:not(.wrap){display:none!important}.mini .wrap{display:block}.mini .logo{font-size:44px}.mini .sub{font-size:14px;margin:2px 0 10px}.mini h1{font-size:20px;margin:10px 0}`));

// ---- разделы настроек
const more=$('more'),box=el('div');more.appendChild(box);
const sec=(title,id)=>{const d=el('details','','<summary>'+title+'</summary>');d.id='s-'+id;box.appendChild(d);return d};
const row=id=>document.querySelector('[data-id="'+id+'"]')?.closest('label');
const put=(d,...n)=>n.forEach(x=>x&&d.appendChild(x));
const field=id=>{const e=$(id),h=e.previousElementSibling;return h&&h.tagName==='H3'?[h,e]:[e]};
const button=cmd=>[...more.querySelectorAll('button.act')].find(b=>(b.getAttribute('onclick')||'').includes(cmd));
let d=sec('Приложения и сайты','apps');
put(d,...['all','telegram','youtube','meta','discord','app:chrome.exe','app:msedge.exe','app:firefox.exe','app:browser.exe','app:Telegram.exe','app:Discord.exe','ru_direct','adblock'].map(row),...field('cu'));
d=sec('Обход ИИ','ai');put(d,...['ai_ChatGPT','ai_Claude','ai_Gemini','ai_Grok'].map(row),el('p','dim','Галочка ✔ на главном значит, что прокси открывает сайт. Вход в аккаунт и голос она не проверяет.'));
d=sec('Подключение','net');put(d,...['masque','wireguard','quic','check','special'].map(row));
d=sec('Для опытных','pro');put(d,...field('sni'),...field('ep'),...field('conf'),button('getconf'));
d=sec('Оформление','look');put(d,$('sets').parentElement);
const ws=sec('Виджеты','widgets');
d=sec('Работа в фоне','bg');put(d,$('auto').closest('label'),button('quit('));
d=sec('Трафик','traffic');put(d,$('traf'));
d=sec('Обновление','upd');put(d,button("'check'"),$('upbtn'),$('upinfo'));
d=sec('Диагностика','diag');put(d,row('speed'),button("'fix'"),button('reports'),$('log'),$('rep'));
[...more.children].forEach(x=>{if(x!==box&&x.tagName!=='HEADER')x.style.display='none'});

// ---- меню
const bar=document.querySelector('.bar button'),menu=el('div');menu.id='menu';menu.hidden=true;document.body.appendChild(menu);
for(const[t,id]of[['Дополнительно',''],['Диагностика','diag'],['Оформление','look'],['Виджеты','widgets'],['Трафик','traffic']]){const b=el('button','',t);b.onclick=()=>{menu.hidden=true;view(1);box.querySelectorAll('details').forEach(x=>x.open=x.id==='s-'+id);if(id)$('s-'+id).scrollIntoView()};menu.appendChild(b)}
bar.onclick=e=>{e.stopPropagation();menu.hidden=!menu.hidden};
addEventListener('click',()=>menu.hidden=true);

// ---- виджеты
const NAMES={clock:'Часы и сеанс',ping:'График пинга',speed:'График скорости',traffic:'Трафик',quick:'Кнопки управления',power:'Круглая кнопка',status:'Строка статуса',eyes:'Глаза'};
let W={order:Object.keys(NAMES),on:['clock','quick'],style:'card',size:'small',alpha:'90',radius:'16'},last=null,since=0,info={},hp=[],hs=[];
const host=el('div');host.id='wg';document.querySelector('main').appendChild(host);
const save=()=>fetch('/theme'+k+'&name=widgets',{method:'POST',body:JSON.stringify({order:W.order.join(),on:W.on.join(),style:W.style,size:W.size,alpha:W.alpha,radius:W.radius})});
function build(){host.className='k-'+W.style+' k-'+W.size;host.innerHTML='';
 for(const id of W.order){if(!W.on.includes(id))continue;const w=el('div','w','<h5>'+NAMES[id]+'</h5>');
  if(id==='clock')w.innerHTML+='<b id="wt"></b><div class="dim" id="wu"></div>';
  if(id==='ping'||id==='speed')w.innerHTML+='<canvas id="c_'+id+'" width="272" height="74"></canvas><div class="dim" id="t_'+id+'">—</div>';
  if(id==='traffic')w.innerHTML+='<div id="wtr" style="font-size:13px;text-align:left;white-space:pre-line"></div>';
  if(id==='quick'){for(const[t,c]of[['⟳ Сменить конфиг','next'],['🔧 Почини всё','fix'],['⧉ Мини-окно','mini']]){const b=el('button','',t);b.onclick=()=>post(c);w.appendChild(b)}}
  if(id==='power'){const b=el('button','','⏻');b.id='wp';b.style.cssText='width:64px;height:64px;border-radius:50%;font-size:28px';b.onclick=()=>$('main').click();w.appendChild(b)}
  if(id==='status')w.innerHTML+='<div id="wst" style="font-size:13px"></div>';
  if(id==='eyes')w.innerHTML+='<div id="wey" style="font-size:44px">👀</div>';
  w.style.borderRadius=W.radius+'px';if(W.style==='card')w.style.background='rgba(30,30,30,'+W.alpha/100+')';
  host.appendChild(w)}}
function settings(){[...ws.children].slice(1).forEach(x=>x.remove());
 W.order.forEach((id,i)=>{const l=el('label','','<span>'+NAMES[id]+'</span><span></span>'),r=l.lastChild;
  for(const[t,step]of[['▲',-1],['▼',1]]){const b=el('button','mv',t);b.onclick=e=>{e.preventDefault();const j=i+step;if(j<0||j>=W.order.length)return;[W.order[i],W.order[j]]=[W.order[j],W.order[i]];redo()};r.appendChild(b)}
  const c=el('input');c.type='checkbox';c.style.marginLeft='10px';c.style.verticalAlign='middle';c.checked=W.on.includes(id);c.onchange=e=>{e.stopPropagation();W.on=c.checked?[...W.on,id]:W.on.filter(x=>x!==id);redo()};r.appendChild(c);ws.appendChild(l)});
 for(const[key,title,o]of[['style','Вид виджетов',{card:'Карточки',glass:'Стекло',neon:'Неоновая рамка'}],['size','Размер',{small:'Обычные',big:'Крупные'}],['alpha','Прозрачность карточек',{'90':'Плотные','60':'Полупрозрачные','30':'Почти прозрачные'}],['radius','Углы',{'16':'Мягкие','4':'Острые','32':'Круглые'}]]){const l=el('label','','<span>'+title+'</span>'),s=el('select');s.style.cssText='background:#2c2c2c;color:#fff;border:0;padding:8px;border-radius:8px;font:inherit';for(const[v,n]of Object.entries(o))s.add(new Option(n,v));s.value=W[key];s.onchange=e=>{e.stopPropagation();W[key]=s.value;redo()};l.appendChild(s);ws.appendChild(l)}
 const b=el('button','act','⧉ Открыть мини-окно поверх всех окон');b.onclick=()=>post('mini');ws.appendChild(b)}
function redo(){build();settings();tick();save()}
function graph(id,data,unit){const c=$('c_'+id);if(!c)return;const g=c.getContext('2d'),max=Math.max(1,...data)*1.15;g.clearRect(0,0,272,74);g.strokeStyle=getComputedStyle(document.documentElement).getPropertyValue('--a')||'#2f6bff';g.lineWidth=2.5;g.beginPath();data.forEach((v,i)=>g[i?'lineTo':'moveTo'](i*272/59,72-v/max*68));g.stroke();
 $('t_'+id).textContent=data.length?data[data.length-1].toFixed(unit==='мс'?0:1)+' '+unit:'—'}
function tick(){const now=new Date();if($('wt')){$('wt').textContent=now.toLocaleTimeString('ru',{hour:'2-digit',minute:'2-digit'});const s=since?(Date.now()-since)/1000|0:0;$('wu').textContent=since?'в сети '+(s/3600|0)+' ч '+(s/60%60|0)+' мин':'не подключено'}
 graph('ping',hp,'мс');graph('speed',hs,'Мбит/с');if($('wp'))$('wp').style.opacity=info.up?1:.45;if($('wst'))$('wst').textContent=info.up?[info.colo,info.ms+' мс',info.checks||''].join(' · '):'Отключено';if($('wey'))$('wey').textContent=info.up?'👀':'😴';
 if($('wtr'))$('wtr').textContent=(info.traffic||'').split(' · ').join('\n')}
async function poll(){try{const s=await(await fetch('/state'+k)).json();info=s.info||{};
 if(info.up){if(!since)since=Date.now();if(info.ping>=0&&info.ping!=null)hp.push(info.ping);if(last&&info.rx>=last.rx)hs.push((info.rx-last.rx)*8/1e6/((Date.now()-last.t)/1000));last={rx:info.rx,t:Date.now()};hp=hp.slice(-60);hs=hs.slice(-60)}else{since=0;last=null;hp=[];hs=[]}
 tick()}catch(e){}setTimeout(poll,2000)}
if(mini){document.title='WARP Мини';document.body.classList.add('mini')}
fetch('/theme'+k+'&name=widgets').then(r=>r.json()).then(s=>{if(s.order){const o=s.order.split(',').filter(x=>NAMES[x]);W={order:[...o,...Object.keys(NAMES).filter(x=>!o.includes(x))],on:(s.on||'').split(',').filter(x=>NAMES[x]),style:s.style||'card',size:s.size||'small',alpha:s.alpha||'90',radius:s.radius||'16'}}}).catch(()=>{}).finally(()=>{build();settings();poll()});
})();
