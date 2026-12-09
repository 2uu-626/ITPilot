import {
  CheckCircleOutlined, DeleteOutlined, EditOutlined, PlusOutlined, ReloadOutlined, SyncOutlined,
} from '@ant-design/icons';
import {
  Alert, Button, Card, Descriptions, Form, Input, InputNumber, Modal, Popconfirm, Select, Space,
  Switch, Table, Tabs, Tag, Tooltip,
} from 'antd';
import { useCallback, useEffect, useState } from 'react';
import {
  createChatModel, deleteChatModel, getModel, getModelObservability, getModelRouting,
  listChatModels, resetModelCircuit, saveModelRouting, testChatModel, updateChatModel,
  type CallLogView, type ChatModelInput, type ChatModelView, type ModelHealthMetrics,
  type ModelView, type ObservabilityReport, type RoutingRuleInput, type RoutingRuleView,
} from '../services/ai';
import RagModelSettings from '../components/RagModelSettings';

const healthColors: Record<string, string> = {
  HEALTHY: 'green',
  DEGRADED: 'gold',
  UNHEALTHY: 'red',
  UNCONFIGURED: 'default',
};

const circuitColors: Record<string, string> = {
  CLOSED: 'green',
  HALF_OPEN: 'gold',
  OPEN: 'red',
};

const statusColors: Record<string, string> = {
  SUCCESS: 'green',
  FAILED: 'red',
  CIRCUIT_OPEN: 'volcano',
  CANCELLED: 'default',
};

