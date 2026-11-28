/* Copyright (C) 2024-2026, zly2006. SPDX-License-Identifier: AGPL-3.0-only */
import assert from 'node:assert/strict';
import test from 'node:test';
import {createRequire} from 'node:module';
import {existsSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {createQrScanner} from '../wasmJsMain/resources/qr-scanner/scanner.mjs';

const labels = Object.fromEntries(['title','hint','camera','stop','image','cancel','failed','cameraUnavailable','cameraFailed','scanning','imageLoading','decoderFailed'].map(key => [key,key]));
const tick = () => new Promise(resolve => setImmediate(resolve));
function environment({camera = false} = {}) {
    const events = new Map(), windowEvents = new Map(), elements = [], workers = [], urls = new Set();
    let mediaCalls = 0, resolveMedia, decodedText = 'https://www.zhihu.com/account/scan/login/synthetic';
    class Element {
        constructor(tag) { this.tag = tag; this.children = []; this.style = {}; this.hidden = false; this.disabled = false; this.readyState = 0; elements.push(this); }
        append(...children) { this.children.push(...children); }
        setAttribute() {}
        addEventListener(name, listener) { this.listeners ??= new Map(); this.listeners.set(name, listener); }
        remove() { this.removed = true; }
        showModal() { this.shown = true; }
        close() { this.shown = false; this.listeners?.get('close')?.(); }
        click() { this.onclick?.(); }
        pause() {}
        play() { return Promise.resolve(); }
        getContext() { return {drawImage() {}, getImageData: (_x,_y,w,h) => ({data:new Uint8ClampedArray(w*h*4)})}; }
    }
    globalThis.document = {
        hidden:false,
        body: {append(element) { elements.push(element); }},
        createElement: tag => new Element(tag),
        addEventListener: (name,listener) => events.set(name,listener),
        removeEventListener: name => events.delete(name),
    };
    globalThis.window = {addEventListener:(name,listener)=>windowEvents.set(name,listener), removeEventListener:name=>windowEvents.delete(name)};
    globalThis.location = {origin:'null'};
    globalThis.isSecureContext = camera;
    Object.defineProperty(globalThis,'navigator',{configurable:true,value:{mediaDevices:{getUserMedia() {
        mediaCalls++; return new Promise(resolve => { resolveMedia = resolve; });
    }}}});
    const originalCreate = URL.createObjectURL, originalRevoke = URL.revokeObjectURL;
    URL.createObjectURL = () => { const value = `blob:synthetic-${urls.size}`; urls.add(value); return value; };
    URL.revokeObjectURL = value => urls.delete(value);
    globalThis.fetch = async () => ({ok:true,arrayBuffer:async()=>new Uint8Array([1]).buffer});
    globalThis.createImageBitmap = async () => ({width:21,height:21,close() {}});
    globalThis.Worker = class {
        constructor() { workers.push(this); }
        terminate() { this.terminated = true; }
        postMessage() { const text = decodedText; queueMicrotask(()=>this.onmessage?.({data:{text}})); }
    };
    return {
        elements,events,windowEvents,workers,urls,
        decodeAs: text => { decodedText = text; },
        button: name => elements.find(e=>e.tag==='button'&&e.textContent===name),
        get mediaCalls() { return mediaCalls; },
        grant: stream => resolveMedia(stream),
        restore() { URL.createObjectURL = originalCreate; URL.revokeObjectURL = originalRevoke; },
    };
}

test('image scanning works without BarcodeDetector or camera and closes worker before confirmation', async () => {
    const env = environment(); let result;
    const scanner = createQrScanner(labels, value => { result = value; });
    assert.equal(env.mediaCalls,0);
    assert.equal(env.button('camera').disabled,true);
    const input = env.elements.find(e=>e.tag==='input');
    input.files = [{size:100,type:'image/png'}]; input.onchange();
    await tick(); await tick();
    assert.equal(result,'https://www.zhihu.com/account/scan/login/synthetic');
    assert.equal(env.workers.length,1);
    assert.equal(env.workers[0].terminated,true);
    assert.equal(env.urls.size,0);
    assert.equal(env.events.size,0);
    scanner.close(); env.restore();
});

test('invalid QR URLs leave the panel open and a subsequent valid image still completes', async () => {
    const env = environment(), results = [];
    const scanner = createQrScanner(labels, value => results.push(value));
    const input = env.elements.find(e => e.tag === 'input');
    const dialog = env.elements.find(e => e.tag === 'dialog');
    const root = 'https://www.zhihu.com/account/scan/login/';
    const invalid = [
        root, root + 'token?next=somewhere', root + 'token#fragment', root + 'token?', root + 'token#',
        root + 'token/extra', root + 'token//', root + '../token', root + 'token/../valid',
        root + 'encoded%2Ftoken', root + 'a'.repeat(257), root + 't'.repeat(8193),
        root + 'token\n', root + 'token\u007f', root + 'token\u0085', root + ' token',
        'https://user:secret@www.zhihu.com/account/scan/login/token',
        'https://@www.zhihu.com/account/scan/login/token',
        'https://www.zhihu.com:444/account/scan/login/token',
        'https://www.zhihu.com.evil.invalid/account/scan/login/token',
    ];
    try {
        for (const value of invalid) {
            env.decodeAs(value);
            input.files = [{size:100, type:'image/png'}]; input.onchange();
            await tick(); await tick();
            assert.equal(dialog.shown, true, value);
            assert.notEqual(dialog.removed, true, value);
            assert.equal(results.length, 0, value);
        }
        const valid = root + 'Valid_token-123/';
        env.decodeAs(valid);
        input.files = [{size:100, type:'image/png'}]; input.onchange();
        await tick(); await tick();
        assert.deepEqual(results, [valid]);
        assert.equal(dialog.removed, true);
        assert.equal(env.urls.size, 0);
    } finally { scanner.close(); env.restore(); }
});

test('invalid camera QR does not stop capture and the next valid frame still completes', async () => {
    const env = environment({camera:true}), results = [];
    const scanner = createQrScanner(labels, value => results.push(value));
    const video = env.elements.find(e => e.tag === 'video');
    video.readyState = 2; video.videoWidth = 21; video.videoHeight = 21;
    let stops = 0;
    try {
        env.decodeAs('https://www.zhihu.com/account/scan/login/token?invalid=1');
        env.button('camera').click(); env.grant({getTracks:()=>[{stop(){stops++;}}]});
        await tick(); await tick();
        assert.equal(stops, 0);
        assert.equal(results.length, 0);
        assert.equal(env.elements.find(e => e.tag === 'dialog').shown, true);
        env.decodeAs('https://www.zhihu.com/account/scan/login/next-valid');
        await new Promise(resolve => setTimeout(resolve, 250));
        assert.deepEqual(results, ['https://www.zhihu.com/account/scan/login/next-valid']);
        assert.equal(stops, 1);
    } finally { scanner.close(); env.restore(); }
});

test('closing during camera permission request stops a late stream', async () => {
    const env = environment({camera:true}); const scanner = createQrScanner(labels,()=>assert.fail('unexpected result'));
    assert.equal(env.mediaCalls,0);
    env.button('camera').click(); assert.equal(env.mediaCalls,1);
    scanner.close();
    let stops = 0; env.grant({getTracks:()=>[{stop(){stops++;}}]});
    await tick(); assert.equal(stops,1); assert.equal(env.windowEvents.size,0);
    env.restore();
});

test('hidden page stops an active camera and leaves image fallback available', async () => {
    const env = environment({camera:true}); const scanner = createQrScanner(labels,()=>assert.fail('unexpected result'));
    let stops = 0;
    env.button('camera').click(); env.grant({getTracks:()=>[{stop(){stops++;}}]});
    await tick();
    document.hidden = true; env.events.get('visibilitychange')();
    assert.equal(stops,1); assert.equal(env.button('stop').disabled,true); assert.equal(env.button('image').disabled,false);
    scanner.close(); env.restore();
});

const require = createRequire(import.meta.url);
const decoderPath = process.env.QR_DECODER_JS || fileURLToPath(new URL('../../../build/wasm/node_modules/jsqr/dist/jsQR.js',import.meta.url));
const generatorPath = fileURLToPath(new URL('../../../build/wasm/node_modules/qrcode-generator/dist/qrcode.js',import.meta.url));
test('pinned jsQR decodes synthetic official URL pixels without browser or account', {skip:!existsSync(decoderPath)||!existsSync(generatorPath)}, () => {
    const qr = require(generatorPath)(0,'M');
    const text = 'https://www.zhihu.com/account/scan/login/synthetic-fixture';
    qr.addData(text); qr.make();
    const side = qr.getModuleCount(), border = 4, scale = 6, size = (side+border*2)*scale;
    const pixels = new Uint8ClampedArray(size*size*4).fill(255);
    for(let y=0;y<size;y++) for(let x=0;x<size;x++) {
        const row=Math.floor(y/scale)-border,col=Math.floor(x/scale)-border;
        if(row>=0&&row<side&&col>=0&&col<side&&qr.isDark(row,col)) {
            const i=(y*size+x)*4; pixels[i]=pixels[i+1]=pixels[i+2]=0;
        }
    }
    assert.equal(require(decoderPath)(pixels,size,size).data,text);
});
