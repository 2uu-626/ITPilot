import { Alert, Button, Form, Input, Modal, Select } from 'antd';
import { useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { priorityLabel } from '../components/TicketDisplay';
import TicketTable from '../components/TicketTable';
import { useLoad } from '../components/useLoad';
import { createTicket, errorMessage, listTickets, type NewTicket } from '../services/api';

export default function Tickets() {
  const result = useLoad(listTickets);
  const [params, setParams] = useSearchParams();
  const open = params.get('create') === '1';
  const [query, setQuery] = useState('');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [form] = Form.useForm<NewTicket>();
  const navigate = useNavigate();
  const tickets = (result.data ?? []).filter(ticket => ticket.title.toLowerCase().includes(query.trim().toLowerCase()));

  async function submit(values: NewTicket) {
    setSaving(true);
    setError('');
    try {
      const ticket = await createTicket(values);
      navigate('/tickets/' + ticket.id);
    } catch (failure) {
      setError(errorMessage(failure));
    } finally { setSaving(false); }
  }

  return <>
    <div className="page-title"><div><h1>IT工单</h1><p>提交故障、查看处理进度和状态记录。</p></div><Button type="primary" onClick={() => setParams({ create: '1' })}>＋ 新建工单</Button></div>
    <section className="panel table-panel">
      <div className="panel-heading"><h2>工单列表</h2><Input aria-label="搜索工单标题" placeholder="搜索工单标题" value={query} onChange={event => setQuery(event.target.value)} style={{ maxWidth: 240 }} /></div>
      {result.error && <Alert showIcon type="error" title={result.error} action={<Button onClick={result.refresh}>重试</Button>} />}
      <TicketTable tickets={tickets} loading={result.loading} paginate />
    </section>
    <Modal title="新建工单" open={open} onCancel={() => { form.resetFields(); setError(''); setParams({}); }}
      onOk={() => form.submit()} confirmLoading={saving} closable={!saving} maskClosable={!saving} cancelButtonProps={{ disabled: saving }} okText="创建工单">
      {error && <Alert showIcon type="error" title={error} />}
      <Form form={form} layout="vertical" initialValues={{ priority: 'NORMAL' }} onFinish={submit}>
        <Form.Item name="title" label="标题" rules={[{ required: true, whitespace: true, message: '请输入工单标题' }]}><Input maxLength={120} /></Form.Item>
        <Form.Item name="description" label="故障描述" rules={[{ required: true, whitespace: true, message: '请输入故障描述' }]}><Input.TextArea rows={4} maxLength={4000} /></Form.Item>
        <Form.Item name="priority" label="优先级" rules={[{ required: true }]}><Select options={Object.entries(priorityLabel).map(([value,label]) => ({ value,label }))} /></Form.Item>
      </Form>
    </Modal>
  </>;
}
