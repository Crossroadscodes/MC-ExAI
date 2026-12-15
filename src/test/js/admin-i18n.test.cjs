// Run with node src/test/js/admin-i18n.test.cjs
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const html = fs.readFileSync(path.join(__dirname, '../../main/resources/web/admin.html'), 'utf8');
const source = html.split('<script>')[1].split('</script>')[0];

function element() {
    return {
        dataset: {}, style: {}, children: [], textContent: '',
        addEventListener(type, handler) { this[type] = handler; },
        setAttribute(key, value) { this[key] = value; },
        appendChild(node) { this.children.push(node); },
        append(...nodes) { this.children.push(...nodes); },
        replaceChildren() { this.children = []; }
    };
}

async function check(locale) {
    const nodes = new Map([...html.matchAll(/\bid="([^"]+)"/g)].map(match => [match[1], element()]));
    const get = id => nodes.get(id);
    const context = vm.createContext({
        document: {
            documentElement: { lang: locale },
            getElementById: get,
            querySelectorAll: () => [],
            createElement: element
        },
        localStorage: { getItem: () => 'test' },
        window: { fetch: async () => ({ ok: false, status: 401 }) }
    });
    await vm.runInContext(source, context);
    const ui = vm.runInContext('UI', context);
    for (const [, key] of source.matchAll(/\bUI\.(\w+)/g)) assert.ok(ui[key], key);
    const placeholders = text => (text.match(/\{\w+\}/g) || []).sort();
    for (const [key, value] of Object.entries(ui)) {
        assert.ok(value.zh_CN && value.en_US, key);
        assert.deepEqual(placeholders(value.zh_CN), placeholders(value.en_US), key);
    }
    const en = locale === 'en';
    assert.equal(get('loginSubmit').textContent, en ? 'Sign in' : '登录');
    assert.equal(get('logoutBtn').textContent, en ? 'Sign out' : '退出登录');
    await get('loginForm').submit({ preventDefault() {} });
    assert.equal(get('loginError').textContent, en ? 'Invalid username or password.' : '用户名或密码错误。');
    context.cliApplyMeta({ canContinue: true, iterations: 2, totalIterations: 6 });
    assert.match(get('cliContinue').title, en ? /Total: 6/ : /累计 6/);
    const log = element();
    context.renderPlayerTestTrace(log, {stage:'agent_finished', details:{status:'INVALID_ARGUMENTS'}});
    assert.match(log.children[0].textContent, en ? /Invalid tool arguments/ : /工具参数无效/);
    context.applyLang(en ? 'zh_CN' : 'en_US');
    assert.equal(get('cliNewBtn').textContent, en ? '+ 新建' : '+ New');
    assert.match(get('cliContinue').title, en ? /累计 6/ : /Total: 6/);
}

Promise.all([check('en'), check('zh-CN')]).then(() => console.log('Admin locale checks passed'));
