import { Route, Routes } from 'react-router-dom';
import Workspace from './layouts/Workspace';
import Dashboard from './pages/Dashboard';
import Chat from './pages/Chat';
import Tickets from './pages/Tickets';
import TicketDetail from './pages/TicketDetail';
import Knowledge from './pages/Knowledge';
import ModelSettings from './pages/ModelSettings';
import McpTools from './pages/McpTools';

export default function App() {
  return (
    <Routes>
      <Route element={<Workspace />}>
        <Route index element={<Dashboard />} />
        <Route path="chat" element={<Chat />} />
        <Route path="tickets" element={<Tickets />} />
        <Route path="tickets/:id" element={<TicketDetail />} />
        <Route path="knowledge" element={<Knowledge />} />
        <Route path="settings/model" element={<ModelSettings />} />
        <Route path="mcp" element={<McpTools />} />
        <Route path="*" element={<p>页面不存在。</p>} />
      </Route>
    </Routes>
  );
}
