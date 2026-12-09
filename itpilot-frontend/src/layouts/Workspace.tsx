import { AppstoreOutlined, BookOutlined, CommentOutlined, CompassOutlined, FileTextOutlined, SettingOutlined, UserOutlined } from '@ant-design/icons';
import { ApiOutlined } from '@ant-design/icons';
import { NavLink, Outlet, useLocation } from 'react-router-dom';

const menu = [
  // MCP入口放在模型配置下方。
  { to: '/', label: '首页仪表盘', Icon: AppstoreOutlined },
  { to: '/chat', label: 'AI智能服务台', Icon: CommentOutlined },
  { to: '/tickets', label: 'IT工单', Icon: FileTextOutlined },
  { to: '/knowledge', label: '知识库', Icon: BookOutlined },
  { to: '/settings/model', label: '模型配置', Icon: SettingOutlined },
];
menu.push({ to: '/mcp', label: 'MCP工具', Icon: ApiOutlined });

export default function Workspace() {
  const { pathname } = useLocation();
  const active = pathname.startsWith('/tickets/') ? '工单详情' : menu.find(item => item.to === pathname)?.label;
  return (
    <div className="workspace">
      <aside className="sidebar">
        <NavLink to="/" className="brand"><span className="brand-icon"><CompassOutlined /></span><span>ITPilot<small>企业IT服务台</small></span></NavLink>
        <nav aria-label="工作区">
          <div className="nav-heading">工作区</div>
          {menu.map(({ to, label, Icon }) => (
            <NavLink key={to} to={to} end={to === '/'} title={label}><Icon /><span>{label}</span></NavLink>
          ))}
        </nav>
        <div className="sidebar-user"><span className="avatar"><UserOutlined /></span><span>演示用户<small>本地工作区</small></span></div>
      </aside>
      <div className="body">
        <header className="topbar"><span>ITPilot</span><span aria-hidden="true">/</span><strong>{active ?? '工作区'}</strong></header>
        <main className="content"><Outlet /></main>
      </div>
    </div>
  );
}
