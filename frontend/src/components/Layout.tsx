import { Link, NavLink, Outlet } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext';
import { Button } from './ui';
import { GatewayStatusBanner } from './GatewayStatusBanner';

export function Layout() {
  const { customer, isAdmin, logout } = useAuth();
  const navClass = ({ isActive }: { isActive: boolean }) =>
    `rounded-md px-3 py-1.5 font-medium ${isActive ? 'bg-slate-100 text-slate-900' : 'text-slate-600 hover:text-slate-900'}`;
  return (
    <div className="min-h-screen">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-7xl items-center justify-between gap-4 px-4 py-3 sm:px-6">
          <Link to="/dashboard" className="flex items-center gap-2 font-semibold text-slate-900">
            <img src="/favicon.svg" alt="" className="h-7 w-7" />
            SmartLB-AI
          </Link>
          <nav className="flex items-center gap-1 text-sm">
            <NavLink to="/dashboard" className={navClass}>
              My websites
            </NavLink>
            {isAdmin && (
              <NavLink to="/admin" className={navClass}>
                Admin Console
              </NavLink>
            )}
          </nav>
          <div className="flex items-center gap-3 text-sm">
            {customer && (
              <span className="hidden text-slate-600 sm:inline" title={customer.email}>
                {customer.name}
                {isAdmin && (
                  <span className="ml-2 rounded-full bg-violet-100 px-2 py-0.5 text-xs font-medium text-violet-800 ring-1 ring-inset ring-violet-600/30">
                    Admin
                  </span>
                )}
              </span>
            )}
            <Button variant="secondary" onClick={logout}>
              Sign out
            </Button>
          </div>
        </div>
      </header>
      <GatewayStatusBanner />
      <main className="mx-auto max-w-7xl px-4 py-6 sm:px-6">
        <Outlet />
      </main>
    </div>
  );
}
