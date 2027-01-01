// Mục lục các ô S-57 trong một thư mục, dùng đúng bộ đọc của app. Chạy: node tools/s57_index.js <thư mục> <tệp ra .json>
const fs = require('fs'), path = require('path');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const a = html.indexOf('function s57Core(){'), b = html.indexOf('/* ================= Hải đồ vector (MBTiles pbf');
const C = new Function(html.slice(a, b) + 'return s57Core();')();
const [dir, out] = process.argv.slice(2), cells = [];
for (const f of fs.readdirSync(dir).filter(x => /^[A-Z0-9_]{1,16}\.000$/.test(x)).sort()) {
  const e = C.index([new Uint8Array(fs.readFileSync(path.join(dir, f)))]);
  if (e.n !== f.slice(0, -4)) throw new Error('tên ô trong tệp khác tên tệp: ' + f);
  cells.push(e);
}
fs.writeFileSync(out, JSON.stringify(cells));
console.log(cells.length + ' ô');
