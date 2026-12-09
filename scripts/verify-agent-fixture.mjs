import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { setTimeout as sleep } from 'node:timers/promises';

// 仅用于隔离的本地QA后端，模型回复由此脚本控制，工单及任务由真实PostgreSQL持久化。
const base = 'http://127.0.0.1:28580/api';
const conversations = '/chat/conversations';
const receipt = process.argv[2];
const inspectOnly = process.argv[3] === '--inspect';
const title = 'Agent fixture ' + randomUUID();
const keyword = 'agent-fixture';
const approvalDescription = 'Isolated QA';
let seed;
let requests = 0;

async function api(path, method = 'GET', body, code = 200) {
  const response = await fetch(base + path, {
    method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    signal: AbortSignal.timeout(10000),
  });
  assert.equal(response.status, code, method + ' ' + path + ' returned ' + response.status);
  if (code === 202 || code === 204) return;
  return (await response.json()).data;
}

const detail = id => api(conversations + '/' + id);
const create = () => api(conversations, 'POST', undefined, 201);
const rawTool = (name, argumentsValue) => ({ id: 'call_' + (++requests), type: 'function',
  function: { name, arguments: JSON.stringify(argumentsValue) } });

function decide(input) {
  assert.equal(input.model, keyword);
  const tools = input.tools.map(tool => tool.function.name);
  assert.ok(tools.includes('get_ticket') && tools.includes('request_user_input'));
  const users = input.messages.filter(message => message.role === 'user').map(message => message.content);
  const task = users[0];
  const observations = input.messages.filter(message => message.role === 'tool').map(message => JSON.parse(message.content));
  if (task === 'fixture plain') return 'VPN故障可以先检查网络连通性。';
  if (task === 'fixture stop') return null;
  if (task === 'fixture memory') return users.length > 1 ? '继续之前的多轮话题。' : '已记住话题。';
  if (task === 'fixture supplement') {
    if (users.length === 1) return rawTool('request_user_input', { question: '请提供要查询的工单编号。' });
    if (!observations.length) return rawTool('get_ticket', { ticketId: Number(users.at(-1)) });
    assert.equal(observations[0].result.ticket.id, seed.id);
    return '已按补充的编号查询。';
  }
  if (task === 'fixture approve' || task === 'fixture cancel') {
    const resumed = users.at(-1).includes('系统恢复同一任务');
    if (task === 'fixture approve' && !resumed && !observations.length) {
      return rawTool('get_ticket', { ticketId: seed.id });
    }
    if (!resumed) return rawTool('create_ticket', { title, description: approvalDescription, priority: 'NORMAL' });
    assert.ok(users.at(-1).includes('EXECUTED') && users.at(-1).includes(title));
    assert.ok(input.messages.some(message => message.content?.includes('此任务先前的工具结果') && message.content.includes(seed.title)),
      'The pre-approval tool result was not restored after resume');
    if (!observations.length) {
      const observation = JSON.parse(users.at(-1).split('\n').at(-1));
      return rawTool('get_ticket', { ticketId: observation.result.id });
    }
    assert.equal(observations[0].result.ticket.title, title);
    return '工单确认后已创建并复查。';
  }
  if (task === 'fixture update') return rawTool('update_ticket', { ticketId: seed.id, status: 'RESOLVED' });
  if (task === 'fixture limit') return rawTool('get_ticket', { ticketId: 100000 + observations.length });
  if (task === 'fixture error') {
    if (!observations.length) return rawTool('get_ticket', { ticketId: 99999999 });
    assert.equal(observations[0].state, 'FAILED');
    return '没有找到指定工单。';
  }
  if (task === 'fixture duplicate') {
    if (observations.length < 2) return rawTool('get_ticket', { ticketId: seed.id });
    assert.equal(observations[1].state, 'DUPLICATE');
    return '同一参数已查询一次。';
  }
  if (!observations.length) return rawTool('get_ticket', { ticketId: seed.id });
  const status = observations[0].result.ticket.status;
  if (task === 'fixture positive' && status === 'IN_PROGRESS' && observations.length === 1) {
    return rawTool('list_tickets', { limit: 3 });
  }
  if (task === 'fixture negative' && status === 'CLOSED') {
    return rawTool('list_tickets', { limit: 3 });
  }
  return '实际工单状态为' + status;
}

