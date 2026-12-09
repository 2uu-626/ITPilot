import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { randomUUID } from 'node:crypto';

const live = process.argv.includes('--live');
const base = 'http://127.0.0.1:' + (live ? '18573' : '28580') + '/api';
const fixtureEndpoint = 'http://127.0.0.1:28581/v1';
const marker = 'ITP-MEM-' + randomUUID().slice(0, 10).toUpperCase();
const chatPath = '/chat/conversations';
const encoding = { 'Content-Type': 'application/json' };

async function api(path, method = 'GET', body, status = 200) {
  const response = await fetch(base + path, {
    method, headers: encoding, body: JSON.stringify(body), signal: AbortSignal.timeout(12000),
  });
  assert.equal(response.status, status, method + ' ' + path + ' returned ' + response.status);
  return (await response.json()).data;
}

const create = () => api(chatPath, 'POST', undefined, 201);
const detail = id => api(chatPath + '/' + id);

async function turn(id, text, knowledgeId) {
  const response = await fetch(base + chatPath + '/' + id + '/messages', {
    method: 'POST', headers: { ...encoding, Accept: 'text/event-stream' },
    body: JSON.stringify({ requestId: randomUUID(), text, knowledgeId }), signal: AbortSignal.timeout(125000),
  });
  assert.equal(response.status, 200);
  assert.match(response.headers.get('content-type'), /text\/event-stream/);
  let pending = '';
  const decoder = new TextDecoder();
  const result = { answer: '' };
  for await (const chunk of response.body) {
    pending += decoder.decode(chunk, { stream: true });
    const frames = pending.split(/\r?\n\r?\n/);
    pending = frames.pop();
    for (const frame of frames) {
      const event = frame.match(/^event:\s*(.+)$/m)?.[1];
      const data = frame.match(/^data:\s*(.+)$/m)?.[1];
      if (!event || !data) continue;
      const parsed = JSON.parse(data);
      if (event === 'delta') result.answer += parsed.text;
      if (event === 'context') result.context = parsed;
      if (event === 'done') result.done = parsed;
      if (event === 'error') result.error = parsed.message;
      if (event === 'sources') result.sources = parsed;
    }
  }
  assert.equal(result.done?.state, 'COMPLETE', result.error ?? 'missing completion');
  return result;
}

const provider = createServer(async (req, res) => {
  try {
    let data = '';
    for await (const chunk of req) data += chunk;
    const input = JSON.parse(data);
    if (req.url === '/v1/embeddings') {
      assert.ok(!input.input.some(text => text.includes('synthetic-secret-provider')));
      res.setHeader('content-type', 'application/json');
      return res.end(JSON.stringify({ data: input.input.map((text, index) =>
        ({ index, embedding: text.includes('设备代号') ? [1, 0.1, 0.1] : [0, 1, 0.1] })) }));
    }
    assert.equal(req.url, '/v1/chat/completions');
    assert.equal(input.stream, true);
    const messages = input.messages.map(message => message.content ?? '');
    const query = messages.at(-1);
    const recalled = query.includes('早期设备代号');
    const answer = recalled ? (messages.some(message => message.includes(marker)) ? marker : '无记录') : '收到';
    const sse = (delta, finish_reason) => 'data: ' + JSON.stringify({
      id: 'context-' + randomUUID(), object: 'chat.completion.chunk', created: 1, model: input.model,
      choices: [{ index: 0, delta, finish_reason }],
    }) + '\n\n';
    res.setHeader('content-type', 'text/event-stream');
    res.write(sse({ role: 'assistant', content: answer }, null));
    res.end(sse({}, 'stop') + 'data: [DONE]\n\n');
  } catch (error) {
    res.statusCode = 500;
    res.end('{}');
    console.error(error.message);
  }
});

