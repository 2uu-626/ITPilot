import { Alert, Button, Card, Empty, Input, Select, Space, Tag } from 'antd';
import { useEffect, useState } from 'react';

type Parameter = { type: 'string'; pattern?: string; maxLength?: number; enum?: string[] };
type Tool = { name: string; description: string; schema: {
  properties: Record<string, Parameter>; required: string[];
} };
type Overview = {
  server: { serverName: string; state: string; protocolVersion: string | null; error: string | null; tools: Tool[] };
  stats: { name: string; calls: number; lastElapsedMs: number; lastError: string | null }[];
};
type Outcome = { succeeded: boolean; result: unknown; error: string | null; elapsedMs: number };
const statusNames: Record<string, string> = { CONNECTED: '已连接', UNAVAILABLE: '无法连接', CONNECTING: '连接中', DISABLED: '未启用' };

async function mcp<T>(path = '', args?: Record<string, string>): Promise<T> {
  const response = await fetch('/api/mcp' + path, args === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(args),
  });
  const body = await response.json();
  if (!response.ok || !body.success) throw new Error(body.message || 'MCP请求失败');
  return body.data;
}

export default function McpTools() {
  const [overview, setOverview] = useState<Overview>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [opening, setOpening] = useState('');
  const [args, setArgs] = useState<Record<string, string>>({});
  const [testing, setTesting] = useState(false);
  const [outcome, setOutcome] = useState<Outcome>();

  async function load() {
    setBusy(true);
    setError('');
    try { setOverview(await mcp<Overview>()); }
    catch (failure) { setError(failure instanceof Error ? failure.message : '无法读取MCP工具'); }
    finally { setBusy(false); }
  }
  useEffect(() => { void load(); }, []);

  async function test(tool: Tool) {
    setTesting(true);
    setError('');
    setOutcome(undefined);
    try {
      setOutcome(await mcp<Outcome>('/tools/' + encodeURIComponent(tool.name) + '/test', args));
      await load();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '工具测试失败');
    } finally { setTesting(false); }
  }

  const server = overview?.server;
  return <section className="mcp-page">
    <div className="page-heading"><h1>MCP工具</h1><p>查看和测试IT诊断工具。设备、故障和服务状态均来自模拟企业数据。</p></div>
    <Card title={server?.serverName ?? 'MCP工具服务'} extra={<Button loading={busy} onClick={load}>刷新状态</Button>}>
      <Space wrap>
        <Tag color={server?.state === 'CONNECTED' ? 'green' : server?.state === 'UNAVAILABLE' ? 'red' : 'default'}>
          {statusNames[server?.state ?? 'CONNECTING'] ?? '未知状态'}
        </Tag>
        {server?.protocolVersion && <span>Streamable HTTP · {server.protocolVersion}</span>}
      </Space>
      {(server?.error || error) && <Alert showIcon type="error" message={error || server?.error} />}
    </Card>
    {server && !server.tools.length && <Card><Empty description="暂无已发现的授权工具" /></Card>}
    {server?.tools.map(tool => {
      const stat = overview?.stats.find(row => row.name === tool.name);
      return <Card key={tool.name} title={tool.name} extra={<Tag color="blue">MCP·只读</Tag>}>
        <p>{tool.description}</p>
        <p className="mcp-meta">调用 {stat?.calls ?? 0} 次{stat && <> · 最近耗时 {stat.lastElapsedMs} ms</>}</p>
        {stat?.lastError && <p className="mcp-meta">最近错误：{stat.lastError}</p>}
        <details><summary>参数Schema</summary><pre>{JSON.stringify(tool.schema, null, 2)}</pre></details>
        {opening === tool.name ? <form onSubmit={event => { event.preventDefault(); void test(tool); }}>
          {Object.entries(tool.schema.properties).map(([field, parameter]) => <label key={field}>
            {field}{tool.schema.required.includes(field) && '（必填）'}
            {parameter.enum ? <Select aria-label={field} value={args[field]} onChange={value => setArgs(previous => ({ ...previous, [field]: value }))}
              options={parameter.enum.map(value => ({ value, label: value }))} /> :
              <Input value={args[field] ?? ''} maxLength={parameter.maxLength} required={tool.schema.required.includes(field)}
                onChange={event => { const value = event.target.value; setArgs(previous => ({ ...previous, [field]: value })); }} />}
          </label>)}
          <Button type="primary" htmlType="submit" loading={testing} disabled={tool.schema.required.some(field => !args[field]?.trim())}>执行测试</Button>
          {outcome && <div>
            <Alert showIcon type={outcome.succeeded ? 'success' : 'error'}
              message={outcome.succeeded ? `调用成功 · ${outcome.elapsedMs} ms` : outcome.error} />
            {outcome.result != null && <pre>{JSON.stringify(outcome.result, null, 2)}</pre>}
          </div>}
        </form> : <Button onClick={() => { setOpening(tool.name); setArgs({}); setOutcome(undefined); }} disabled={testing}>测试工具</Button>}
      </Card>;
    })}
  </section>;
}
