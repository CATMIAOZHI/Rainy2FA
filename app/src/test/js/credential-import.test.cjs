// Run with: node --test app/src/test/js/credential-import.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const OTPAuth = require('../../main/assets/otpauth.umd.min.js');
const script = fs.readFileSync(require.resolve('../../main/assets/script.js'), 'utf8');

function page(initial = [], AndroidBridge) {
    const nodes = new Map();
    function node(id) {
        if (!nodes.has(id)) nodes.set(id, {
            style: {}, value: '', classList: {add() {}},
            addEventListener(name, callback) { this[name] = callback; }, appendChild() {}, querySelector: node
        });
        return nodes.get(id);
    }
    const localStorage = {
        data: JSON.stringify(initial),
        getItem(key) { assert.equal(key, '2fa_accounts'); return this.data; },
        setItem(key, data) { assert.equal(key, '2fa_accounts'); this.data = data; }
    };
    const context = {
        window: {OTPAuth, AndroidBridge, addEventListener() {}}, localStorage,
        document: {querySelector: node, createElement: node, getElementById: node},
        Date: class extends Date { static now() { return 90000; } }, setInterval() {}
    };
    vm.runInNewContext(script, context);
    return {node, localStorage, status: context.window.exportStatus, merge: context.window.mergeImportedTotp, totpFor: context.totpFor};
}

function rfcKey(length) {
    // Public RFC 6238 Appendix B test vectors, not account data.
    return OTPAuth.Secret.fromUTF8('1234567890'.repeat(7).slice(0, length)).base32;
}

const old = {issuer: 'Existing', label: '', secret: rfcKey(20), createdAt: 1};
const incoming = {issuer: 'New', label: '<b>Name</b>', secret: rfcKey(32),
    algorithm: 'sha256', digits: 8, period: 60};

test('OTPAuth uses all three RFC algorithms and the legacy defaults', () => {
    const {totpFor} = page();
    for (const [algorithm, length, expected] of [
        ['sha1', 20, '94287082'], ['sha256', 32, '46119246'], ['sha512', 64, '90693936']
    ]) {
        const t = totpFor({secret: rfcKey(length), digits: 8, algorithm});
        assert.equal(t.generate({timestamp: 59000}), expected);
    }
    assert.equal(totpFor(old).generate({timestamp: 59000}), '287082');
});

test('atomic merge preserves older entries, ignores duplicates, renders text and per-row countdown', () => {
    const {node, localStorage, merge} = page([old]);
    assert.equal(merge([incoming, incoming, {...old, issuer: 'EXISTING'}]), 1);
    assert.deepEqual(JSON.parse(localStorage.data), [old, {...incoming, createdAt: 90000}]);
    assert.equal(merge([incoming]), 0);
    assert.equal(node('.label').textContent, incoming.label);
    assert.equal(node('div').innerHTML.includes('<b>Name</b>'), false);
    assert.equal(node('code-1').innerText, '46119246');
    assert.equal(node('progress-0').style.width, '100%');
    assert.equal(node('progress-1').style.width, '50%');
});

test('storage failure, stale contents or invalid parameters cannot overwrite accounts', () => {
    const {merge, localStorage} = page([old]);
    const before = localStorage.data;
    assert.equal(merge([incoming, {...old, issuer: 'test', algorithm: 'steam'}]), -1);
    assert.equal(localStorage.data, before);
    const save = localStorage.setItem;
    localStorage.setItem = () => { throw new Error('quota'); };
    assert.equal(merge([incoming]), -1);
    assert.equal(localStorage.data, before);
    localStorage.setItem = save;
    localStorage.data = '[]';
    assert.equal(merge([incoming]), -1);
    assert.equal(localStorage.data, '[]');
    localStorage.data = before;
    assert.equal(merge([incoming]), 1);
});


test('registration bridge receives presence only; settings toggle passes no account data', () => {
    const calls = [];
    const {node, status, merge} = page([], {
        refreshExport(...args) { calls.push(['refresh', ...args]); },
        toggleExport(...args) { calls.push(['toggle', ...args]); }
    });
    assert.deepEqual(calls.shift(), ['refresh', false]);
    status(false, 'off');
    const toggle = node('allow-export');
    assert.equal(toggle.checked, false);
    toggle.checked = true;
    toggle.change();
    assert.deepEqual(calls.shift(), ['toggle', true, false]);
    status(true, 'on');
    assert.equal(toggle.disabled, false);
    assert.equal(node('export-status').textContent, 'on');
    assert.equal(merge([incoming]), 1);
    assert.deepEqual(calls.shift(), ['refresh', true]);
    toggle.checked = false;
    toggle.change();
    assert.deepEqual(calls, [['toggle', false, true]]);
});
