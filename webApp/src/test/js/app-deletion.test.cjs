/*
 * Zhihu++ - Free & Ad-Free Zhihu client for all platforms.
 * Copyright (C) 2024-2026, zly2006 <i@zly2006.me>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
'use strict';
// All APIs below are isolated in-memory substitutes. No browser profile, real DB, cookie or file is opened.
const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {webcrypto} = require('node:crypto');
const resources = resolve(__dirname, '../../wasmJsMain/resources');
const root = resolve(__dirname, '../../../..');
const source = name => readFileSync(resolve(resources, name), 'utf8');
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return {promise, resolve}; };
const tick = () => new Promise(resolve => setImmediate(resolve));
class Events {
    constructor() { this.listeners = new Map(); }
    addEventListener(name, fn) { const list = this.listeners.get(name) || new Set(); list.add(fn); this.listeners.set(name, list); }
    removeEventListener(name, fn) { this.listeners.get(name)?.delete(fn); }
    dispatchEvent(event) { for (const fn of [...(this.listeners.get(event.type) || [])]) fn(event); return true; }
}
class Port {
    postMessage(data) { queueMicrotask(() => { if (!this.peer.closed) this.peer.onmessage?.({data}); }); }
    close() { this.closed = true; }
}
class Channel {
    constructor() { this.port1 = new Port(); this.port2 = new Port(); this.port1.peer = this.port2; this.port2.peer = this.port1; }
}
class Locks {
    constructor() { this.states = new Map(); }
    request(name, options, action) {
        if (typeof options === 'function') { action = options; options = {}; }
        const state = this.states.get(name) || {active: [], queue: []}; this.states.set(name, state);
        return new Promise((resolve, reject) => {
            const job = {mode: options.mode || 'exclusive', action, resolve, reject};
            if (options.ifAvailable && (state.active.length || state.queue.length)) { Promise.resolve(action(null)).then(resolve, reject); return; }
            if (options.signal?.aborted) { reject(new Error('Aborted')); return; }
            options.signal?.addEventListener('abort', () => {
                if (state.queue.includes(job)) { state.queue.splice(state.queue.indexOf(job), 1); reject(new Error('Aborted')); }
            });
            state.queue.push(job); this.pump(state, name);
        });
    }
    pump(state, name) {
        while (state.queue.length) {
            const job = state.queue[0];
            if (state.active.length && (job.mode !== 'shared' || state.active.some(item => item.mode !== 'shared'))) return;
            state.queue.shift(); state.active.push(job);
            Promise.resolve().then(() => job.action({name, mode: job.mode})).then(job.resolve, job.reject).finally(() => {
                state.active.splice(state.active.indexOf(job), 1); this.pump(state, name);
            });
            if (job.mode !== 'shared') return;
        }
    }
}
function environment() {
    const origin = 'https://fixture.test';
    const values = new Map(), cacheData = new Map(), dbData = new Map(), blocked = new Set(), falseSuccess = new Set();
    const directories = new Map([['zhihu-offline-nlp-v1', new Map([['synthetic-model', new Map([['candidate-partial', true]])]])], ['other-app', new Map([['sentinel', true]])]]);
    const locks = new Locks(), broadcasts = new Set(), pages = [], registrations = new Map();
    const deletions = [], workers = [], notifications = [];
    let cachePut = async () => {}, clickTransaction = async () => {}, reloads = 0;
    const localStorage = {
        get length() { return values.size; }, key: index => [...values.keys()][index] ?? null,
        getItem: key => values.get(key) ?? null,
        setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key),
        clear() { throw new Error('Global clear is forbidden'); },
    };
    const caches = {
        async has(name) { return cacheData.has(name); }, async keys() { return [...cacheData.keys()]; },
        async open(name) {
            if (!cacheData.has(name)) cacheData.set(name, new Map());
            const map = cacheData.get(name);
            return {async put(key, value) { await cachePut(name); map.set(String(key), value); }, async match(key) { return map.get(String(key)); }, async keys() { return [...map.keys()].map(key => ({url: key})); }, async delete(key) { return map.delete(typeof key === 'string' ? key : key.url); }};
        },
        async delete(name) { deletions.push(['cache', name]); return cacheData.delete(name); },
    };
    const indexedDB = {
        async databases() { return [...dbData.keys()].map(name => ({name})); },
        deleteDatabase(name) {
            const request = {};
            queueMicrotask(() => {
                deletions.push(['idb', name]);
                if (blocked.has(name)) { request.onblocked?.(); return; }
                if (!falseSuccess.has(name)) dbData.delete(name);
                request.onsuccess?.();
            });
            return request;
        },
        open(name) {
            const request = {};
            queueMicrotask(() => {
                if (!dbData.has(name)) dbData.set(name, new Map());
                request.result = {
                    close() {}, createObjectStore() {},
                    transaction(store, mode) {
                        const tx = {objectStore: () => ({
                            getAllKeys: () => ({result: [...dbData.get(name).keys()]}),
                            put(value, key) { dbData.get(name).set(key, value); return {result: key}; },
                            delete(key) { dbData.get(name).delete(key); return {result: undefined}; },
                        })};
                        Promise.resolve(clickTransaction(mode)).then(() => tx.oncomplete?.());
                        return tx;
                    },
                };
                request.onsuccess?.();
            });
            return request;
        },
    };
    const notFound = () => Object.assign(new Error('Not found'), {name: 'NotFoundError'});
    const directory = map => ({
        async getDirectoryHandle(name) { if (!map.has(name)) throw notFound(); return directory(map.get(name)); },
        async *keys() { yield* map.keys(); },
        async removeEntry(name) { if (!map.delete(name)) throw notFound(); },
    });
    class Broadcast extends Events {
        constructor(name) { super(); this.name = name; broadcasts.add(this); }
        postMessage(data) { for (const target of broadcasts) if (target !== this && target.name === this.name && !target.frozen) queueMicrotask(() => target.dispatchEvent({type: 'message', data})); }
        close() { broadcasts.delete(this); }
    }
    // Speed up only deadlines. Business ordering is driven by deferred promises, not sleeps.
    const timeout = (action, ms) => setTimeout(action, ms >= 10000 ? 120 : ms);
    function node(tag, nodes) {
        const value = {tag, children: [], style: {}, hidden: false, textContent: '', attributes: {},
            setAttribute(key, text) { this.attributes[key] = text; }, removeAttribute(key) { delete this.attributes[key]; },
            appendChild(child) { this.children.push(child); if (child.id) nodes.set(child.id, child); },
            replaceChildren() { this.children = []; }, remove() { nodes.delete(this.id); }};
        return value;
    }
    function makeWorker(path = '/app/') {
        const scope = origin + path;
        const events = new Events();
        const registration = {scope, active: null, waiting: null, installing: null,
            async getNotifications(options) { return notifications.filter(item => !item.closed && (!options?.tag || item.tag === options.tag)); },
            async showNotification(title, options) { notifications.push({tag: options.tag, close() { this.closed = true; }}); },
            async unregister() { registrations.delete(scope); return true; }};
        const self = {location: {href: scope + 'zhihu-notifications-sw.js'}, registration,
            addEventListener: events.addEventListener.bind(events),
            clients: {async matchAll() { return pages.filter(page => !page.closed).map(page => page.client); }, async get(id) { return pages.find(page => page.client.id === id)?.client; }, async claim() {}, async openWindow() { throw new Error('No window may open after disabling'); }}};
        const context = vm.createContext({self, URL, Request, Response, Uint8Array, TextDecoder, AbortController, crypto: webcrypto,
            caches, indexedDB, MessageChannel: Channel, setTimeout: timeout, clearTimeout, console,
            fetch: async () => new Response('fixture'),
            importScripts(name) { vm.runInContext(source(name.replace('./', '')), context); },
        });
        vm.runInContext(source('zhihu-notifications-sw.js'), context);
        const worker = {scriptURL: self.location.href, state: 'activated', events, context, registration};
        registration.active = worker; registrations.set(scope, registration); workers.push(worker);
        return worker;
    }
    function makePage(path = '/app/', options = {}) {
        const scope = origin + path;
        const window = new Events(), document = new Events(), serviceWorker = new Events(), nodes = new Map();
        document.documentElement = {lang: 'en'}; document.body = node('body', nodes);
        document.getElementById = id => nodes.get(id);
        document.createElement = tag => node(tag, nodes);
        document.querySelector = () => null;
        for (const id of ['app', 'boot-status']) { const value = node('div', nodes); value.id = id; nodes.set(id, value); }
        const location = {href: scope, origin, reload() { reloads++; }};
        const page = {window, document, serviceWorker, nodes, location, frozen: options.frozen, closed: false, stopMessages: 0};
        page.client = {id: 'page-' + pages.length, type: 'window', frameType: 'top-level', url: scope,
            async focus() { return this; },
            postMessage(data, ports) {
                if (data.type === 'zhihu-app-stop-v1') page.stopMessages++;
                if (page.frozen) return;
                serviceWorker.dispatchEvent({type: 'message', data, ports: ports || [], source: workers[0]});
            }};
        const proxy = registration => ({...registration, active: {...registration.active, postMessage(data, ports) {
            registration.active.events.dispatchEvent({type: 'message', data, ports: ports || [], source: page.client, waitUntil(promise) { promise.catch(() => {}); }});
        }}});
        serviceWorker.getRegistrations = async () => [...registrations.values()].map(proxy);
        serviceWorker.register = async () => proxy(registrations.get(scope) || makeWorker(path).registration);
        const navigator = {locks, serviceWorker, storage: {getDirectory: async () => directory(directories)}};
        const context = vm.createContext({window, document, navigator, location, URL, Response, Request, indexedDB, caches, localStorage,
            BroadcastChannel: class extends Broadcast { constructor(name) { super(name); this.frozen = page.frozen; } },
            MessageChannel: Channel, AbortController, crypto: webcrypto, setTimeout: timeout, clearTimeout, console});
        page.context = context; pages.push(page);
        if (!options.legacy) {
            vm.runInContext(source('zhihu-app-deletion.js'), context);
            // Browser globalThis and window are the same object; expose it to extracted runtime fragments too.
            context.zhihuAppDeletion = window.zhihuAppDeletion;
        }
        return page;
    }
    function seed() {
        for (const key of ['zhihu++:settings:creation_answer_draft', 'zhihu++:notifications:enabled', 'zhihu++:file:history.json', 'zhihu++:file:home_feed_startup_cache_server_guest.json', 'zhihu-system-notifications:v1:/app/:state', 'zhihu-system-notifications:v1:/app/:read-revision', 'zhihu-system-notifications:v1:/app/:probe:broken', 'other-app:sentinel', 'zhihu++:file:unowned.json', 'zhihu-system-notifications:v1:/other/:state']) values.set(key, 'CORRUPT SYNTHETIC VALUE');
        for (const name of ['zhihu-plus-content-filter', 'zhihu-plus-local-content', 'zhihu++:offline-nlp:v1', 'zhihu-notification-clicks-v1:/app/', 'other-app-db', 'zhihu-notification-clicks-v1:/other/']) dbData.set(name, new Map());
        for (const name of ['zhihu++:app:v1:%2Fapp%2F:meta', 'zhihu++:app:v1:%2Fapp%2F:broken', 'zhihu++:offline-nlp-runtime:old', 'other-app-cache', 'zhihu++:app:v1:%2Fother%2F:meta']) cacheData.set(name, new Map());
    }
    return {values, cacheData, dbData, directories, deletions, blocked, falseSuccess, locks, notifications, registrations, workers, pages,
        seed, makeWorker, makePage, get reloads() { return reloads; }, setCachePut(fn) { cachePut = fn; }, setClickTransaction(fn) { clickTransaction = fn; }};
}
const heading = page => page.nodes.get('app-deleted')?.children.find(node => node.tag === 'h1')?.textContent;
const button = page => page.nodes.get('app-deleted')?.children.find(node => node.tag === 'button');
const mount = async (page, stop = async () => {}) => { assert.equal(await page.window.zhihuAppDeletion.ready, true); assert.equal(page.window.zhihuAppDeletion.launching(), true); page.window.zhihuAppDeletion.attachHost(stop); };

test('deletes only owned data, including corrupt entries, and certifies no app metadata remains', async () => {
    const e = environment(); e.seed(); e.makeWorker();
    const unrelated = e.makePage('/unrelated/', {legacy: true});
    const page = e.makePage(); await mount(page);
    await page.window.zhihuAppDeletion.remove();
    assert.equal(e.values.get('zhihu++:app-deletion:v1'), 'deleted:%2Fapp%2F');
    assert.equal(heading(page), 'Zhihu++ deleted');
    assert.equal(unrelated.stopMessages, 0);
    for (const key of ['other-app:sentinel', 'zhihu++:file:unowned.json', 'zhihu-system-notifications:v1:/other/:state']) assert.ok(e.values.has(key));
    assert.deepEqual([...e.dbData.keys()].sort(), ['other-app-db', 'zhihu-notification-clicks-v1:/other/']);
    assert.deepEqual([...e.cacheData.keys()].sort(), ['other-app-cache', 'zhihu++:app-deletion-control:v1', 'zhihu++:app:v1:%2Fother%2F:meta']);
    assert.deepEqual([...e.directories.keys()], ['other-app']);
    assert.equal(e.registrations.size, 0);
    assert.equal(e.reloads, 0);
});

test('Compose shared cache removes only this base debug and versioned resources, and deletes the container only when empty', async () => {
    for (const keepOtherApp of [true, false]) {
        const e = environment(); e.seed(); e.makeWorker(); const page = e.makePage(); await mount(page);
        const own = [
            'https://fixture.test/app/composeResources/zhihu.uicomponents.generated.resources/drawable/splash_cat.xml',
            'https://fixture.test/app/composeResources/zhihu.uicomponents.generated.resources/drawable/splash_accent.xml?variant=2',
            'https://fixture.test/app/app-resources/752-0.32.1/composeResources/zhihu.uicomponents.generated.resources/drawable/ic_license_24dp.xml',
            'https://fixture.test/app/app-resources/751-0.32.0/composeResources/zhihu.uicomponents.generated.resources/values/strings.cvr',
        ];
        const other = [
            'https://fixture.test/other/composeResources/other.app/drawable/icon.xml',
            'https://fixture.test/app/other/composeResources/other.app/drawable/icon.xml',
            'https://fixture.test/app-other/composeResources/other.app/drawable/icon.xml',
            'https://other.test/app/composeResources/other.app/drawable/icon.xml',
            'https://fixture.test/app/app-resources/not-a-release/composeResources/other.app/drawable/icon.xml',
        ];
        const entries = new Map([...own, ...(keepOtherApp ? other : [])].map(url => [url, 'synthetic']));
        e.cacheData.set('compose_web_resources_cache', entries);
        await page.window.zhihuAppDeletion.remove();
        assert.equal(heading(page), 'Zhihu++ deleted');
        assert.equal(own.some(url => entries.has(url)), false);
        if (keepOtherApp) {
            assert.deepEqual([...entries.keys()], other);
            assert.equal(e.cacheData.get('compose_web_resources_cache'), entries);
            assert.equal(e.deletions.some(([kind, name]) => kind === 'cache' && name === 'compose_web_resources_cache'), false);
        } else assert.equal(e.cacheData.has('compose_web_resources_cache'), false);
    }
});

test('two scopes await actual host ACKs and an in-flight write, not a broadcast send', async () => {
    const e = environment(); e.seed(); e.makeWorker(); e.makeWorker('/second/');
    const pending = deferred(), started = deferred();
    const a = e.makePage(), b = e.makePage('/second/');
    await mount(a); await mount(b, async () => {
        started.resolve();
        assert.equal(b.window.zhihuAppDeletion.canWrite(), false, 'dispose must not save drafts');
        await pending.promise;
        e.values.set('zhihu++:settings:already-started-write', 'synthetic');
    });
    const deletion = a.window.zhihuAppDeletion.remove();
    await started.promise;
    assert.equal(e.deletions.length, 0);
    pending.resolve(); await deletion;
    assert.equal(e.values.has('zhihu++:settings:already-started-write'), false);
    assert.ok(b.stopMessages >= 2, 'both censuses wait for matching scoped ACKs');
});

test('known legacy/frozen tab without ACK blocks deletion and does not affect another app', async () => {
    for (const frozen of [false, true]) {
        const e = environment(); e.seed(); e.makeWorker();
        const page = e.makePage(); await mount(page);
        e.makePage('/app/', {legacy: true, frozen});
        await page.window.zhihuAppDeletion.remove();
        assert.equal(e.values.get('zhihu++:app-deletion:v1'), 'disabled');
        assert.equal(e.deletions.length, 0);
        assert.match(heading(page), /incomplete/);
        assert.equal(e.reloads, 0);
    }
});

test('blocked IDB and falsely successful deletion stay disabled, name category and support retry', async () => {
    for (const fault of ['blocked', 'falseSuccess']) {
        const e = environment(); e.seed(); e.makeWorker(); const page = e.makePage(); await mount(page);
        e[fault].add('zhihu-plus-content-filter');
        await page.window.zhihuAppDeletion.remove();
        assert.equal(e.values.get('zhihu++:app-deletion:v1'), 'disabled');
        assert.match(page.nodes.get('app-deleted').children.map(node => node.textContent).join('\n'), /Content filter database/);
        assert.ok(e.registrations.size, 'failed deletion does not pretend all cleanup succeeded');
        e[fault].clear(); await page.window.zhihuAppDeletion.remove();
        assert.equal(heading(page), 'Zhihu++ deleted');
    }
});

test('disabled/deleted refresh never loads bootstrap and a sibling cannot claim its private caches were deleted', async () => {
    const e = environment(); e.seed(); e.makeWorker(); e.makeWorker('/other/');
    const a = e.makePage(); await mount(a); await a.window.zhihuAppDeletion.remove();
    a.closed = true;
    const refresh = e.makePage(); assert.equal(await refresh.window.zhihuAppDeletion.ready, false);
    const sibling = e.makePage('/other/'); assert.equal(await sibling.window.zhihuAppDeletion.ready, false);
    assert.match(heading(sibling), /incomplete/);
    assert.equal(button(sibling).textContent, 'Retry deletion');
    assert.ok(e.cacheData.has('zhihu++:app:v1:%2Fother%2F:meta'));
    const inline = [...source('index.html').matchAll(/<script>\s*([\s\S]*?)<\/script>/g)].at(-1)[1];
    let appended = [];
    refresh.document.body.appendChild = node => appended.push(node);
    vm.runInContext(inline, refresh.context);
    assert.equal(appended.length, 1); assert.equal(appended[0].id, 'app-deletion-gate');
    await appended[0].onload(); assert.equal(appended.length, 1, 'no bootstrap script after reload');
});

test('explicit enable is the only reload and releases a sibling SW from its disabled state', async () => {
    const e = environment(); e.seed(); e.makeWorker(); const sibling = e.makeWorker('/other/');
    const a = e.makePage(); await mount(a); await a.window.zhihuAppDeletion.remove();
    assert.equal(await vm.runInContext('isDisabled()', sibling.context), true);
    button(a).onclick(); await tick(); await tick();
    assert.equal(e.reloads, 1);
    assert.equal(e.values.has('zhihu++:app-deletion:v1'), false);
    assert.equal(await vm.runInContext('isDisabled()', sibling.context), false);
});

test('NLP download holds model lock until shutdown and partial candidate directory is removed', async () => {
    const e = environment(); e.seed(); e.makeWorker();
    const download = deferred(), held = deferred();
    const task = e.locks.request('zhihu++:offline-nlp:v1:synthetic-model', async () => { held.resolve(); await download.promise; });
    await held.promise;
    const page = e.makePage(); await mount(page, async () => { download.resolve(); await task; });
    await page.window.zhihuAppDeletion.remove();
    assert.equal(e.directories.has('zhihu-offline-nlp-v1'), false);
    assert.equal(heading(page), 'Zhihu++ deleted');
});

test('notificationclick race drains existing transaction and disabled worker cannot recreate clicks DB', async () => {
    const e = environment(); e.seed(); const worker = e.makeWorker();
    const started = deferred(), pending = deferred();
    e.setClickTransaction(async mode => { if (mode === 'readwrite') { started.resolve(); await pending.promise; } });
    const receipt = 'zhihu-web-v1-' + 'a'.repeat(64);
    const event = {type: 'notificationclick', action: '', notification: {tag: receipt, data: {receipt}, close() {}}, waitUntil(promise) { this.promise = promise; }};
    worker.events.dispatchEvent(event); await started.promise;
    const page = e.makePage(); await mount(page);
    const deletion = page.window.zhihuAppDeletion.remove(); await tick();
    assert.equal(e.deletions.length, 0);
    pending.resolve(); await event.promise; await deletion;
    assert.equal(e.dbData.has('zhihu-notification-clicks-v1:/app/'), false);
    worker.events.dispatchEvent(event); await event.promise;
    assert.equal(e.dbData.has('zhihu-notification-clicks-v1:/app/'), false);
});

test('app cache freeze waits pending Cache.put and never reopens meta after drain', async () => {
    const e = environment(); const worker = e.makeWorker();
    const started = deferred(), release = deferred();
    e.setCachePut(async name => { if (name.endsWith('late')) { started.resolve(); await release.promise; } });
    const store = vm.runInContext('appCache', worker.context);
    const writing = store.writeForVisit(0, {}, async () => { const cache = await worker.context.caches.open(store.prefix + 'late'); await cache.put('https://fixture.test/item', new Response('synthetic')); await store.save(); });
    await started.promise;
    let stopped = false; const freeze = store.freezeForDeletion().then(() => { stopped = true; });
    await tick(); assert.equal(stopped, false);
    release.resolve(); await writing; await freeze;
    for (const key of [...e.cacheData.keys()]) e.cacheData.delete(key);
    await store.save();
    assert.equal(e.cacheData.size, 0);
    assert.equal((await store.command('page', 'begin')).unavailable, true);
});

test('BFCache gate blocks synchronous writes before pageshow, and failed enable remains disabled', async () => {
    const e = environment(); e.seed(); e.makeWorker();
    const page = e.makePage(); await mount(page);
    e.values.set('zhihu++:app-deletion:v1', 'disabled');
    assert.equal(page.window.zhihuAppDeletion.canWrite(), false);
    page.window.dispatchEvent({type: 'pageshow', persisted: true});
    await tick(); assert.match(heading(page), /incomplete/);
    await page.window.zhihuAppDeletion.remove();
    const removeItem = page.context.localStorage.removeItem;
    page.context.localStorage.removeItem = key => { if (key === 'zhihu++:app-deletion:v1') throw new Error('denied'); return removeItem(key); };
    button(page).onclick(); await tick(); await tick();
    assert.equal(e.reloads, 0);
    assert.equal(e.values.get('zhihu++:app-deletion:v1'), 'disabled');
    assert.ok(e.cacheData.has('zhihu++:app-deletion-control:v1'));
});

function jsFunction(file, name) {
    const kotlin = readFileSync(resolve(root, file), 'utf8');
    const end = kotlin.indexOf('external fun ' + name);
    assert.ok(end >= 0, name);
    const start = kotlin.lastIndexOf('@JsFun(', end);
    return kotlin.slice(start, end).match(/"""([\s\S]*?)"""/)[1];
}

test('public Compose reader preserves full/ranged reads and URI mapping without touching its shared persistent cache', async () => {
    const code = jsFunction('webApp/src/wasmJsMain/kotlin/Main.kt', 'createWebResourceReader');
    for (const mode of ['debug', 'production']) {
        const base = 'https://fixture.test/app/' + (mode === 'production' ? 'app-resources/752-0.32.1/' : '');
        const fetches = [];
        const context = vm.createContext({URL, AbortController, Uint8Array, location: {origin: 'https://fixture.test'},
            zhihuAppCache: {snapshot: () => ({mode})}, zhihuAppDeletion: {canWrite: () => true},
            caches: {open() { throw new Error('Compose shared cache must not be used'); }, delete() { throw new Error('Compose shared cache must not be reset'); }},
            fetch: async (url, options) => { fetches.push({url, options}); return new Response(new Uint8Array([0, 1, 127, 128, 255])); },
        });
        const createReader = vm.runInContext('(' + code + ')', context);
        const reader = createReader(base);
        const path = 'composeResources/zhihu.uicomponents.generated.resources/drawable/icon.xml';
        assert.equal(reader.uri('./' + path), base + path);
        assert.equal(reader.uri(base + path), base + path);
        assert.equal(reader.uri('/app/' + path), 'https://fixture.test/app/' + path);
        assert.throws(() => reader.uri('https://other.test/' + path), /Invalid resource origin/);
        const read = (start = 0, end = 0, partial = false) => new Promise(resolve => reader.read(path, start, end, partial, resolve));
        assert.deepEqual(Array.from(await read()), [0, 1, 127, 128, 255]);
        assert.deepEqual(Array.from(await read(1, 4, true)), [1, 127, 128]);
        assert.deepEqual(Array.from(await read(-2, 5, true)), [128, 255]);
        assert.deepEqual(Array.from(await read(99, 100, true)), []);
        assert.equal(fetches.every(({url, options}) => url === base + path && options.cache === (mode === 'debug' ? 'no-store' : 'default')), true);
        await new Promise(resolve => reader.closeAndJoin(resolve));
        assert.equal(await read(), null);
        assert.equal(fetches.length, 4, 'closed reader must not start another fetch');
    }
});

test('root resource shutdown aborts and drains a late response before deleting old Compose cache entries', async () => {
    const e = environment(); e.seed(); e.makeWorker(); const page = e.makePage();
    const entered = deferred(), response = deferred(); let signal;
    page.context.Uint8Array = Uint8Array;
    page.context.fetch = async (url, options) => { signal = options.signal; entered.resolve(); return response.promise; };
    page.context.zhihuAppCache = {snapshot: () => ({mode: 'debug'})};
    const code = jsFunction('webApp/src/wasmJsMain/kotlin/Main.kt', 'createWebResourceReader');
    const createReader = vm.runInContext('(' + code + ')', page.context);
    const reader = createReader('https://fixture.test/app/');
    await mount(page, () => new Promise(resolve => reader.closeAndJoin(resolve)));
    const url = 'https://fixture.test/app/composeResources/zhihu.uicomponents.generated.resources/drawable/splash_cat.xml';
    e.cacheData.set('compose_web_resources_cache', new Map([[url, 'synthetic']]));
    const read = new Promise(resolve => reader.read(url, 0, 0, false, resolve));
    await entered.promise;
    const deletion = page.window.zhihuAppDeletion.remove();
    await tick(); assert.equal(signal.aborted, true);
    assert.equal(e.deletions.length, 0, 'no purge until resource owner has actually drained');
    response.resolve(new Response('late image'));
    assert.equal(await read, null);
    await deletion;
    assert.equal(heading(page), 'Zhihu++ deleted');
    assert.equal(e.cacheData.has('compose_web_resources_cache'), false);
    assert.equal(await new Promise(resolve => reader.read(url, 0, 0, false, resolve)), null);
    assert.equal(e.cacheData.has('compose_web_resources_cache'), false);
});

test('disabled bridge allows only revocation with the original owner and requires a reply', async () => {
    const code = jsFunction('shared-domain/src/wasmJsMain/kotlin/com/github/zly2006/zhihu/account/WebBridgeEngine.wasmJs.kt', 'openBrowserBridge');
    const window = new Events(); window.top = window;
    const owner = 'a'.repeat(32); let posts = 0;
    window.postMessage = (data, origin, ports) => {
        posts++;
        ports[0].onmessage = event => {
            assert.equal(event.data.op, 'revokeProfile');
            assert.equal(event.data.owner, owner);
            ports[0].postMessage({kind: 'http', status: 200, body: '{"revoked":true}'});
        };
        ports[0].postMessage({kind: 'accepted'});
    };
    const context = vm.createContext({window, location: {href: 'http://127.0.0.1:8080/', origin: 'http://127.0.0.1:8080'}, URL, navigator: {},
        zhihuAppDeletion: {canWrite: () => false}, MessageChannel: Channel, Event, setTimeout, clearTimeout});
    const bridge = vm.runInContext('(' + code + ')', context);
    let cancelled;
    bridge('business', 'vote', owner, '', '', '', null, kind => { cancelled = kind; });
    assert.equal(cancelled, 'cancelled'); assert.equal(posts, 0);
    const replies = []; let connected = 0;
    bridge('session', 'revokeProfile', owner, '', '', '', null, (...reply) => replies.push(reply), () => { connected++; });
    await tick();
    assert.equal(connected, 1);
    assert.deepEqual(replies.map(reply => reply[0]), ['http'], 'connection notifications must never become operation results');
    assert.equal(replies[0][2], '{"revoked":true}');
});

test('production NLP runtime shutdown waits a pending cache open and prevents worker startup', async () => {
    const code = jsFunction('shared-domain/src/wasmJsMain/kotlin/com/github/zly2006/zhihu/nlp/OfflineNlpPlatform.wasmJs.kt', 'createWebNlpRuntime');
    const pending = deferred(), entered = deferred(); let terminated = false;
    const context = vm.createContext({window: new Events(), location: {href: 'https://fixture.test/app/'}, URL, AbortController, TextEncoder, TextDecoder, Uint8Array,
        navigator: {}, setTimeout, clearTimeout, console,
        caches: {async open() { entered.resolve(); await pending.promise; return {async match() { return null; }}; }},
        crypto: webcrypto, fetch: async (url, options) => { options.signal.throwIfAborted(); throw new Error('No synthetic download expected'); },
        Worker: class { terminate() { terminated = true; } },
    });
    const runtime = vm.runInContext('(' + code + ')()', context);
    let settled = false;
    runtime.request('prepare', '{}', () => {}, () => { settled = true; });
    await entered.promise;
    let drained = false; runtime.shutdownForDeletion(ok => { assert.equal(ok, true); drained = true; });
    assert.equal(settled, true); await tick(); assert.equal(drained, false);
    pending.resolve(); await tick(); assert.equal(drained, true);
    assert.equal(terminated, false, 'runtime download was aborted before creating a worker');
});

test('real retired notification bridge drains late publication and retries a temporary withdrawal failure', async () => {
    const code = jsFunction('shared-feature-settings/src/wasmJsMain/kotlin/com/github/zly2006/zhihu/notification/WebSystemNotifications.kt', 'connectWebNotifications');
    const e = environment(); const worker = e.makeWorker(); const page = e.makePage(); await mount(page);
    const pending = deferred(); let shown = false, failWithdrawals = true;
    const getNotifications = worker.registration.getNotifications;
    worker.registration.getNotifications = async options => { if (failWithdrawals) throw new Error('Temporary browser failure'); return getNotifications(options); };
    worker.registration.showNotification = async (title, options) => { await pending.promise; shown = true; e.notifications.push({tag: options.tag, close() { this.closed = true; }}); };
    const context = page.context;
    context.isSecureContext = true; context.window.top = context.window;
    context.window.Notification = context.Notification = {permission: 'granted'};
    context.window.indexedDB = context.indexedDB;
    context.ServiceWorkerRegistration = function() {};
    context.ServiceWorkerRegistration.prototype.showNotification = () => {};
    context.ServiceWorkerRegistration.prototype.getNotifications = () => {};
    context.window.ServiceWorkerRegistration = context.ServiceWorkerRegistration;
    context.document.baseURI = page.location.href;
    context.crypto = webcrypto;
    const connect = vm.runInContext('(' + code + ')', context);
    const old = connect(() => {}, () => {}); await tick();
    page.serviceWorker.dispatchEvent({type: 'message', source: worker, data: {type: 'zhihu-notifications-ready-v1'}});
    assert.equal(old.available(), true);
    old.publish('zhihu-web-v1-' + 'b'.repeat(64), 'fixture', 'fixture', () => {});
    old.close();
    let drained; old.drain(ok => { drained = ok; });
    const next = connect(() => {}, () => {}); await tick(); next.close();
    assert.equal(drained, undefined);
    pending.resolve(); await tick();
    assert.equal(shown, true); assert.equal(drained, false);
    assert.equal(e.notifications.some(item => !item.closed), true);
    failWithdrawals = false;
    assert.equal(await new Promise(resolve => old.drain(resolve)), true);
    assert.equal(e.notifications.some(item => !item.closed), false, 'retired publication is withdrawn and verified before a successful retry ACK');
});
