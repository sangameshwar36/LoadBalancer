import { lazy, Suspense } from 'react';
import { Navigate, Route, Routes } from 'react-router-dom';
import { AuthProvider } from './auth/AuthContext';
import { RequireAdmin, RequireAuth } from './auth/RequireAuth';
import { Layout } from './components/Layout';
import { LoginPage, RegisterPage } from './pages/AuthPages';
import { DashboardPage } from './pages/DashboardPage';
import { AdminPage } from './pages/AdminPage';
import { Spinner } from './components/ui';
import { ToastProvider } from './components/Toast';

// The console carries the chart library: load it on first visit so login and the list stay light.
const WebsiteConsolePage = lazy(() => import('./pages/WebsiteConsolePage').then((m) => ({ default: m.WebsiteConsolePage })));

export function App() {
  return (
    <AuthProvider>
      <ToastProvider>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route path="/register" element={<RegisterPage />} />
          <Route element={<RequireAuth />}>
            <Route element={<Layout />}>
              <Route path="/dashboard" element={<DashboardPage />} />
              <Route element={<RequireAdmin />}>
                <Route path="/admin" element={<AdminPage />} />
              </Route>
              <Route
                path="/websites/:websiteId"
                element={
                  <Suspense
                    fallback={
                      <div className="flex items-center gap-2 py-16 text-sm text-slate-500">
                        <Spinner /> Loading console…
                      </div>
                    }
                  >
                    <WebsiteConsolePage />
                  </Suspense>
                }
              />
            </Route>
          </Route>
          <Route path="*" element={<Navigate to="/dashboard" replace />} />
        </Routes>
      </ToastProvider>
    </AuthProvider>
  );
}
