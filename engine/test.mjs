// Smoke test of the built engine in Node: DWG -> DXF -> DWG -> DXF.
import fs from 'node:fs';
import path from 'node:path';
const dir = process.argv[2];
const sample = process.argv[3];
const createEngine = (await import(path.resolve(dir, 'engine.js'))).default;
const m = await createEngine();
m.FS.writeFile('/a.dwg', new Uint8Array(fs.readFileSync(sample)));
const call = (fn, a, b) => m.ccall(fn, 'number', ['string', 'string'], [a, b]);
const size = (p) => m.FS.stat(p).size;
let r = call('cl_dwg2dxf', '/a.dwg', '/a.dxf'); console.log('dwg2dxf', r.toString(16), size('/a.dxf'));
r = call('cl_dxf2dwg', '/a.dxf', '/b.dwg');    console.log('dxf2dwg', r.toString(16), size('/b.dwg'));
r = call('cl_dwg2dxf', '/b.dwg', '/b.dxf');    console.log('dwg2dxf(b)', r.toString(16), size('/b.dxf'));
const head = new TextDecoder().decode(m.FS.readFile('/b.dwg').subarray(0, 6));
console.log('output DWG signature', head);
if (head !== 'AC1015' || size('/b.dxf') < 1000) { console.error('FAILED'); process.exit(1); }
console.log('OK');
