import { ArrowRightOutlined, CheckCircleOutlined, ClockCircleOutlined, DatabaseOutlined, FileTextOutlined, SyncOutlined } from '@ant-design/icons';
import { Alert } from 'antd';
import { Link } from 'react-router-dom';
import { useLoad } from '../components/useLoad';
import TicketTable from '../components/TicketTable';
import { getReadiness, listTickets } from '../services/api';

export default function Dashboard() {
  const ticketData = useLoad(listTickets);
  const readiness = useLoad(getReadiness);
  const tickets = ticketData.data ?? [];
  const metrics = [
    { label: '全部工单', value: tickets.length, Icon: FileTextOutlined, color: 'blue' },
    { label: '待处理', value: tickets.filter(ticket => ticket.status === 'PENDING').length, Icon: ClockCircleOutlined, color: 'orange' },
    { label: '处理中', value: tickets.filter(ticket => ticket.status === 'IN_PROGRESS').length, Icon: SyncOutlined, color: 'violet' },
    { label: '已解决', value: tickets.filter(ticket => ticket.status === 'RESOLVED').length, Icon: CheckCircleOutlined, color: 'green' },
  ];
  const services = [{ key: 'postgres', title: 'PostgreSQL' }, { key: 'pgvector', title: 'pgvector' }, { key: 'redis', title: 'Redis' }] as const;
  return <>
    <div className="page-title"><div><h1>工作台概览</h1><p>查看工单进度与本地基础设施状态。</p></div><Link className="primary-link" to="/tickets?create=1">＋ 新建工单</Link></div>
    <div className="metrics">{metrics.map(({ label, value, Icon, color }) => (
      <section className="panel metric" key={label}><span className={'metric-icon ' + color}><Icon /></span><span>{label}</span><strong>{ticketData.data ? value : '—'}</strong></section>
    ))}</div>
    <div className="dashboard-grid">
      <section className="panel table-panel">
        <div className="panel-heading"><h2>最近工单</h2><Link to="/tickets">查看全部 <ArrowRightOutlined /></Link></div>
        {ticketData.error && <Alert showIcon type="error" title={ticketData.error} />}
        <TicketTable tickets={tickets.slice(0, 5)} loading={ticketData.loading} />
      </section>
      <section className="panel status-panel">
        <div className="panel-heading"><h2><DatabaseOutlined /> 服务状态</h2><button className="text-button" onClick={readiness.refresh}>刷新</button></div>
        {services.map(service => {
          const up = readiness.data?.[service.key];
          return <div className="service-row" key={service.key}><span>{service.title}</span><span className={'service-state ' + (up ? 'ready' : '')}><i />{readiness.loading ? '检查中' : up === undefined ? '无法检查' : up ? '已连接' : '未就绪'}</span></div>;
        })}
      </section>
    </div>
  </>;
}
