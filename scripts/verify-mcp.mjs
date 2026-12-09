import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { createServer } from 'node:http';

const params = new Map([
  ['get_device_info', { deviceId: 'DEV-0001' }],
  ['list_user_devices', { userId: 'USR-0001' }],
  ['check_network_status', {}],
  ['check_vpn_status', {}],
  ['check_dns_status', {}],
  ['search_fault_history', { keyword: 'VPN' }],
  ['get_service_status', { service: 'SSO' }],
]);
const protocol = '2025-11-25';

async function verifyProtocol(endpoint) {
  const headers = { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream' };
  let id = 0;
  async function rpc(method, args = {}, expected = 200, notification = false) {
    const request = { jsonrpc: '2.0', method, params: args };
    if (!notification) request.id = ++id;
    const response = await fetch(endpoint, { method: 'POST', headers, body: JSON.stringify(request), signal: AbortSignal.timeout(6000) });
    assert.equal(response.status, expected);
    if (expected !== 200) return;
    const envelope = await response.json();
    assert.equal(envelope.jsonrpc, '2.0');
    assert.equal(envelope.id, id);
    return { envelope, response };
  }
  const init = await rpc('initialize', { protocolVersion: protocol, clientInfo: { name: 'acceptance', version: '1' }, capabilities: {} });
  assert.equal(init.envelope.result.protocolVersion, protocol);
  assert.ok(init.envelope.result.capabilities.tools);
  headers['Mcp-Session-Id'] = init.response.headers.get('Mcp-Session-Id');
  headers['MCP-Protocol-Version'] = protocol;
  assert.ok(headers['Mcp-Session-Id']);
  assert.equal((await rpc('tools/list')).envelope.error.code, -32002);
  await rpc('notifications/initialized', {}, 202, true);
  const { tools } = (await rpc('tools/list')).envelope.result;
  assert.deepEqual(new Set(tools.map(tool => tool.name)), new Set(params.keys()));
  for (const tool of tools) {
    const args = params.get(tool.name);
    assert.equal(tool.annotations.readOnlyHint, true);
    assert.equal(tool.inputSchema.additionalProperties, false);
    assert.deepEqual(tool.inputSchema.required, Object.keys(args));
    const result = (await rpc('tools/call', { name: tool.name, arguments: args })).envelope.result;
    assert.equal(result.isError, false);
    assert.equal(result.structuredContent.dataset, 'SIMULATED_COMPANY');
    assert.deepEqual(JSON.parse(result.content[0].text), result.structuredContent);
    if (tool.name === 'check_vpn_status') assert.equal(result.structuredContent.serviceStatus.incidentId, 'INC-0101');
  }
  assert.equal((await rpc('tools/call', { name: 'check_vpn_status', arguments: { extra: 'unexpected' } })).envelope.result.isError, true);
  assert.equal((await rpc('tools/call', { name: 'unknown', arguments: {} })).envelope.error.code, -32602);
  const request = (method, extra = {}) => fetch(endpoint, { method, headers: { ...headers, ...extra }, signal: AbortSignal.timeout(6000) });
  assert.equal((await request('GET')).status, 405);
  assert.equal((await request('GET', { Origin: 'https://other.invalid' })).status, 403);
  assert.equal((await request('DELETE')).status, 204);
  await rpc('ping', {}, 404);
  console.log('Protocol passed: initialize, capabilities, notification, seven schemas and calls, argument/Origin rejection, DELETE and session expiry');
}

const chat = '/chat/conversations';

async function api(base, path, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, { method, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body), signal: AbortSignal.timeout(15000) });
  assert.equal(response.status, expected, method + ' ' + path + ' HTTP ' + response.status);
  return (await response.json()).data;
}

async function turn(base, conversationId, path, text) {
  const response = await fetch(base + chat + '/' + conversationId + path, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({ requestId: randomUUID(), ...(text ? { text } : {}) }), signal: AbortSignal.timeout(125000),
  });
  assert.equal(response.status, 200);
  assert.match(response.headers.get('content-type'), /text\/event-stream/);
  const events = {};
  const frames = (await response.text()).split(/\r?\n\r?\n/);
  for (const frame of frames) {
    const name = frame.match(/^event:\s*(.+)$/m)?.[1];
    const data = frame.match(/^data:\s*(.+)$/m)?.[1];
    if (name && data) (events[name] ??= []).push(JSON.parse(data));
  }
  assert.equal(events.done?.at(-1)?.state, 'COMPLETE', events.error?.at(-1)?.message);
  return events;
}