function ChatModelSettings() {
  const [form] = Form.useForm<ChatModelInput>();
  const [legacyInfo, setLegacyInfo] = useState<ModelView>();
  const [models, setModels] = useState<ChatModelView[]>([]);
  const [routing, setRouting] = useState<RoutingRuleView[]>([]);
  const [report, setReport] = useState<ObservabilityReport | null>(null);
  const [loading, setLoading] = useState(true);
  const [savingModel, setSavingModel] = useState(false);
  const [savingRouting, setSavingRouting] = useState(false);
  const [testingId, setTestingId] = useState<string | null>(null);
  const [resettingId, setResettingId] = useState<string | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<ChatModelView | null>(null);
  const [logTab, setLogTab] = useState<'failures' | 'all'>('failures');
  const [notice, setNotice] = useState<{ type: 'success' | 'error'; text: string }>();

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [legacy, modelList, rules, obs] = await Promise.all([
        getModel().catch(() => undefined),
        listChatModels(),
        getModelRouting(),
        getModelObservability(30),
      ]);
      if (legacy) setLegacyInfo(legacy);
      setModels(modelList);
      setRouting(rules);
      setReport(obs);
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '加载模型治理数据失败' });
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  function openCreateModal() {
    setEditing(null);
    form.setFieldsValue({
      id: '',
      name: '',
      provider: 'SiliconFlow',
      baseUrl: legacyInfo?.baseUrl || 'https://api.siliconflow.cn/v1',
      modelName: '',
      apiKey: '',
      temperature: 0.3,
      maxTokens: 4096,
      contextWindow: 16384,
      streamUsage: false,
      supportsFunctionCalling: true,
      supportsSse: true,
      supportsStructuredOutput: true,
      priority: models.length + 1,
      enabled: true,
      isDefault: models.length === 0,
    });
    setModalOpen(true);
  }

  function openEditModal(record: ChatModelView) {
    setEditing(record);
    form.setFieldsValue({
      id: record.id,
      name: record.name,
      provider: record.provider,
      baseUrl: record.baseUrl,
      modelName: record.modelName,
      apiKey: '',
      temperature: record.temperature,
      maxTokens: record.maxTokens,
      contextWindow: record.contextWindow,
      streamUsage: record.streamUsage,
      supportsFunctionCalling: record.supportsFunctionCalling,
      supportsSse: record.supportsSse,
      supportsStructuredOutput: record.supportsStructuredOutput,
      priority: record.priority,
      enabled: record.enabled,
      isDefault: record.isDefault,
    });
    setModalOpen(true);
  }

  async function submitModel(values: ChatModelInput) {
    setSavingModel(true);
    setNotice(undefined);
    try {
      const payload: ChatModelInput = {
        ...values,
        id: editing ? editing.id : (values.id?.trim() || undefined),
        apiKey: values.apiKey?.trim() ? values.apiKey.trim() : undefined,
      };
      if (editing) {
        await updateChatModel(editing.id, payload);
        setNotice({ type: 'success', text: `已更新模型「${values.name}」` });
      } else {
        await createChatModel(payload);
        setNotice({ type: 'success', text: `已新增模型「${values.name}」` });
      }
      setModalOpen(false);
      await loadAll();
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '保存模型配置失败' });
    } finally {
      setSavingModel(false);
    }
  }

  async function handleTest(record: ChatModelView) {
    setTestingId(record.id);
    setNotice(undefined);
    try {
      const res = await testChatModel(record.id);
      setNotice({
        type: 'success',
        text: `模型 ${res.modelName} (${res.provider}) 连接正常，耗时 ${res.latencyMs}ms`,
      });
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '模型连接测试失败' });
    } finally {
      setTestingId(null);
    }
  }

  async function handleResetCircuit(id: string) {
    setResettingId(id);
    setNotice(undefined);
    try {
      const res = await resetModelCircuit(id);
      setNotice({ type: 'success', text: `已重置模型 ${id} 熔断器状态（当前：${res.circuitState}）` });
      await loadAll();
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '重置熔断器失败' });
    } finally {
      setResettingId(null);
    }
  }

  async function handleDelete(record: ChatModelView) {
    setNotice(undefined);
    try {
      await deleteChatModel(record.id);
      setNotice({ type: 'success', text: `已删除模型「${record.name}」` });
      await loadAll();
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '删除模型失败' });
    }
  }

  function updateRule(role: string, patch: Partial<RoutingRuleInput>) {
    setRouting(prev => prev.map(item => (item.role === role ? { ...item, ...patch } : item)));
  }

  async function handleSaveRouting() {
    setSavingRouting(true);
    setNotice(undefined);
    try {
      const rules: RoutingRuleInput[] = routing.map(r => ({
        role: r.role,
        primaryModelId: r.primaryModelId,
        fallbackModelId: r.fallbackModelId ?? null,
      }));
      const saved = await saveModelRouting(rules);
      setRouting(saved);
      setNotice({ type: 'success', text: '已保存任务角色模型路由配置' });
      await loadAll();
    } catch (error) {
      setNotice({ type: 'error', text: error instanceof Error ? error.message : '保存路由配置失败' });
    } finally {
      setSavingRouting(false);
    }
  }

  const metricsMap = new Map<string, ModelHealthMetrics>(
    (report?.models ?? []).map(m => [m.modelId, m]),
  );
  const summary = report?.summary;
  const keyStorageEnabled = legacyInfo?.keyStorageEnabled ?? true;

  return (
    <div className="governance-stack">
      {notice && <Alert type={notice.type} title={notice.text} showIcon closable onClose={() => setNotice(undefined)} />}

      <div className="governance-metrics" aria-label="模型调用汇总指标">
        <div className="governance-metric">
          <span>模型总调用 / 成功 / 失败</span>
          <strong>
            {summary?.totalCalls ?? 0} / {summary?.successCalls ?? 0} / {summary?.failedCalls ?? 0}
          </strong>
        </div>
        <div className="governance-metric">
          <span>退避重试 / 熔断 / 备用降级</span>
          <strong>
            {summary?.retryCount ?? 0} / {summary?.circuitBreaks ?? 0} / {summary?.fallbackCount ?? 0}
          </strong>
        </div>
        <div className="governance-metric">
          <span>平均耗时 / 首Token</span>
          <strong>
            {summary?.avgLatencyMs ?? 0}ms / {summary?.avgFirstTokenMs != null ? `${summary.avgFirstTokenMs}ms` : '—'}
          </strong>
        </div>
        <div className="governance-metric">
          <span>实际总Token vs 估算输入</span>
          <strong>
            {summary?.actualTotalTokens != null ? summary.actualTotalTokens.toLocaleString() : '未返回'} / {(summary?.estimatedInputTokens ?? 0).toLocaleString()}
          </strong>
        </div>
      </div>

      <Card
        size="small"
        title="多模型配置池与健康状态"
        extra={
          <Space wrap>
            <Button icon={<ReloadOutlined />} loading={loading} onClick={() => void loadAll()}>刷新状态</Button>
            <Button type="primary" icon={<PlusOutlined />} onClick={openCreateModal}>新增Chat模型</Button>
          </Space>
        }
      >
        <Table<ChatModelView>
          rowKey="id"
          loading={loading}
          dataSource={models}
          pagination={false}
          size="small"
          scroll={{ x: 960 }}
          columns={[
            {
              title: '模型与供应商',
              key: 'name',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <Space size={6} wrap>
                    <strong>{r.name}</strong>
                    {r.isDefault && <Tag color="geekblue">主默认</Tag>}
                    {!r.enabled && <Tag>已禁用</Tag>}
                    {!r.keyConfigured && <Tag color="warning">未配密钥</Tag>}
                  </Space>
                  <span className="muted">{r.modelName} · {r.provider} · 优先级 {r.priority}</span>
                  <span className="muted">{r.baseUrl}</span>
                </Space>
              ),
            },
            {
              title: '能力矩阵',
              key: 'caps',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <Space size={4} wrap>
                    <Tag color={r.supportsFunctionCalling ? 'blue' : 'default'}>工具 {r.supportsFunctionCalling ? '支持' : '否'}</Tag>
                    <Tag color={r.supportsSse ? 'cyan' : 'default'}>SSE {r.supportsSse ? '支持' : '否'}</Tag>
                    <Tag color={r.supportsStructuredOutput ? 'purple' : 'default'}>结构化 {r.supportsStructuredOutput ? '支持' : '否'}</Tag>
                  </Space>
                  <span className="muted">窗口 {r.contextWindow} · 上限 {r.maxTokens} · Temp {r.temperature}</span>
                </Space>
              ),
            },
            {
              title: '健康与熔断状态',
              key: 'health',
              render: (_, r) => {
                const m = metricsMap.get(r.id);
                const health = m?.healthStatus ?? (r.configured ? 'HEALTHY' : 'UNCONFIGURED');
                const circuit = m?.circuitState ?? 'CLOSED';
                return (
                  <Space orientation="vertical" size={2}>
                    <Space size={4}>
                      <Tag color={healthColors[health] ?? 'default'}>{health}</Tag>
                      <Tag color={circuitColors[circuit] ?? 'default'}>熔断：{circuit}</Tag>
                    </Space>
                    {m?.lastError && (
                      <Tooltip title={m.lastError}>
                        <span className="muted">最近异常：{m.lastError.slice(0, 28)}{m.lastError.length > 28 ? '…' : ''}</span>
                      </Tooltip>
                    )}
                  </Space>
                );
              },
            },
            {
              title: '调用统计与Token',
              key: 'stats',
              render: (_, r) => {
                const m = metricsMap.get(r.id);
                if (!m) return <span className="muted">暂无调用</span>;
                return (
                  <Space orientation="vertical" size={2}>
                    <span>调用 {m.callCount} 次（失败 {m.failureCount} · 降级 {m.fallbackCount}）</span>
                    <span className="muted">
                      均耗 {m.avgLatencyMs}ms{m.avgFirstTokenMs != null ? ` · 首Token ${m.avgFirstTokenMs}ms` : ''}
                    </span>
                    <span className="muted">
                      实际Token {m.actualTotalTokens != null ? m.actualTotalTokens : '未返回'} · 估算输入 {m.estimatedInputTokens}
                    </span>
                  </Space>
                );
              },
            },
            {
              title: '操作',
              key: 'actions',
              render: (_, r) => {
                const m = metricsMap.get(r.id);
                const circuit = m?.circuitState ?? 'CLOSED';
                return (
                  <Space wrap size={4}>
                    <Button size="small" icon={<CheckCircleOutlined />} loading={testingId === r.id}
                      disabled={!r.configured} onClick={() => void handleTest(r)}>测试</Button>
                    <Button size="small" icon={<EditOutlined />} onClick={() => openEditModal(r)}>编辑</Button>
                    {circuit !== 'CLOSED' && (
                      <Button size="small" icon={<SyncOutlined />} loading={resettingId === r.id}
                        onClick={() => void handleResetCircuit(r.id)}>重置熔断</Button>
                    )}
                    {!r.isDefault && r.id !== 'default-chat' && (
                      <Popconfirm title={`确认删除模型「${r.name}」？`} okText="删除" cancelText="取消"
                        onConfirm={() => void handleDelete(r)}>
                        <Button size="small" danger icon={<DeleteOutlined />}>删除</Button>
                      </Popconfirm>
                    )}
                  </Space>
                );
              },
            },
          ]}
        />
      </Card>

      <Card
        size="small"
        title="任务角色模型路由（ModelRouter 主备分配）"
        extra={
          <Button type="primary" loading={savingRouting} onClick={() => void handleSaveRouting()}>
            保存路由配置
          </Button>
        }
      >
        <p className="muted" style={{ marginBottom: 12 }}>
          未配置备用模型时，系统继续使用主模型运行；配置备用模型后，主模型遇到限流（429）、5xx、连接失败或熔断开启（OPEN）时将按能力兼容前提自动切换。
        </p>
        <Table<RoutingRuleView>
          rowKey="role"
          loading={loading}
          dataSource={routing}
          pagination={false}
          size="small"
          columns={[
            {
              title: '任务角色',
              key: 'roleLabel',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <strong>{r.roleLabel}</strong>
                  <span className="muted">{r.role}</span>
                </Space>
              ),
            },
            {
              title: '能力要求',
              key: 'req',
              render: (_, r) => (
                <Space size={4} wrap>
                  {r.requiresTools && <Tag color="blue">Function Calling</Tag>}
                  {r.requiresSse && <Tag color="cyan">SSE流式</Tag>}
                  {r.requiresStructuredOutput && <Tag color="purple">结构化输出</Tag>}
                  {!r.requiresTools && !r.requiresSse && !r.requiresStructuredOutput && <Tag>通用</Tag>}
                </Space>
              ),
            },
            {
              title: '主模型（Primary）',
              key: 'primary',
              width: 260,
              render: (_, r) => (
                <Select
                  style={{ width: '100%' }}
                  value={r.primaryModelId ?? undefined}
                  onChange={val => updateRule(r.role, { primaryModelId: val })}
                  options={models.map(m => ({
                    label: `${m.name} (${m.modelName})${!m.enabled ? ' [禁用]' : ''}`,
                    value: m.id,
                  }))}
                />
              ),
            },
            {
              title: '备用模型（Fallback）',
              key: 'fallback',
              width: 260,
              render: (_, r) => (
                <Select
                  style={{ width: '100%' }}
                  allowClear
                  placeholder="未配置（仅使用主模型）"
                  value={r.fallbackModelId ?? undefined}
                  onChange={val => updateRule(r.role, { fallbackModelId: val ?? null })}
                  options={models.filter(m => m.id !== r.primaryModelId).map(m => ({
                    label: `${m.name} (${m.modelName})${!m.enabled ? ' [禁用]' : ''}`,
                    value: m.id,
                  }))}
                />
              ),
            },
          ]}
        />
      </Card>

      <Card
        size="small"
        title="调用监控与失败 / 降级审计日志"
        extra={
          <Space>
            <Button size="small" type={logTab === 'failures' ? 'primary' : 'default'} onClick={() => setLogTab('failures')}>
              失败与降级 ({report?.recentFailures.length ?? 0})
            </Button>
            <Button size="small" type={logTab === 'all' ? 'primary' : 'default'} onClick={() => setLogTab('all')}>
              最近全部调用 ({report?.recentCalls.length ?? 0})
            </Button>
          </Space>
        }
      >
        <Table<CallLogView>
          rowKey="id"
          loading={loading}
          size="small"
          pagination={{ pageSize: 8 }}
          scroll={{ x: 960 }}
          dataSource={logTab === 'failures' ? (report?.recentFailures ?? []) : (report?.recentCalls ?? [])}
          columns={[
            {
              title: 'Trace / 角色',
              key: 'trace',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <Tooltip title={r.traceId}><span>{r.traceId.slice(0, 8)} · {r.taskRole}</span></Tooltip>
                  <span className="muted">{r.executionMode ?? '—'} / {r.agentName ?? '—'}</span>
                </Space>
              ),
            },
            {
              title: '模型与供应商',
              key: 'model',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <span>{r.modelName}</span>
                  <span className="muted">{r.provider} · 熔断 {r.circuitState}</span>
                </Space>
              ),
            },
            {
              title: '状态与类型',
              key: 'status',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <Space size={4} wrap>
                    <Tag color={statusColors[r.status] ?? 'default'}>{r.status}</Tag>
                    {r.isFallback && <Tag color="orange">备用切换</Tag>}
                    {r.retryAttempt > 0 && <Tag color="gold">重试 #{r.retryAttempt}</Tag>}
                  </Space>
                  {r.failureKind && <span className="muted">{r.failureKind}{r.httpStatus ? ` (HTTP ${r.httpStatus})` : ''}</span>}
                </Space>
              ),
            },
            {
              title: '耗时与Token',
              key: 'perf',
              render: (_, r) => (
                <Space orientation="vertical" size={2}>
                  <span>总 {r.latencyMs}ms{r.firstTokenMs != null ? ` · 首Token ${r.firstTokenMs}ms` : ''}</span>
                  <span className="muted">
                    实 {r.actualTotalTokens ?? '未返回'} / 估 {r.estimatedInputTokens ?? '—'}
                  </span>
                </Space>
              ),
            },
            {
              title: '失败 / 降级原因',
              dataIndex: 'errorMessage',
              key: 'err',
              render: (v: string | null) => v ? <span className="muted">{v}</span> : <span className="muted">—</span>,
            },
          ]}
        />
      </Card>

      <Modal
        open={modalOpen}
        title={editing ? `编辑Chat模型：${editing.name}` : '新增Chat模型'}
        okText="保存模型"
        cancelText="取消"
        confirmLoading={savingModel}
        onCancel={() => setModalOpen(false)}
        onOk={() => form.submit()}
        width={640}
        destroyOnHidden
      >
        <Form form={form} layout="vertical" onFinish={submitModel}>
          <Descriptions size="small" column={1} style={{ marginBottom: 8 }}>
            <Descriptions.Item label="安全存储">
              API Key 将使用 AES-256-GCM 与服务端密钥绑定 Base URL 加密保存，页面永不回显明文。
            </Descriptions.Item>
          </Descriptions>
          {!editing && (
            <Form.Item label="模型标识ID（可选）" name="id" extra="留空将自动生成，只能包含字母、数字、连字符和下划线">
              <Input placeholder="例如 backup-qwen" maxLength={64} />
            </Form.Item>
          )}
          <div className="model-parameters">
            <Form.Item style={{ flex: 1, minWidth: 220 }} label="显示名称" name="name" rules={[{ required: true }]}>
              <Input placeholder="例如 备用通义模型" maxLength={120} />
            </Form.Item>
            <Form.Item style={{ flex: 1, minWidth: 200 }} label="供应商名称" name="provider" rules={[{ required: true }]}>
              <Input placeholder="SiliconFlow / OpenAI / Local" maxLength={80} />
            </Form.Item>
          </div>
          <Form.Item label="API Base URL" name="baseUrl" rules={[{ required: true }]}>
            <Input placeholder="https://api.siliconflow.cn/v1" maxLength={512} />
          </Form.Item>
          <Form.Item label="模型名称（Model Name）" name="modelName" rules={[{ required: true }]}>
            <Input placeholder="Qwen/Qwen3.5-4B" maxLength={160} />
          </Form.Item>
          <Form.Item
            label="API Key"
            name="apiKey"
            rules={editing ? [] : [{ required: true, message: '新增模型必须手动配置API Key' }]}
            extra={keyStorageEnabled
              ? editing?.keyConfigured ? '已加密保存密钥，留空将继续沿用原密钥（更改 Base URL 时需重新填写）。' : '密钥保存后不会回显。'
              : '服务端未配置 ITPILOT_AI_ENCRYPTION_KEY。'}
          >
            <Input.Password autoComplete="new-password" maxLength={4096} visibilityToggle={false} disabled={!keyStorageEnabled} />
          </Form.Item>
          <div className="model-parameters">
            <Form.Item label="Temperature" name="temperature" rules={[{ required: true }]}>
              <InputNumber min={0} max={2} step={0.1} />
            </Form.Item>
            <Form.Item label="Max Tokens" name="maxTokens" rules={[{ required: true }]}>
              <InputNumber min={16} max={32768} precision={0} />
            </Form.Item>
            <Form.Item label="上下文窗口" name="contextWindow" rules={[{ required: true }]}>
              <InputNumber min={4096} max={262144} step={1024} precision={0} />
            </Form.Item>
            <Form.Item label="优先级（越小越高）" name="priority" rules={[{ required: true }]}>
              <InputNumber min={1} max={1000} precision={0} />
            </Form.Item>
          </div>
          <Space wrap size={18}>
            <Form.Item label="启用状态" name="enabled" valuePropName="checked"><Switch /></Form.Item>
            <Form.Item label="设为默认主模型" name="isDefault" valuePropName="checked"><Switch /></Form.Item>
            <Form.Item label="流式Token统计" name="streamUsage" valuePropName="checked"><Switch /></Form.Item>
            <Form.Item label="Function Calling" name="supportsFunctionCalling" valuePropName="checked"><Switch /></Form.Item>
            <Form.Item label="SSE流式" name="supportsSse" valuePropName="checked"><Switch /></Form.Item>
            <Form.Item label="结构化输出" name="supportsStructuredOutput" valuePropName="checked"><Switch /></Form.Item>
          </Space>
        </Form>
      </Modal>
    </div>
  );
}

export default function ModelSettings() {
  return <>
    <div className="page-title"><div><h1>模型治理与配置</h1><p>多模型管理、角色路由、熔断降级监控，以及向量化和检索重排序配置。</p></div></div>
    <section className="panel padded model-settings">
      <Tabs items={[
        { key: 'chat', label: 'Chat 多模型治理', children: <ChatModelSettings /> },
        { key: 'embedding', label: 'Embedding', children: <RagModelSettings kind="embedding" /> },
        { key: 'rerank', label: 'Rerank', children: <RagModelSettings kind="rerank" /> },
      ]} />
    </section>
  </>;
}
