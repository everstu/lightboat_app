const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync('app/src/main/assets/website-data.js', 'utf8');
let codec;
const context = vm.createContext({ window: { __WEBSITE_BRIDGE__: { action: () => 'test' } },
    Blob, File: require('node:buffer').File, atob, btoa,
    __websiteCodecTest: value => { codec = value; } });
vm.runInContext(source, context);

test('portable IDB codec preserves cycles, aliases, sparse arrays, map/set and special primitives', async () => {
    const original = vm.runInContext(`(() => {
        const value = { text: '中文😀', number: NaN, infinity: Infinity, negativeZero: -0, empty: undefined, bigint: 12345678901234567890n };
        value.self = value; value.array = new Array(4); value.array[2] = value;
        value.date = new Date('2026-11-17T00:00:00Z'); value.regexp = /ad\\d+/gi;
        value.map = new Map([[value, 'key']]); value.set = new Set([value]);
        Object.defineProperty(value, '__proto__', { value: { safe: true }, enumerable: true });
        return value;
    })()`, context);
    const restored = codec.decode(JSON.parse(JSON.stringify(await codec.encode(original))));
    assert.equal(restored.self, restored);
    assert.equal(restored.array[2], restored);
    assert.equal(0 in restored.array, false);
    assert.equal(restored.map.get(restored), 'key');
    assert.equal(restored.set.has(restored), true);
    assert.equal(restored.text, '中文😀');
    assert.equal(Number.isNaN(restored.number), true);
    assert.equal(Object.is(restored.negativeZero, -0), true);
    assert.equal(restored.infinity, Infinity);
    assert.equal(restored.empty, undefined);
    assert.equal(restored.bigint, 12345678901234567890n);
    assert.equal(restored.date.toISOString(), '2026-11-17T00:00:00.000Z');
    assert.equal(restored.regexp.flags, 'gi');
    assert.equal(restored.__proto__.safe, true);
    assert.equal(Object.prototype.safe, undefined);
});

test('portable codec preserves binary views sharing a buffer and Blob/File contents', async () => {
    const original = vm.runInContext(`(() => {
        const buffer = new Uint8Array([1,2,3,4,5,6,7,8]).buffer;
        return { buffer, view: new Uint16Array(buffer, 2, 2), data: new DataView(buffer, 1, 5),
            blob: new Blob(['规则😀'], { type: 'text/plain' }), file: new File(['file'], 'rules.txt', { lastModified: 123, type: 'text/plain' }) };
    })()`, context);
    const restored = codec.decode(JSON.parse(JSON.stringify(await codec.encode(original))));
    assert.equal(restored.view.buffer, restored.buffer);
    assert.equal(restored.data.buffer, restored.buffer);
    assert.equal(restored.view.byteOffset, 2);
    assert.equal(restored.data.byteLength, 5);
    assert.deepEqual(Array.from(new Uint8Array(restored.buffer)), [1,2,3,4,5,6,7,8]);
    assert.equal(await restored.blob.text(), '规则😀');
    assert.equal(restored.blob.type, 'text/plain');
    assert.equal(restored.file.name, 'rules.txt');
    assert.equal(restored.file.lastModified, 123);
    assert.equal(await restored.file.text(), 'file');
});

test('codec rejects unsupported values and invalid references rather than dropping data', async () => {
    await assert.rejects(codec.encode(() => {}), /不可移植/);
    assert.throws(() => codec.decode({ root: ['ref', 5], nodes: [] }), /引用无效/);
    assert.throws(() => codec.decode({ root: ['ref', 0], nodes: [['view', 'Function', ['scalar', null], 0, 1]] }), /二进制类型/);
});
