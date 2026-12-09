import { readdir, readFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';

const options = Object.fromEntries(process.argv.slice(2).map(argument => {
  const [key, ...value] = argument.replace(/^--/, '').split('=');
  return [key, value.join('=') || true];
}));
const root = new URL(String(options.base ?? 'http://127.0.0.1:18573'));
const mode = options.mode ?? 'keyword';
if (!['keyword', 'vector', 'hybrid', 'rrf', 'rerank'].includes(mode)) throw new Error('Invalid --mode');
const folder = new URL('../examples/rag/documents/', import.meta.url);
const questions = JSON.parse(await readFile(new URL('../examples/rag/questions.json', import.meta.url), 'utf8'));
const libraryName = 'ITPilot企业IT手册（模拟）';
const strategy = {
  vector: mode !== 'keyword', keyword: mode !== 'vector', rrf: mode === 'rrf' || mode === 'rerank',
  rerank: mode === 'rerank', rewrite: false, candidates: 20, topK: 5, rrfK: 60, minSimilarity: 0.3,
};

async function api(path, method = 'GET', body) {
  const form = body instanceof FormData;
  const response = await fetch(new URL('/api/knowledge' + path, root), {
    method, signal: AbortSignal.timeout(80000),
    headers: body && !form ? { 'content-type': 'application/json' } : undefined,
    body: form ? body : body ? JSON.stringify(body) : undefined,
  });
  const result = await response.json();
  if (!response.ok) throw Object.assign(new Error(result.message || 'HTTP ' + response.status), { status: response.status });
  return result.data;
}

let library = (await api('')).find(row => row.name === libraryName);
if (options.seed) {
  library ??= await api('', 'POST', { name: libraryName, description: '样例文档和问题仅用于RAG评估。',
    chunkSize: 600, chunkOverlap: 80, strategy: { ...strategy, vector: true, keyword: true, rrf: true, rerank: false } });
  for (const filename of (await readdir(folder)).filter(name => name.endsWith('.md')).sort()) {
    const form = new FormData();
    form.set('file', new Blob([await readFile(new URL(filename, folder))], { type: 'text/markdown' }), filename);
    try { await api('/' + library.id + '/documents', 'POST', form); }
    catch (error) { if (error.status !== 409) throw error; }
  }
}
if (!library) throw new Error('找不到模拟知识库，请使用 --seed');

const deadline = Date.now() + 240000;
let documents;
do {
  documents = await api('/' + library.id + '/documents');
  if (documents.some(row => row.state === 'FAILED')) throw new Error('有样例文档解析失败');
  if (documents.length < 7) throw new Error('样例库缺少文档');
  if (documents.every(row => row.state === 'READY')) break;
  await sleep(1000);
} while (Date.now() < deadline);
if (documents.some(row => row.state !== 'READY')) throw new Error('文档还在处理，请稍后重新评估');
if (strategy.vector && documents.some(row => row.vectorState !== 'READY')) {
  throw new Error('请先配置并测试真实Embedding，然后等全部样例向量完成');
}

let top1 = 0;
let top5 = 0;
let reciprocal = 0;
for (const fixture of questions) {
  const trace = await api('/' + library.id + '/search', 'POST', { query: fixture.question, strategy });
  if (trace.warnings.length) throw new Error(trace.warnings.join(' '));
  const index = trace.sources.findIndex(source => source.documentName === fixture.source.document && source.heading === fixture.source.heading);
  if (index >= 0) { top5++; reciprocal += 1 / (index + 1); }
  if (index === 0) top1++;
  console.log(fixture.id + ' ' + (index < 0 ? 'MISS' : 'rank=' + (index + 1)) + ' ' + trace.elapsedMs + ' ms');
}
console.log(JSON.stringify({ mode, questions: questions.length, top1, top5, mrr: Number((reciprocal / questions.length).toFixed(4)) }));
