const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const html = fs.readFileSync(path.join(__dirname, '../../main/resources/web/admin.html'), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];
const renderer = script.slice(script.indexOf('function escapeHtml('), script.indexOf('function cliKey('));
const browser = vm.createContext({ LANG: 'zh_CN' });
browser.window = browser;
const bundle = path.join(__dirname, '../../../target/classes/web/vendor/markdown-it/markdown-it.umd.min.js');
vm.runInContext(fs.readFileSync(bundle, 'utf8'), browser);
const renderMarkdown = vm.runInContext(renderer + '\nrenderMarkdown', browser);

test('task checkbox labels follow the active language', () => {
  try {
    assert.match(renderMarkdown('- [x] Done'), /aria-label="任务"/);
    browser.LANG = 'en_US';
    assert.match(renderMarkdown('- [x] Done'), /aria-label="Task"/);
  } finally {
    browser.LANG = 'zh_CN';
  }
});

test('renders the terminal table with headers, code and bold text', () => {
  const output = renderMarkdown([
    '## 命令配置',
    '',
    '| 文件路径 | 用途 | 关键字段 | 示例 |',
    '|---------|------|----------|------|',
    '| `CMI/Settings/Alias.yml` | **启用命令** | `Enabled:` | `home: {Enabled: false}` |',
    '',
    '表格后的内容'
  ].join('\n'));

  assert.match(output, /<h2>命令配置<\/h2>/);
  assert.match(output, /<thead>\s*<tr>\s*<th scope="col">文件路径<\/th>/);
  assert.match(output, /<td><code>CMI\/Settings\/Alias\.yml<\/code><\/td>\s*<td><strong>启用命令<\/strong><\/td>/);
  assert.match(output, /<\/table><\/div>\s*<p>表格后的内容<\/p>/);
});

test('handles alignment, escaped pipes and pipes inside inline code', () => {
  const output = renderMarkdown('命令 | 参数 | 示例\n:--- | :---: | ---:\n'
    + 'alias \\| alternate | `first|second` | /home');
  assert.match(output, /<td style="text-align:left">alias \| alternate<\/td>/);
  assert.match(output, /<td style="text-align:center"><code>first\|second<\/code><\/td>/);
  assert.match(output, /<td style="text-align:right">\/home<\/td>/);
});

test('escapes HTML in cells and keeps fenced table text in code blocks', () => {
  const table = '| Column | Example |\n| --- | --- |\n| <img src=x onerror=alert(1)> | `<script>` |';
  const output = renderMarkdown(table);
  assert.match(output, /&lt;img src=x onerror=alert\(1\)&gt;/);
  assert.match(output, /<code>&lt;script&gt;<\/code>/);
  assert.doesNotMatch(output, /<(img|script)\b/);
  assert.match(renderMarkdown('```text\n' + table + '\n```'), /<pre><code class="language-text">/);
  assert.doesNotMatch(renderMarkdown('```text\n' + table + '\n```'), /<table>/);
});

test('waits for a valid separator during streaming and preserves ordinary pipes', () => {
  const header = '| Key | Value |';
  assert.doesNotMatch(renderMarkdown(header + '\n| --'), /<table>/);
  assert.match(renderMarkdown(header + '\n| --- | --- |\n| enabled | true |'), /<table>/);
  assert.equal(renderMarkdown('value | alternative').trimEnd(), '<p>value | alternative</p>');
});

test('renders ordered and nested lists, loose items and task checkboxes', () => {
  const output = renderMarkdown('3. One\n   - Nested *item*\n   - [x] **Done**\n   - [ ] Pending\n\n   Second paragraph.');
  assert.match(output, /<ol start="3">\s*<li>/);
  assert.match(output, /<ul>\s*<li>Nested <em>item<\/em><\/li>/);
  assert.match(output, /type="checkbox"[^>]* disabled checked> <strong>Done<\/strong>/);
  assert.match(output, /type="checkbox"[^>]* disabled> Pending/);
  assert.match(output, /<p>Second paragraph\.<\/p>/);
  assert.doesNotMatch(renderMarkdown('- \\[x] literal'), /type="checkbox"/);
});

test('renders reference links, bare HTTPS links and responsive images', () => {
  const output = renderMarkdown('[Guide][docs]\nhttps://example.com/options\n![Diagram](https://example.com/example.png)\n\n'
    + '[docs]: https://example.com/docs');
  assert.match(output, /<a href="https:\/\/example\.com\/docs" target="_blank" rel="noopener noreferrer">Guide<\/a>/);
  assert.match(output, /href="https:\/\/example\.com\/options"/);
  assert.match(output, /<img src="https:\/\/example\.com\/example\.png" alt="Diagram" loading="lazy" referrerpolicy="no-referrer">/);
  assert.doesNotMatch(renderMarkdown('[Example](javascript:example) ![Example](data:image/png;base64,AA==)'), /<(a|img) /);
});

test('renders headings, emphasis, rule and streamed code without formatting code contents', () => {
  const output = renderMarkdown('#### Heading\n\n> *Italic* and ~~removed~~\n\n---\n\n'
    + '```yaml\ntext: "**literal**"');
  assert.match(output, /<h4>Heading<\/h4>/);
  assert.match(output, /<blockquote>\s*<p><em>Italic<\/em> and <s>removed<\/s><\/p>/);
  assert.match(output, /<hr>/);
  assert.match(output, /<pre><code class="language-yaml">text: &quot;\*\*literal\*\*&quot;/);
});
