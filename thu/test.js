(()=>{ const L=(...a)=>{ const m='THU '+a.join(' '); console.log(m); }; window.addEventListener('error',e=>L('LOI',e.message,e.lineno)); window.addEventListener('unhandledrejection',e=>L('LOI2',e.reason&&e.reason.message||e.reason));
const W=ms=>new Promise(r=>setTimeout(r,ms)), wait=async(f,n)=>{ for(let i=0;i<(n||60);i++){ if(f()) return true; await W(500); } return false; }; let keys=0;
/* trang https không gọi được http: thay phần hỏi kho, còn tải tệp thì đi bằng mã Java thật */
licPost=async(p,o)=>{ if(p==='/vec/key'){ keys++; return {v:1,k:'@KEY@'}; } throw 0; }; licSync=async()=>{}; licEval=async()=>{};
const lic0=t=>{ licSt.id='A11111111111'; lic.code='ABCD'; licSt.ready=true; licSt.ok=true; licSt.type=t; licSt.exp=Date.now()+9e8; $('lock').style.display='none'; vkCheck(); redraw(); };
const ok=(n,c,x)=>L(c?'DAT':'HONG',n,x==null?'':x);
setTimeout(async()=>{ try{ L('UA',navigator.userAgent); lic0('trial'); await W(800); ok('dung thu chi hai do nen',activeLayers().every(l=>!l.cid),activeLayers().map(l=>l.id)); lic0('paid');
 ok('ban dau trong',S57.L.length===0&&Android.s57List()==='[]',Android.s57List());
 drvStart([{id:'v1/s57vn.hdp/abc',name:'s57vn.hdp',size:+'@SIZE@',force:1}],'S-57'); ok('tai bo tu kho',await wait(()=>S57.L.length===1),S57.L.map(c=>c.n+c.s)); ok('ghi nho ban da tai',JSON.parse(Android.driveState())['s57vn.hdp']==='v1/s57vn.hdp/abc');
 s57Go('1B5X02NE'); await W(1500); await wait(()=>inflight===0&&want.size===0,60); await W(800); const T=()=>[...tiles.values()].filter(t=>t.vec&&t.ok&&t.img).length; ok('ve tu bo da ma hoa',T()>0&&keys===1,T()+' o, chia '+keys); L('CHUP1'); await W(6000);
 Android.s57Delete('pack'); S57.b=null; await s57Load(); ok('xoa bo',S57.L.length===0);
 L('CHON'); Android.pickMbtiles(); ok('chon tep zip',await wait(()=>S57.L.length===1&&S57.L[0].s==='u',240),JSON.stringify(Android.s57List())); closePanel(); s57Go('1B5X02NE'); await W(1500); await wait(()=>inflight===0&&want.size===0,60); await W(800); ok('ve o nguoi dung them',T()>0,T()); L('CHUP2'); await W(5000);
 L('CHONTM'); Android.s57Delete('*'); await s57Load(); Android.pickChartFolder(); ok('chon thu muc',await wait(()=>S57.L.length===1,240)); L('CHUP3'); await W(5000); Android.s57Delete('*'); await s57Load(); ok('xoa o',S57.L.length===0&&Android.s57List()==='[]');
 }catch(e){ L('HONG ngoai le',e&&e.stack||e); } L('XONG'); },7000); })();
