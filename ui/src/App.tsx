import { NavLink, Navigate, Route, Routes } from 'react-router-dom';
import { API_URL, MOCK_URL } from './lib/config';
import { WorkflowsPage } from './pages/Workflows';
import { WorkflowEditorPage } from './pages/WorkflowEditor';
import { ExecutionsPage } from './pages/Executions';
import { ExecutionDetailPage } from './pages/ExecutionDetail';
import { MockApisPage } from './pages/MockApis';
import { StatsPage } from './pages/Stats';

const NAV = [
  { to: '/workflows', label: 'Workflows', icon: 'M4 6h16M4 12h10M4 18h6' },
  { to: '/executions', label: 'Executions', icon: 'M5 4l14 8-14 8V4z' },
  { to: '/mocks', label: 'Mock APIs', icon: 'M4 7h16v10H4zM8 11h.01M12 11h4' },
  { to: '/stats', label: 'Stats', icon: 'M5 19V11M12 19V5M19 19v-6' },
];

export function App() {
  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="brand">
          <span className="brand-mark">⇄</span>
          <span>DevRelay</span>
        </div>
        <nav>
          {NAV.map((n) => (
            <NavLink key={n.to} to={n.to} className={({ isActive }) => `nav-item${isActive ? ' active' : ''}`}>
              <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden>
                <path d={n.icon} fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
              {n.label}
            </NavLink>
          ))}
        </nav>
        <div className="sidebar-foot mono">
          <div title="Engine">{API_URL.replace(/^https?:\/\//, '')}</div>
          <div title="Mock APIs">{MOCK_URL.replace(/^https?:\/\//, '')}</div>
        </div>
      </aside>
      <main className="content">
        <Routes>
          <Route path="/" element={<Navigate to="/workflows" replace />} />
          <Route path="/workflows" element={<WorkflowsPage />} />
          <Route path="/workflows/new" element={<WorkflowEditorPage key="new" />} />
          <Route path="/workflows/:id" element={<WorkflowEditorPage />} />
          <Route path="/executions" element={<ExecutionsPage />} />
          <Route path="/executions/:id" element={<ExecutionDetailPage />} />
          <Route path="/mocks" element={<MockApisPage />} />
          <Route path="/stats" element={<StatsPage />} />
          <Route path="*" element={<div className="empty">Page not found.</div>} />
        </Routes>
      </main>
    </div>
  );
}