const model = createServer(async (req, res) => {
  try {
    let body = '';
    for await (const chunk of req) body += chunk;
    const input = JSON.parse(body);
    assert.equal(req.url, '/v1/chat/completions');
    assert.equal(input.stream, true);
    const output = decide(input);
    if (output == null) return;
    const baseChunk = { id: 'fixture-' + (++requests), object: 'chat.completion.chunk', created: 1, model: keyword };
    const part = (delta, finish_reason) => 'data: ' + JSON.stringify({ ...baseChunk,
      choices: [{ index: 0, delta, finish_reason }] }) + '\n\n';
    res.setHeader('content-type', 'text/event-stream');
    if (typeof output === 'string') {
      res.write(part({ role: 'assistant', content: output }, null));
      res.end(part({}, 'stop') + 'data: [DONE]\n\n');
    } else {
      res.write(part({ role: 'assistant', tool_calls: [{ ...output, index: 0 }] }, null));
      res.end(part({}, 'tool_calls') + 'data: [DONE]\n\n');
    }
  } catch (error) {
    console.error('Fixture model failed', error.message);
    res.statusCode = 422;
    res.end('{}');
  }
});

async function turn(id, prompt, agentId, onStart) {
  const requestId = randomUUID();
  const path = conversations + '/' + id + (agentId ? '/agents/' + agentId + '/resume' : '/messages');
  const response = await fetch(base + path, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify(agentId ? { requestId } : { requestId, text: prompt }), signal: AbortSignal.timeout(15000),
  });
  assert.equal(response.status, 200);
  assert.match(response.headers.get('content-type'), /text\/event-stream/);
  let pending = '';
  let last;
  let done;
  const decoder = new TextDecoder();
  for await (const chunk of response.body) {
    pending += decoder.decode(chunk, { stream: true });
    const frames = pending.split(/\r?\n\r?\n/);
    pending = frames.pop();
    for (const frame of frames) {
      const event = frame.match(/^event:(.+)$/m)?.[1]?.trim();
      const data = frame.match(/^data:(.+)$/m)?.[1];
      if (event === 'start' && onStart) await onStart(requestId);
      if (event === 'agent') last = JSON.parse(data);
      if (event === 'done') done = JSON.parse(data);
    }
  }
  return { last, done };
}

function executed(trace) {
  return trace.steps.filter(step => step.kind === 'TOOL' && step.state === 'EXECUTED').map(step => step.name);
}

async function inspect(saved) {
  const result = await detail(saved.conversationId);
  assert.equal(result.agents[0].run.id, saved.agentId);
  assert.equal(result.agents[0].run.state, 'COMPLETED');
  assert.ok(result.tools.some(tool => tool.id === saved.approvalId && tool.state === 'EXECUTED'));
  assert.equal((await detail(saved.waitingId)).agents[0].run.state, 'WAITING_USER_INPUT');
  assert.equal((await detail(saved.pendingId)).agents[0].run.state, 'WAITING_APPROVAL');
  assert.equal((await api('/tickets')).filter(ticket => ticket.title === saved.title).length, 1);
}

const modelView = await api('/ai/model');
assert.equal(modelView.model, keyword, 'Fixture requires an isolated application and database');
if (inspectOnly) {
  await inspect(JSON.parse(await readFile(receipt, 'utf8')));
  console.log('Agent fixture persistence: PASS');
} else {
  await verifyFixture();
}

