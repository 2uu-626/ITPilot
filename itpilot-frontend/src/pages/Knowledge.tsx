import { PlusOutlined, SearchOutlined, UploadOutlined } from '@ant-design/icons';
import { Alert, Button, Checkbox, Empty, Form, Input, InputNumber, Modal, Pagination, Popconfirm,
  Progress, Select, Space, Table, Tag, Upload } from 'antd';
import { useEffect, useState } from 'react';
import { errorMessage } from '../services/api';
import { createKnowledge, defaultKnowledge, deleteKnowledge, getChunks, getDocument, listDocuments, listKnowledge,
  reindexDocument, removeDocument, searchKnowledge, updateKnowledge, uploadDocument,
  type Chunk, type KnowledgeBase, type KnowledgeDocument, type KnowledgeInput, type RetrievalTrace } from '../services/knowledge';
import RetrievalSources from '../components/RetrievalSources';

const stages: Record<string, string> = { QUEUED: '排队中', PARSING: '解析中', SPLITTING: '切分中', EMBEDDING: '向量化中', READY: '完成', FAILED: '失败' };
const vectors: Record<string, string> = { PENDING: '待处理', READY: '已入库', UNCONFIGURED: '待配置Embedding', FAILED: '向量化失败' };
const pageSize = 30;