async function experiment() {
  const primary = await create();
  const isolated = await create();
  await turn(primary.id, '早期设备代号：' + marker + '。合成实验资料，请只答「收到」，不要调用业务工具。'
    + (live ? '' : 'api key: sk-synthetic-secret-provider-1234'));
  for (let i = 1; i <= 7; i++) {
    const record = ('第' + i + '项无关设备例行保养，已检查电源连接和散热风扇。').repeat(22);
    await turn(primary.id, '实验中间记录，只答「收到」，不要调用工具，不要复述设备代号。' + record);
    console.log('History turn ' + i + '/7 persisted');
  }
  const question = '请从当前会话找出早期设备代号，只输出完整代号；如果当前会话无记录，只回复「无记录」。不要调用业务工具。';
  const recalled = await turn(primary.id, question);
  assert.ok(recalled.answer.includes(marker), 'Did not recall the seeded device code');
  const trace = recalled.context;
  assert.equal(trace.recall, 'MATCHED');
  assert.ok(trace.sources.some(source => source.kind === 'VECTOR_RECALL' && source.messageCount >= 6));
  const [raw, window, hybrid] = trace.strategies;
  assert.ok(window.rawMessages < raw.rawMessages);
  assert.ok(hybrid.historyTokens < raw.historyTokens);
  assert.ok(hybrid.coveredMessages > window.coveredMessages);
  assert.ok(trace.inputs.every(input => input.estimatedInput <= trace.inputBudget));
  const control = await turn(isolated.id, question);
  assert.ok(control.answer.includes('无记录'));
  assert.ok(!control.answer.includes(marker));
  assert.ok(!control.context.sources.some(source => source.kind === 'VECTOR_RECALL'));

  const saved = await detail(primary.id);
  assert.deepEqual(saved.contextTraces.find(record => record.messageId === trace.messageId), trace);
  for (const source of trace.sources) {
    assert.ok(saved.messages.some(message => message.id === source.firstMessageId));
    assert.ok(saved.messages.some(message => message.id === source.lastMessageId));
  }
  if (live) {
    const rag = await turn(primary.id, '按VPN手册，动态验证码的有效期是多少？', 1);
    assert.match(rag.answer, /30\s*秒|三十秒/);
    assert.equal(rag.context.mode, 'RAG');
    assert.ok(rag.sources?.sources.some(item => item.documentName === 'vpn.md' && item.chunkId === 77));
    const ticket = await create();
    const status = await turn(ticket.id, '请调用 get_ticket 查询工单 IT-00007（ID 7）。只输出工单业务状态的中文名称及代码。');
    assert.match(status.answer, /待处理/);
    assert.match(status.answer, /PENDING/);
    assert.doesNotMatch(status.answer, /待确认/);
    assert.ok(status.context.rawToolTokens > 0 && status.context.keptToolTokens > 0);
    const ticketHistory = await detail(ticket.id);
    assert.ok(ticketHistory.tools.some(call => call.name === 'get_ticket' && call.result?.ticket?.status === 'PENDING'));
    console.log(JSON.stringify({ businessStatusConversation: ticket.id, businessStatus: 'PENDING/待处理',
      rawToolTokens: status.context.rawToolTokens, keptToolTokens: status.context.keptToolTokens,
      ragConversation: primary.id, ragVerified: true }));
  }
  console.log(JSON.stringify({
    environment: live ? '18573-real-model' : 'isolated-model-fixture',
    primary: primary.id, isolated: isolated.id, recall: trace.recall, strategies: trace.strategies,
    providerPromptTokens: trace.inputs.at(-1)?.providerPromptTokens,
    source: trace.sources.find(source => source.kind === 'VECTOR_RECALL'),
    crossConversationIsolation: true, persisted: true,
  }));
}

if (live) {
  const recent = await api(chatPath);
  assert.ok(recent.length && Array.isArray((await detail(recent[0].id)).contextTraces),
    'Deploy the context-enabled backend before running the real-model experiment');
  await experiment();
} else {
  const configured = await api('/ai/model');
  assert.equal(configured.model, 'agent-fixture', 'Use only the isolated fixture backend on 28580');
  await new Promise(resolve => provider.listen(28581, '127.0.0.1', resolve));
  try {
    await api('/ai/rag-model/embedding', 'PUT', { baseUrl: fixtureEndpoint, apiKey: 'local-context-fixture',
      model: 'context-fixture', dimensions: 3, batchSize: 8, rebuild: true });
    await experiment();
  } finally {
    provider.closeAllConnections();
    await new Promise(resolve => provider.close(resolve));
  }
}