async function verifyManagement(base) {
  const overview = await api(base, '/mcp');
  assert.equal(overview.server.state, 'CONNECTED', overview.server.error);
  for (const [name, args] of params) {
    const found = overview.server.tools.find(tool => tool.name === name);
    assert.deepEqual(found?.schema.required, Object.keys(args));
    const result = await api(base, '/mcp/tools/' + name + '/test', 'POST', args);
    assert.equal(result.succeeded, true, result.error);
    assert.equal(result.result.dataset, 'SIMULATED_COMPANY');
  }
  assert.equal((await api(base, '/mcp/tools/get_device_info/test', 'POST', { deviceId: 'unsafe/input' })).succeeded, false);
  assert.equal((await api(base, '/mcp/tools/create_ticket/test', 'POST', {})).succeeded, false);
  const again = await api(base, '/mcp');
  assert.ok(again.stats.find(stat => stat.name === 'get_device_info').lastError);
  assert.ok(again.stats.every(stat => stat.calls >= 1 && stat.lastElapsedMs >= 0));
  console.log('Management passed: discovery, schemas, seven test calls, whitelist, validation, PostgreSQL audit counters');
}

async function verifyLive(base, scenario) {
  for (const [key, text, expected] of [
    ['vpn', '公司VPN目前正常吗？根据状态查询结果用两句话回答，注明数据性质。', ['mcp__check_vpn_status']],
    ['device', 'DEV-0001连不上内网，请结合设备信息、公司办公网和VPN的状态排查。请简短给出下一步建议。', [
      'mcp__get_device_info', 'mcp__check_network_status', 'mcp__check_vpn_status',
    ]],
  ]) {
    if (scenario && scenario !== key) continue;
    const conversation = await api(base, chat, 'POST', undefined, 201);
    const events = await turn(base, conversation.id, '/messages', text);
    const persisted = await api(base, chat + '/' + conversation.id);
    for (const name of expected) assert.ok(persisted.tools.some(call => call.name === name && call.state === 'EXECUTED'), name);
    assert.match(events.delta?.map(item => item.text).join('') ?? '', /模拟|演示/);
    assert.ok(persisted.contextTraces.some(trace => trace.inputs.length));
    console.log('Real model passed: conversation ' + conversation.id + ' used ' + expected.join(', '));
  }
  if (scenario && scenario !== 'escalate') return;
  const conversation = await api(base, chat, 'POST', undefined, 201);
  const title = 'MCP人工审批验收-' + randomUUID().slice(0, 8);
  const initialCount = (await api(base, '/tickets')).filter(ticket => ticket.title === title).length;
  const result = await turn(base, conversation.id, '/messages',
    '公司VPN登录失败，重试无效。请在同一轮分别查询公司VPN服务状态（无参数）和知识库VPN排障流程。' +
    '如果服务降级，请按诊断内容发起普通优先级工单并等待人工确认，标题必须为「' + title + '」。请简短回答。');
  const waiting = await api(base, chat + '/' + conversation.id);
  const approval = waiting.tools.find(call => call.name === 'create_ticket' && call.state === 'PENDING');
  assert.ok(waiting.tools.some(call => call.state === 'EXECUTED' && call.result?.serviceStatus?.service === 'VPN'
    && ['mcp__check_vpn_status', 'mcp__get_service_status'].includes(call.name)));
  assert.ok(waiting.tools.some(call => call.name === 'search_knowledge' && call.state === 'EXECUTED'));
  assert.ok(result.sources?.some(trace => trace.sources.length));
  assert.ok(approval, 'Missing approval');
  assert.equal((await api(base, '/tickets')).filter(ticket => ticket.title === title).length, initialCount);
  console.log('Real model passed: MCP+RAG evidence, pending ticket without writes. Conversation ' + conversation.id);
  console.log('Open the conversation and approve in the user interface. Receipt: ' + JSON.stringify({
    conversationId: conversation.id, approvalId: approval.id, agentId: waiting.agents.at(-1).run.id, title,
  }));
}

