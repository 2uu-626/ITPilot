import { Table } from 'antd';
import { Link } from 'react-router-dom';
import { dateLabel, priorityLabel, StatusTag, ticketNumber } from './TicketDisplay';
import type { Ticket } from '../services/api';

export default function TicketTable({ tickets, loading, paginate = false }: { tickets: Ticket[]; loading: boolean; paginate?: boolean }) {
  return <Table<Ticket> rowKey="id" dataSource={tickets} loading={loading} scroll={{ x: 620 }}
    pagination={paginate ? { pageSize: 8, hideOnSinglePage: true } : false}
    locale={{ emptyText: '暂无工单' }}
    columns={[
      { title: '工单编号', key: 'id', width: 116, render: (_, ticket) => <Link to={'/tickets/' + ticket.id}>{ticketNumber(ticket.id)}</Link> },
      { title: '工单标题', dataIndex: 'title', ellipsis: true, render: (_, ticket) => <Link className="title-link" to={'/tickets/' + ticket.id}>{ticket.title}</Link> },
      { title: '优先级', key: 'priority', width: 86, render: (_, ticket) => <span className={ticket.priority === 'HIGH' ? 'high-priority' : ''}>{priorityLabel[ticket.priority]}</span> },
      { title: '状态', key: 'status', width: 102, render: (_, ticket) => <StatusTag status={ticket.status} /> },
      { title: '更新时间', key: 'updatedAt', width: 175, render: (_, ticket) => dateLabel(ticket.updatedAt) },
    ]} />;
}