export default function Knowledge() {
  const [form] = Form.useForm<KnowledgeInput>();
  const [libraries, setLibraries] = useState<KnowledgeBase[]>([]);
  const [selected, setSelected] = useState<number>();
  const [documents, setDocuments] = useState<KnowledgeDocument[]>([]);
  const [editing, setEditing] = useState<'new' | 'edit'>();
  const [preview, setPreview] = useState<KnowledgeDocument>();
  const [chunks, setChunks] = useState<Chunk[]>([]);
  const [page, setPage] = useState(1);
  const [query, setQuery] = useState('');
  const [trace, setTrace] = useState<RetrievalTrace>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [searching, setSearching] = useState(false);
  const current = libraries.find(item => item.id === selected);

  async function refreshLibraries() {
    const results = await listKnowledge();
    setLibraries(results);
    return results;
  }

  useEffect(() => {
    let alive = true;
    void listKnowledge().then(rows => {
      if (alive) { setLibraries(rows); setSelected(rows[0]?.id); }
    }).catch(problem => { if (alive) setError(errorMessage(problem)); });
    return () => { alive = false; };
  }, []);

  useEffect(() => {
    if (selected == null) return;
    let active = true;
    let timer: ReturnType<typeof setTimeout>;
    async function refresh() {
      try {
        const rows = await listDocuments(selected!);
        if (active) {
          setDocuments(rows);
          setPreview(previous => previous && rows.find(row => row.id === previous.id));
          timer = setTimeout(() => void refresh(), rows.some(row => row.state === 'QUEUED' || row.state === 'PROCESSING') ? 1400 : 5000);
        }
      } catch (problem) {
        if (active) setError(errorMessage(problem));
      }
    }
    void refresh();
    return () => { active = false; clearTimeout(timer); };
  }, [selected]);

  useEffect(() => {
    if (!preview || preview.state !== 'READY') return;
    let active = true;
    void getChunks(preview.knowledgeId, preview.id, (page - 1) * pageSize, pageSize)
      .then(rows => { if (active) setChunks(rows); })
      .catch(problem => { if (active) setError(errorMessage(problem)); });
    return () => { active = false; };
  }, [preview?.id, preview?.knowledgeId, preview?.state, page]);

  function select(id?: number) {
    setSelected(id); setDocuments([]); setPreview(undefined); setTrace(undefined); setQuery('');
  }

  async function operation(task: () => Promise<void>) {
    setError(''); setBusy(true);
    try { await task(); } catch (problem) { setError(errorMessage(problem)); }
    finally { setBusy(false); }
  }

  function edit(value: 'new' | 'edit') {
    form.setFieldsValue(value === 'new' ? defaultKnowledge : (current ?? defaultKnowledge));
    setEditing(value);
  }

  async function save(values: KnowledgeInput) {
    await operation(async () => {
      const row = editing === 'edit' && selected != null
        ? await updateKnowledge(selected, values) : await createKnowledge(values);
      setEditing(undefined);
      await refreshLibraries();
      if (row.id !== selected) select(row.id);
      else { setDocuments(await listDocuments(row.id)); setTrace(undefined); }
    });
  }

  async function inspect(row: KnowledgeDocument) {
    await operation(async () => {
      setChunks([]); setPage(1);
      setPreview(await getDocument(row.knowledgeId, row.id));
    });
  }

  function upload(file: File) {
    if (selected == null) return;
    if (file.size < 1 || file.size > 10 * 1024 * 1024) { setError('请上传10MB以内的非空文件'); return; }
    void operation(async () => {
      await uploadDocument(selected, file);
      setDocuments(await listDocuments(selected));
      await refreshLibraries();
    });
  }

  async function search() {
    if (!selected || !query.trim()) return;
    setError(''); setSearching(true);
    try { setTrace(await searchKnowledge(selected, query.trim())); }
    catch (problem) { setError(errorMessage(problem)); }
    finally { setSearching(false); }
  }

  return <>
    <div className="page-title"><div><h1>知识库</h1><p>管理企业IT文档、分块与检索策略。</p></div>
      <Button type="primary" icon={<PlusOutlined />} disabled={busy} onClick={() => edit('new')}>新建知识库</Button>
    </div>
    {error && <Alert type="error" showIcon title={error} closable onClose={() => setError('')} />}
    {libraries.length === 0 ? <section className="panel padded"><Empty description="暂无知识库" /></section> : <>
      <section className="panel padded knowledge-toolbar">
        <Select aria-label="选择知识库" value={selected} disabled={busy || searching} onChange={select}
          options={libraries.map(item => ({ label: item.name, value: item.id }))} />
        {current && <Space wrap>
          <Button disabled={busy} onClick={() => edit('edit')}>编辑与检索策略</Button>
          <Popconfirm title="删除所选知识库及其文档和向量？" okText="删除" cancelText="取消"
            onConfirm={() => operation(async () => {
              await deleteKnowledge(current.id);
              const remaining = await refreshLibraries();
              select(remaining[0]?.id);
            })}>
            <Button danger disabled={busy}>删除知识库</Button>
          </Popconfirm>
        </Space>}
        {current?.description && <span className="muted">{current.description}</span>}
      </section>
      {current && <>
        <section className="panel table-panel">
          <div className="panel-heading"><h2>文档列表</h2>
            <Upload accept=".pdf,.docx,.txt,.md,.markdown" showUploadList={false} disabled={busy}
              beforeUpload={file => { upload(file); return Upload.LIST_IGNORE; }}>
              <Button icon={<UploadOutlined />} disabled={busy}>上传文档</Button>
            </Upload>
          </div>
          <Table<KnowledgeDocument> rowKey="id" dataSource={documents} scroll={{ x: 760 }} pagination={{ pageSize: 10 }}
            columns={[
              { title: '文档', dataIndex: 'name', render: (name: string, row) => <Button type="link" onClick={() => void inspect(row)}>{name}</Button> },
              { title: '解析进度', render: (_, row) => <Space orientation="vertical" size={2}>
                <span>{stages[row.stage] ?? row.stage}</span><Progress percent={row.progress} size="small"
                  status={row.state === 'FAILED' ? 'exception' : row.state === 'PROCESSING' ? 'active' : 'normal'} />
              </Space> },
              { title: '分块', dataIndex: 'chunkCount', width: 70 },
              { title: '向量', render: (_, row) => <Tag color={row.vectorState === 'READY' ? 'green' : row.vectorState === 'FAILED' ? 'red' : 'default'}>
                {vectors[row.vectorState]}</Tag> },
              { title: '操作', render: (_, row) => <Space>
                <Button size="small" disabled={busy || row.state === 'PROCESSING' || row.state === 'QUEUED'} onClick={() => void operation(async () => {
                  const value = await reindexDocument(row.knowledgeId, row.id);
                  setDocuments(previous => previous.map(item => item.id === value.id ? value : item));
                })}>{row.state === 'FAILED' || row.vectorState === 'FAILED' ? '重试' : '重新索引'}</Button>
                <Popconfirm title="删除文档及其向量？" okText="删除" cancelText="取消" onConfirm={() => operation(async () => {
                  await removeDocument(row.knowledgeId, row.id);
                  setDocuments(previous => previous.filter(item => item.id !== row.id));
                  if (preview?.id === row.id) setPreview(undefined);
                  await refreshLibraries();
                })}><Button size="small" danger disabled={busy}>删除</Button></Popconfirm>
              </Space> },
            ]} />
        </section>
        <section className="panel padded knowledge-search">
          <h2>检索测试</h2>
          <form onSubmit={event => { event.preventDefault(); void search(); }} className="knowledge-query">
            <Input placeholder="输入要检索的企业IT问题" value={query} maxLength={2000}
              onChange={event => setQuery(event.target.value)} />
            <Button htmlType="submit" icon={<SearchOutlined />} type="primary" loading={searching} disabled={!query.trim()}>检索</Button>
          </form>
          {trace && <RetrievalSources trace={trace} />}
        </section>
      </>}
    </>}
    <Modal title={editing === 'new' ? '新建知识库' : '编辑知识库和检索策略'} open={Boolean(editing)} forceRender
      onCancel={() => setEditing(undefined)} onOk={() => form.submit()} confirmLoading={busy} width={650}>
      <Form form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label="名称" rules={[{ required: true, whitespace: true }]}><Input maxLength={120} /></Form.Item>
        <Form.Item name="description" label="说明"><Input.TextArea rows={2} maxLength={1000} /></Form.Item>
        <div className="knowledge-form-grid">
          <Form.Item name="chunkSize" label="Chunk大小（字符）" rules={[{ required: true }]}><InputNumber min={100} max={2000} precision={0} /></Form.Item>
          <Form.Item name="chunkOverlap" label="Chunk Overlap" rules={[{ required: true }]}><InputNumber min={0} max={1999} precision={0} /></Form.Item>
        </div>
        <Space wrap>
          {([['vector', '向量'], ['keyword', '关键词'], ['rrf', 'RRF融合'], ['rerank', 'Rerank'], ['rewrite', '查询重写']] as const).map(([field, label]) =>
            <Form.Item key={field} name={['strategy', field]} valuePropName="checked"><Checkbox>{label}</Checkbox></Form.Item>)}
        </Space>
        <div className="knowledge-form-grid">
          <Form.Item name={['strategy', 'candidates']} label="候选数" rules={[{ required: true }]}><InputNumber min={1} max={30} precision={0} /></Form.Item>
          <Form.Item name={['strategy', 'topK']} label="最终片段数" rules={[{ required: true }]}><InputNumber min={1} max={10} precision={0} /></Form.Item>
          <Form.Item name={['strategy', 'rrfK']} label="RRF参数k" rules={[{ required: true }]}><InputNumber min={1} max={120} precision={0} /></Form.Item>
          <Form.Item name={['strategy', 'minSimilarity']} label="最小余弦相似度（0关闭）" rules={[{ required: true }]}><InputNumber min={0} max={1} step={0.05} /></Form.Item>
        </div>
        <p className="muted">同时启用向量和关键词即进行混合检索。修改Chunk参数会重新索引此知识库的文档。</p>
      </Form>
    </Modal>
    <Modal open={Boolean(preview)} title={preview?.name} onCancel={() => setPreview(undefined)} footer={null} width={760}>
      {preview && <Space orientation="vertical" className="knowledge-preview">
        <Space wrap><Tag>{stages[preview.stage] ?? preview.stage}</Tag><Tag>{vectors[preview.vectorState]}</Tag>
          <span>{preview.format.toUpperCase()} · {Math.ceil(preview.fileSize / 1024)} KB · {preview.chunkCount}片段</span></Space>
        {preview.error && <Alert type="warning" title={preview.error} />}
        {preview.state === 'READY' && chunks.map(chunk => <details className="rag-excerpt" key={chunk.id}>
          <summary>片段{chunk.ordinal}{chunk.page != null ? ' · 第' + chunk.page + '页' : ''}{chunk.heading ? ' · ' + chunk.heading : ''}
            {' · ' + chunk.startOffset + '–' + chunk.endOffset}</summary><pre>{chunk.text}</pre>
        </details>)}
        {preview.state === 'READY' && preview.chunkCount > pageSize &&
          <Pagination current={page} pageSize={pageSize} total={preview.chunkCount} showSizeChanger={false} onChange={setPage} />}
      </Space>}
    </Modal>
  </>;
}