async function verifyFixture() {
  await new Promise(resolve => model.listen(28581, '127.0.0.1', resolve));
  try {
    seed = await api('/tickets', 'POST', { title: 'IT baseline ' + title, description: approvalDescription, priority: 'NORMAL' }, 201);
    await api('/tickets/' + seed.id + '/status', 'PATCH', { status: 'IN_PROGRESS' });
    for (const [prompt, expected] of [
      ['fixture plain', []], ['fixture single', ['get_ticket']],
      ['fixture positive', ['get_ticket', 'list_tickets']], ['fixture negative', ['get_ticket']],
      ['fixture duplicate', ['get_ticket']],
    ]) {
      const chat = await create();
      const { last, done } = await turn(chat.id, prompt);
      assert.equal(done?.state, 'COMPLETE', prompt);
      assert.deepEqual(executed(last), expected, prompt);
      if (prompt === 'fixture positive') {
        assert.deepEqual(last.steps.filter(step => step.kind === 'TOOL').map(step => step.round), [1, 2]);
      }
      if (prompt === 'fixture duplicate') assert.ok(last.steps.some(step => step.state === 'DUPLICATE'));
    }
    for (const [prompt, final] of [['fixture error', 'COMPLETED'], ['fixture limit', 'FAILED']]) {
      const { id } = await create();
      const { last } = await turn(id, prompt);
      assert.equal(last.run.state, final);
      assert.ok(last.steps.some(step => step.kind === 'TOOL' && step.state === 'FAILED'));
      if (prompt === 'fixture limit') assert.equal(last.run.rounds, 4);
    }
    const memory = await create();
    await turn(memory.id, 'fixture memory');
    const followUp = await turn(memory.id, '继续');
    assert.equal(followUp.last.run.state, 'COMPLETED');
    assert.match((await detail(memory.id)).messages.at(-1).content, /之前的多轮话题/);
    const waiting = await create();
    const pre = await turn(waiting.id, 'fixture supplement');
    assert.equal(pre.last.run.state, 'WAITING_USER_INPUT');
    const post = await turn(waiting.id, String(seed.id));
    assert.equal(post.last.run.id, pre.last.run.id);
    assert.deepEqual(executed(post.last), ['get_ticket']);
    assert.equal(post.last.run.state, 'COMPLETED');

    const cancel = await create();
    const cancelRequest = await turn(cancel.id, 'fixture cancel');
    assert.equal(cancelRequest.last.run.state, 'WAITING_APPROVAL');
    const cancelId = cancelRequest.last.run.approvalId;
    const reject = await api(conversations + '/' + cancel.id + '/tools/' + cancelId + '/decision', 'POST', { approve: false });
    assert.equal(reject.state, 'CANCELLED');
    assert.equal((await detail(cancel.id)).agents[0].run.state, 'CANCELLED');
    assert.equal((await api('/tickets')).filter(ticket => ticket.title === title).length, 0);
    const approve = await create();
    const proposal = await turn(approve.id, 'fixture approve');
    assert.equal(proposal.last.run.state, 'WAITING_APPROVAL');
    const approvalId = proposal.last.run.approvalId;
    const path = conversations + '/' + approve.id + '/tools/' + approvalId + '/decision';
    assert.equal((await api('/tickets')).filter(ticket => ticket.title === title).length, 0);
    const approvals = await Promise.all([api(path, 'POST', { approve: true }), api(path, 'POST', { approve: true })]);
    assert.ok(approvals.every(call => call.state === 'EXECUTED' && call.result.id === approvals[0].result.id));
    const resumed = await turn(approve.id, '', proposal.last.run.id);
    assert.equal(resumed.last.run.id, proposal.last.run.id);
    assert.equal(resumed.last.run.state, 'COMPLETED');
    assert.deepEqual(executed(resumed.last), ['get_ticket', 'get_ticket']);
    assert.equal((await api('/tickets')).filter(ticket => ticket.title === title).length, 1);
    await api(conversations + '/' + approve.id + '/agents/' + proposal.last.run.id + '/resume',
      'POST', { requestId: randomUUID() }, 409);

    const update = await create();
    const change = await turn(update.id, 'fixture update');
    assert.equal(change.last.run.state, 'WAITING_APPROVAL');
    const ticketPath = '/tickets/' + seed.id;
    const before = await api(ticketPath);
    assert.equal(before.ticket.status, 'IN_PROGRESS');
    const decision = conversations + '/' + update.id + '/tools/' + change.last.run.approvalId + '/decision';
    const changes = await Promise.all([api(decision, 'POST', { approve: true }), api(decision, 'POST', { approve: true })]);
    assert.ok(changes.every(call => call.state === 'EXECUTED'));
    const after = await api(ticketPath);
    assert.equal(after.ticket.status, 'RESOLVED');
    assert.equal(after.records.length, before.records.length + 1);

    const stop = await create();
    await turn(stop.id, 'fixture stop', undefined,
      id => api(conversations + '/' + stop.id + '/turns/' + id + '/stop', 'POST', undefined, 202));
    for (let i = 0; i < 20 && (await detail(stop.id)).agents[0].run.state === 'RUNNING'; i++) await sleep(50);
    assert.equal((await detail(stop.id)).agents[0].run.state, 'CANCELLED');
    const waitingInput = await create();
    assert.equal((await turn(waitingInput.id, 'fixture supplement')).last.run.state, 'WAITING_USER_INPUT');
    const pendingApproval = await create();
    assert.equal((await turn(pendingApproval.id, 'fixture approve')).last.run.state, 'WAITING_APPROVAL');
    const saved = { conversationId: approve.id, agentId: proposal.last.run.id, approvalId, title,
      waitingId: waitingInput.id, pendingId: pendingApproval.id };
    await inspect(saved);
    if (receipt) await writeFile(receipt, JSON.stringify(saved));
    console.log('Agent fixture: PASS (branches, rounds, errors, duplicate calls, approval, resume, cancel and history)');
  } finally {
    model.closeAllConnections();
    await new Promise(resolve => model.close(resolve));
  }
}