async function verifyFixture(base, unavailable) {
  const config = await api(base, '/ai/model');
  assert.equal(config.model, 'agent-fixture', 'Use the isolated fixture backend for scripted model responses');
  const title = 'MCP isolated approval ' + randomUUID();
  const model = createServer(async (req, res) => {
    try {
      let raw = '';
      for await (const chunk of req) raw += chunk;
      const { messages, tools, model: name } = JSON.parse(raw);
      assert.equal(req.url, '/v1/chat/completions');
      assert.equal(name, 'agent-fixture');
      assert.ok(tools.some(tool => tool.function?.name === 'mcp__check_vpn_status'));
      const outcomes = messages.filter(message => message.role === 'tool').map(message => JSON.parse(message.content));
      const users = messages.filter(message => message.role === 'user');
      let calls;
      if (users.at(-1)?.content.includes(title) && users.at(-1)?.content.includes('EXECUTED')) {
        assert.ok(users.some(message => message.content.includes('INC-0101')), 'MCP observations missing on resume');
        assert.ok(users.some(message => message.content.includes('vpn-fixture.md')), 'Knowledge observations missing on resume');
      } else if (users.some(message => message.content === 'MCP QA offline plain')) {
        assert.equal(outcomes.length, 0);
      } else if (users.some(message => message.content === 'MCP QA offline local')) {
        if (!outcomes.length) calls = [['list_tickets', { limit: 3 }]];
        else assert.ok(outcomes[0].result.length);
      } else if (!outcomes.length) {
        calls = [['mcp__check_vpn_status', {}]];
        if (!unavailable) calls.push(['mcp__get_device_info', { deviceId: 'DEV-0001' }]);
      } else if (unavailable) {
        assert.equal(outcomes[0].state, 'FAILED');
      } else if (outcomes.length === 2) {
        assert.equal(outcomes[0].result.serviceStatus.status, 'DEGRADED');
        assert.equal(outcomes[0].result.dataset, 'SIMULATED_COMPANY');
        assert.equal(outcomes[1].result.devices[0].deviceId, 'DEV-0001');
        calls = [['search_knowledge', { query: 'VPN' }]];
      } else {
        assert.equal(outcomes[2].result.sources[0].documentName, 'vpn-fixture.md');
        calls = [['create_ticket', { title, description: 'Isolated simulated VPN escalation', priority: 'NORMAL' }]];
      }
      const sse = (delta, finish_reason) => 'data: ' + JSON.stringify({
        id: 'mcp-fixture-' + randomUUID(), object: 'chat.completion.chunk', created: 1, model: name,
        choices: [{ index: 0, delta, finish_reason }],
      }) + '\n\n';
      res.setHeader('content-type', 'text/event-stream');
      if (calls) res.write(sse({ role: 'assistant', tool_calls: calls.map(([tool, args], index) => ({
        index, id: randomUUID(), type: 'function',
        function: { name: tool, arguments: tool === 'mcp__check_vpn_status' ? '' : JSON.stringify(args) },
      })) }, null));
      else res.write(sse({ role: 'assistant', content: 'Fixture response complete.' }, null));
      res.end(sse({}, calls ? 'tool_calls' : 'stop') + 'data: [DONE]\n\n');
    } catch (error) {
      console.error(error.message);
      res.writeHead(422).end('{}');
    }
  });
  await new Promise(resolve => model.listen(28581, '127.0.0.1', resolve));
  try {
    const conversation = await api(base, chat, 'POST', undefined, 201);
    const events = await turn(base, conversation.id, '/messages', 'MCP QA: VPN status, devices, handbook and escalation');
    const detail = await api(base, chat + '/' + conversation.id);
    if (unavailable) {
      assert.ok(detail.tools.some(call => call.name === 'mcp__check_vpn_status' && call.state === 'FAILED'));
      assert.equal(events.agent.at(-1).run.calls, 1);
      for (const kind of ['plain', 'local']) {
        const next = await api(base, chat, 'POST', undefined, 201);
        const offline = await turn(base, next.id, '/messages', 'MCP QA offline ' + kind);
        assert.equal(offline.tool?.filter(record => record.name === 'list_tickets').length ?? 0, kind === 'local' ? 1 : 0);
      }
      console.log('Scripted model passed: MCP failure with a single tool attempt, basic chat and local list_tickets still work');
      return;
    }
    assert.ok(events.sources.some(trace => trace.sources[0].documentName === 'vpn-fixture.md'));
    assert.deepEqual(detail.tools.map(call => call.name), ['mcp__check_vpn_status', 'mcp__get_device_info', 'search_knowledge', 'create_ticket']);
    const approval = detail.tools.at(-1);
    const agent = detail.agents.at(-1).run;
    assert.equal(approval.state, 'PENDING');
    assert.equal(agent.state, 'WAITING_APPROVAL');
    assert.equal((await api(base, '/tickets')).filter(ticket => ticket.title === title).length, 0);
    const path = chat + '/' + conversation.id + '/tools/' + approval.id + '/decision';
    const approved = await Promise.all([api(base, path, 'POST', { approve: true }), api(base, path, 'POST', { approve: true })]);
    assert.equal(approved[0].result.id, approved[1].result.id);
    await turn(base, conversation.id, '/agents/' + agent.id + '/resume');
    assert.equal((await api(base, '/tickets')).filter(ticket => ticket.title === title).length, 1);
    const saved = await api(base, chat + '/' + conversation.id);
    assert.ok(saved.contextTraces.some(trace => trace.sources.some(source => source.kind === 'TOOL_CHECKPOINT')));
    console.log('Scripted model passed: consecutive real MCP observations, RAG citation, idempotent approval and context restoration');
  } finally {
    model.closeAllConnections();
    await new Promise(resolve => model.close(resolve));
  }
}

const [mode, endpoint, scenario] = process.argv.slice(2);
if (mode === '--protocol') await verifyProtocol(endpoint ?? 'http://127.0.0.1:28582/mcp');
else if (mode === '--management') await verifyManagement(endpoint ?? 'http://127.0.0.1:28580/api');
else if (mode === '--live') await verifyLive(endpoint ?? 'http://127.0.0.1:18573/api', scenario);
else if (mode === '--fixture' || mode === '--offline') await verifyFixture(endpoint ?? 'http://127.0.0.1:28580/api', mode === '--offline');
else throw new Error('Use --protocol, --management, --live, --fixture or --offline');
