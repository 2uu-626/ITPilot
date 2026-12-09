import { useCallback, useState } from 'react';
import { Alert, Button, Select, Spin, Timeline } from 'antd';
import { Link, useParams } from 'react-router-dom';
import { dateLabel, priorityLabel, statusLabel, StatusTag, ticketNumber, transitions } from '../components/TicketDisplay';
import { useLoad } from '../components/useLoad';
import { errorMessage, getTicket, updateStatus, type Status } from '../services/api';

export default function TicketDetail() {
  const { id = '' } = useParams();
  const load = useCallback(() => getTicket(id), [id]);
  const result = useLoad(load);
  const [next, setNext] = useState<Status>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function save(status: Status) {
    setSaving(true);
    setError('');
    try {
      await updateStatus(id, status);
      setNext(undefined);
      result.refresh();
    } catch (failure) { setError(errorMessage(failure)); }
    finally { setSaving(false); }
  }

  const ticket = result.data?.ticket;
  return <>
    <Link to="/tickets">← 返回工单列表</Link>
    {result.loading && <div className="loading"><Spin /></div>}
    {result.error && <Alert showIcon type="error" title={result.error} action={<Button onClick={result.refresh}>重试</Button>} />}
    {ticket && <>
      <div className="page-title detail-heading"><div><h1>{ticket.title}</h1><p>{ticketNumber(ticket.id)} · {dateLabel(ticket.createdAt)}创建</p></div><StatusTag status={ticket.status} /></div>
      <div className="detail-grid">
        <section className="panel padded"><h2>故障描述</h2><p className="description">{ticket.description}</p><p className="muted">优先级 · {priorityLabel[ticket.priority]}</p></section>
        <section className="panel padded">
          <h2>处理进度</h2>
          {error && <Alert showIcon type="error" title={error} />}
          {transitions[ticket.status].length > 0 && <div className="status-actions">
            <Select aria-label="目标状态" placeholder="选择目标状态" value={next} onChange={setNext} disabled={saving}
              options={transitions[ticket.status].map(value => ({ value, label: statusLabel[value] }))} />
            <Button type="primary" loading={saving} disabled={!next} onClick={() => { if (next) void save(next); }}>更新状态</Button>
          </div>}
          <Timeline items={result.data?.records.map(record => ({
            children: <><div>{record.previousStatus ? statusLabel[record.previousStatus] + ' → ' + statusLabel[record.newStatus] : '创建工单'}</div><small className="muted">{dateLabel(record.createdAt)}</small></>,
          }))} />
        </section>
      </div>
    </>}
  </>;
}
