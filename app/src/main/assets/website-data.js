/* Runs only in an offline, app-owned document at the exported origin. No userscripts or site JS. */
(async function () {
    'use strict';
    const bridge = window.__WEBSITE_BRIDGE__;
    const action = bridge.action();
    let buffered = '', eof = false;
    function emit(value) {
        const text = JSON.stringify(value) + '\n';
        if (text.length > 16 * 1024 * 1024) throw new Error('单条网站数据超过 16 MiB');
        for (let i = 0; i < text.length;) {
            let end = Math.min(i + 32768, text.length);
            if (end < text.length && /[\uD800-\uDBFF]/.test(text[end - 1])) end--;
            if (!bridge.write(text.slice(i, end))) throw new Error('网站数据写入失败或超过 32 MiB');
            i = end;
        }
    }
    function next() {
        while (true) {
            const at = buffered.indexOf('\n');
            if (at >= 0) { const line = buffered.slice(0, at); buffered = buffered.slice(at + 1); return JSON.parse(line); }
            if (eof) { if (buffered) throw new Error('网站数据被截断'); return null; }
            const chunk = bridge.read();
            if (chunk === '') eof = true;
            else buffered += chunk;
            if (buffered.length > 16 * 1024 * 1024) throw new Error('网站数据记录过大');
        }
    }
    function request(req) { return new Promise((resolve, reject) => {
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(new Error('IndexedDB 操作失败：' + (req.error && req.error.name || 'unknown')));
        req.onblocked = () => reject(new Error('IndexedDB 正在被其他页面占用，请关闭网页后重试'));
    }); }
    function transaction(tx) { return new Promise((resolve, reject) => {
        tx.oncomplete = resolve;
        tx.onabort = () => reject(new Error('IndexedDB 事务失败：' + (tx.error && tx.error.name || 'unknown')));
        tx.onerror = () => {};
    }); }
    function base64(bytes) {
        let result = '';
        for (let i = 0; i < bytes.length; i += 8192) result += String.fromCharCode(...bytes.subarray(i, i + 8192));
        return btoa(result);
    }
    async function encode(value) {
        const seen = new Map(), nodes = [];
        async function visit(item) {
            if (item === undefined) return ['undefined'];
            if (typeof item === 'bigint') return ['bigint', String(item)];
            if (typeof item === 'number') return ['number', Object.is(item, -0) ? '-0' : String(item)];
            if (item === null || typeof item === 'string' || typeof item === 'boolean') return ['scalar', item];
            if (typeof item !== 'object') throw new Error('网站数据含不可移植的数据类型');
            if (seen.has(item)) return ['ref', seen.get(item)];
            if (nodes.length >= 200000) throw new Error('网站数据对象过大');
            const id = nodes.length; seen.set(item, id); nodes.push(null);
            let node;
            if (item instanceof Date) node = ['date', String(item.getTime())];
            else if (item instanceof RegExp) node = ['regexp', item.source, item.flags];
            else if (item instanceof ArrayBuffer) node = ['buffer', base64(new Uint8Array(item))];
            else if (ArrayBuffer.isView(item)) node = ['view', item.constructor.name, await visit(item.buffer), item.byteOffset, item.byteLength];
            else if (item instanceof Blob) node = ['blob', base64(new Uint8Array(await item.arrayBuffer())), item.type,
                typeof File !== 'undefined' && item instanceof File ? item.name : null, item.lastModified || 0];
            else if (item instanceof Map) { node = ['map', []]; for (const [key, val] of item) node[1].push([await visit(key), await visit(val)]); }
            else if (item instanceof Set) { node = ['set', []]; for (const val of item) node[1].push(await visit(val)); }
            else if (item instanceof Number || item instanceof Boolean || item instanceof String) node = ['boxed', typeof item.valueOf(), await visit(item.valueOf())];
            else if (Array.isArray(item) || Object.getPrototypeOf(item) === Object.prototype || Object.getPrototypeOf(item) === null) {
                node = [Array.isArray(item) ? 'array' : 'object', [], Array.isArray(item) ? item.length : 0];
                for (const key of Object.keys(item)) node[1].push([key, await visit(item[key])]);
            } else throw new Error('网站数据含暂不支持备份的类型：' + Object.prototype.toString.call(item));
            nodes[id] = node;
            return ['ref', id];
        }
        return { root: await visit(value), nodes };
    }
    function decode(graph) {
        const nodes = graph.nodes, values = new Map();
        if (!Array.isArray(nodes) || nodes.length > 200000) throw new Error('网站数据对象无效');
        function bytes(text) { return Uint8Array.from(atob(text), c => c.charCodeAt(0)); }
        function visit(token) {
            const [type, value] = token;
            if (type === 'scalar') return value;
            if (type === 'undefined') return undefined;
            if (type === 'bigint') return BigInt(value);
            if (type === 'number') return value === '-0' ? -0 : Number(value);
            if (type !== 'ref' || !Number.isInteger(value) || value < 0 || value >= nodes.length) throw new Error('网站数据引用无效');
            if (values.has(value)) return values.get(value);
            const node = nodes[value], tag = node[0];
            let result;
            if (tag === 'array') { if (!Number.isInteger(node[2]) || node[2] < 0 || node[2] > 10000000) throw new Error('网站数组过大'); result = new Array(node[2]); }
            else if (tag === 'object') result = {};
            else if (tag === 'map') result = new Map();
            else if (tag === 'set') result = new Set();
            else if (tag === 'date') result = new Date(Number(node[1]));
            else if (tag === 'regexp') result = new RegExp(node[1], node[2]);
            else if (tag === 'buffer') result = bytes(node[1]).buffer;
            else if (tag === 'blob') result = node[3] === null ? new Blob([bytes(node[1])], { type: node[2] }) : new File([bytes(node[1])], node[3], { type: node[2], lastModified: node[4] });
            else if (tag === 'boxed') result = Object(visit(node[2]));
            else if (tag === 'view') {
                const types = { Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array, DataView };
                if (typeof BigInt64Array !== 'undefined') { types.BigInt64Array = BigInt64Array; types.BigUint64Array = BigUint64Array; }
                const Type = Object.prototype.hasOwnProperty.call(types, node[1]) ? types[node[1]] : null;
                if (!Type) throw new Error('不支持的二进制类型');
                result = new Type(visit(node[2]), node[3], node[1] === 'DataView' ? node[4] : node[4] / Type.BYTES_PER_ELEMENT);
            } else throw new Error('不支持的网站数据类型');
            values.set(value, result);
            if (tag === 'array' || tag === 'object') for (const [key, val] of node[1]) Object.defineProperty(result, key, { value: visit(val), writable: true, enumerable: true, configurable: true });
            if (tag === 'map') for (const [key, val] of node[1]) result.set(visit(key), visit(val));
            if (tag === 'set') for (const val of node[1]) result.add(visit(val));
            return result;
        }
        return visit(graph.root);
    }
    // Kept private in normal operation; Node tests exercise the exact portable codec.
    if (typeof globalThis.__websiteCodecTest === 'function') { globalThis.__websiteCodecTest({ encode, decode }); return; }
    const databases = new Map();
    const generators = [];
    async function nextAutoKey(db, name) {
        const tx = db.transaction(name, 'readwrite');
        let key;
        const done = new Promise((resolve, reject) => {
            tx.onabort = () => key === undefined ? reject(new Error('无法读取数据库自增序号')) : resolve(key);
            tx.onerror = () => {};
        });
        const add = tx.objectStore(name).add({});
        add.onsuccess = () => { key = add.result; tx.abort(); };
        add.onerror = () => { tx.abort(); };
        return done;
    }
    async function advanceAutoKey(db, spec) {
        if (!spec.autoIncrement || spec.nextKey <= 1) return;
        const tx = db.transaction(spec.name, 'readwrite'), done = transaction(tx), store = tx.objectStore(spec.name);
        const key = spec.nextKey - 1;
        const existing = await request(store.getKey(key));
        if (existing === undefined) {
            const value = {};
            if (store.keyPath === null) store.put(value, key);
            else {
                const parts = store.keyPath.split('.'); let parent = value;
                for (const part of parts.slice(0, -1)) parent = parent[part] = {};
                Object.defineProperty(parent, parts[parts.length - 1], { value: key, enumerable: true });
                store.put(value);
            }
            store.delete(key);
        }
        await done;
    }
    try {
        if (typeof indexedDB.databases !== 'function') throw new Error('当前系统 WebView 不支持完整枚举网站数据库，请更新 WebView 后重试');
        if (action === 'export') {
            emit({ type: 'header', version: 1, origin: bridge.origin() });
            for (let i = 0; i < localStorage.length; i++) { const key = localStorage.key(i); emit({ type: 'local', key, value: localStorage.getItem(key) }); }
            for (const info of await indexedDB.databases()) {
                const db = await request(indexedDB.open(info.name)); databases.set(info.name, db);
                const names = Array.from(db.objectStoreNames), stores = [];
                if (names.length) {
                    const tx = db.transaction(names, 'readonly');
                    for (const name of names) {
                        const store = tx.objectStore(name);
                        stores.push({ name, keyPath: store.keyPath, autoIncrement: store.autoIncrement,
                            indexes: Array.from(store.indexNames, name => { const index = store.index(name); return { name, keyPath: index.keyPath, unique: index.unique, multiEntry: index.multiEntry }; }) });
                    }
                }
                for (const store of stores) if (store.autoIncrement) store.nextKey = await nextAutoKey(db, store.name);
                emit({ type: 'database', name: db.name, version: db.version, stores });
                // One bounded record at a time: async Blob encoding must not keep an IDB transaction alive.
                for (const store of stores) {
                    let previous, first = true;
                    while (true) {
                        const tx = db.transaction(store.name, 'readonly');
                        const cursor = await request(tx.objectStore(store.name).openCursor(first ? null : IDBKeyRange.lowerBound(previous, true)));
                        if (!cursor) break;
                        previous = cursor.key; first = false;
                        emit({ type: 'record', database: db.name, store: store.name, key: await encode(cursor.key), value: await encode(cursor.value) });
                    }
                }
                db.close(); databases.delete(info.name);
            }
            emit({ type: 'end' });
        } else if (action === 'import' || action === 'clear') {
            for (const info of await indexedDB.databases()) await request(indexedDB.deleteDatabase(info.name));
            localStorage.clear();
            if (action === 'import') {
                let header = false, ended = false, record;
                while ((record = next()) !== null) {
                    if (ended) throw new Error('网站数据结尾无效');
                    if (record.type === 'header') { if (header || record.version !== 1 || record.origin !== bridge.origin()) throw new Error('网站数据来源不匹配'); header = true; }
                    else if (!header) throw new Error('缺少网站数据头');
                    else if (record.type === 'local') localStorage.setItem(record.key, record.value);
                    else if (record.type === 'database') {
                        const open = indexedDB.open(record.name, record.version);
                        open.onupgradeneeded = () => { for (const spec of record.stores) {
                            const store = open.result.createObjectStore(spec.name, { keyPath: spec.keyPath, autoIncrement: spec.autoIncrement });
                            for (const index of spec.indexes) store.createIndex(index.name, index.keyPath, { unique: index.unique, multiEntry: index.multiEntry });
                        } };
                        const db = await request(open);
                        databases.set(record.name, db);
                        for (const spec of record.stores) if (spec.autoIncrement) generators.push([db, spec]);
                    } else if (record.type === 'record') {
                        const db = databases.get(record.database);
                        if (!db) throw new Error('缺少网站数据库定义');
                        const key = decode(record.key), value = decode(record.value);
                        const tx = db.transaction(record.store, 'readwrite'), done = transaction(tx), store = tx.objectStore(record.store);
                        if (store.keyPath === null) store.put(value, key); else store.put(value);
                        await done;
                    } else if (record.type === 'end') ended = true;
                    else throw new Error('未知网站数据记录');
                }
                if (!header || !ended) throw new Error('网站数据不完整');
                for (const [db, spec] of generators) await advanceAutoKey(db, spec);
            }
        } else throw new Error('未知网站数据操作');
        bridge.finish('');
    } catch (error) { bridge.finish(String(error && error.message || error)); }
    finally { for (const db of databases.values()) db.close(); }
})();
